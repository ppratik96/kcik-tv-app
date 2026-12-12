/**
 * File: TvVodSummaryManager.kt
 *
 * Description: Multi-signal VOD & Live intelligence engine combining:
 *  1) Kick HLS WebVTT (.vtt) closed-caption speech transcripts
 *  2) Kick historical chat velocity spikes & viewer messages
 *  3) Viewer-created channel clips recorded during the broadcast
 * Powered by Gemini 4 Hydrogen (VOD Chapters) and Gemini 3 Flash (Catch Me Up),
 * with automatic on-device fallback when no API key is configured.
 */
package dev.xacnio.kciktv.tv

import android.util.Log
import dev.xacnio.kciktv.shared.data.api.RetrofitClient
import dev.xacnio.kciktv.shared.data.model.ChatHistoryMessage
import dev.xacnio.kciktv.shared.util.DateParseUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class VodChapterItem(
    val offsetMs: Long,
    val title: String,
    val summary: String,
    val isHighlight: Boolean = false,
    val messageCount: Int = 0
)

data class VodSummaryResult(
    val overview: String,
    val chapters: List<VodChapterItem>,
    val poweredByAi: Boolean,
    val sampledBuckets: Int,
    val sourcesLabel: String = "Chat",
    val note: String? = null
)

data class CatchMeUpResult(
    val summaryText: String,
    val poweredByAi: Boolean,
    val messageCount: Int,
    val usedCaptions: Boolean = false
)

class TvVodSummaryManager {

    private data class SampledBucket(
        val offsetMs: Long,
        val count: Int,
        val cleanedMessages: List<String>,
        val spokenTranscript: String = ""
    )

    private data class VttSegmentRef(
        val startMs: Long,
        val durationMs: Long,
        val url: String
    )

    private data class MatchedVodClip(
        val offsetMs: Long,
        val title: String,
        val views: Int
    )

