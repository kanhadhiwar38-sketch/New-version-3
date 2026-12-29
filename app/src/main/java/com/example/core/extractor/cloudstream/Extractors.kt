package com.example.core.extractor.cloudstream

import android.content.Context
import com.example.core.extractor.ExtractedMediaType
import com.example.core.extractor.ExtractionResult
import com.example.core.extractor.ExtractorConfig
import com.example.core.extractor.IframeMediaExtractor
import com.example.core.extractor.MediaUrlClassifier
import com.example.core.models.AudioKind
import com.example.core.models.SourceContainer
import com.example.core.models.Subtitle
import com.example.core.models.VideoSource
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class DirectVideoExtractor : BaseExtractor {
    override val name: String = "DirectVideo"
    override val priority: Int = 100

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean {
        val type = MediaUrlClassifier.classifyDirectUrl(url)
        if (type == ExtractedMediaType.MP4) return true
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".mov")
    }

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult {
        val headers = MediaUrlClassifier.buildPreservedHeaders(
            streamUrl = context.url,
            requestHeaders = context.headers,
            activeFrameUrl = context.referer.orEmpty(),
            userAgent = DEFAULT_UA,
            initialHeaders = context.headers,
        )
        return CloudExtractorResult(
            success = true,
            sources = listOf(
                VideoSource(
                    url = context.url,
                    quality = inferQualityFromUrl(context.url),
                    label = "Direct Video",
                    container = SourceContainer.MP4,
                    headers = headers,
                ),
            ),
            fallbackEmbedUrl = context.url,
        )
    }
}

