/**
 * File: WebKickVodModels.kt
 *
 * Description: Models for Kick's web.kick.com/api/v1 VOD list and stream playback endpoints.
 */
package dev.xacnio.kciktv.shared.data.model

import com.google.gson.annotations.SerializedName
import kotlin.math.abs

data class WebChannelVideosResponse(
    @SerializedName("data") val data: List<WebChannelVideoItem>?,
    @SerializedName("message") val message: String?
)

data class WebChannelVideoItem(
    @SerializedName("id") val id: String?,
    @SerializedName("title") val title: String?,
    @SerializedName("duration") val durationSeconds: Long?,
    @SerializedName("start_time") val startTime: String?,
    @SerializedName("end_time") val endTime: String?,
    @SerializedName("is_live") val isLive: Boolean?,
    @SerializedName("is_mature") val isMature: Boolean?,
    @SerializedName("language") val language: String?,
    @SerializedName("status") val status: String?,
    @SerializedName("viewer_count") val viewerCount: Int?,
    @SerializedName("recording_url") val recordingUrl: String?,
    @SerializedName("category") val category: WebVideoCategory?,
    @SerializedName("channel") val channel: WebVideoChannel?,
    @SerializedName("thumbnail") val thumbnail: WebVideoThumbnail?
) {
    fun toListChannelVideo(): ListChannelVideo {
        val numericId = deriveStableNumericId(id)
        val durationMs = (durationSeconds ?: 0L) * 1000L
        val cleanSource = recordingUrl?.takeIf { it.isNotBlank() }
        val thumbObj = thumbnail?.src?.takeIf { it.isNotBlank() }?.let { src ->
            VideoThumbnail(src = src, srcset = thumbnail.srcSet)
        }
        val channelObj = channel?.let { ch ->
            ChannelVideoChannel(
                id = ch.id,
                userId = null,
                slug = ch.slug,
                playbackUrl = null,
                vodEnabled = true,
                subscriptionEnabled = null,
                followersCount = null,
                user = ChannelVideoUser(
                    username = ch.username,
                    profilePic = null,
                    bio = null
                )
            )
        }
        val categoryList = category?.takeIf { !it.name.isNullOrBlank() }?.let { cat ->
            listOf(
                TopCategory(
                    id = cat.id ?: 0L,
                    categoryId = 0L,
                    name = cat.name ?: "",
                    slug = cat.slug ?: "",
                    tags = emptyList(),
                    description = null,
                    viewers = 0,
                    followersCount = null,
                    banner = null,
                    parentCategory = null
                )
            )
        }

        return ListChannelVideo(
            id = numericId,
            slug = id,
            channelId = channel?.id,
            createdAt = startTime,
            sessionTitle = title,
            isLive = isLive,
            startTime = startTime,
            source = cleanSource,
            duration = durationMs,
            language = language,
            viewerCount = viewerCount,
            thumbnail = thumbObj,
            views = viewerCount,
            video = ListChannelVideoDetail(
                id = numericId,
                liveStreamId = numericId,
                slug = id,
                uuid = id,
                createdAt = startTime,
                updatedAt = endTime ?: startTime
            ),
            channel = channelObj,
            categories = categoryList
        )
    }

    companion object {
        internal fun deriveStableNumericId(uuid: String?): Long {
            if (uuid.isNullOrBlank()) return 0L
            val hex = uuid.replace("-", "")
            if (hex.length >= 12) {
                hex.takeLast(12).toLongOrNull(16)?.let { if (it > 0L) return it }
            }
            return abs(uuid.hashCode().toLong()).coerceAtLeast(1L)
        }
    }
}

data class WebVideoCategory(
    @SerializedName("id") val id: Long?,
    @SerializedName("name") val name: String?,
    @SerializedName("slug") val slug: String?
)

data class WebVideoChannel(
    @SerializedName("id") val id: Long?,
    @SerializedName("slug") val slug: String?,
    @SerializedName("username") val username: String?
)

data class WebVideoThumbnail(
    @SerializedName("src") val src: String?,
    @SerializedName("srcSet") val srcSet: String?
)

data class StreamPlaybackRequest(
    @SerializedName("video_player") val videoPlayer: StreamVideoPlayerReq = StreamVideoPlayerReq(),
    @SerializedName("video_session") val videoSession: Map<String, String> = emptyMap(),
    @SerializedName("user_session") val userSession: StreamUserSessionReq = StreamUserSessionReq()
)

