package com.example.data

import android.util.Xml
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.util.concurrent.TimeUnit

class YouTubePublicFetcher(
    private val client: OkHttpClient = defaultClient()
) {
    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val CONSENT_COOKIE =
            "CONSENT=YES+cb.20210328-17-p0.en+FX+999; SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        private val metaTitleRegex = Regex("""<meta\s+property="og:title"\s+content="([^"]+)"""")
        private val metaImageRegex = Regex("""<meta\s+property="og:image"\s+content="([^"]+)"""")
        private val rssLinkIdRegex = Regex("""feeds/videos\.xml\?channel_id=(UC[a-zA-Z0-9_-]{18,})""")
        private val externalIdRegex = Regex(""""externalId"\s*:\s*"(UC[a-zA-Z0-9_-]{18,})"""")
        private val browseIdRegex = Regex(""""browseId"\s*:\s*"(UC[a-zA-Z0-9_-]{18,})"""")
        private val handleJsonRegex = Regex(""""vanityChannelUrl"\s*:\s*"https?://www\.youtube\.com/(@[^"]+)"""")
        private val subFallbackRegex = Regex("""([0-9]+(?:[.,][0-9]+)?\s*[KMBkmb]?)\s+subscribers?""", RegexOption.IGNORE_CASE)

        private val watchViewCountRegex = Regex(""""viewCount"\s*:\s*"(\d+)"""")
        private val interactionCountRegex = Regex("""<meta\s+itemprop="interactionCount"\s+content="(\d+)"""")
        private val likeCountJsonRegex = Regex(""""likeCount"\s*:\s*"(\d+)"""")
        private val likeA11yRegex = Regex("""along with ([0-9,]+) other""", RegexOption.IGNORE_CASE)
        private val publishDateRegex = Regex(""""(?:publishDate|uploadDate)"\s*:\s*"([^"]+)"""")
        private val datePublishedMetaRegex = Regex("""<meta\s+itemprop="datePublished"\s+content="([^"]+)"""")
        private val shortsEntityIdRegex = Regex("""shorts-shelf-item-([a-zA-Z0-9_-]{11})""")
        private val commentsTurnedOffRegex = Regex("""comments are turned off""", RegexOption.IGNORE_CASE)
    }

    /**
     * Fetches public channel info (subscriber count, avatar, title, handle) and the
     * latest 2 uploads (any format) with exact views, likes, comments, and upload time.
     */
    suspend fun fetchChannel(existing: TrackedChannel): Result<TrackedChannel> =
        withContext(Dispatchers.IO) {
            try {
                val parsed = ChannelInputParser.parseOne(existing.originalInput)
                    ?: ChannelInputParser.parseOne(existing.channelId.ifBlank { existing.handle })
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("Invalid channel handle, URL, or ID.")
                    )

                val candidateUrls = buildCandidateUrls(parsed, existing.channelId)
                var html: String? = null
                for (url in candidateUrls) {
                    val fetched = httpGet(url)
                    if (fetched != null && (fetched.contains("ytInitialData") || fetched.contains("externalId") || fetched.contains("og:title"))) {
                        html = fetched
                        break
                    }
                }

                if (html == null) {
                    return@withContext Result.failure(
                        IllegalStateException("Could not reach YouTube channel page.")
                    )
                }

                val meta = parseChannelPageMetadata(html, parsed, existing.channelId)
                val resolvedId = meta.channelId.ifBlank { existing.channelId }
                if (resolvedId.isBlank() && meta.title.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException("Channel not found. Check the @handle or link.")
                    )
                }

                // 1) Fast unified feed (newest uploads across both videos & Shorts, sorted newest-first)
                val rssEntries = if (resolvedId.isNotBlank()) fetchRssEntries(resolvedId) else emptyList()
                val rssById = rssEntries.associateBy { it.videoId }

                val baseLatestTwo: List<LatestVideo> = if (rssEntries.size >= 2) {
                    rssEntries
                        .sortedByDescending { it.publishedEpochMs }
                        .take(2)
                        .map { entry ->
                            LatestVideo(
                                videoId = entry.videoId,
                                thumbnailUrl = "https://i.ytimg.com/vi/${entry.videoId}/hqdefault.jpg",
                                publishedText = CountFormatter.formatRelativeTime(entry.publishedEpochMs),
                                publishedEpochMs = entry.publishedEpochMs,
                                viewCount = entry.views,
                                viewCountText = entry.views?.let { CountFormatter.formatCompact(it) }.orEmpty()
                            )
                        }
                } else {
                    // Fallback: combine /videos and /shorts tabs with RSS entries
                    val (longTab, shortTab) = coroutineScope {
                        val longDef = async {
                            if (resolvedId.isNotBlank()) fetchLongVideosFromTab(resolvedId) else emptyList()
                        }
                        val shortDef = async {
                            if (resolvedId.isNotBlank()) fetchShortsFromTab(resolvedId) else emptyList()
                        }
                        Pair(longDef.await(), shortDef.await())
                    }
                    val combined = mutableListOf<LatestVideo>()
                    for (entry in rssEntries) {
                        if (combined.none { it.videoId == entry.videoId }) {
                            combined.add(
                                LatestVideo(
                                    videoId = entry.videoId,
                                    thumbnailUrl = "https://i.ytimg.com/vi/${entry.videoId}/hqdefault.jpg",
                                    publishedText = CountFormatter.formatRelativeTime(entry.publishedEpochMs),
                                    publishedEpochMs = entry.publishedEpochMs,
                                    viewCount = entry.views,
                                    viewCountText = entry.views?.let { CountFormatter.formatCompact(it) }.orEmpty()
                                )
                            )
                        }
                    }
                    for (vid in (longTab + shortTab)) {
                        if (combined.none { it.videoId == vid.videoId }) {
                            combined.add(vid)
                        }
                    }
                    combined.take(4)
                }

                // Enrich candidates in parallel with exact views, likes, comments & publishDate
                val enriched = coroutineScope {
                    baseLatestTwo.map { video ->
                        async { enrichWithWatchPage(video, rssById[video.videoId]) }
                    }.awaitAll()
                }

                val latestTwo = if (enriched.any { it.publishedEpochMs > 0L }) {
                    enriched.sortedByDescending { it.publishedEpochMs }.take(2)
                } else {
                    enriched.take(2)
                }

                val finalKey = if (resolvedId.isNotBlank()) "id:$resolvedId" else existing.key
                val updated = existing.copy(
                    key = finalKey,
                    channelId = resolvedId,
                    title = meta.title.ifBlank { existing.title },
                    handle = meta.handle.ifBlank { existing.handle },
                    avatarUrl = meta.avatarUrl.ifBlank { existing.avatarUrl },
                    subscriberCountText = meta.subscriberCountText.ifBlank { existing.subscriberCountText },
                    subscriberCount = meta.subscriberCount ?: existing.subscriberCount,
                    subscribersHidden = meta.subscribersHidden,
                    videoCountText = meta.videoCountText.ifBlank { existing.videoCountText },
                    latestVideos = latestTwo.ifEmpty { existing.latestVideos },
                    lastUpdatedMs = System.currentTimeMillis(),
                    isLoading = false,
                    errorMessage = null
                )
                Result.success(updated)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun buildCandidateUrls(parsed: ParsedChannelRef, knownChannelId: String): List<String> {
        val urls = mutableListOf<String>()
        if (knownChannelId.startsWith("UC")) {
            urls.add("https://www.youtube.com/channel/$knownChannelId")
        }
        when (parsed) {
            is ParsedChannelRef.ChannelId -> urls.add("https://www.youtube.com/channel/${parsed.id}")
            is ParsedChannelRef.Handle -> {
                urls.add("https://www.youtube.com/${parsed.handle}")
                if (!parsed.raw.startsWith("@") && !parsed.raw.contains("youtube.com")) {
                    urls.add("https://www.youtube.com/c/${parsed.handle.removePrefix("@")}")
                }
            }
            is ParsedChannelRef.CustomPath -> urls.add("https://www.youtube.com/${parsed.path}")
        }
        return urls.distinct()
    }

    private fun httpGet(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", CONSENT_COOKIE)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private data class PageMetadata(
        val channelId: String = "",
        val title: String = "",
        val handle: String = "",
        val avatarUrl: String = "",
        val subscriberCountText: String = "",
        val subscriberCount: Long? = null,
        val subscribersHidden: Boolean = false,
        val videoCountText: String = ""
    )

    private data class RssEntry(
        val videoId: String,
        val publishedEpochMs: Long,
        val views: Long?
    )

    private fun parseChannelPageMetadata(
        html: String,
        parsed: ParsedChannelRef,
        fallbackId: String
    ): PageMetadata {
        var channelId = rssLinkIdRegex.find(html)?.groupValues?.get(1)
            ?: externalIdRegex.find(html)?.groupValues?.get(1)
            ?: browseIdRegex.find(html)?.groupValues?.get(1)
            ?: fallbackId
        var title = metaTitleRegex.find(html)?.groupValues?.get(1)?.unescapeHtml().orEmpty()
        var avatarUrl = metaImageRegex.find(html)?.groupValues?.get(1)?.unescapeHtml().orEmpty()
        var handle = handleJsonRegex.find(html)?.groupValues?.get(1).orEmpty()
        if (handle.isBlank() && parsed is ParsedChannelRef.Handle) handle = parsed.handle
        var subText = ""
        var videoCountText = ""
        var hidden = false

        val initialDataJson = extractJsonObject(html, "var ytInitialData = ")
            ?: extractJsonObject(html, "window[\"ytInitialData\"] = ")

        if (initialDataJson != null) {
            try {
                val root = JSONObject(initialDataJson)
                root.optJSONObject("metadata")
                    ?.optJSONObject("channelMetadataRenderer")
                    ?.let { cmr ->
                        if (channelId.isBlank()) channelId = cmr.optString("externalId")
                        if (title.isBlank()) title = cmr.optString("title")
                        if (avatarUrl.isBlank()) {
                            avatarUrl = cmr.optJSONObject("avatar")
                                ?.optJSONArray("thumbnails")
                                ?.optJSONObject(0)
                                ?.optString("url")
                                .orEmpty()
                        }
                        val vanity = cmr.optString("vanityChannelUrl")
                        if (handle.isBlank() && vanity.contains("/@")) {
                            handle = "@" + vanity.substringAfter("/@").substringBefore("/")
                        }
                    }

                val pageHeaderVm = root.optJSONObject("header")
                    ?.optJSONObject("pageHeaderRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("pageHeaderViewModel")

                if (pageHeaderVm != null) {
                    if (title.isBlank()) {
                        title = pageHeaderVm.optJSONObject("title")
                            ?.optJSONObject("dynamicTextViewModel")
                            ?.optJSONObject("text")
                            ?.optString("content")
                            .orEmpty()
                    }
                    val rows = pageHeaderVm.optJSONObject("metadata")
                        ?.optJSONObject("contentMetadataViewModel")
                        ?.optJSONArray("metadataRows")
                    if (rows != null) {
                        for (i in 0 until rows.length()) {
                            val parts = rows.optJSONObject(i)?.optJSONArray("metadataParts") ?: continue
                            for (j in 0 until parts.length()) {
                                val text = parts.optJSONObject(j)
                                    ?.optJSONObject("text")
                                    ?.optString("content")
                                    .orEmpty()
                                    .trim()
                                when {
                                    text.startsWith("@") && handle.isBlank() -> handle = text
                                    text.contains("subscriber", ignoreCase = true) && subText.isBlank() -> subText = text
                                    text.contains("video", ignoreCase = true) && videoCountText.isBlank() -> videoCountText = text
                                }
                            }
                        }
                    }
                    if (avatarUrl.isBlank()) {
                        val sources = pageHeaderVm.optJSONObject("image")
                            ?.optJSONObject("decoratedAvatarViewModel")
                            ?.optJSONObject("avatar")
                            ?.optJSONObject("avatarViewModel")
                            ?.optJSONObject("image")
                            ?.optJSONArray("sources")
                        if (sources != null && sources.length() > 0) {
                            avatarUrl = sources.optJSONObject(sources.length() - 1)?.optString("url").orEmpty()
                        }
                    }
                }

                val c4 = root.optJSONObject("header")?.optJSONObject("c4TabbedHeaderRenderer")
                if (c4 != null) {
                    if (title.isBlank()) title = c4.optString("title")
                    if (handle.isBlank()) handle = c4.optJSONObject("channelHandleText")?.optString("simpleText").orEmpty()
                    if (subText.isBlank()) {
                        subText = c4.optJSONObject("subscriberCountText")?.optString("simpleText")
                            ?: extractRunsText(c4.optJSONObject("subscriberCountText"))
                    }
                    if (videoCountText.isBlank()) {
                        videoCountText = c4.optJSONObject("videosCountText")?.optString("simpleText")
                            ?: extractRunsText(c4.optJSONObject("videosCountText"))
                    }
                    if (avatarUrl.isBlank()) {
                        val thumbs = c4.optJSONObject("avatar")?.optJSONArray("thumbnails")
                        if (thumbs != null && thumbs.length() > 0) {
                            avatarUrl = thumbs.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty()
                        }
                    }
                }
            } catch (_: Exception) {
                // Keep regex fallback metadata
            }
        }

        if (subText.isBlank()) {
            val fallbackMatch = subFallbackRegex.find(html)
            if (fallbackMatch != null) {
                subText = fallbackMatch.value.trim()
            } else if (channelId.isNotBlank()) {
                hidden = true
            }
        }

        val parsedSubCount = CountFormatter.parseCount(subText)
        val cleanAvatar = if (avatarUrl.startsWith("//")) "https:$avatarUrl" else avatarUrl

        return PageMetadata(
            channelId = channelId,
            title = title,
            handle = handle,
            avatarUrl = cleanAvatar,
            subscriberCountText = subText,
            subscriberCount = parsedSubCount,
            subscribersHidden = hidden && parsedSubCount == null,
            videoCountText = videoCountText
        )
    }

    private fun fetchRssEntries(channelId: String): List<RssEntry> {
        val xml = httpGet("https://www.youtube.com/feeds/videos.xml?channel_id=$channelId") ?: return emptyList()
        val entries = mutableListOf<RssEntry>()

        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))

            var inEntry = false
            var currentTag = ""
            var videoId = ""
            var published = ""
            var views: Long? = null

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name ?: ""
                        if (name == "entry") {
                            inEntry = true
                            videoId = ""
                            published = ""
                            views = null
                        } else if (inEntry) {
                            currentTag = name
                            if (name == "media:statistics") {
                                views = parser.getAttributeValue(null, "views")?.toLongOrNull()
                            }
                        }
                    }

                    XmlPullParser.TEXT -> {
                        if (inEntry) {
                            val text = parser.text ?: ""
                            when (currentTag) {
                                "yt:videoId" -> videoId += text
                                "published" -> published += text
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val name = parser.name ?: ""
                        if (name == "entry" && inEntry) {
                            val cleanId = videoId.trim()
                            if (cleanId.isNotEmpty()) {
                                entries.add(
                                    RssEntry(
                                        videoId = cleanId,
                                        publishedEpochMs = CountFormatter.parseIsoToEpoch(published.trim()),
                                        views = views
                                    )
                                )
                            }
                            inEntry = false
                        }
                        if (currentTag == name) currentTag = ""
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {
            // Return whatever parsed
        }
        return entries
    }

    private fun fetchLongVideosFromTab(channelId: String): List<LatestVideo> {
        val html = httpGet("https://www.youtube.com/channel/$channelId/videos") ?: return emptyList()
        val initialDataJson = extractJsonObject(html, "var ytInitialData = ")
            ?: extractJsonObject(html, "window[\"ytInitialData\"] = ")
            ?: return emptyList()
        val found = mutableListOf<LatestVideo>()
        try {
            collectVideoRenderers(JSONObject(initialDataJson), found, maxItems = 2)
        } catch (_: Exception) { }
        return found
    }

    private fun fetchShortsFromTab(channelId: String): List<LatestVideo> {
        val html = httpGet("https://www.youtube.com/channel/$channelId/shorts") ?: return emptyList()
        val initialDataJson = extractJsonObject(html, "var ytInitialData = ")
            ?: extractJsonObject(html, "window[\"ytInitialData\"] = ")
            ?: return emptyList()
        val found = mutableListOf<LatestVideo>()
        try {
            collectShortsRenderers(JSONObject(initialDataJson), found, maxItems = 2)
        } catch (_: Exception) { }
        return found
    }

    private fun collectVideoRenderers(node: Any?, out: MutableList<LatestVideo>, maxItems: Int) {
        if (node == null || out.size >= maxItems) return
        when (node) {
            is JSONObject -> {
                val vr = node.optJSONObject("videoRenderer")
                if (vr != null) {
                    parseVideoRenderer(vr)?.let { video ->
                        if (out.none { it.videoId == video.videoId }) out.add(video)
                    }
                    if (out.size >= maxItems) return
                }
                val keys = node.keys()
                while (keys.hasNext() && out.size < maxItems) {
                    collectVideoRenderers(node.opt(keys.next()), out, maxItems)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (out.size >= maxItems) return
                    collectVideoRenderers(node.opt(i), out, maxItems)
                }
            }
        }
    }

    private fun collectShortsRenderers(node: Any?, out: MutableList<LatestVideo>, maxItems: Int) {
        if (node == null || out.size >= maxItems) return
        when (node) {
            is JSONObject -> {
                node.optJSONObject("shortsLockupViewModel")?.let { svm ->
                    parseShortsLockup(svm)?.let { short ->
                        if (out.none { it.videoId == short.videoId }) out.add(short)
                    }
                    if (out.size >= maxItems) return
                }
                node.optJSONObject("reelItemRenderer")?.let { rir ->
                    parseReelItemRenderer(rir)?.let { short ->
                        if (out.none { it.videoId == short.videoId }) out.add(short)
                    }
                    if (out.size >= maxItems) return
                }
                val keys = node.keys()
                while (keys.hasNext() && out.size < maxItems) {
                    collectShortsRenderers(node.opt(keys.next()), out, maxItems)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (out.size >= maxItems) return
                    collectShortsRenderers(node.opt(i), out, maxItems)
                }
            }
        }
    }

    private fun parseVideoRenderer(vr: JSONObject): LatestVideo? {
        val videoId = vr.optString("videoId").trim()
        if (videoId.isBlank()) return null
        val viewText = vr.optJSONObject("viewCountText")?.let { v ->
            v.optString("simpleText").ifBlank { extractRunsText(v) }
        }.orEmpty()
        val published = vr.optJSONObject("publishedTimeText")?.optString("simpleText").orEmpty()
        val thumbUrl = vr.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
            ?.let { arr -> if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url") else null }
            ?.takeIf { it.isNotBlank() }
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return LatestVideo(
            videoId = videoId,
            thumbnailUrl = thumbUrl,
            publishedText = published,
            publishedEpochMs = 0L,
            viewCount = CountFormatter.parseCount(viewText),
            viewCountText = viewText
        )
    }

    private fun parseShortsLockup(svm: JSONObject): LatestVideo? {
        val videoId = svm.optJSONObject("onTap")
            ?.optJSONObject("innertubeCommand")
            ?.optJSONObject("reelWatchEndpoint")
            ?.optString("videoId")
            ?.takeIf { it.isNotBlank() }
            ?: shortsEntityIdRegex.find(svm.optString("entityId"))?.groupValues?.get(1)
            ?: return null
        val viewText = svm.optJSONObject("overlayMetadata")
            ?.optJSONObject("secondaryText")
            ?.optString("content")
            .orEmpty()
        val thumbUrl = svm.optJSONObject("thumbnail")
            ?.optJSONArray("sources")
            ?.let { arr -> if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url") else null }
            ?.takeIf { it.isNotBlank() }
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return LatestVideo(
            videoId = videoId,
            thumbnailUrl = thumbUrl,
            publishedText = "",
            publishedEpochMs = 0L,
            viewCount = CountFormatter.parseCount(viewText),
            viewCountText = viewText
        )
    }

    private fun parseReelItemRenderer(rir: JSONObject): LatestVideo? {
        val videoId = rir.optString("videoId").trim()
        if (videoId.isBlank()) return null
        val viewText = rir.optJSONObject("viewCountText")?.let { v ->
            v.optString("simpleText").ifBlank { extractRunsText(v) }
        }.orEmpty()
        val thumbUrl = rir.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
            ?.let { arr -> if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url") else null }
            ?.takeIf { it.isNotBlank() }
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return LatestVideo(
            videoId = videoId,
            thumbnailUrl = thumbUrl,
            publishedText = "",
            publishedEpochMs = 0L,
            viewCount = CountFormatter.parseCount(viewText),
            viewCountText = viewText
        )
    }

    private fun enrichWithWatchPage(video: LatestVideo, rssEntry: RssEntry?): LatestVideo {
        val html = httpGet("https://www.youtube.com/watch?v=${video.videoId}") ?: return video

        var views: Long? = video.viewCount ?: rssEntry?.views
        var likes: Long? = video.likeCount
        var likeText = video.likeCountText
        var comments: Long? = video.commentCount
        var commentText = video.commentCountText
        var commentsDisabled = commentsTurnedOffRegex.containsMatchIn(html)
        var epochMs = if (video.publishedEpochMs > 0L) video.publishedEpochMs else (rssEntry?.publishedEpochMs ?: 0L)

        (interactionCountRegex.find(html)?.groupValues?.get(1)?.toLongOrNull()
            ?: watchViewCountRegex.find(html)?.groupValues?.get(1)?.toLongOrNull())?.let { exactViews ->
            views = exactViews
        }

        if (epochMs <= 0L) {
            val isoDate = datePublishedMetaRegex.find(html)?.groupValues?.get(1)
                ?: publishDateRegex.find(html)?.groupValues?.get(1)
            epochMs = CountFormatter.parseIsoToEpoch(isoDate)
        }

        val initialDataJson = extractJsonObject(html, "var ytInitialData = ")
            ?: extractJsonObject(html, "window[\"ytInitialData\"] = ")

        if (initialDataJson != null) {
            try {
                val root = JSONObject(initialDataJson)
                extractLikeCountFromWatchData(root)?.let { (parsed, text) ->
                    likes = parsed
                    likeText = text
                }
                extractCommentCountFromWatchData(root)?.let { (parsed, text) ->
                    comments = parsed
                    commentText = text
                    commentsDisabled = false
                }
            } catch (_: Exception) { }
        }

        if (likes == null) {
            likeCountJsonRegex.find(html)?.groupValues?.get(1)?.toLongOrNull()?.let { exact ->
                likes = exact
                likeText = CountFormatter.formatCompact(exact)
            } ?: likeA11yRegex.find(html)?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull()?.let { exact ->
                likes = exact
                likeText = CountFormatter.formatCompact(exact)
            }
        }

        val relTime = if (epochMs > 0L) {
            CountFormatter.formatRelativeTime(epochMs)
        } else {
            video.publishedText
        }

        return video.copy(
            viewCount = views,
            viewCountText = views?.let { CountFormatter.formatCompact(it) } ?: video.viewCountText,
            likeCount = likes,
            likeCountText = likeText.ifBlank { likes?.let { CountFormatter.formatCompact(it) }.orEmpty() },
            commentCount = comments,
            commentCountText = commentText.ifBlank { comments?.let { CountFormatter.formatCompact(it) }.orEmpty() },
            commentsDisabled = commentsDisabled && comments == null,
            publishedEpochMs = epochMs,
            publishedText = relTime
        )
    }

    private fun extractLikeCountFromWatchData(root: JSONObject): Pair<Long?, String>? {
        var result: Pair<Long?, String>? = null
        fun walk(node: Any?) {
            if (node == null || result != null) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("likeButtonViewModel")?.let { outer ->
                        val bvm = outer.optJSONObject("likeButtonViewModel")
                            ?.optJSONObject("toggleButtonViewModel")
                            ?.optJSONObject("toggleButtonViewModel")
                            ?.optJSONObject("defaultButtonViewModel")
                            ?.optJSONObject("buttonViewModel")
                        val title = bvm?.optString("title").orEmpty().trim()
                        val a11y = bvm?.optString("accessibilityText").orEmpty()
                        val exact = likeA11yRegex.find(a11y)?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull()
                        if (exact != null) {
                            result = exact to CountFormatter.formatCompact(exact)
                            return
                        }
                        val parsed = CountFormatter.parseCount(title)
                        if (parsed != null) {
                            result = parsed to title
                            return
                        }
                    }

                    node.optJSONObject("factoidRenderer")?.let { factoid ->
                        val label = factoid.optJSONObject("label")?.optString("simpleText").orEmpty()
                        if (label.contains("like", ignoreCase = true)) {
                            val value = factoid.optJSONObject("value")?.optString("simpleText").orEmpty().trim()
                            val parsed = CountFormatter.parseCount(value)
                            if (parsed != null || value.isNotBlank()) {
                                result = parsed to value
                                return
                            }
                        }
                    }

                    val keys = node.keys()
                    while (keys.hasNext() && result == null) {
                        walk(node.opt(keys.next()))
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        if (result != null) return
                        walk(node.opt(i))
                    }
                }
            }
        }
        walk(root)
        return result
    }

    private fun extractCommentCountFromWatchData(root: JSONObject): Pair<Long?, String>? {
        var result: Pair<Long?, String>? = null
        fun walk(node: Any?) {
            if (node == null || result != null) return
            when (node) {
                is JSONObject -> {
                    if (node.optString("panelIdentifier") == "engagement-panel-comments-section") {
                        val header = node.optJSONObject("header")
                            ?.optJSONObject("engagementPanelTitleHeaderRenderer")
                        val countText = header?.optJSONObject("contextualInfo")
                            ?.let { it.optString("simpleText").ifBlank { extractRunsText(it) } }
                            .orEmpty()
                            .trim()
                        if (countText.isNotBlank()) {
                            result = CountFormatter.parseCount(countText) to countText
                            return
                        }
                    }

                    node.optJSONObject("commentsEntryPointHeaderRenderer")?.let { entry ->
                        val countText = entry.optJSONObject("commentCount")
                            ?.let { it.optString("simpleText").ifBlank { extractRunsText(it) } }
                            .orEmpty()
                            .trim()
                        if (countText.isNotBlank()) {
                            result = CountFormatter.parseCount(countText) to countText
                            return
                        }
                    }

                    val keys = node.keys()
                    while (keys.hasNext() && result == null) {
                        walk(node.opt(keys.next()))
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        if (result != null) return
                        walk(node.opt(i))
                    }
                }
            }
        }
        walk(root)
        return result
    }

    private fun extractRunsText(obj: JSONObject?): String {
        val runs = obj?.optJSONArray("runs") ?: return ""
        return buildString {
            for (i in 0 until runs.length()) {
                append(runs.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
    }

    private fun extractJsonObject(source: String, marker: String): String? {
        val markerIdx = source.indexOf(marker)
        if (markerIdx < 0) return null
        val start = source.indexOf('{', markerIdx + marker.length)
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escaped = false

        for (i in start until source.length) {
            val ch = source[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return source.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun String.unescapeHtml(): String = this
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}
