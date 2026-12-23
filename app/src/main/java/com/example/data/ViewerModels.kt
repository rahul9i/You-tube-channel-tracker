package com.example.data

import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

data class LatestVideo(
    val videoId: String,
    val thumbnailUrl: String,
    val publishedText: String,
    val publishedEpochMs: Long,
    val viewCount: Long?,
    val viewCountText: String,
    val likeCount: Long? = null,
    val likeCountText: String = "",
    val commentCount: Long? = null,
    val commentCountText: String = "",
    val commentsDisabled: Boolean = false
) {
    val watchUrl: String
        get() = "https://www.youtube.com/watch?v=$videoId"
}

data class TrackedChannel(
    val key: String,                 // Unique normalized identifier (e.g. "id:UC..." or "handle:@foo")
    val originalInput: String,       // What the user pasted
    val channelId: String = "",      // Resolved UC... ID
    val title: String = "",          // Public channel name
    val handle: String = "",         // Public @handle
    val avatarUrl: String = "",      // Public channel avatar URL
    val subscriberCountText: String = "",
    val subscriberCount: Long? = null,
    val subscribersHidden: Boolean = false,
    val videoCountText: String = "",
    val latestVideos: List<LatestVideo> = emptyList(),
    val accentHex: String = "#FF3B5C",
    val addedAtMs: Long = 0L,
    val lastUpdatedMs: Long = 0L,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
) {
    val displayName: String
        get() = title.ifBlank { handle.ifBlank { originalInput } }

    val displayHandle: String
        get() = when {
            handle.isNotBlank() -> if (handle.startsWith("@")) handle else "@$handle"
            originalInput.startsWith("@") -> originalInput
            channelId.isNotBlank() -> channelId.take(14) + "…"
            else -> originalInput
        }

    val channelUrl: String
        get() = when {
            channelId.isNotBlank() -> "https://www.youtube.com/channel/$channelId"
            handle.isNotBlank() -> "https://www.youtube.com/${if (handle.startsWith("@")) handle else "@$handle"}"
            else -> "https://www.youtube.com"
        }

    val combinedRecentViews: Long?
        get() {
            val counts = latestVideos.take(2).mapNotNull { it.viewCount }
            return if (counts.isEmpty()) null else counts.sum()
        }

    val initials: String
        get() {
            val source = displayName.removePrefix("@").trim()
            if (source.isEmpty()) return "YT"
            val parts = source.split(Regex("\\s+")).filter { it.isNotBlank() }
            return if (parts.size >= 2) {
                "${parts[0].first()}${parts[1].first()}".uppercase(Locale.US)
            } else {
                source.take(2).uppercase(Locale.US)
            }
        }
}

enum class SortMode {
    RECENT,
    SUBS,
    LATEST_VIEWS
}

sealed class ParsedChannelRef(val canonicalKey: String, val rawInput: String) {
    data class ChannelId(val id: String, val raw: String) :
        ParsedChannelRef("id:$id", raw)

    data class Handle(val handle: String, val raw: String) :
        ParsedChannelRef("handle:${handle.lowercase(Locale.US)}", raw)

    data class CustomPath(val path: String, val raw: String) :
        ParsedChannelRef("path:${path.lowercase(Locale.US)}", raw)
}

object ChannelInputParser {
    private val channelIdRegex = Regex("""(?:youtube\.com|youtu\.be)/channel/(UC[a-zA-Z0-9_-]{18,})""", RegexOption.IGNORE_CASE)
    private val handleUrlRegex = Regex("""(?:youtube\.com|youtu\.be)/(@[a-zA-Z0-9_.\-]+)""", RegexOption.IGNORE_CASE)
    private val customUrlRegex = Regex("""(?:youtube\.com|youtu\.be)/(c|user)/([^/?#&]+)""", RegexOption.IGNORE_CASE)
    private val rawChannelIdRegex = Regex("""^UC[a-zA-Z0-9_-]{18,}$""")
    private val rawHandleRegex = Regex("""^@[a-zA-Z0-9_.\-]{2,}$""")