data class StreamVideoPlayerReq(
    @SerializedName("player") val player: Map<String, String> = emptyMap()
)

data class StreamUserSessionReq(
    @SerializedName("non_personalised_ads") val nonPersonalisedAds: Boolean = true
)

data class StreamPlaybackResponse(
    @SerializedName("playback_url") val playbackUrl: StreamPlaybackUrls?,
    @SerializedName("video_session") val videoSession: StreamVideoSessionInfo?,
    @SerializedName("data") val errorData: StreamPlaybackErrorData?
) {
    fun resolvedVodOrDvrUrl(preferDvr: Boolean = false): String? {
        return if (preferDvr) {
            playbackUrl?.dvr?.takeIf { it.isNotBlank() }
                ?: playbackUrl?.vod?.takeIf { it.isNotBlank() }
        } else {
            playbackUrl?.vod?.takeIf { it.isNotBlank() }
                ?: playbackUrl?.dvr?.takeIf { it.isNotBlank() }
        }
    }

    fun toChannelVideo(requestedId: String, preferDvr: Boolean = false): ChannelVideo {
        val m3u8 = resolvedVodOrDvrUrl(preferDvr)
        val vidUuid = videoSession?.videoId?.takeIf { it.isNotBlank() } ?: requestedId
        val numericId = WebChannelVideoItem.deriveStableNumericId(vidUuid)
        val durMs = videoSession?.videoDurationSeconds?.takeIf { it > 0L }?.let { it * 1000L }
        val liveFlag = videoSession?.videoStreamStatus.equals("live", ignoreCase = true)
        val creatorIdLong = videoSession?.creatorId?.toLongOrNull()

        val lsChannel = creatorIdLong?.let { cid ->
            val seriesName = videoSession?.videoSeries
            ChannelVideoChannel(
                id = cid,
                userId = null,
                slug = seriesName?.lowercase()?.replace(" ", ""),
                playbackUrl = playbackUrl?.live?.takeIf { it.isNotBlank() },
                vodEnabled = true,
                subscriptionEnabled = null,
                followersCount = null,
                user = ChannelVideoUser(
                    username = seriesName,
                    profilePic = null,
                    bio = null
                )
            )
        }

        val catList = videoSession?.videoContentType?.takeIf { it.isNotBlank() }?.let { catName ->
            listOf(
                TopCategory(
                    id = 0L,
                    categoryId = 0L,
                    name = catName,
                    slug = "",
                    tags = emptyList(),
                    description = null,
                    viewers = 0,
                    followersCount = null,
                    banner = null,
                    parentCategory = null
                )
            )
        }

        return ChannelVideo(
            topId = numericId,
            topLiveStreamId = numericId,
            uuid = vidUuid,
            createdAt = null,
            updatedAt = null,
            topSessionTitle = videoSession?.videoTitle,
            topDuration = durMs,
            topViewerCount = null,
            views = null,
            topLanguage = videoSession?.videoLanguageCode,
            topIsMature = null,
            topCategories = catList,
            topThumbnail = null,
            topThumb = null,
            topIsLive = liveFlag,
            source = m3u8,
            livestream = ChannelVideoLivestream(
                id = numericId,
                slug = null,
                sessionTitle = videoSession?.videoTitle,
                createdAt = null,
                isLive = liveFlag,
                startTime = null,
                duration = durMs,
                language = videoSession?.videoLanguageCode,
                isMature = null,
                viewerCount = null,
                thumbnailUrl = null,
                channel = lsChannel,
                categories = catList
            )
        )
    }
}

data class StreamPlaybackUrls(
    @SerializedName("vod") val vod: String?,
    @SerializedName("dvr") val dvr: String?,
    @SerializedName("live") val live: String?,
    @SerializedName("thumbnail") val thumbnail: String?
)

data class StreamVideoSessionInfo(
    @SerializedName("creator_id") val creatorId: String?,
    @SerializedName("video_id") val videoId: String?,
    @SerializedName("video_title") val videoTitle: String?,
    @SerializedName("video_series") val videoSeries: String?,
    @SerializedName("video_content_type") val videoContentType: String?,
    @SerializedName("video_duration") val videoDurationSeconds: Long?,
    @SerializedName("video_language_code") val videoLanguageCode: String?,
    @SerializedName("video_stream_status") val videoStreamStatus: String?
)

data class StreamPlaybackErrorData(
    @SerializedName("type") val type: String?,
    @SerializedName("details") val details: String?
)