    companion object {
        private const val TAG = "TvVodSummaryManager"
        private val EMOTE_TAG_REGEX = Regex("\\[emote:\\d+:([^\\]]+)\\]")
        private val NON_WORD_REGEX = Regex("[^a-zA-Z0-9']+")
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val SUBTITLE_URI_REGEX = Regex("URI=\"([^\"]+)\"")
        private val SUBTITLE_LANG_REGEX = Regex("LANGUAGE=\"([^\"]+)\"")

        private val KNOWN_BOT_NAMES = setOf(
            "botrix", "kickbot", "nightbot", "streamelements", "fossabot",
            "moobot", "streamlabs", "wizebot", "botisimo", "coebot"
        )

        private val STOP_WORDS = setOf(
            "the", "and", "that", "this", "with", "from", "have", "they", "what", "when",
            "where", "just", "like", "your", "about", "there", "their", "would", "could",
            "should", "been", "were", "will", "into", "more", "some", "them", "then", "than",
            "here", "only", "very", "dont", "cant", "wont", "didnt", "youre", "hes", "shes",
            "bro", "nah", "yeah", "yea", "yep", "yes", "lol", "lmao", "lmaoo", "lmaooo"
        )

        // Best quality-to-latency split for TV:
        // - VOD Chapters (cached once per VOD, multi-hour transcript + chat + clips): Gemini 4 Hydrogen first
        // - Catch Me Up (interactive live popup, needs ~1-2s latency): Gemini 3 Flash first
        private val VOD_CHAPTER_MODELS = listOf(
            "gemini-4-hydrogen",
            "gemini-3-flash-preview",
            "gemini-2.5-flash"
        )
        private val CATCH_ME_UP_MODELS = listOf(
            "gemini-3-flash-preview",
            "gemini-4-hydrogen",
            "gemini-2.5-flash"
        )

        private val geminiHttpClient by lazy {
            RetrofitClient.okHttpClient.newBuilder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(75, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        private val chapterCache = ConcurrentHashMap<String, VodSummaryResult>()
        private val subtitleIndexCache = ConcurrentHashMap<String, List<VttSegmentRef>>()
    }

    fun getCachedSummary(cacheKey: String): VodSummaryResult? = chapterCache[cacheKey]

    fun clearCacheFor(cacheKey: String) {
        chapterCache.remove(cacheKey)
    }

    /**
     * Multi-signal VOD chapter generator:
     * Pulls HLS WebVTT closed captions + Kick chat history spikes + viewer-created clips in parallel.
     */
    suspend fun generateVodChapters(
        cacheKey: String,
        channelId: Long,
        channelSlug: String,
        channelName: String,
        vodTitle: String,
        vodStartEpochMs: Long,
        vodDurationMs: Long,
        playbackM3u8Url: String?,
        apiKey: String?,
        forceRefresh: Boolean = false
    ): VodSummaryResult = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            chapterCache[cacheKey]?.let { return@withContext it }
        }

        if (vodDurationMs < 30_000L) {
            return@withContext VodSummaryResult(
                overview = "VOD metadata is still loading — try again in a few seconds.",
                chapters = emptyList(),
                poweredByAi = false,
                sampledBuckets = 0
            )
        }

        // Choose 24..76 evenly-spaced windows across the VOD for granular hourly coverage
        val bucketCount = when {
            vodDurationMs < 20 * 60_000L -> 24
            vodDurationMs < 90 * 60_000L -> 38
            vodDurationMs < 4 * 3_600_000L -> 52
            vodDurationMs < 7 * 3_600_000L -> 64
            else -> 76
        }

        val stepMs = (vodDurationMs / bucketCount.toLong()).coerceAtLeast(15_000L)
        val offsets = (0 until bucketCount).map { idx ->
            (idx.toLong() * stepMs).coerceAtMost((vodDurationMs - 5_000L).coerceAtLeast(0L))
        }.distinct()

        // Fetch all 3 signals concurrently:
        // 1) HLS WebVTT subtitle timeline + sampled spoken transcripts
        // 2) Kick archived chat buckets
        // 3) Viewer-created clips recorded during this broadcast
        val (rawChatBuckets, vttByOffset, matchedClips) = coroutineScope {
            val chatDeferred = async {
                if (channelId > 0L && vodStartEpochMs > 0L) {
                    sampleChatBuckets(channelId, vodStartEpochMs, offsets)
                } else {
                    offsets.map { SampledBucket(it, 0, emptyList()) }
                }
            }
            val captionsDeferred = async {
                if (!playbackM3u8Url.isNullOrBlank()) {
                    val timeline = getOrLoadSubtitleTimeline(cacheKey, playbackM3u8Url)
                    if (timeline.isNotEmpty()) {
                        sampleVttTranscripts(timeline, offsets)
                    } else {
                        emptyMap()
                    }
                } else {
                    emptyMap()
                }
            }
            val clipsDeferred = async {
                if (channelSlug.isNotBlank() && vodStartEpochMs > 0L) {
                    fetchMatchingVodClips(channelSlug, vodStartEpochMs, vodDurationMs)
                } else {
                    emptyList()
                }
            }
            Triple(chatDeferred.await(), captionsDeferred.await(), clipsDeferred.await())
        }

        val sampled = rawChatBuckets.map { bucket ->
            bucket.copy(spokenTranscript = vttByOffset[bucket.offsetMs].orEmpty())
        }

        val hasChat = sampled.any { it.count > 0 }
        val hasCaptions = sampled.any { it.spokenTranscript.isNotBlank() }
        val hasClips = matchedClips.isNotEmpty()

        val sourceParts = mutableListOf<String>()
        if (hasCaptions) sourceParts.add("Captions")
        if (hasChat) sourceParts.add("Chat")
        if (hasClips) sourceParts.add("${matchedClips.size} Clips")
        val sourcesLabel = sourceParts.joinToString(" + ").ifEmpty { "Metadata" }

        if (!hasChat && !hasCaptions && !hasClips) {
            return@withContext VodSummaryResult(
                overview = "No captions, archived chat, or clips were found for this VOD.",
                chapters = emptyList(),
                poweredByAi = false,
                sampledBuckets = sampled.size,
                sourcesLabel = sourcesLabel
            )
        }

        val onDeviceResult = buildOnDeviceHighlights(sampled, matchedClips, vodDurationMs, vodTitle, sourcesLabel)
        val cleanKey = apiKey?.trim().orEmpty()

        val finalResult = if (cleanKey.isNotEmpty()) {
            val (aiResult, aiError) = callGeminiForVodChapters(
                apiKey = cleanKey,
                channelName = channelName,
                vodTitle = vodTitle,
                vodDurationMs = vodDurationMs,
                sampled = sampled,
                matchedClips = matchedClips,
                sourcesLabel = sourcesLabel
            )
            aiResult ?: onDeviceResult.copy(
                note = "Gemini AI unavailable (${aiError ?: "unknown error"}) — showing on-device highlights ($sourcesLabel)"
            )
        } else {
            onDeviceResult.copy(
                note = "On-device highlights ($sourcesLabel) — add a Gemini API key in Settings for AI chapters"
            )
        }

        if (finalResult.chapters.isNotEmpty()) {
            chapterCache[cacheKey] = finalResult
        }
        finalResult
    }

