package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

private val Context.channelPrefsDataStore by preferencesDataStore(name = "channel_pulse_viewer_prefs")

/**
 * Lightweight private on-device preferences store (no database, no cloud, no account).
 */
class LocalChannelStore(private val context: Context) {
    private val channelsJsonKey = stringPreferencesKey("watched_channels_json")

    suspend fun loadChannels(): List<TrackedChannel> {
        val raw = context.channelPrefsDataStore.data.first()[channelsJsonKey].orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val key = obj.optString("key").trim()
                    val input = obj.optString("originalInput").trim()
                    if (key.isEmpty() || input.isEmpty()) continue

                    val unified = parseVideoList(obj.optJSONArray("latestVideos"))
                    val fallbackMerged = if (unified.isEmpty()) {
                        (parseVideoList(obj.optJSONArray("latestLongVideos")) +
                            parseVideoList(obj.optJSONArray("latestShortVideos")))
                            .sortedByDescending { it.publishedEpochMs }
                            .take(2)
                    } else {
                        unified
                    }

                    add(
                        TrackedChannel(
                            key = key,
                            originalInput = input,
                            channelId = obj.optString("channelId"),
                            title = obj.optString("title"),
                            handle = obj.optString("handle"),
                            avatarUrl = obj.optString("avatarUrl"),
                            subscriberCountText = obj.optString("subscriberCountText"),
                            subscriberCount = obj.optNullableLong("subscriberCount"),
                            subscribersHidden = obj.optBoolean("subscribersHidden", false),
                            videoCountText = obj.optString("videoCountText"),
                            latestVideos = fallbackMerged,
                            accentHex = obj.optString("accentHex", "#FF3B5C"),
                            addedAtMs = obj.optLong("addedAtMs", 0L),
                            lastUpdatedMs = obj.optLong("lastUpdatedMs", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun saveChannels(channels: List<TrackedChannel>) {
        val array = JSONArray()
        for (channel in channels) {
            array.put(
                JSONObject().apply {
                    put("key", channel.key)
                    put("originalInput", channel.originalInput)
                    put("channelId", channel.channelId)
                    put("title", channel.title)
                    put("handle", channel.handle)
                    put("avatarUrl", channel.avatarUrl)
                    put("subscriberCountText", channel.subscriberCountText)
                    putNullableLong("subscriberCount", channel.subscriberCount)
                    put("subscribersHidden", channel.subscribersHidden)
                    put("videoCountText", channel.videoCountText)
                    put("latestVideos", encodeVideoList(channel.latestVideos.take(2)))
                    put("accentHex", channel.accentHex)
                    put("addedAtMs", channel.addedAtMs)
                    put("lastUpdatedMs", channel.lastUpdatedMs)
                }
            )
        }
        context.channelPrefsDataStore.edit { prefs ->
            prefs[channelsJsonKey] = array.toString()
        }
    }

    private fun parseVideoList(videosJson: JSONArray?): List<LatestVideo> {
        if (videosJson == null) return emptyList()
        return buildList {
            for (j in 0 until videosJson.length()) {
                val v = videosJson.optJSONObject(j) ?: continue
                val videoId = v.optString("videoId").trim()
                if (videoId.isEmpty()) continue
                add(
                    LatestVideo(
                        videoId = videoId,
                        thumbnailUrl = v.optString("thumbnailUrl"),
                        publishedText = v.optString("publishedText"),
                        publishedEpochMs = v.optLong("publishedEpochMs", 0L),
                        viewCount = v.optNullableLong("viewCount"),
                        viewCountText = v.optString("viewCountText"),
                        likeCount = v.optNullableLong("likeCount"),
                        likeCountText = v.optString("likeCountText"),
                        commentCount = v.optNullableLong("commentCount"),
                        commentCountText = v.optString("commentCountText"),
                        commentsDisabled = v.optBoolean("commentsDisabled", false)
                    )
                )
            }
        }.take(2)
    }

    private fun encodeVideoList(videos: List<LatestVideo>): JSONArray {
        val array = JSONArray()
        for (video in videos) {
            array.put(
                JSONObject().apply {
                    put("videoId", video.videoId)
                    put("thumbnailUrl", video.thumbnailUrl)
                    put("publishedText", video.publishedText)
                    put("publishedEpochMs", video.publishedEpochMs)
                    putNullableLong("viewCount", video.viewCount)
                    put("viewCountText", video.viewCountText)
                    putNullableLong("likeCount", video.likeCount)
                    put("likeCountText", video.likeCountText)
                    putNullableLong("commentCount", video.commentCount)
                    put("commentCountText", video.commentCountText)
                    put("commentsDisabled", video.commentsDisabled)
                }
            )
        }
        return array
    }

    private fun JSONObject.optNullableLong(name: String): Long? =
        if (has(name) && !isNull(name)) optLong(name) else null

    private fun JSONObject.putNullableLong(name: String, value: Long?) {
        if (value != null) put(name, value) else put(name, JSONObject.NULL)
    }
}