class HLSExtractor(
    private val client: OkHttpClient? = null,
) : BaseExtractor {
    override val name: String = "HLS"
    override val priority: Int = 100

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean =
        MediaUrlClassifier.classifyDirectUrl(url) == ExtractedMediaType.HLS

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult {
        val headers = MediaUrlClassifier.buildPreservedHeaders(
            streamUrl = context.url,
            requestHeaders = context.headers,
            activeFrameUrl = context.referer.orEmpty(),
            userAgent = context.headers["User-Agent"] ?: DEFAULT_UA,
            initialHeaders = context.headers,
        )

        if (client != null) {
            val probe = fetchAndVerifyMasterPlaylist(context.url, headers, context.allowedHosts)
                ?: return CloudExtractorResult(
                    success = false,
                    fallbackEmbedUrl = context.url,
                    error = "HLS playlist was inaccessible or blocked by the CDN",
                )
            val effectiveHeaders = probe.effectiveHeaders
            val parsed = probe.parsed
            val autoSource = VideoSource(
                url = probe.finalUrl,
                quality = "Auto",
                label = "HLS (Auto)",
                container = SourceContainer.HLS,
                headers = effectiveHeaders,
                subtitles = parsed.subtitles,
            )
            val sources = buildList {
                add(autoSource)
                addAll(parsed.variants)
            }
            return CloudExtractorResult(
                success = true,
                sources = sources,
                subtitles = parsed.subtitles,
                fallbackEmbedUrl = context.url,
            )
        }

        val autoSource = VideoSource(
            url = context.url,
            quality = "Auto",
            label = "HLS (Auto)",
            container = SourceContainer.HLS,
            headers = headers,
        )
        return CloudExtractorResult(
            success = true,
            sources = listOf(autoSource),
            fallbackEmbedUrl = context.url,
        )
    }

    private suspend fun fetchAndVerifyMasterPlaylist(
        masterUrl: String,
        headers: Map<String, String>,
        allowedHosts: Set<String>?,
    ): VerifiedHlsManifest? = withContext(Dispatchers.IO) {
        val okClient = client ?: return@withContext null
        val candidates = buildHeaderCandidates(headers)
        for (attemptHeaders in candidates) {
            val attempt = runCatching {
                val req = Request.Builder().url(masterUrl).apply {
                    attemptHeaders.forEach { (k, v) -> header(k, v) }
                }.build()
                okClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val finalUrl = resp.request.url.toString()
                    if (!URLValidator.isRedirectAuthorized(finalUrl, allowedHosts)) return@use null
                    val body = resp.body?.source()?.let { src ->
                        src.request(MAX_MANIFEST_BYTES)
                        src.buffer.clone().readUtf8()
                    }.orEmpty()
                    if (!body.contains("#EXTM3U", ignoreCase = true)) return@use null
                    val parsed = parseMasterPlaylist(finalUrl, body, attemptHeaders)
                    VerifiedHlsManifest(
                        finalUrl = finalUrl,
                        effectiveHeaders = attemptHeaders,
                        parsed = parsed,
                    )
                }
            }.getOrNull()
            if (attempt != null) return@withContext attempt
        }
        null
    }

    private fun buildHeaderCandidates(base: Map<String, String>): List<Map<String, String>> {
        val out = ArrayList<Map<String, String>>(3)
        out.add(base)
        if (base.containsKey("Origin")) {
            val withoutOrigin = base.filterKeys { !it.equals("Origin", ignoreCase = true) }
            out.add(withoutOrigin)
        }
        val minimal = LinkedHashMap<String, String>()
        base.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.let { minimal["User-Agent"] = it.value }
        base.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.let { minimal["Cookie"] = it.value }
        if (minimal.isNotEmpty() && minimal != base) {
            out.add(minimal)
        } else if (minimal.isEmpty()) {
            out.add(mapOf("User-Agent" to DEFAULT_UA))
        }
        return out.distinct()
    }

    private data class VerifiedHlsManifest(
        val finalUrl: String,
        val effectiveHeaders: Map<String, String>,
        val parsed: ParsedHlsMaster,
    )

    internal data class ParsedHlsMaster(
        val variants: List<VideoSource>,
        val subtitles: List<Subtitle>,
    )

    companion object {
        private const val MAX_MANIFEST_BYTES = 512L * 1024L

        internal fun parseMasterPlaylist(
            baseUrl: String,
            manifestText: String,
            headers: Map<String, String>,
        ): ParsedHlsMaster {
            val lines = manifestText.lineSequence().map { it.trim() }.toList()
            val subtitles = ArrayList<Subtitle>()
            val variants = ArrayList<VideoSource>()

            for (i in lines.indices) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                    line.contains("TYPE=SUBTITLES", ignoreCase = true)
                ) {
                    val uri = extractAttr(line, "URI") ?: continue
                    val resolved = MediaUrlClassifier.resolveRelativeUrl(baseUrl, uri) ?: continue
                    val lang = extractAttr(line, "LANGUAGE") ?: "en"
                    val label = extractAttr(line, "NAME") ?: lang.uppercase(Locale.ROOT)
                    val isDefault = extractAttr(line, "DEFAULT")?.equals("YES", ignoreCase = true) == true
                    subtitles.add(
                        Subtitle(
                            url = resolved,
                            lang = lang,
                            label = label,
                            format = SubtitleManager.inferFormat(resolved),
                            isDefault = isDefault,
                        ),
                    )
                } else if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                    val nextUrlLine = lines.drop(i + 1).firstOrNull {
                        it.isNotEmpty() && !it.startsWith("#")
                    } ?: continue
                    val resolved = MediaUrlClassifier.resolveRelativeUrl(baseUrl, nextUrlLine) ?: continue
                    if (URLValidator.validate(resolved) !is URLValidator.ValidationResult.Valid) continue
                    val qualityLabel = inferHlsVariantQuality(line, nextUrlLine) ?: continue
                    variants.add(
                        VideoSource(
                            url = resolved,
                            quality = qualityLabel,
                            label = "HLS · $qualityLabel",
                            container = SourceContainer.HLS,
                            headers = headers,
                        ),
                    )
                }
            }

            return ParsedHlsMaster(
                variants = variants.distinctBy { it.quality ?: it.url },
                subtitles = SubtitleManager.normalize(subtitles),
            )
        }

        private fun inferHlsVariantQuality(streamInfLine: String, variantUrl: String): String? {
            val resMatch = Regex("RESOLUTION=(\\d+)x(\\d+)", RegexOption.IGNORE_CASE)
                .find(streamInfLine)
            if (resMatch != null) {
                val width = resMatch.groupValues[1].toIntOrNull() ?: 0
                val height = resMatch.groupValues[2].toIntOrNull() ?: 0
                return when {
                    width >= 3600 || height >= 2000 -> "2160p"
                    width >= 2400 || height >= 1350 -> "1440p"
                    width >= 1700 || height >= 960 -> "1080p"
                    width >= 1150 || height >= 660 -> "720p"
                    width >= 760 || height >= 430 -> "480p"
                    height > 0 -> "${height}p"
                    else -> null
                }
            }
            val nameAttr = extractAttr(streamInfLine, "NAME")
            inferQualityFromUrl(nameAttr.orEmpty())?.let { return it }
            inferQualityFromUrl(variantUrl)?.let { return it }
            val bwMatch = Regex("(?:AVERAGE-)?BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
                .find(streamInfLine)
            val bw = bwMatch?.groupValues?.get(1)?.toLongOrNull() ?: return null
            return when {
                bw >= 8_000_000L -> "2160p"
                bw >= 3_800_000L -> "1080p"
                bw >= 1_600_000L -> "720p"
                bw >= 700_000L -> "480p"
                else -> "360p"
            }
        }

        private fun extractAttr(line: String, key: String): String? {
            val quoted = Regex("""\b$key="([^"]+)"""", RegexOption.IGNORE_CASE).find(line)
            if (quoted != null) return quoted.groupValues[1]
            val unquoted = Regex("""\b$key=([^,\s]+)""", RegexOption.IGNORE_CASE).find(line)
            return unquoted?.groupValues?.get(1)
        }
    }
}