    /**
     * Summarizes the last ~4-5 minutes around [currentEpochMs] / [currentVodPositionMs]
     * using BOTH closed captions (when available on VOD/DVR) AND recent chat messages.
     */
    suspend fun summarizeRecentChat(
        cacheKey: String?,
        channelId: Long,
        channelName: String,
        streamTitle: String,
        currentEpochMs: Long,
        currentVodPositionMs: Long?,
        playbackM3u8Url: String?,
        apiKey: String?
    ): CatchMeUpResult = withContext(Dispatchers.IO) {
        if (channelId <= 0L && playbackM3u8Url.isNullOrBlank()) {
            return@withContext CatchMeUpResult(
                summaryText = "Stream info isn't ready yet — try again in a moment.",
                poweredByAi = false,
                messageCount = 0
            )
        }

        val (allMsgs, recentTranscript) = coroutineScope {
            val chatDeferred = async {
                if (channelId > 0L && currentEpochMs > 0L) {
                    val windowStartMs = currentEpochMs - 5 * 60_000L
                    val offsets = (0 until 10).map { it * 30_000L }
                    sampleChatBuckets(channelId, windowStartMs, offsets)
                        .flatMap { it.cleanedMessages }
                        .distinct()
                } else {
                    emptyList()
                }
            }
            val captionDeferred = async {
                if (!playbackM3u8Url.isNullOrBlank() && currentVodPositionMs != null && currentVodPositionMs >= 0L) {
                    val key = cacheKey ?: playbackM3u8Url.take(64)
                    val timeline = getOrLoadSubtitleTimeline(key, playbackM3u8Url)
                    if (timeline.isNotEmpty()) {
                        // Sample ~10 segments covering the last ~3.5 minutes right before the playhead
                        val startPos = (currentVodPositionMs - 210_000L).coerceAtLeast(0L)
                        val matchingSegs = timeline
                            .filter { it.startMs in startPos..currentVodPositionMs }
                            .takeLast(12)
                        val vttLines = fetchVttSegmentsOrdered(matchingSegs)
                        vttLines.joinToString(" ").trim().take(2400)
                    } else {
                        ""
                    }
                } else {
                    ""
                }
            }
            Pair(chatDeferred.await(), captionDeferred.await())
        }

        val usedCaptions = recentTranscript.isNotBlank()
        if (allMsgs.isEmpty() && !usedCaptions) {
            return@withContext CatchMeUpResult(
                summaryText = "Not enough recent speech captions or chat messages in the last 5 minutes to summarize.",
                poweredByAi = false,
                messageCount = 0,
                usedCaptions = false
            )
        }

        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isNotEmpty()) {
            val aiSummary = callGeminiForCatchMeUp(
                apiKey = cleanKey,
                channelName = channelName,
                streamTitle = streamTitle,
                spokenTranscript = recentTranscript,
                messages = allMsgs.takeLast(80)
            )
            if (!aiSummary.isNullOrBlank()) {
                return@withContext CatchMeUpResult(
                    summaryText = aiSummary,
                    poweredByAi = true,
                    messageCount = allMsgs.size,
                    usedCaptions = usedCaptions
                )
            }
        }