    fun parseMany(rawBlock: String): List<ParsedChannelRef> {
        val tokens = rawBlock
            .split(Regex("[,\\n;]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val seen = mutableSetOf<String>()
        val results = mutableListOf<ParsedChannelRef>()
        for (token in tokens) {
            val parsed = parseOne(token) ?: continue
            if (seen.add(parsed.canonicalKey)) {
                results.add(parsed)
            }
        }
        return results
    }

    fun parseOne(input: String): ParsedChannelRef? {
        val trimmed = input.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null

        channelIdRegex.find(trimmed)?.groupValues?.get(1)?.let { id ->
            return ParsedChannelRef.ChannelId(id, trimmed)
        }
        handleUrlRegex.find(trimmed)?.groupValues?.get(1)?.let { handle ->
            return ParsedChannelRef.Handle(handle, trimmed)
        }
        customUrlRegex.find(trimmed)?.let { match ->
            val kind = match.groupValues[1].lowercase(Locale.US)
            val slug = match.groupValues[2]
            return ParsedChannelRef.CustomPath("$kind/$slug", trimmed)
        }
        if (rawChannelIdRegex.matches(trimmed)) {
            return ParsedChannelRef.ChannelId(trimmed, trimmed)
        }
        if (rawHandleRegex.matches(trimmed)) {
            return ParsedChannelRef.Handle(trimmed, trimmed)
        }

        val cleaned = trimmed.replace(" ", "")
        return if (cleaned.matches(Regex("""[a-zA-Z0-9_.\-]{2,}"""))) {
            ParsedChannelRef.Handle("@$cleaned", trimmed)
        } else {
            null
        }
    }
}

object CountFormatter {
    private val oneDecimal = DecimalFormat("0.#")
    private val twoDecimals = DecimalFormat("0.##")
    private val numberRegex = Regex("""([0-9]+(?:[.,][0-9]+)*)\s*([KkMmBb])?""")

    fun parseCount(rawText: String?): Long? {
        if (rawText.isNullOrBlank()) return null
        val lower = rawText.lowercase(Locale.US)
        if (lower.contains("no view") || lower.contains("no comment")) return 0L
        if (lower.contains("hidden") || lower == "like") return null

        val match = numberRegex.find(rawText.replace("\u00A0", " ")) ?: return null
        val numericRaw = match.groupValues[1]
        val suffix = match.groupValues[2].uppercase(Locale.US)

        return try {
            if (suffix.isEmpty()) {
                numericRaw.replace(",", "").replace(".", "").toLongOrNull()
            } else {
                val normalized = numericRaw.replace(",", "")
                val value = normalized.toDoubleOrNull() ?: return null
                val multiplier = when (suffix) {
                    "K" -> 1_000.0
                    "M" -> 1_000_000.0
                    "B" -> 1_000_000_000.0
                    else -> 1.0
                }
                (value * multiplier).toLong()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun formatCompact(count: Long): String {
        val absCount = abs(count)
        return when {
            absCount >= 1_000_000_000L -> "${twoDecimals.format(count / 1_000_000_000.0)}B"
            absCount >= 1_000_000L -> "${twoDecimals.format(count / 1_000_000.0)}M"
            absCount >= 10_000L -> "${oneDecimal.format(count / 1_000.0)}K"
            absCount >= 1_000L -> "${twoDecimals.format(count / 1_000.0)}K"
            else -> count.toString()
        }
    }

    fun formatShortSubs(channel: TrackedChannel): String {
        if (channel.subscribersHidden) return "Hidden"
        channel.subscriberCount?.let { return formatCompact(it) }
        val cleaned = channel.subscriberCountText
            .replace(Regex("""(?i)\s*subscribers?"""), "")
            .trim()
        return cleaned.ifBlank { "—" }
    }

    fun formatViewsShort(video: LatestVideo): String {
        video.viewCount?.let { return formatCompact(it) }
        val cleaned = video.viewCountText
            .replace(Regex("""(?i)\s*views?"""), "")
            .trim()
        return cleaned.ifBlank { "—" }
    }

    fun formatLikesShort(video: LatestVideo): String {
        video.likeCount?.let { return formatCompact(it) }
        val cleaned = video.likeCountText.trim()
        return cleaned.ifBlank { "—" }
    }

    fun formatCommentsShort(video: LatestVideo): String {
        if (video.commentsDisabled) return "Off"
        video.commentCount?.let { return formatCompact(it) }
        val cleaned = video.commentCountText.trim()
        return cleaned.ifBlank { "—" }
    }

    fun parseIsoToEpoch(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd"
        )
        for (pattern in patterns) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                val parsed = sdf.parse(iso)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return 0L
    }

    fun formatRelativeTime(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (epochMs <= 0L) return ""
        val diffMs = (nowMs - epochMs).coerceAtLeast(0L)
        val mins = diffMs / 60_000L
        val hours = mins / 60L
        val days = hours / 24L
        val weeks = days / 7L
        val months = days / 30L
        val years = days / 365L
        return when {
            mins < 2 -> "Now"
            mins < 60 -> "${mins}m"
            hours < 24 -> "${hours}h"
            days < 7 -> "${days}d"
            days < 30 -> "${weeks}w"
            days < 365 -> "${months}mo"
            else -> "${years}y"
        }
    }
}
