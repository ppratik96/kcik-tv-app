/**
 * File: TvVodSummaryManager.kt
 *
 * Description: Samples Kick VOD & Live chat history to generate jumpable chapters,
 * hype-spike highlights, and "Catch Me Up" summaries (on-device + optional Gemini AI).
 */
package dev.xacnio.kciktv.tv

import android.util.Log
import dev.xacnio.kciktv.shared.data.api.RetrofitClient
import dev.xacnio.kciktv.shared.data.model.ChatHistoryMessage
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
    val note: String? = null
)

data class CatchMeUpResult(
    val summaryText: String,
    val poweredByAi: Boolean,
    val messageCount: Int
)

class TvVodSummaryManager {

    private data class SampledBucket(
        val offsetMs: Long,
        val count: Int,
        val cleanedMessages: List<String>
    )

    companion object {
        private const val TAG = "TvVodSummaryManager"
        private val EMOTE_TAG_REGEX = Regex("\\[emote:\\d+:([^\\]]+)\\]")
        private val NON_WORD_REGEX = Regex("[^a-zA-Z0-9']+")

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
        // - VOD Chapters (cached once per VOD, noisy multi-hour chat): Gemini 4 Hydrogen first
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
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        private val chapterCache = ConcurrentHashMap<String, VodSummaryResult>()
    }

    fun getCachedSummary(cacheKey: String): VodSummaryResult? = chapterCache[cacheKey]

    fun clearCacheFor(cacheKey: String) {
        chapterCache.remove(cacheKey)
    }

