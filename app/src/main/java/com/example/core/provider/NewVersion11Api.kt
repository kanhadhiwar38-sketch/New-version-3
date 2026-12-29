package com.example.core.provider

import com.example.core.models.AudioKind
import com.example.core.models.SourceContainer
import com.example.core.models.VideoSource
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

/**
 * Resolves AniKoto sub/dub mirror streams from the shared New-Version-11 / ToonStream API worker.
 */
internal object NewVersion11Api {

    private const val API_BASE = ToonStreamProvider.API_BASE
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    suspend fun resolveAniKotoSources(
        client: OkHttpClient,
        queries: List<String>,
        seasonNum: Int,
        episodeNum: Int,
        isMovie: Boolean,
    ): List<VideoSource> = withContext(Dispatchers.IO) {
        if (queries.isEmpty()) return@withContext emptyList()

        val searchQueries = buildList {
            for (q in queries.take(2)) {
                if (seasonNum > 1 && !isMovie) {
                    add("$q Season $seasonNum")
                    add("$q S$seasonNum")
                }
                add(q)
            }
        }

        var chosenSlug: String? = null
        for (q in searchQueries) {
            val encoded = URLEncoder.encode(q.trim(), "UTF-8")
            val json = getJson(client, "$API_BASE/api/anikoto/search?q=$encoded") ?: continue
            val results = json.optJSONArray("results") ?: continue
            if (results.length() == 0) continue

            var bestScore = -1
            for (i in 0 until results.length()) {
                val obj = results.optJSONObject(i) ?: continue
                val slug = obj.optString("slug").ifBlank { obj.optString("id") }.trim()
                val title = obj.optString("title").trim()
                val titleJp = obj.optString("title_jp").trim()
                val type = obj.optString("type").trim()
                if (slug.isEmpty() || title.isEmpty()) continue

                var score = scoreMatch(title, queries)
                if (titleJp.isNotEmpty()) score = maxOf(score, scoreMatch(titleJp, queries))
                if (isMovie && type.equals("movie", ignoreCase = true) && score >= 40) score += 25
                if (score > bestScore) {
                    bestScore = score
                    chosenSlug = slug
                }
            }
            if (bestScore >= 60 && chosenSlug != null) break
        }

        val slug = chosenSlug ?: return@withContext emptyList()
        val epResp = getJson(
            client,
            "$API_BASE/api/anikoto/episodes?id=${URLEncoder.encode(slug, "UTF-8")}",
        ) ?: return@withContext emptyList()

        val epArr = epResp.optJSONArray("episodes") ?: return@withContext emptyList()
        var dataIds: String? = null
        val targetEp = if (isMovie) 1 else episodeNum.coerceAtLeast(1)
        for (i in 0 until epArr.length()) {
            val epObj = epArr.optJSONObject(i) ?: continue
            val num = epObj.optInt("episode_number", epObj.optInt("epNum", i + 1))
            if (num == targetEp || (i == targetEp - 1 && dataIds == null)) {
                dataIds = epObj.optString("data_ids").trim().takeIf { it.isNotEmpty() }
                if (num == targetEp && dataIds != null) break
            }
        }
        if (dataIds.isNullOrBlank()) return@withContext emptyList()

        val srvResp = getJson(
            client,
            "$API_BASE/api/anikoto/servers?servers=${URLEncoder.encode(dataIds, "UTF-8")}",
        ) ?: return@withContext emptyList()

        val serversObj = srvResp.optJSONObject("servers") ?: return@withContext emptyList()
        val serverRefs = ArrayList<Triple<String, String, AudioKind>>()
        collectServerRefs(serversObj.optJSONArray("sub"), AudioKind.SUB, serverRefs)
        collectServerRefs(serversObj.optJSONArray("dub"), AudioKind.DUB, serverRefs)

        if (serverRefs.isEmpty()) return@withContext emptyList()

        coroutineScope {
            serverRefs.take(10).map { (name, linkId, kind) ->
                async {
                    val streamJson = getJson(
                        client,
                        "$API_BASE/api/anikoto/streams?link_id=${URLEncoder.encode(linkId, "UTF-8")}",
                    ) ?: return@async null
                    val link = streamJson.optString("stream_url").trim().ifBlank {
                        streamJson.optJSONArray("streams")
                            ?.optJSONObject(0)
                            ?.optString("link")
                            ?.trim()
                            .orEmpty()
                    }
                    if (link.isEmpty()) return@async null
                    val kindTag = if (kind == AudioKind.DUB) "Dub" else "Sub"
                    val container = when {
                        link.contains(".m3u8", ignoreCase = true) -> SourceContainer.HLS
                        link.contains(".mp4", ignoreCase = true) -> SourceContainer.MP4
                        else -> SourceContainer.UNKNOWN
                    }
                    VideoSource(
                        url = link,
                        label = "$name ($kindTag · AniKoto)",
                        container = container,
                        headers = ToonStreamProvider.SITE_HEADERS,
                        kind = kind,
                    )
                }
            }.awaitAll().filterNotNull()
        }
    }

    private fun collectServerRefs(
        arr: JSONArray?,
        kind: AudioKind,
        out: MutableList<Triple<String, String, AudioKind>>,
    ) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim().ifBlank { "Server ${i + 1}" }
            val linkId = obj.optString("link_id").trim()
            if (linkId.isNotEmpty()) {
                out.add(Triple(name, linkId, kind))
            }
        }
    }

    internal fun scoreMatch(candidateTitle: String, targets: List<String>): Int {
        val cleanCand = normalizeTitle(candidateTitle)
        if (cleanCand.isEmpty()) return 0
        val candTokens = cleanCand.split(' ').filter { it.length >= 2 }.toSet()
        var best = 0
        for (t in targets) {
            val cleanT = normalizeTitle(t)
            if (cleanT.isEmpty()) continue
            if (cleanCand == cleanT) return 100
            if (cleanCand.startsWith(cleanT) || cleanT.startsWith(cleanCand)) {
                best = maxOf(best, 85)
                continue
            }
            if (cleanCand.contains(cleanT) || cleanT.contains(cleanCand)) {
                best = maxOf(best, 72)
                continue
            }
            val targetTokens = cleanT.split(' ').filter { it.length >= 2 }.toSet()
            if (candTokens.isNotEmpty() && targetTokens.isNotEmpty()) {
                val overlap = candTokens.intersect(targetTokens).size
                val union = candTokens.union(targetTokens).size
                val minSize = minOf(candTokens.size, targetTokens.size)
                val jaccard = overlap.toDouble() / union.toDouble()
                val coverage = overlap.toDouble() / minSize.toDouble()
                if (coverage >= 0.75 && jaccard >= 0.5) {
                    best = maxOf(best, (55 + (jaccard * 30)).toInt())
                }
            }
        }
        return best
    }

    internal fun normalizeTitle(s: String): String =
        s.lowercase()
            .replace(Regex("\\[[^\\]]*]"), " ")
            .replace(Regex("\\([^)]*(dub|sub|hindi|tamil|telugu|eng|jap|tv|movie)[^)]*\\)"), " ")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun getJson(client: OkHttpClient, url: String): JSONObject? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "${ToonStreamProvider.SITE_URL}/")
            .header("Origin", ToonStreamProvider.SITE_URL)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string()?.trim().orEmpty()
            if (body.isEmpty()) return@use null
            JSONObject(body)
        }
    }.getOrNull()
}