        // On-device fallback summary
        val sb = StringBuilder()
        if (usedCaptions) {
            sb.appendLine("Spoken captions (last ~3 min):")
            sb.appendLine("\"${recentTranscript.takeLast(320)}\"")
            sb.appendLine()
        }
        val topWords = extractTopKeywords(allMsgs, limit = 6)
        if (topWords.isNotEmpty()) {
            sb.appendLine("Trending in chat: ${topWords.joinToString(", ")}")
            sb.appendLine()
        }
        if (allMsgs.isNotEmpty()) {
            sb.appendLine("Recent chat (${allMsgs.size} sampled):")
            allMsgs.takeLast(4).forEach { sb.appendLine("• $it") }
        }
        CatchMeUpResult(
            summaryText = sb.toString().trim(),
            poweredByAi = false,
            messageCount = allMsgs.size,
            usedCaptions = usedCaptions
        )
    }

    // ==================== Signal 1: HLS WebVTT Closed Captions ====================

    private fun getOrLoadSubtitleTimeline(cacheKey: String, masterM3u8Url: String): List<VttSegmentRef> {
        subtitleIndexCache[cacheKey]?.let { return it }
        return try {
            val masterReq = Request.Builder().url(masterM3u8Url).get().build()
            val masterBody = RetrofitClient.okHttpClient.newCall(masterReq).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string()
            } ?: return emptyList()

            val subLines = masterBody.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=SUBTITLES") }
                .toList()
            if (subLines.isEmpty()) return emptyList()

            // Prefer English track, otherwise first available subtitle track
            val chosenLine = subLines.firstOrNull { line ->
                SUBTITLE_LANG_REGEX.find(line)?.groupValues?.getOrNull(1)?.equals("en", ignoreCase = true) == true
            } ?: subLines.first()

            val rawSubUri = SUBTITLE_URI_REGEX.find(chosenLine)?.groupValues?.getOrNull(1) ?: return emptyList()
            val subPlaylistUrl = if (rawSubUri.startsWith("http")) {
                rawSubUri
            } else {
                "${masterM3u8Url.substringBeforeLast("/")}/$rawSubUri"
            }

            val subReq = Request.Builder().url(subPlaylistUrl).get().build()
            val subBody = RetrofitClient.okHttpClient.newCall(subReq).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string()
            } ?: return emptyList()

            val subBase = subPlaylistUrl.substringBeforeLast("/")
            val segments = mutableListOf<VttSegmentRef>()
            var cumulativeMs = 0L
            var pendingDurationMs = 12_500L

            for (rawLine in subBody.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF:")) {
                    val durSec = line.removePrefix("#EXTINF:").substringBefore(",").trim().toDoubleOrNull()
                    if (durSec != null && durSec > 0.0) {
                        pendingDurationMs = (durSec * 1000.0).toLong()
                    }
                } else if (!line.startsWith("#")) {
                    val segUrl = if (line.startsWith("http")) line else "$subBase/$line"
                    segments.add(
                        VttSegmentRef(
                            startMs = cumulativeMs,
                            durationMs = pendingDurationMs,
                            url = segUrl
                        )
                    )
                    cumulativeMs += pendingDurationMs
                }
            }

            if (segments.isNotEmpty()) {
                subtitleIndexCache[cacheKey] = segments
                Log.d(TAG, "Indexed ${segments.size} VTT caption segments for $cacheKey")
            }
            segments
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load HLS subtitle timeline: ${e.message}")
            emptyList()
        }
    }

    private suspend fun sampleVttTranscripts(
        timeline: List<VttSegmentRef>,
        offsetsMs: List<Long>
    ): Map<Long, String> = coroutineScope {
        val semaphore = Semaphore(10)
        offsetsMs.map { offsetMs ->
            async(Dispatchers.IO) {
                val seg = timeline.minByOrNull { abs(it.startMs - offsetMs) }
                if (seg == null) {
                    offsetMs to ""
                } else {
                    val text = semaphore.withPermit { fetchAndCleanSingleVtt(seg.url) }
                    offsetMs to text
                }
            }
        }.awaitAll().toMap()
    }

    private suspend fun fetchVttSegmentsOrdered(segments: List<VttSegmentRef>): List<String> = coroutineScope {
        val semaphore = Semaphore(8)
        segments.map { seg ->
            async(Dispatchers.IO) {
                semaphore.withPermit { fetchAndCleanSingleVtt(seg.url) }
            }
        }.awaitAll().filter { it.isNotBlank() }
    }

    private fun fetchAndCleanSingleVtt(url: String): String {
        return try {
            val req = Request.Builder().url(url).get().build()
            val raw = RetrofitClient.okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                resp.body?.string().orEmpty()
            }
            deduplicateRollingVtt(raw)
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Collapses Kick's rolling live WebVTT captions (where each 300ms cue repeats and appends
     * one word to the previous cue) into clean, deduplicated spoken text.
     */
    private fun deduplicateRollingVtt(rawVtt: String): String {
        if (rawVtt.isBlank()) return ""
        val cueLines = mutableListOf<String>()
        for (rawLine in rawVtt.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() ||
                line.startsWith("WEBVTT") ||
                line.startsWith("X-TIMESTAMP-MAP") ||
                line.startsWith("NOTE") ||
                line.contains("-->") ||
                line.all { it.isDigit() }
            ) {
                continue
            }
            val cleaned = HTML_TAG_REGEX.replace(line, "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isNotEmpty()) {
                cueLines.add(cleaned)
            }
        }
        if (cueLines.isEmpty()) return ""

        val mergedWords = mutableListOf<String>()
        for (cue in cueLines) {
            val words = cue.split(" ").filter { it.isNotBlank() }
            if (words.isEmpty()) continue
            if (mergedWords.isEmpty()) {
                mergedWords.addAll(words)
                continue
            }
            // Find the largest overlap between the tail of mergedWords and the head of words
            val maxOverlap = minOf(mergedWords.size, words.size, 14)
            var overlap = 0
            for (k in maxOverlap downTo 1) {
                var allMatch = true
                for (i in 0 until k) {
                    if (!mergedWords[mergedWords.size - k + i].equals(words[i], ignoreCase = true)) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) {
                    overlap = k
                    break
                }
            }
            if (overlap < words.size) {
                for (i in overlap until words.size) {
                    mergedWords.add(words[i])
                }
            }
        }
        return mergedWords.joinToString(" ").trim().take(260)
    }

    // ==================== Signal 2: Kick Chat History ====================

    private suspend fun sampleChatBuckets(
        channelId: Long,
        baseEpochMs: Long,
        offsetsMs: List<Long>
    ): List<SampledBucket> = coroutineScope {
        val semaphore = Semaphore(8)
        offsetsMs.map { offsetMs ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val bucketEpoch = ((baseEpochMs + offsetMs) / 5_000L) * 5_000L
                    val iso = formatIsoUtc(bucketEpoch)
                    val msgs = try {
                        val resp = RetrofitClient.channelService.getChannelMessagesFromTime(channelId, iso)
                        if (resp.isSuccessful) {
                            resp.body()?.data?.messages.orEmpty()
                        } else {
                            emptyList()
                        }
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val cleaned = cleanChatMessages(msgs)
                    SampledBucket(
                        offsetMs = offsetMs,
                        count = cleaned.size,
                        cleanedMessages = cleaned
                    )
                }
            }
        }.awaitAll().sortedBy { it.offsetMs }
    }

    private fun cleanChatMessages(raw: List<ChatHistoryMessage>): List<String> {
        val out = mutableListOf<String>()
        for (m in raw) {
            val user = m.sender?.username?.trim().orEmpty()
            if (user.lowercase() in KNOWN_BOT_NAMES) continue
            val content = m.content?.trim().orEmpty()
            if (content.isEmpty() || content.startsWith("!")) continue
            val normalized = EMOTE_TAG_REGEX.replace(content, "$1")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(140)
            if (normalized.isNotEmpty()) {
                out.add(normalized)
            }
        }
        return out
    }

    // ==================== Signal 3: Viewer-Created Channel Clips ====================

    private suspend fun fetchMatchingVodClips(
        channelSlug: String,
        vodStartEpochMs: Long,
        vodDurationMs: Long
    ): List<MatchedVodClip> {
        return try {
            val resp = RetrofitClient.channelService.getChannelClips(
                slug = channelSlug,
                cursor = null,
                sort = "date",
                time = "month"
            )
            if (!resp.isSuccessful) return emptyList()
            val clips = resp.body()?.clips.orEmpty()
            val vodEndEpochMs = vodStartEpochMs + vodDurationMs + 120_000L
            clips.mapNotNull { clip ->
                val clipCreatedMs = DateParseUtils.parseIsoDateWithMs(clip.createdAt)
                val title = clip.title?.trim().orEmpty()
                if (clipCreatedMs in vodStartEpochMs..vodEndEpochMs && title.isNotEmpty()) {
                    val clipDurMs = ((clip.duration ?: 30).coerceIn(5, 120)) * 1000L
                    val offsetMs = (clipCreatedMs - vodStartEpochMs - clipDurMs).coerceIn(0L, vodDurationMs)
                    MatchedVodClip(
                        offsetMs = offsetMs,
                        title = title.take(90),
                        views = clip.views ?: 0
                    )
                } else {
                    null
                }
            }.sortedByDescending { it.views }.take(12).sortedBy { it.offsetMs }
        } catch (e: Exception) {
            Log.w(TAG, "Clip lookup skipped for $channelSlug: ${e.message}")
            emptyList()
        }
    }

    // ==================== On-Device Fallback Highlights ====================

    private fun buildOnDeviceHighlights(
        sampled: List<SampledBucket>,
        matchedClips: List<MatchedVodClip>,
        vodDurationMs: Long,
        vodTitle: String,
        sourcesLabel: String
    ): VodSummaryResult {
        val nonZeroCounts = sampled.map { it.count }.filter { it > 0 }.sorted()
        val median = if (nonZeroCounts.isNotEmpty()) {
            nonZeroCounts[nonZeroCounts.size / 2].toDouble()
        } else {
            1.0
        }
        val spikeThreshold = maxOf((median * 2.1).toInt(), 6)

        val rawSpikes = sampled.filter { it.count >= spikeThreshold }
            .sortedByDescending { it.count }

        val maxSpikes = when {
            vodDurationMs >= 6 * 3_600_000L -> 16
            vodDurationMs >= 3 * 3_600_000L -> 12
            else -> 8
        }
        val selectedSpikes = mutableListOf<SampledBucket>()
        for (candidate in rawSpikes) {
            if (selectedSpikes.none { abs(it.offsetMs - candidate.offsetMs) < 120_000L }) {
                selectedSpikes.add(candidate)
            }
            if (selectedSpikes.size >= maxSpikes) break
        }

        val chapters = mutableListOf<VodChapterItem>()

        // Always include Start
        sampled.firstOrNull { it.count > 0 || it.spokenTranscript.isNotBlank() }?.let { first ->
            val summary = first.spokenTranscript.take(160).ifBlank {
                val words = extractTopKeywords(first.cleanedMessages, 5)
                if (words.isNotEmpty()) words.joinToString(", ") else vodTitle.take(80)
            }
            chapters.add(
                VodChapterItem(
                    offsetMs = 0L,
                    title = "Stream Start",
                    summary = summary,
                    isHighlight = false,
                    messageCount = first.count
                )
            )
        }

        // Add viewer-created clips from this broadcast first
        matchedClips.take(8).forEach { clip ->
            chapters.add(
                VodChapterItem(
                    offsetMs = clip.offsetMs,
                    title = "Clip: ${clip.title}",
                    summary = "${clip.views} clip views",
                    isHighlight = true
                )
            )
        }

        // Add detected chat hype spikes (enriched with spoken captions if available)
        selectedSpikes.sortedBy { it.offsetMs }.forEach { spike ->
            if (chapters.any { abs(it.offsetMs - spike.offsetMs) < 60_000L }) return@forEach
            val words = extractTopKeywords(spike.cleanedMessages, 4)
            val speechPreview = spike.spokenTranscript.take(160)
            val sampleQuote = spike.cleanedMessages.firstOrNull { it.length in 10..90 }
                ?: spike.cleanedMessages.firstOrNull().orEmpty()
            val title = if (words.isNotEmpty()) {
                "Chat Spike • ${words.take(3).joinToString(" / ")}"
            } else {
                "Chat Spike (${spike.count} msgs/5s)"
            }
            chapters.add(
                VodChapterItem(
                    offsetMs = spike.offsetMs,
                    title = title,
                    summary = speechPreview.ifBlank { sampleQuote.ifBlank { "${spike.count} messages in 5s" } },
                    isHighlight = true,
                    messageCount = spike.count
                )
            )
        }

        // Guarantee granular coverage: at least 1 segment every 45-60 min on long VODs (or every 20 min on shorter VODs)
        if (vodDurationMs >= 20 * 60_000L) {
            val windowMs = when {
                vodDurationMs >= 3 * 3_600_000L -> 45 * 60_000L
                vodDurationMs >= 90 * 60_000L -> 30 * 60_000L
                else -> 15 * 60_000L
            }
            val minGapMs = (windowMs * 2L) / 3L
            var targetMs = windowMs
            var segNum = 1
            while (targetMs < vodDurationMs - 5 * 60_000L) {
                if (chapters.none { abs(it.offsetMs - targetMs) < minGapMs }) {
                    val windowCandidates = sampled.filter {
                        abs(it.offsetMs - targetMs) <= windowMs / 2L &&
                            (it.count > 0 || it.spokenTranscript.isNotBlank())
                    }
                    val best = windowCandidates.maxByOrNull { it.count + if (it.spokenTranscript.isNotBlank()) 3 else 0 }
                        ?: sampled.minByOrNull { abs(it.offsetMs - targetMs) }
                    if (best != null && (best.count > 0 || best.spokenTranscript.isNotBlank())) {
                        val words = extractTopKeywords(best.cleanedMessages, 4)
                        val preview = best.spokenTranscript.take(160).ifBlank {
                            best.cleanedMessages.firstOrNull { it.length in 10..90 }.orEmpty()
                        }
                        val hourLabel = "Hour ${(best.offsetMs / 3_600_000L) + 1}"
                        chapters.add(
                            VodChapterItem(
                                offsetMs = best.offsetMs,
                                title = if (words.isNotEmpty()) "$hourLabel • ${words.take(3).joinToString(", ")}" else "$hourLabel Segment $segNum",
                                summary = preview,
                                isHighlight = false,
                                messageCount = best.count
                            )
                        )
                    }
                }
                targetMs += windowMs
                segNum++
            }
        }

        val sortedChapters = chapters.sortedBy { it.offsetMs }
        val overview = "Analyzed ${TvVodManager.formatDurationMs(vodDurationMs)} using $sourcesLabel."

        return VodSummaryResult(
            overview = overview,
            chapters = sortedChapters,
            poweredByAi = false,
            sampledBuckets = sampled.size,
            sourcesLabel = sourcesLabel
        )
    }

    private fun extractTopKeywords(messages: List<String>, limit: Int): List<String> {
        val counts = mutableMapOf<String, Int>()
        for (msg in messages) {
            val seenInMsg = mutableSetOf<String>()
            for (rawTok in msg.split(NON_WORD_REGEX)) {
                val tok = rawTok.trim()
                val lower = tok.lowercase()
                if (tok.length < 3 || lower in STOP_WORDS || lower.all { it.isDigit() }) continue
                if (seenInMsg.add(lower)) {
                    counts[lower] = (counts[lower] ?: 0) + 1
                }
            }
        }
        return counts.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    // ==================== Gemini Multi-Signal Prompts ====================

    private fun callGeminiForVodChapters(
        apiKey: String,
        channelName: String,
        vodTitle: String,
        vodDurationMs: Long,
        sampled: List<SampledBucket>,
        matchedClips: List<MatchedVodClip>,
        sourcesLabel: String
    ): Pair<VodSummaryResult?, String?> {
        val nonZero = sampled.map { it.count }.filter { it > 0 }.sorted()
        val median = if (nonZero.isNotEmpty()) nonZero[nonZero.size / 2] else 1
        val spikeThreshold = maxOf((median * 2.1).toInt(), 6)

        val totalHours = maxOf(1, ((vodDurationMs + 3_599_999L) / 3_600_000L).toInt())
        val minChapters = maxOf(8, (totalHours * 2).coerceAtMost(24))
        val maxChapters = (minChapters + 6).coerceAtMost(30)

        val digestBuilder = StringBuilder()
        digestBuilder.appendLine("Streamer: $channelName")
        digestBuilder.appendLine("VOD Title: $vodTitle")
        digestBuilder.appendLine("Duration: ${TvVodManager.formatDurationMs(vodDurationMs)} (${vodDurationMs / 1000L} seconds, ~$totalHours hours)")
        digestBuilder.appendLine("Available signals: $sourcesLabel")
        digestBuilder.appendLine()

        if (matchedClips.isNotEmpty()) {
            digestBuilder.appendLine("Viewer-created clips from this broadcast:")
            matchedClips.forEach { clip ->
                val ts = TvVodManager.formatDurationMs(clip.offsetMs)
                digestBuilder.appendLine("- [$ts | ${clip.offsetMs / 1000L}s | ${clip.views} views]: ${clip.title}")
            }
            digestBuilder.appendLine()
        }

        digestBuilder.appendLine("Chronological VOD timeline samples (Speech captions + Chat reactions):")
        for (bucket in sampled) {
            if (bucket.count == 0 && bucket.spokenTranscript.isBlank()) continue
            val ts = TvVodManager.formatDurationMs(bucket.offsetMs)
            val sec = bucket.offsetMs / 1000L
            val spikeTag = if (bucket.count >= spikeThreshold) " [HYPE SPIKE]" else ""
            digestBuilder.append("[$ts | ${sec}s")
            if (bucket.count > 0) digestBuilder.append(" | ${bucket.count} chat msgs$spikeTag")
            digestBuilder.appendLine("]")
            if (bucket.spokenTranscript.isNotBlank()) {
                digestBuilder.appendLine("  Speech: ${bucket.spokenTranscript}")
            }
            if (bucket.count > 0) {
                val maxSamples = if (bucket.count >= spikeThreshold) 7 else 4
                val lines = bucket.cleanedMessages.distinct().take(maxSamples).joinToString(" | ")
                digestBuilder.appendLine("  Chat: $lines")
            }
        }

        val prompt = """
You are creating YouTube-style jumpable chapters for a Kick livestream VOD on a TV app.
You have the streamer's closed-caption speech transcript, viewer chat reactions (with HYPE SPIKE markers), and any viewer-created clips from the broadcast.

Rules:
- Return ONLY valid JSON matching this exact schema:
  {
    "overview": "1-2 concise sentences summarizing the overall stream.",
    "chapters": [
      {
        "offset_sec": 0,
        "title": "Specific 3-6 word chapter title",
        "summary": "1-2 clear sentences describing what is happening here",
        "is_highlight": false
      }
    ]
  }
- Produce $minChapters to $maxChapters chronological chapters spread evenly across the ENTIRE VOD (0 to ${vodDurationMs / 1000L} seconds).
- CRITICAL GRANULARITY RULE: You MUST include at least 1 chapter inside EVERY single hour of the broadcast (hour 1, hour 2, ..., hour $totalHours) with NO gap longer than 45-60 minutes.
- Use the Speech transcript and Clips to identify concrete events, conversations, locations, games, or story arcs — avoid generic filler like "Chat reacts" or "Gaming moment".
- Set "is_highlight": true on the 4-6 most exciting, funniest, or most clipped/spiked moments.
- Keep titles punchy and summaries informative and easy to read on a TV screen. Do not hallucinate events unsupported by the data.

${digestBuilder}
        """.trimIndent()

        var lastError: String? = null
        for (model in VOD_CHAPTER_MODELS) {
            val (rawText, err) = executeSingleGeminiRequest(
                apiKey = apiKey,
                model = model,
                prompt = prompt,
                expectJson = true
            )
            if (rawText == null) {
                lastError = err
                if (err?.startsWith("HTTP 401") == true || err?.startsWith("HTTP 403") == true) {
                    return Pair(null, err)
                }
                continue
            }
            val parsed = parseVodChaptersJson(rawText, vodDurationMs, sampled.size, sourcesLabel)
            if (parsed != null) {
                return Pair(parsed, null)
            }
            lastError = "$model invalid JSON"
            Log.w(TAG, "Gemini $model returned unparseable chapters JSON (${rawText.length} chars): ${rawText.take(200)}")
        }
        return Pair(null, lastError ?: "all models failed")
    }

    private fun parseVodChaptersJson(
        rawText: String,
        vodDurationMs: Long,
        sampledBuckets: Int,
        sourcesLabel: String
    ): VodSummaryResult? {
        return try {
            var cleanJson = rawText
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val firstBrace = cleanJson.indexOf('{')
            val lastBrace = cleanJson.lastIndexOf('}')
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                cleanJson = cleanJson.substring(firstBrace, lastBrace + 1)
            }
            val root = JSONObject(cleanJson)
            val overview = root.optString("overview", "").trim()
            val arr = root.optJSONArray("chapters") ?: return null
            val chapters = mutableListOf<VodChapterItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val sec = obj.optLong("offset_sec", -1L)
                if (sec < 0L) continue
                val offsetMs = (sec * 1000L).coerceIn(0L, vodDurationMs)
                val title = obj.optString("title", "").trim()
                val summary = obj.optString("summary", "").trim()
                val isHighlight = obj.optBoolean("is_highlight", false)
                if (title.isNotEmpty()) {
                    chapters.add(
                        VodChapterItem(
                            offsetMs = offsetMs,
                            title = title,
                            summary = summary,
                            isHighlight = isHighlight
                        )
                    )
                }
            }
            if (chapters.isEmpty()) return null
            VodSummaryResult(
                overview = overview.ifEmpty { "AI chapters ($sourcesLabel)" },
                chapters = chapters.sortedBy { it.offsetMs },
                poweredByAi = true,
                sampledBuckets = sampledBuckets,
                sourcesLabel = sourcesLabel
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse Gemini chapters JSON: ${e.message}")
            null
        }
    }

    private fun callGeminiForCatchMeUp(
        apiKey: String,
        channelName: String,
        streamTitle: String,
        spokenTranscript: String,
        messages: List<String>
    ): String? {
        val sb = StringBuilder()
        sb.appendLine("Summarize what just happened over the last ~4-5 minutes of this Kick livestream.")
        sb.appendLine("Streamer: $channelName")
        sb.appendLine("Title: $streamTitle")
        sb.appendLine()
        sb.appendLine("Give 2 to 4 short, specific bullet points suitable for a TV popup (no intro filler, no markdown bold asterisks).")
        sb.appendLine()
        if (spokenTranscript.isNotBlank()) {
            sb.appendLine("Spoken captions (what the streamer/voice chat just said):")
            sb.appendLine(spokenTranscript)
            sb.appendLine()
        }
        if (messages.isNotEmpty()) {
            sb.appendLine("Recent viewer chat:")
            messages.forEach { sb.appendLine("- $it") }
        }

        for (model in CATCH_ME_UP_MODELS) {
            val (text, err) = executeSingleGeminiRequest(
                apiKey = apiKey,
                model = model,
                prompt = sb.toString(),
                expectJson = false
            )
            if (!text.isNullOrBlank()) return text.trim()
            if (err?.startsWith("HTTP 401") == true || err?.startsWith("HTTP 403") == true) {
                return null
            }
        }
        return null
    }

    private fun executeSingleGeminiRequest(
        apiKey: String,
        model: String,
        prompt: String,
        expectJson: Boolean
    ): Pair<String?, String?> {
        val reqBodyObj = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.3)
                    // Thinking models count internal thought tokens against maxOutputTokens;
                    // use generous budgets so long 8h+ VOD chapter JSON is never truncated.
                    put("maxOutputTokens", if (expectJson) 8192 else 1536)
                    if (expectJson) {
                        put("responseMimeType", "application/json")
                    }
                }
            )
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val bodyStr = reqBodyObj.toString()

        return try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val req = Request.Builder()
                .url(url)
                .post(bodyStr.toRequestBody(mediaType))
                .build()

            geminiHttpClient.newCall(req).execute().use { resp ->
                val respText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Gemini $model HTTP ${resp.code}: ${respText.take(240)}")
                    return Pair(null, "HTTP ${resp.code} ($model)")
                }
                val root = JSONObject(respText)
                val candidates = root.optJSONArray("candidates") ?: return Pair(null, "$model empty candidates")
                if (candidates.length() == 0) return Pair(null, "$model no candidates")
                val parts = candidates.getJSONObject(0)
                    .optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: return Pair(null, "$model empty parts")
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    // Skip internal thinking parts so they never corrupt JSON or Catch Me Up text
                    if (part.optBoolean("thought", false)) continue
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
                val result = sb.toString().trim()
                if (result.isNotEmpty()) Pair(result, null) else Pair(null, "$model blank output")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini $model request error: ${e.message}")
            Pair(null, "$model: ${e.javaClass.simpleName}")
        }
    }

    private fun formatIsoUtc(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }
}
