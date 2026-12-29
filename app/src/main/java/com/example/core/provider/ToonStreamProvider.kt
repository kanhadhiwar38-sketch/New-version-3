package com.example.core.provider

import com.example.core.models.AudioKind
import com.example.core.models.Episode
import com.example.core.models.HomeSection
import com.example.core.models.MediaDetail
import com.example.core.models.MediaItem
import com.example.core.models.MediaStatus
import com.example.core.models.ProviderType
import com.example.core.models.SourceContainer
import com.example.core.models.VideoSource
import com.example.core.repository.BaseProviderBridge
import com.example.core.zmode.ZKind
import com.example.core.zmode.ZmodeIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * Built-in provider backed by https://toonstream-seven.vercel.app/ and its
 * stream/catalog API (https://anifetch.code9x-rs.workers.dev).
 */
class ToonStreamProvider(
    private val client: OkHttpClient,
) : BaseProviderBridge {

    override val sourceId: String = SOURCE_ID
    override val displayName: String = DISPLAY_NAME

    override suspend fun getHome(category: String): List<HomeSection>? = withContext(Dispatchers.IO) {
        val raw = getJson("$API_BASE/api/home") ?: return@withContext null
        parseHomeSections(raw)
    }

    override suspend fun popular(
        category: String,
        dateRange: Int,
        page: Int,
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val sections = getHome(category).orEmpty()
        sections.flatMap { it.items }.distinctBy { it.url }
    }

    override suspend fun search(
        query: String,
        page: Int,
        category: String,
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || page > 1) return@withContext emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")

        coroutineScope {
            val ts = async { getJson("$API_BASE/api/toonstream/search?q=$encoded") }
            val aslt = async { getJson("$API_BASE/api/animesalt/search?q=$encoded") }
            val out = LinkedHashMap<String, MediaItem>()
            for (json in listOfNotNull(ts.await(), aslt.await())) {
                for (item in parseSearchResults(json)) {
                    out.putIfAbsent(item.url, item)
                }
            }
            out.values.toList()
        }
    }

    override suspend fun getDetail(url: String, category: String): MediaDetail =
        withContext(Dispatchers.IO) {
            val directRef = parseSiteUrl(url)
            if (directRef != null) {
                val epLabel = if (directRef.isMovie) {
                    "Movie"
                } else {
                    "Season ${directRef.season} · Episode ${directRef.episode}"
                }
                return@withContext MediaDetail(
                    id = url,
                    title = directRef.displayTitle,
                    url = url,
                    type = ProviderType.ANIME,
                    sourceId = SOURCE_ID,
                    episodes = listOf(
                        Episode(
                            id = url,
                            title = epLabel,
                            number = directRef.episode.toDouble(),
                            season = if (directRef.isMovie) null else directRef.season,
                            url = url,
                        ),
                    ),
                )
            }

            val endpoint = apiPrefixForUrl(url)
            val encoded = URLEncoder.encode(url, "UTF-8")
            val json = getJson("$API_BASE$endpoint/episodes?url=$encoded")
            if (json != null) {
                return@withContext parseDetail(url, json)
            }
            MediaDetail(
                id = url,
                title = url.substringAfterLast('/').ifBlank { DISPLAY_NAME },
                url = url,
                type = ProviderType.ANIME,
                sourceId = SOURCE_ID,
                episodes = listOf(Episode(id = url, title = "Play", number = 1.0, url = url)),
            )
        }

    override suspend fun getEpisodes(url: String, category: String): List<Episode> =
        getDetail(url, category).episodes

    override suspend fun getVideoSources(
        episodeUrl: String,
        fast: Boolean,
    ): List<VideoSource> = withContext(Dispatchers.IO) {
        val trimmed = episodeUrl.trim()
        if (trimmed.isBlank()) return@withContext emptyList()

        val out = LinkedHashMap<String, VideoSource>()
        fun addSource(src: VideoSource) {
            if (src.url.isNotBlank()) {
                out.putIfAbsent(src.url, src)
            }
        }

        // 1) If this is a toonstream.us / animesalt.cx episode or movie URL, query API streams directly.
        if (trimmed.contains("toonstream.us", ignoreCase = true) ||
            trimmed.contains("animesalt.", ignoreCase = true)
        ) {
            val endpoint = apiPrefixForUrl(trimmed)
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val json = getJson("$API_BASE$endpoint/streams?url=$encoded")
            if (json != null) {
                parseStreamList(json).forEach(::addSource)
            }
        }

        // 2) If this is a toonstream-seven.vercel.app embed URL (/movie/{id} or /tv/{id}/{s}/{e}),
        //    keep it as a direct WebView-extractable VideoSource (IframeMediaExtractor handles its SPA!).
        if (isToonStreamSiteUrl(trimmed)) {
            val ref = parseSiteUrl(trimmed)
            if (ref != null) {
                addSource(
                    VideoSource(
                        url = trimmed,
                        label = "ToonStream Player (${ref.rawId})",
                        container = SourceContainer.UNKNOWN,
                        headers = SITE_HEADERS,
                        kind = AudioKind.SUB,
                    ),
                )
            }
        }

        out.values.toList()
    }

    /**
     * Resolves playback [VideoSource]s for any Zangetsu [MediaItem] + [Episode] using:
     * 1) Title search on ToonStream/AnimeSalt -> episode match -> API stream embed links, AND
     * 2) Direct `https://toonstream-seven.vercel.app/movie/{id}` or `/tv/{id}/{season}/{ep}`
     *    URLs built from AniList / MAL / TMDB / IMDb IDs as reliable SPA embed candidates.
     */
    suspend fun resolvePlaybackSources(
        item: MediaItem,
        episode: Episode,
        category: String = "sub",
    ): List<VideoSource> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, VideoSource>()
        fun addSource(src: VideoSource) {
            if (src.url.isNotBlank()) out.putIfAbsent(src.url, src)
        }

        // Step A: If episode/item already points to a ToonStream/AnimeSalt/site URL, resolve it directly.
        if (isToonStreamOrMirrorUrl(episode.url)) {
            getVideoSources(episode.url).forEach(::addSource)
        } else if (isToonStreamOrMirrorUrl(item.url)) {
            getVideoSources(item.url).forEach(::addSource)
        }

        // Step B: Search by title via ToonStream + AnimeSalt and resolve matching episode/movie streams.
        val queries = buildList {
            if (item.title.isNotBlank()) add(item.title.trim())
            val eng = item.englishTitle?.trim()
            if (!eng.isNullOrBlank() && !eng.equals(item.title.trim(), ignoreCase = true)) {
                add(eng)
            }
        }
        val epNum = (episode.number ?: 1.0).toInt().coerceAtLeast(1)
        val seasonNum = (episode.season ?: 1).coerceAtLeast(1)

        if (queries.isNotEmpty()) {
            coroutineScope {
                val tsDeferred = async {
                    val found = ArrayList<VideoSource>()
                    for (q in queries) {
                        val hits = search(q, category = category)
                        val bestHits = pickBestHitsPerSource(hits, queries)
                        if (bestHits.isEmpty()) continue

                        val resolvedLists = bestHits.map { hit ->
                            async {
                                val candidateUrls = resolveTargetEpisodeUrls(hit.url, seasonNum, epNum)
                                for (targetUrl in candidateUrls) {
                                    val streams = getVideoSources(targetUrl)
                                    if (streams.isNotEmpty()) return@async streams
                                }
                                emptyList()
                            }
                        }.awaitAll()
                        resolvedLists.forEach { found.addAll(it) }
                        if (found.isNotEmpty()) break
                    }
                    found
                }
                val aniKotoDeferred = async {
                    val isMovie = item.type == ProviderType.MOVIE ||
                        item.url.contains("/movies/", ignoreCase = true) ||
                        item.url.startsWith("zm://movie", ignoreCase = true)
                    NewVersion11Api.resolveAniKotoSources(
                        client = client,
                        queries = queries,
                        seasonNum = seasonNum,
                        episodeNum = epNum,
                        isMovie = isMovie,
                    )
                }
                val tsSources = tsDeferred.await()
                val aniKotoSources = aniKotoDeferred.await()
                tsSources.forEach(::addSource)
                aniKotoSources.forEach(::addSource)
            }
        }

        // Step C: Direct https://new-version-11.vercel.app/{movie|tv}/... embed links from IDs.
        for (siteUrl in buildDirectEmbedUrls(item, episode)) {
            addSource(
                VideoSource(
                    url = siteUrl,
                    label = "NewVersion11 Embed",
                    container = SourceContainer.UNKNOWN,
                    headers = SITE_HEADERS,
                    kind = AudioKind.SUB,
                ),
            )
        }

        out.values.toList()
    }

    private suspend fun resolveTargetEpisodeUrls(
        showOrEpUrl: String,
        season: Int,
        epNum: Int,
    ): List<String> {
        val candidates = ArrayList<String>()
        if (showOrEpUrl.contains("/episode/", ignoreCase = true) ||
            showOrEpUrl.contains("/movies/", ignoreCase = true)
        ) {
            candidates.add(showOrEpUrl)
        } else {
            // Try loading real episode list first, and also construct canonical /episode/<slug>-SxE/.
            val detail = getDetail(showOrEpUrl)
            val matched = detail.episodes.firstOrNull { ep ->
                val n = ep.number?.toInt()
                val s = ep.season ?: 1
                n == epNum && s == season
            } ?: detail.episodes.firstOrNull { ep ->
                ep.number?.toInt() == epNum
            } ?: detail.episodes.getOrNull(epNum - 1)
            if (matched != null) {
                candidates.add(matched.url)
            }
            val clean = showOrEpUrl.trimEnd('/')
            val seriesPrefix = Regex("^(https?://[^/]+)/series/([^/]+)$", RegexOption.IGNORE_CASE)
                .matchEntire(clean)
            if (seriesPrefix != null) {
                val (host, slug) = seriesPrefix.destructured
                candidates.add("$host/episode/$slug-${season}x$epNum/")
            }
        }
        return candidates.distinct()
    }

    private fun getJson(url: String): JSONObject? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_UA)
            .header("Referer", "$SITE_URL/")
            .header("Origin", SITE_URL)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string()?.trim().orEmpty()
            if (body.isEmpty()) return@use null
            JSONObject(body)
        }
    }.getOrNull()

    internal data class SiteEmbedRef(
        val isMovie: Boolean,
        val rawId: String,
        val season: Int,
        val episode: Int,
    ) {
        val displayTitle: String
            get() = if (isMovie) "ToonStream ($rawId)" else "ToonStream $rawId · S${season}E$episode"
    }

    companion object {
        const val SOURCE_ID: String = "toonstream"
        const val DISPLAY_NAME: String = "ToonStream"
        const val SITE_URL: String = "https://new-version-11.vercel.app"
        const val ALT_SITE_URL: String = "https://toonstream-seven.vercel.app"
        const val API_BASE: String = "https://anifetch.code9x-rs.workers.dev"

        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        val SITE_HEADERS: Map<String, String> = mapOf(
            "Referer" to "$SITE_URL/",
            "Origin" to SITE_URL,
            "User-Agent" to DEFAULT_UA,
        )

        fun isToonStreamSiteUrl(url: String): Boolean =
            url.contains("new-version-11.vercel.app", ignoreCase = true) ||
                url.contains("toonstream-seven.vercel.app", ignoreCase = true)

        fun isToonStreamOrMirrorUrl(url: String): Boolean =
            isToonStreamSiteUrl(url) ||
                url.contains("toonstream.us", ignoreCase = true) ||
                url.contains("animesalt.", ignoreCase = true) ||
                url.contains("anikoto.", ignoreCase = true)

        internal fun parseSiteUrl(url: String): SiteEmbedRef? {
            val clean = url.trim().substringBefore('?').substringBefore('#').trimEnd('/')
            val movieMatch = Regex(
                "^https?://(?:new-version-11|toonstream-seven)\\.vercel\\.app/movie/([^/]+)$",
                RegexOption.IGNORE_CASE,
            ).matchEntire(clean)
            if (movieMatch != null) {
                return SiteEmbedRef(
                    isMovie = true,
                    rawId = movieMatch.groupValues[1],
                    season = 1,
                    episode = 1,
                )
            }
            val tvMatch = Regex(
                "^https?://(?:new-version-11|toonstream-seven)\\.vercel\\.app/tv/([^/]+)/(\\d+)/(\\d+)$",
                RegexOption.IGNORE_CASE,
            ).matchEntire(clean)
            if (tvMatch != null) {
                return SiteEmbedRef(
                    isMovie = false,
                    rawId = tvMatch.groupValues[1],
                    season = tvMatch.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1,
                    episode = tvMatch.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1,
                )
            }
            return null
        }

        /**
         * Builds https://toonstream-seven.vercel.app/{movie|tv}/... embed URLs
         * matching ToonStream's documented specification from AniList, MAL, TMDB, IMDb, or ZMode IDs.
         */
        fun buildDirectEmbedUrls(item: MediaItem, episode: Episode): List<String> {
            val showRef = ZmodeIds.parseShow(item.url)
            val epRef = ZmodeIds.parseEpisode(episode.url)
            val kind = epRef?.show?.kind ?: showRef?.kind

            val rawCanonicalId = epRef?.show?.id ?: showRef?.id
            val isMovie = when {
                kind == ZKind.MOVIE -> true
                kind == ZKind.TV || kind == ZKind.ANIME -> false
                item.url.contains("/movies/", ignoreCase = true) -> true
                else -> false
            }

            val idTokens = LinkedHashSet<String>()
            if (!rawCanonicalId.isNullOrBlank()) {
                when {
                    rawCanonicalId.startsWith("al:", ignoreCase = true) ->
                        idTokens.add("al-${rawCanonicalId.substring(3)}")
                    rawCanonicalId.startsWith("mal:", ignoreCase = true) ->
                        idTokens.add("mal-${rawCanonicalId.substring(4)}")
                    rawCanonicalId.startsWith("tmdb:", ignoreCase = true) ->
                        idTokens.add(rawCanonicalId.substring(5))
                    else -> idTokens.add(rawCanonicalId)
                }
            }
            item.anilistId?.let { idTokens.add("al-$it") }
            item.malId?.let { idTokens.add("mal-$it") }
            item.tmdbId?.let { idTokens.add("$it") }
            item.imdbId?.takeIf { it.isNotBlank() }?.let { idTokens.add(it) }

            val season = (episode.season ?: 1).coerceAtLeast(1)
            val epNumber = (epRef?.episode ?: episode.number?.toInt() ?: 1).coerceAtLeast(1)

            return idTokens.map { token ->
                if (isMovie) {
                    "$SITE_URL/movie/$token"
                } else {
                    "$SITE_URL/tv/$token/$season/$epNumber"
                }
            }
        }

        internal fun pickBestSearchHit(
            hits: List<MediaItem>,
            queries: List<String>,
            minScore: Int = 55,
        ): MediaItem? {
            var bestItem: MediaItem? = null
            var bestScore = minScore - 1
            for (hit in hits) {
                val score = NewVersion11Api.scoreMatch(hit.title, queries)
                if (score > bestScore) {
                    bestScore = score
                    bestItem = hit
                }
            }
            return bestItem
        }

        internal fun pickBestHitsPerSource(
            hits: List<MediaItem>,
            queries: List<String>,
            minScore: Int = 55,
        ): List<MediaItem> {
            val bestByHost = LinkedHashMap<String, Pair<Int, MediaItem>>()
            for (hit in hits) {
                val score = NewVersion11Api.scoreMatch(hit.title, queries)
                if (score < minScore) continue
                val hostKey = when {
                    hit.url.contains("animesalt.", ignoreCase = true) -> "animesalt"
                    hit.url.contains("toonstream.", ignoreCase = true) -> "toonstream"
                    else -> runCatching { java.net.URI(hit.url).host.orEmpty() }.getOrDefault("other")
                }
                val existing = bestByHost[hostKey]
                if (existing == null || score > existing.first) {
                    bestByHost[hostKey] = score to hit
                }
            }
            return bestByHost.values.sortedByDescending { it.first }.map { it.second }
        }

        private fun apiPrefixForUrl(url: String): String =
            if (url.contains("animesalt.", ignoreCase = true)) "/api/animesalt" else "/api/toonstream"

        internal fun parseHomeSections(json: JSONObject): List<HomeSection> {
            val sections = json.optJSONArray("sections") ?: return emptyList()
            val out = ArrayList<HomeSection>(sections.length())
            for (i in 0 until sections.length()) {
                val sec = sections.optJSONObject(i) ?: continue
                val itemsArr = sec.optJSONArray("items") ?: continue
                val items = ArrayList<MediaItem>(itemsArr.length())
                for (j in 0 until itemsArr.length()) {
                    parseItem(itemsArr.optJSONObject(j))?.let { items.add(it) }
                }
                if (items.isNotEmpty()) {
                    out.add(
                        HomeSection(
                            title = sec.optString("title").ifBlank { "ToonStream" },
                            items = items,
                        ),
                    )
                }
            }
            return out
        }

        internal fun parseSearchResults(json: JSONObject): List<MediaItem> {
            val results = json.optJSONArray("results") ?: return emptyList()
            val out = ArrayList<MediaItem>(results.length())
            for (i in 0 until results.length()) {
                parseItem(results.optJSONObject(i))?.let { out.add(it) }
            }
            return out
        }

        private fun parseItem(obj: JSONObject?): MediaItem? {
            if (obj == null) return null
            val title = obj.optString("title").trim()
            val link = obj.optString("link").trim()
            if (title.isEmpty() || link.isEmpty()) return null
            val image = obj.optString("image").takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val ratingDouble = obj.optString("rating").toDoubleOrNull()
            val score = ratingDouble?.let { (it * 10).toInt().coerceIn(0, 100) }
            return MediaItem(
                id = link,
                title = title,
                cover = image,
                url = link,
                type = ProviderType.ANIME,
                sourceId = SOURCE_ID,
                score = score,
            )
        }

        internal fun parseDetail(url: String, json: JSONObject): MediaDetail {
            val meta = json.optJSONObject("metadata")
            val title = meta?.optString("title")?.trim().takeIf { !it.isNullOrBlank() }
                ?: url.substringAfterLast('/').ifBlank { DISPLAY_NAME }
            val cover = meta?.optString("poster")?.takeIf { it.isNotBlank() }
            val banner = meta?.optString("backdrop")?.takeIf { it.isNotBlank() }
            val synopsis = meta?.optString("synopsis")?.takeIf { it.isNotBlank() }
            val genres = jsonArrayToStrings(meta?.optJSONArray("genres"))

            val episodes = ArrayList<Episode>()
            val seenEpUrls = HashSet<String>()
            val seasonsArr = json.optJSONArray("seasons")
            if (seasonsArr != null && seasonsArr.length() > 0) {
                for (i in 0 until seasonsArr.length()) {
                    val sObj = seasonsArr.optJSONObject(i) ?: continue
                    val sNum = sObj.optString("seasonNum").toIntOrNull() ?: (i + 1)
                    if (sNum == 0) continue // Skip specials when main seasons exist unless empty
                    val sEps = sObj.optJSONArray("episodes") ?: continue
                    collectEpisodes(sEps, defaultSeason = sNum, seenUrls = seenEpUrls, out = episodes)
                }
            }
            if (episodes.isEmpty()) {
                val topEps = json.optJSONArray("episodes")
                if (topEps != null) {
                    collectEpisodes(topEps, defaultSeason = 1, seenUrls = seenEpUrls, out = episodes)
                }
            }
            if (episodes.isEmpty()) {
                episodes.add(Episode(id = url, title = title, number = 1.0, url = url))
            }

            return MediaDetail(
                id = url,
                title = title,
                cover = cover,
                banner = banner,
                url = url,
                type = ProviderType.ANIME,
                sourceId = SOURCE_ID,
                description = synopsis,
                genres = genres,
                status = MediaStatus.UNKNOWN,
                episodes = episodes,
            )
        }

        private fun collectEpisodes(
            arr: JSONArray,
            defaultSeason: Int,
            seenUrls: HashSet<String>,
            out: MutableList<Episode>,
        ) {
            for (j in 0 until arr.length()) {
                val ep = arr.optJSONObject(j) ?: continue
                val link = ep.optString("link").trim()
                if (link.isEmpty() || !seenUrls.add(link)) continue
                val epNumRaw = ep.optString("epNum").trim()
                val sxE = Regex("^(\\d+)x(\\d+(?:\\.\\d+)?)$", RegexOption.IGNORE_CASE)
                    .matchEntire(epNumRaw)
                val season = sxE?.groupValues?.get(1)?.toIntOrNull() ?: defaultSeason
                val number = sxE?.groupValues?.get(2)?.toDoubleOrNull()
                    ?: epNumRaw.toDoubleOrNull()
                    ?: (out.size + 1).toDouble()
                val title = ep.optString("title").trim().ifBlank { "Episode ${number.toInt()}" }
                val thumb = ep.optString("image").takeIf { it.isNotBlank() && !it.startsWith("data:") }
                out.add(
                    Episode(
                        id = link,
                        title = title,
                        number = number,
                        season = season,
                        url = link,
                        thumbnail = thumb,
                    ),
                )
            }
        }

        internal fun parseStreamList(json: JSONObject): List<VideoSource> {
            val streams = json.optJSONArray("streams") ?: return emptyList()
            val out = ArrayList<VideoSource>(streams.length())
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                val link = s.optString("link").trim()
                if (link.isEmpty()) continue
                val server = s.optString("server").trim().ifBlank { "Server ${i + 1}" }
                val lang = s.optString("language").trim()
                val label = if (lang.isNotEmpty() && !lang.equals("Default", ignoreCase = true)) {
                    "$server ($lang)"
                } else {
                    server
                }
                val kind = when {
                    lang.contains("dub", ignoreCase = true) ||
                        lang.contains("hindi", ignoreCase = true) ||
                        lang.contains("tamil", ignoreCase = true) ||
                        lang.contains("telugu", ignoreCase = true) ||
                        lang.contains("english", ignoreCase = true) -> AudioKind.DUB
                    lang.contains("sub", ignoreCase = true) -> AudioKind.SUB
                    else -> AudioKind.UNKNOWN
                }
                val container = when {
                    link.contains(".m3u8", ignoreCase = true) -> SourceContainer.HLS
                    link.contains(".mp4", ignoreCase = true) -> SourceContainer.MP4
                    else -> SourceContainer.UNKNOWN
                }
                out.add(
                    VideoSource(
                        url = link,
                        label = label,
                        container = container,
                        headers = SITE_HEADERS,
                        kind = kind,
                    ),
                )
            }
            return out
        }

        private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val v = arr.optString(i).trim()
                if (v.isNotEmpty()) out.add(v)
            }
            return out
        }
    }
}
