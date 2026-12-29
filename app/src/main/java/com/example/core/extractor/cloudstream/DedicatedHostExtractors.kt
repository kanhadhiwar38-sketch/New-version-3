package com.example.core.extractor.cloudstream

import android.util.Base64
import com.example.core.extractor.MediaUrlClassifier
import com.example.core.models.SourceContainer
import com.example.core.models.Subtitle
import com.example.core.models.VideoSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native HTTP/crypto extractor for MegaPlay / VidTube style players
 * (`megaplay.buzz`, `vidtube.site`, etc.). Avoids slow WebView contention
 * and falls back to [AuthorizedWebViewExtractor] if the page format changes.
 */
class MegaPlayExtractor(
    private val client: OkHttpClient,
    private val webViewExtractor: AuthorizedWebViewExtractor,
    private val hlsExtractor: HLSExtractor,
) : BaseExtractor {
    override val name: String = "MegaPlay"
    override val priority: Int = 85

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        return host.contains("megaplay.buzz") ||
            host.contains("vidtube.site") ||
            Regex("/stream/s-\\d+/").containsMatchIn(path)
    }

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult {
        val native = runCatching { extractNative(context) }.getOrNull()
        if (native != null && native.success && native.sources.isNotEmpty()) {
            return native
        }
        return webViewExtractor.extract(context)
    }

    private suspend fun extractNative(context: ExtractorRequestContext): CloudExtractorResult? =
        withContext(Dispatchers.IO) {
            val uri = URI(context.url)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "https"
            val host = uri.host ?: return@withContext null
            val origin = "$scheme://$host"
            val referer = context.referer?.takeIf { it.isNotBlank() } ?: "$origin/"
            val ua = context.headers["User-Agent"] ?: NATIVE_UA

            val pageReq = Request.Builder()
                .url(context.url)
                .header("User-Agent", ua)
                .header("Referer", referer)
                .build()
            val html = client.newCall(pageReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string().orEmpty()
            }
            if (html.isBlank()) return@withContext null

            val dataId = extractDataId(html, uri) ?: return@withContext null
            val queryParams = parseQueryParams(uri.rawQuery.orEmpty())
            val sourceServerParam = queryParams["s"]?.takeIf { it.isNotBlank() }
            val apiUrl = buildString {
                append(origin)
                append("/stream/getSourcesNew?id=")
                append(URLEncoder.encode(dataId, "UTF-8"))
                if (sourceServerParam != null) {
                    append("&s=")
                    append(URLEncoder.encode(sourceServerParam, "UTF-8"))
                }
            }

            val jsonReq = Request.Builder()
                .url(apiUrl)
                .header("User-Agent", ua)
                .header("Referer", context.url)
                .header("X-Requested-With", "XMLHttpRequest")
                .build()
            val body = client.newCall(jsonReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string().orEmpty()
            }
            if (body.isBlank()) return@withContext null

            val json = JSONObject(body)
            val enc = json.optString("enc").trim()
            if (enc.isEmpty()) return@withContext null
            val decryptedJson = JSONObject(decryptSourcesEnc(enc))
            val rawStreamUrl = decryptedJson.optString("file").trim()
            if (rawStreamUrl.isEmpty() || URLValidator.validate(rawStreamUrl) !is URLValidator.ValidationResult.Valid) {
                return@withContext null
            }

            val audioType = when {
                context.url.contains("/dub", ignoreCase = true) -> "dub"
                context.url.contains("/sub", ignoreCase = true) || context.url.contains("/hsub", ignoreCase = true) -> "sub"
                else -> null
            }
            val signedUrl = signStreamUrl(rawStreamUrl, audioType = audioType)
            val subtitles = parseTracks(json.optJSONArray("tracks"))
            val streamHeaders = MediaUrlClassifier.buildPreservedHeaders(
                streamUrl = signedUrl,
                requestHeaders = emptyMap(),
                activeFrameUrl = "$origin/",
                userAgent = ua,
                initialHeaders = emptyMap(),
            )
            val hlsRes = hlsExtractor.extract(
                ExtractorRequestContext(
                    url = signedUrl,
                    referer = "$origin/",
                    headers = streamHeaders,
                    allowedHosts = context.allowedHosts,
                ),
            )
            if (!hlsRes.success || hlsRes.sources.isEmpty()) return@withContext null

            val mergedSubs = SubtitleManager.normalize(subtitles + hlsRes.subtitles)
            hlsRes.copy(
                sources = hlsRes.sources.map { it.copy(subtitles = mergedSubs) },
                subtitles = mergedSubs,
                fallbackEmbedUrl = context.url,
            )
        }

    companion object {
        private const val SOURCE_ENC_KEY = "i?LMTAx0Q6,:}50U"
        private const val SOURCE_ENC_IV = "W0;27ToaUpl_P%'c"
        private const val CDN_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
        private const val CDN_TOKEN_TTL_SEC = 90L

        internal fun decryptSourcesEnc(encoded: String): String {
            val cipherBytes = base64UrlDecode(encoded)
            val keyBytes = ByteArray(32)
            val rawKey = SOURCE_ENC_KEY.toByteArray(StandardCharsets.UTF_8)
            System.arraycopy(rawKey, 0, keyBytes, 0, minOf(rawKey.size, 32))
            val ivBytes = SOURCE_ENC_IV.toByteArray(StandardCharsets.UTF_8)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                IvParameterSpec(ivBytes),
            )
            return String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        }

        internal fun signStreamUrl(
            rawUrl: String,
            audioType: String? = null,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        ): String {
            val pathMatch = Regex("/([a-f0-9]{32})/([a-f0-9]{32})/", RegexOption.IGNORE_CASE).find(rawUrl)
            var out = rawUrl
            if (pathMatch != null && !rawUrl.contains("token=", ignoreCase = true)) {
                val pathKey = "${pathMatch.groupValues[1].lowercase(Locale.ROOT)}/${pathMatch.groupValues[2].lowercase(Locale.ROOT)}"
                val exp = nowEpochSec + CDN_TOKEN_TTL_SEC
                val payloadBytes = "$exp|$pathKey".toByteArray(StandardCharsets.UTF_8)
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(CDN_TOKEN_SECRET.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
                val sigBytes = mac.doFinal(payloadBytes)
                val token = "${base64UrlEncode(payloadBytes)}.${base64UrlEncode(sigBytes)}"
                val sep = if ('?' in out) '&' else '?'
                out = "$out${sep}token=$token"
            }
            if ((audioType == "sub" || audioType == "dub") &&
                out.contains("/master.m3u8", ignoreCase = true) &&
                !Regex("[?&]t=").containsMatchIn(out)
            ) {
                val sep = if ('?' in out) '&' else '?'
                out = "$out${sep}t=$audioType"
            }
            return out
        }

        private fun extractDataId(html: String, uri: URI): String? {
            val attrMatch = Regex("""data-(?:realid|id)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)
                ?.groupValues?.get(1)?.trim()
            if (!attrMatch.isNullOrEmpty()) return attrMatch
            val pathMatch = Regex("""/stream/s-\d+/([^/?#]+)""", RegexOption.IGNORE_CASE)
                .find(uri.path.orEmpty())
            return pathMatch?.groupValues?.get(1)?.trim()
        }

        private fun parseTracks(arr: JSONArray?): List<Subtitle> {
            if (arr == null) return emptyList()
            val out = ArrayList<Subtitle>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val kind = obj.optString("kind").trim().lowercase(Locale.ROOT)
                if (kind == "thumbnails") continue
                val file = obj.optString("file").trim()
                if (file.isEmpty() || !SubtitleManager.isSubtitleUrl(file)) continue
                val label = obj.optString("label").trim().ifBlank { "Subtitles ${i + 1}" }
                val lang = label.take(2).lowercase(Locale.ROOT).ifBlank { "en" }
                out.add(
                    Subtitle(
                        url = file,
                        lang = lang,
                        label = label,
                        format = SubtitleManager.inferFormat(file),
                        isDefault = obj.optBoolean("default", false),
                    ),
                )
            }
            return SubtitleManager.normalize(out)
        }

        private fun base64UrlDecode(raw: String): ByteArray {
            val normalized = raw.trim().replace('-', '+').replace('_', '/')
            val pad = (4 - normalized.length % 4) % 4
            val padded = normalized + "=".repeat(pad)
            return Base64.decode(padded, Base64.DEFAULT)
        }

        private fun base64UrlEncode(bytes: ByteArray): String =
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}

/**
 * Native HTTP extractor for `blakiteapi.xyz` (`MultiQ` on ToonStream), exposing all
 * multi-quality MP4 / HLS streams hosted on Rumble CDN directly.
 */
class BlakiteExtractor(
    private val client: OkHttpClient,
) : BaseExtractor {
    override val name: String = "Blakite"
    override val priority: Int = 85

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean {
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        return host.contains("blakiteapi.")
    }

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult =
        withContext(Dispatchers.IO) {
            val uri = runCatching { URI(context.url) }.getOrNull()
                ?: return@withContext CloudExtractorResult(success = false, fallbackEmbedUrl = context.url, error = "Invalid Blakite URL")
            val origin = "${uri.scheme ?: "https"}://${uri.host}"
            val ua = context.headers["User-Agent"] ?: NATIVE_UA

            val html = runCatching {
                val req = Request.Builder()
                    .url(context.url)
                    .header("User-Agent", ua)
                    .header("Referer", context.referer ?: "https://toonstream.us/")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
                }
            }.getOrDefault("")

            val sources = parseCfgToSources(
                html = html,
                origin = origin,
                userAgent = ua,
            )
            if (sources.isEmpty()) {
                return@withContext CloudExtractorResult(
                    success = false,
                    fallbackEmbedUrl = context.url,
                    error = "Blakite player did not return playable qualities",
                )
            }
            CloudExtractorResult(
                success = true,
                sources = sources,
                fallbackEmbedUrl = context.url,
            )
        }

    companion object {
        private val CODE_MAP = linkedMapOf(
            1080 to "haa",
            720 to "gaa",
            480 to "caa",
            360 to "baa",
            240 to "oaa",
        )
        private val ORDERED_HEIGHTS = listOf(240, 360, 480, 720, 1080)
        private const val RUMBLE_BASE = "https://hugh.cdn.rumble.cloud/video/"

        internal fun parseCfgToSources(
            html: String,
            origin: String,
            userAgent: String = NATIVE_UA,
        ): List<VideoSource> {
            val cfgMatch = Regex("""window\.CFG\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
                .find(html) ?: return emptyList()
            val cfg = runCatching { JSONObject(cfgMatch.groupValues[1]) }.getOrNull() ?: return emptyList()
            val dataId = cfg.optString("dataId").trim()
            if (dataId.isEmpty() || cfg.optString("err").isNotBlank()) return emptyList()

            val isHls = cfg.optString("format").trim().equals("M3U8", ignoreCase = true)
            val ranges = cfg.optString("ranges").trim()
            val qid = cfg.optInt("qid", ORDERED_HEIGHTS.size).coerceIn(1, ORDERED_HEIGHTS.size)

            val headers = mapOf(
                "Referer" to "$origin/",
                "Origin" to origin,
                "User-Agent" to userAgent,
            )

            val out = ArrayList<VideoSource>()
            val seenHeights = HashSet<Int>()
            if (isHls && ranges.isNotEmpty()) {
                for (line in ranges.lineSequence()) {
                    val m = Regex("""(\d+-\d+)\s*\(\s*(\d+)\s*p\s*\)""", RegexOption.IGNORE_CASE).find(line) ?: continue
                    val h = m.groupValues[2].toIntOrNull() ?: continue
                    val code = CODE_MAP[h] ?: continue
                    if (!seenHeights.add(h)) continue
                    val url = "${RUMBLE_BASE}$dataId.$code.tar?r_file=chunklist.m3u8&r_type=application%2Fvnd.apple.mpegurl&r_range=${m.groupValues[1]}"
                    out.add(
                        VideoSource(
                            url = url,
                            quality = "${h}p",
                            label = "HLS · ${h}p",
                            container = SourceContainer.HLS,
                            headers = headers,
                        ),
                    )
                }
            }

            if (out.isEmpty()) {
                for (h in ORDERED_HEIGHTS.take(qid)) {
                    val code = CODE_MAP[h] ?: continue
                    val url = if (isHls) {
                        "${RUMBLE_BASE}$dataId.$code.tar?r_file=chunklist.m3u8&r_type=application%2Fvnd.apple.mpegurl"
                    } else {
                        "${RUMBLE_BASE}$dataId.$code.mp4"
                    }
                    out.add(
                        VideoSource(
                            url = url,
                            quality = "${h}p",
                            label = if (isHls) "HLS · ${h}p" else "MP4 · ${h}p",
                            container = if (isHls) SourceContainer.HLS else SourceContainer.MP4,
                            headers = headers,
                        ),
                    )
                }
            }
            return out.sortedByDescending { it.quality?.removeSuffix("p")?.toIntOrNull() ?: 0 }
        }
    }
}

/**
 * Native HTTP extractor for `ravok.buzz` (`Play` on ToonStream / `X` on AnimeSalt).
 */
class RavokExtractor(
    private val client: OkHttpClient,
    private val hlsExtractor: HLSExtractor,
) : BaseExtractor {
    override val name: String = "Ravok"
    override val priority: Int = 85

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean {
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        return host.contains("ravok.")
    }

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult =
        withContext(Dispatchers.IO) {
            val uri = runCatching { URI(context.url) }.getOrNull()
                ?: return@withContext CloudExtractorResult(success = false, fallbackEmbedUrl = context.url, error = "Invalid Ravok URL")
            val origin = "${uri.scheme ?: "https"}://${uri.host}"
            val hash = uri.path.orEmpty().trimEnd('/').substringAfterLast('/').trim()
            if (hash.isEmpty()) {
                return@withContext CloudExtractorResult(success = false, fallbackEmbedUrl = context.url, error = "Missing video hash")
            }

            val ua = context.headers["User-Agent"] ?: NATIVE_UA
            val ref = context.referer?.takeIf { it.isNotBlank() } ?: "https://toonstream.us/"
            val postUrl = "$origin/player/index.php?data=${URLEncoder.encode(hash, "UTF-8")}&do=getVideo"
            val form = FormBody.Builder()
                .add("hash", hash)
                .add("r", ref)
                .build()
            val req = Request.Builder()
                .url(postUrl)
                .post(form)
                .header("User-Agent", ua)
                .header("Referer", context.url)
                .header("X-Requested-With", "XMLHttpRequest")
                .build()
            val json = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    JSONObject(resp.body?.string().orEmpty())
                }
            }.getOrNull()
                ?: return@withContext CloudExtractorResult(success = false, fallbackEmbedUrl = context.url, error = "Ravok server returned no stream")

            val streamUrl = json.optString("securedLink").trim()
                .ifBlank { json.optString("videoSource").trim() }
            if (streamUrl.isEmpty() || URLValidator.validate(streamUrl) !is URLValidator.ValidationResult.Valid) {
                return@withContext CloudExtractorResult(success = false, fallbackEmbedUrl = context.url, error = "Ravok returned empty media URL")
            }

            val headers = MediaUrlClassifier.buildPreservedHeaders(
                streamUrl = streamUrl,
                requestHeaders = emptyMap(),
                activeFrameUrl = "$origin/",
                userAgent = ua,
                initialHeaders = emptyMap(),
            )
            if (json.optBoolean("hls", false) || MediaUrlClassifier.classifyDirectUrl(streamUrl) == com.example.core.extractor.ExtractedMediaType.HLS) {
                val hlsRes = hlsExtractor.extract(
                    ExtractorRequestContext(
                        url = streamUrl,
                        referer = "$origin/",
                        headers = headers,
                        allowedHosts = context.allowedHosts,
                    ),
                )
                if (hlsRes.success && hlsRes.sources.isNotEmpty()) {
                    return@withContext hlsRes.copy(fallbackEmbedUrl = context.url)
                }
            }
            CloudExtractorResult(
                success = true,
                sources = listOf(
                    VideoSource(
                        url = streamUrl,
                        quality = "Auto",
                        label = "Ravok Direct",
                        container = SourceContainer.MP4,
                        headers = headers,
                    ),
                ),
                fallbackEmbedUrl = context.url,
            )
        }
}

private fun parseQueryParams(rawQuery: String): Map<String, String> {
    if (rawQuery.isBlank()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in rawQuery.split('&')) {
        if (pair.isBlank()) continue
        val idx = pair.indexOf('=')
        val k = URLDecoder.decode(if (idx >= 0) pair.substring(0, idx) else pair, "UTF-8")
        val v = if (idx >= 0) URLDecoder.decode(pair.substring(idx + 1), "UTF-8") else ""
        out[k] = v
    }
    return out
}

private const val NATIVE_UA =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