class DASHExtractor : BaseExtractor {
    override val name: String = "DASH"
    override val priority: Int = 100

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean =
        MediaUrlClassifier.classifyDirectUrl(url) == ExtractedMediaType.DASH

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult {
        val headers = MediaUrlClassifier.buildPreservedHeaders(
            streamUrl = context.url,
            requestHeaders = context.headers,
            activeFrameUrl = context.referer.orEmpty(),
            userAgent = context.headers["User-Agent"] ?: DEFAULT_UA,
            initialHeaders = context.headers,
        )
        return CloudExtractorResult(
            success = true,
            sources = listOf(
                VideoSource(
                    url = context.url,
                    quality = inferQualityFromUrl(context.url),
                    label = "DASH",
                    container = SourceContainer.UNKNOWN,
                    headers = headers,
                ),
            ),
            fallbackEmbedUrl = context.url,
        )
    }
}

/**
 * Authorized embed/stream probe extractor for the user's New-Version-11 / ToonStream API engine.
 * Probing `/api/stream-probe` identifies redirects to direct M3U8/MP4 streams before falling back
 * to [AuthorizedWebViewExtractor].
 */
class NewVersion11Extractor(
    private val client: OkHttpClient,
    private val webViewExtractor: AuthorizedWebViewExtractor,
    private val hlsExtractor: HLSExtractor? = null,
) : BaseExtractor {
    override val name: String = "NewVersion11"
    override val priority: Int = 75

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean {
        val host = runCatching { java.net.URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        return host.contains("new-version-11.vercel.app") ||
            host.contains("toonstream-seven.vercel.app") ||
            host.contains("toonstream.") ||
            host.contains("animesalt.") ||
            host.contains("anikoto.") ||
            host.contains("abyssplayer.com") ||
            host.contains("rubystm.")
    }

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult {
        // First probe redirect/content-type if the URL doesn't already look like an HTML page.
        val probed = probeStream(context.url)
        if (probed != null && probed.isDirect && URLValidator.isRedirectAuthorized(probed.finalUrl, context.allowedHosts)) {
            val preservedHeaders = MediaUrlClassifier.buildPreservedHeaders(
                streamUrl = probed.finalUrl,
                requestHeaders = context.headers,
                activeFrameUrl = context.referer ?: context.url,
                userAgent = DEFAULT_UA,
                initialHeaders = context.headers,
            )
            if (probed.format == "hls" && hlsExtractor != null) {
                val hlsRes = hlsExtractor.extract(
                    ExtractorRequestContext(
                        url = probed.finalUrl,
                        referer = context.referer ?: context.url,
                        headers = preservedHeaders,
                        allowedHosts = context.allowedHosts,
                    ),
                )
                if (hlsRes.success && hlsRes.sources.isNotEmpty()) {
                    return hlsRes.copy(fallbackEmbedUrl = context.url)
                }
            }
            val container = when (probed.format) {
                "hls" -> SourceContainer.HLS
                "mp4", "mkv", "webm" -> SourceContainer.MP4
                else -> SourceContainer.UNKNOWN
            }
            return CloudExtractorResult(
                success = true,
                sources = listOf(
                    VideoSource(
                        url = probed.finalUrl,
                        label = "Direct (${probed.format.uppercase(Locale.ROOT)})",
                        container = container,
                        headers = preservedHeaders,
                    ),
                ),
                fallbackEmbedUrl = context.url,
            )
        }

        // Delegate authorized embed page / SPA extraction to WebView sniffer.
        return webViewExtractor.extract(context)
    }

    private data class ProbeResult(val finalUrl: String, val format: String, val isDirect: Boolean)

    private suspend fun probeStream(url: String): ProbeResult? = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(url, "UTF-8")
            val probeUrl = "https://new-version-11.vercel.app/api/stream-probe?url=$encoded"
            val req = Request.Builder()
                .url(probeUrl)
                .header("User-Agent", DEFAULT_UA)
                .header("Referer", "https://new-version-11.vercel.app/")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string()?.take(65_536).orEmpty()
                if (body.isBlank()) return@use null
                val json = JSONObject(body)
                val finalUrl = json.optString("finalUrl").trim()
                val format = json.optString("format").trim().lowercase(Locale.ROOT)
                val isDirect = json.optBoolean("isDirect", false)
                if (finalUrl.isNotEmpty() && isDirect) {
                    ProbeResult(finalUrl = finalUrl, format = format, isDirect = true)
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}

class AuthorizedWebViewExtractor(
    private val iframeExtractor: IframeMediaExtractor,
    private val hlsExtractor: HLSExtractor? = null,
    private val timeoutMs: Long = 20_000L,
) : BaseExtractor {
    override val name: String = "AuthorizedWebView"
    override val priority: Int = -10

    override fun canHandle(url: String, context: ExtractorRequestContext): Boolean =
        MediaUrlClassifier.isHttpUrl(url) && !MediaUrlClassifier.isAdOrTrackerUrl(url)

    override suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult {
        val mergedInitialHeaders = LinkedHashMap<String, String>(context.headers).apply {
            context.referer?.takeIf { it.isNotBlank() }?.let { putIfAbsent("Referer", it) }
        }
        val config = ExtractorConfig(
            timeoutMs = timeoutMs,
            initialHeaders = mergedInitialHeaders,
            probeAmbiguousContentType = true,
        )
        return when (val res = iframeExtractor.extractResult(context.url, config)) {
            is ExtractionResult.Success -> {
                if (res.media.mediaType == ExtractedMediaType.HLS && hlsExtractor != null) {
                    val hlsResult = hlsExtractor.extract(
                        ExtractorRequestContext(
                            url = res.media.url,
                            referer = res.media.sourcePageUrl,
                            headers = res.media.headers,
                            allowedHosts = context.allowedHosts,
                        ),
                    )
                    if (hlsResult.success && hlsResult.sources.isNotEmpty()) {
                        val mergedSubs = SubtitleManager.normalize(res.media.subtitles + hlsResult.subtitles)
                        return hlsResult.copy(
                            sources = hlsResult.sources.map { it.copy(subtitles = mergedSubs) },
                            subtitles = mergedSubs,
                            fallbackEmbedUrl = context.url,
                        )
                    }
                    return CloudExtractorResult(
                        success = false,
                        fallbackEmbedUrl = context.url,
                        error = hlsResult.error ?: "Extracted HLS stream could not be loaded directly",
                    )
                }
                val src = res.media.toVideoSource(
                    label = "${res.media.mediaType.name} Stream",
                )
                CloudExtractorResult(
                    success = true,
                    sources = listOf(src),
                    subtitles = SubtitleManager.normalize(res.media.subtitles),
                    fallbackEmbedUrl = context.url,
                )
            }
            is ExtractionResult.Error -> CloudExtractorResult(
                success = false,
                fallbackEmbedUrl = context.url,
                error = res.message,
            )
        }
    }
}

fun buildDefaultExtractorManager(
    context: Context,
    okHttpClient: OkHttpClient = defaultExtractorHttpClient(),
): ExtractorManager {
    val registry = ExtractorRegistry()
    val hlsExtractor = HLSExtractor(client = okHttpClient)
    val iframeExtractor = IframeMediaExtractor(context = context, okHttpClient = okHttpClient)
    val webViewExtractor = AuthorizedWebViewExtractor(
        iframeExtractor = iframeExtractor,
        hlsExtractor = hlsExtractor,
    )

    registry.register(DirectVideoExtractor())
    registry.register(hlsExtractor)
    registry.register(DASHExtractor())
    registry.register(
        MegaPlayExtractor(
            client = okHttpClient,
            webViewExtractor = webViewExtractor,
            hlsExtractor = hlsExtractor,
        ),
    )
    registry.register(BlakiteExtractor(client = okHttpClient))
    registry.register(
        RavokExtractor(
            client = okHttpClient,
            hlsExtractor = hlsExtractor,
        ),
    )
    registry.register(
        NewVersion11Extractor(
            client = okHttpClient,
            webViewExtractor = webViewExtractor,
            hlsExtractor = hlsExtractor,
        ),
    )
    registry.register(webViewExtractor)

    return ExtractorManager(registry = registry, cache = StreamCache())
}

fun defaultExtractorHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()

private const val DEFAULT_UA =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

private fun inferQualityFromUrl(url: String): String? {
    val match = Regex("(2160|1080|720|480|360)p", RegexOption.IGNORE_CASE).find(url)
    return match?.let { "${it.groupValues[1]}p" }
}