    /**
     * Samples chat across the VOD and generates jumpable chapters + highlights.
     * Uses Gemini Flash when [apiKey] is non-blank, with automatic fallback to on-device highlights.
     */
    suspend fun generateVodChapters(
        cacheKey: String,
        channelId: Long,
        channelName: String,
        vodTitle: String,
        vodStartEpochMs: Long,
        vodDurationMs: Long,
        apiKey: String?,
        forceRefresh: Boolean = false
    ): VodSummaryResult = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            chapterCache[cacheKey]?.let { return@withContext it }
        }

        if (channelId <= 0L || vodStartEpochMs <= 0L || vodDurationMs < 30_000L) {
            return@withContext VodSummaryResult(
                overview = "VOD metadata is still loading — try again in a few seconds.",
                chapters = emptyList(),
                poweredByAi = false,
                sampledBuckets = 0
            )
        }

        // Choose 40..64 evenly-spaced 5s chat buckets across the VOD
        val bucketCount = when {
            vodDurationMs < 20 * 60_000L -> 30
            vodDurationMs < 90 * 60_000L -> 48
            vodDurationMs < 4 * 3_600_000L -> 56
            else -> 64
        }

        val stepMs = (vodDurationMs / bucketCount.toLong()).coerceAtLeast(15_000L)
        val offsets = (0 until bucketCount).map { idx ->
            (idx.toLong() * stepMs).coerceAtMost((vodDurationMs - 5_000L).coerceAtLeast(0L))
        }.distinct()

        val sampled = sampleChatBuckets(channelId, vodStartEpochMs, offsets)
        val nonEmptyCount = sampled.count { it.count > 0 }

        if (nonEmptyCount == 0) {
            return@withContext VodSummaryResult(
                overview = "No archived chat messages were found for this VOD.",
                chapters = emptyList(),
                poweredByAi = false,
                sampledBuckets = sampled.size
            )
        }

        val onDeviceResult = buildOnDeviceHighlights(sampled, vodDurationMs, vodTitle)
        val cleanKey = apiKey?.trim().orEmpty()

        val finalResult = if (cleanKey.isNotEmpty()) {
            val aiResult = callGeminiForVodChapters(
                apiKey = cleanKey,
                channelName = channelName,
                vodTitle = vodTitle,
                vodDurationMs = vodDurationMs,
                sampled = sampled
            )
            aiResult ?: onDeviceResult.copy(
                note = "Gemini AI unavailable — showing on-device chat highlights"
            )
        } else {
            onDeviceResult.copy(
                note = "On-device chat highlights (add a Gemini API key in Settings for AI summaries)"
            )
        }

        if (finalResult.chapters.isNotEmpty()) {
            chapterCache[cacheKey] = finalResult
        }
        finalResult
    }

    /**
     * Summarizes the last ~5 minutes of chat around [currentEpochMs] (works for both VODs and Live!).
     */
    suspend fun summarizeRecentChat(
        channelId: Long,
        channelName: String,
        streamTitle: String,
        currentEpochMs: Long,
        apiKey: String?
    ): CatchMeUpResult = withContext(Dispatchers.IO) {
        if (channelId <= 0L || currentEpochMs <= 0L) {
            return@withContext CatchMeUpResult(
                summaryText = "Chat channel info isn't ready yet — try again in a moment.",
                poweredByAi = false,
                messageCount = 0
            )
        }

        // Sample 10 buckets across the last 5 minutes (every 30 seconds)
        val windowStartMs = currentEpochMs - 5 * 60_000L
        val offsets = (0 until 10).map { it * 30_000L }
        val sampled = sampleChatBuckets(channelId, windowStartMs, offsets)
        val allMsgs = sampled.flatMap { it.cleanedMessages }.distinct()

        if (allMsgs.isEmpty()) {
            return@withContext CatchMeUpResult(
                summaryText = "Chat has been quiet over the last 5 minutes — not enough messages to summarize.",
                poweredByAi = false,
                messageCount = 0
            )
        }

        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isNotEmpty()) {
            val aiSummary = callGeminiForCatchMeUp(
                apiKey = cleanKey,
                channelName = channelName,
                streamTitle = streamTitle,
                messages = allMsgs.takeLast(90)
            )
            if (!aiSummary.isNullOrBlank()) {
                return@withContext CatchMeUpResult(
                    summaryText = aiSummary,
                    poweredByAi = true,
                    messageCount = allMsgs.size
                )
            }
        }

        // On-device fallback summary
        val topWords = extractTopKeywords(allMsgs, limit = 6)
        val sampleLines = allMsgs.takeLast(5).joinToString("\n") { "• $it" }
        val keywordLine = if (topWords.isNotEmpty()) {
            "Trending in chat: ${topWords.joinToString(", ")}\n\n"
        } else {
            ""
        }
        CatchMeUpResult(
            summaryText = "Last 5 min (${allMsgs.size} sampled messages)\n\n${keywordLine}Recent chat:\n$sampleLines",
            poweredByAi = false,
            messageCount = allMsgs.size
        )
    }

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

    private fun buildOnDeviceHighlights(
        sampled: List<SampledBucket>,
        vodDurationMs: Long,
        vodTitle: String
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

        val selectedSpikes = mutableListOf<SampledBucket>()
        for (candidate in rawSpikes) {
            if (selectedSpikes.none { abs(it.offsetMs - candidate.offsetMs) < 120_000L }) {
                selectedSpikes.add(candidate)
            }
            if (selectedSpikes.size >= 8) break
        }

        val chapters = mutableListOf<VodChapterItem>()

        // Always include Start
        sampled.firstOrNull { it.count > 0 }?.let { first ->
            val words = extractTopKeywords(first.cleanedMessages, 4)
            val kwStr = if (words.isNotEmpty()) words.joinToString(", ") else vodTitle.take(40)
            chapters.add(
                VodChapterItem(
                    offsetMs = 0L,
                    title = "Stream Start",
                    summary = kwStr,
                    isHighlight = false,
                    messageCount = first.count
                )
            )
        }

        // Add detected hype spikes
        selectedSpikes.sortedBy { it.offsetMs }.forEach { spike ->
            val words = extractTopKeywords(spike.cleanedMessages, 4)
            val sampleQuote = spike.cleanedMessages.firstOrNull { it.length in 10..65 }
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
                    summary = sampleQuote.ifEmpty { "${spike.count} messages in 5s" },
                    isHighlight = true,
                    messageCount = spike.count
                )
            )
        }

        // Fill in evenly-spaced timeline segments if fewer than 6 chapters exist
        if (chapters.size < 6 && vodDurationMs >= 20 * 60_000L) {
            val targetSegments = 6
            val segStep = vodDurationMs / targetSegments
            for (i in 1 until targetSegments) {
                val targetMs = i * segStep
                if (chapters.any { abs(it.offsetMs - targetMs) < segStep / 2 }) continue
                val nearest = sampled.minByOrNull { abs(it.offsetMs - targetMs) } ?: continue
                if (nearest.count == 0) continue
                val words = extractTopKeywords(nearest.cleanedMessages, 4)
                val quote = nearest.cleanedMessages.firstOrNull { it.length in 10..65 }
                    ?: nearest.cleanedMessages.firstOrNull().orEmpty()
                chapters.add(
                    VodChapterItem(
                        offsetMs = nearest.offsetMs,
                        title = if (words.isNotEmpty()) words.take(3).joinToString(", ") else "Segment $i",
                        summary = quote,
                        isHighlight = false,
                        messageCount = nearest.count
                    )
                )
            }
        }

        val sortedChapters = chapters.sortedBy { it.offsetMs }
        val peakCount = selectedSpikes.size
        val overview = if (peakCount > 0) {
            "Found $peakCount chat hype spikes across ${TvVodManager.formatDurationMs(vodDurationMs)}."
        } else {
            "Sampled ${sampled.size} chat windows across ${TvVodManager.formatDurationMs(vodDurationMs)}."
        }

        return VodSummaryResult(
            overview = overview,
            chapters = sortedChapters,
            poweredByAi = false,
            sampledBuckets = sampled.size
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

    private fun callGeminiForVodChapters(
        apiKey: String,
        channelName: String,
        vodTitle: String,
        vodDurationMs: Long,
        sampled: List<SampledBucket>
    ): VodSummaryResult? {
        val nonZero = sampled.map { it.count }.filter { it > 0 }.sorted()
        val median = if (nonZero.isNotEmpty()) nonZero[nonZero.size / 2] else 1
        val spikeThreshold = maxOf((median * 2.1).toInt(), 6)

        val digestBuilder = StringBuilder()
        digestBuilder.appendLine("Streamer: $channelName")
        digestBuilder.appendLine("VOD Title: $vodTitle")
        digestBuilder.appendLine("Duration: ${TvVodManager.formatDurationMs(vodDurationMs)} (${vodDurationMs / 1000L} seconds)")
        digestBuilder.appendLine()
        digestBuilder.appendLine("Sampled chat windows (format: [HH:MM:SS | offset_sec | msgs_in_5s]):")

        for (bucket in sampled) {
            if (bucket.count == 0) continue
            val ts = TvVodManager.formatDurationMs(bucket.offsetMs)
            val sec = bucket.offsetMs / 1000L
            val spikeTag = if (bucket.count >= spikeThreshold) " [HYPE SPIKE]" else ""
            val maxSamples = if (bucket.count >= spikeThreshold) 10 else 5
            val lines = bucket.cleanedMessages.distinct().take(maxSamples).joinToString(" | ")
            digestBuilder.appendLine("[$ts | ${sec}s | ${bucket.count} msgs$spikeTag]: $lines")
        }

        val prompt = """
You are summarizing a Kick livestream VOD for a TV viewer using sampled chat messages.
Based on the chat transcript below, produce a clean chronological chapter list so the viewer can jump to interesting moments or topic changes.

Rules:
- Return ONLY valid JSON matching this exact schema:
  {
    "overview": "1-2 concise sentences summarizing what happens overall in this VOD.",
    "chapters": [
      {
        "offset_sec": 0,
        "title": "Short 3-6 word title",
        "summary": "1 concise sentence about what's happening",
        "is_highlight": false
      }
    ]
  }
- Produce 8 to 14 chronological chapters spread across the VOD (0 to ${vodDurationMs / 1000L} seconds).
- Set "is_highlight": true on the 3-5 biggest hype spikes / funniest / most exciting moments.
- Keep titles specific and punchy for a TV screen (avoid generic labels like "Chat reacts"). Do not invent events unsupported by chat.

${digestBuilder}
        """.trimIndent()

        val rawText = executeGeminiJsonRequest(apiKey, prompt, expectJson = true, models = VOD_CHAPTER_MODELS) ?: return null
        return try {
            val cleanJson = rawText
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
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
                overview = overview.ifEmpty { "AI-generated VOD chapters" },
                chapters = chapters.sortedBy { it.offsetMs },
                poweredByAi = true,
                sampledBuckets = sampled.size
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
        messages: List<String>
    ): String? {
        val prompt = """
Summarize what has been happening in the last 5 minutes of this Kick livestream based on chat messages.
Streamer: $channelName
Title: $streamTitle

Give 2 to 4 short, punchy bullet points suitable for a TV popup (no intro filler, no markdown bold asterisks).

Recent chat messages:
${messages.joinToString("\n") { "- $it" }}
        """.trimIndent()

        return executeGeminiJsonRequest(apiKey, prompt, expectJson = false, models = CATCH_ME_UP_MODELS)?.trim()
    }

    private fun executeGeminiJsonRequest(
        apiKey: String,
        prompt: String,
        expectJson: Boolean,
        models: List<String>
    ): String? {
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
                    put("maxOutputTokens", if (expectJson) 1400 else 350)
                    if (expectJson) {
                        put("responseMimeType", "application/json")
                    }
                }
            )
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val bodyStr = reqBodyObj.toString()

        for (model in models) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
                val req = Request.Builder()
                    .url(url)
                    .post(bodyStr.toRequestBody(mediaType))
                    .build()

                geminiHttpClient.newCall(req).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Gemini $model HTTP ${resp.code}: ${respText.take(240)}")
                        if (resp.code == 401 || resp.code == 403) {
                            return null
                        }
                        return@use
                    }
                    val root = JSONObject(respText)
                    val candidates = root.optJSONArray("candidates") ?: return@use
                    if (candidates.length() == 0) return@use
                    val parts = candidates.getJSONObject(0)
                        .optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?: return@use
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                        if (t.isNotEmpty()) sb.append(t)
                    }
                    val result = sb.toString().trim()
                    if (result.isNotEmpty()) return result
                }
            } catch (e: Exception) {
                Log.w(TAG, "Gemini $model request error: ${e.message}")
            }
        }
        return null
    }

    private fun formatIsoUtc(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }
}
