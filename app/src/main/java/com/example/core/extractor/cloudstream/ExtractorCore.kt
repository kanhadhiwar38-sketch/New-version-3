package com.example.core.extractor.cloudstream

import com.example.core.extractor.MediaUrlClassifier
import com.example.core.models.AudioKind
import com.example.core.models.SourceContainer
import com.example.core.models.Subtitle
import com.example.core.models.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class CloudExtractorResult(
    val success: Boolean,
    val sources: List<VideoSource> = emptyList(),
    val subtitles: List<Subtitle> = emptyList(),
    val fallbackEmbedUrl: String? = null,
    val error: String? = null,
    val fromCache: Boolean = false,
    val expiresAtMs: Long? = null,
)

data class ExtractorRequestContext(
    val url: String,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val allowedHosts: Set<String>? = null,
    val forceRefresh: Boolean = false,
)

interface BaseExtractor {
    val name: String
    /** Higher priority runs earlier when multiple extractors match a URL. */
    val priority: Int get() = 0

    fun canHandle(url: String, context: ExtractorRequestContext): Boolean

    suspend fun extract(context: ExtractorRequestContext): CloudExtractorResult
}

/**
 * Validates external URLs to prevent malformed schemes, localhost/loopback/private-LAN
 * SSRF targets, and unauthorized redirect destinations.
 */
object URLValidator {

    sealed interface ValidationResult {
        data class Valid(val normalizedUrl: String, val host: String) : ValidationResult
        data class Invalid(val reason: String) : ValidationResult
    }

    fun validate(
        rawUrl: String?,
        allowedHosts: Set<String>? = null,
    ): ValidationResult {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return ValidationResult.Invalid("Empty URL")

        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return ValidationResult.Invalid("Malformed URL")

        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "http" && scheme != "https") {
            return ValidationResult.Invalid("Only http and https URLs are allowed")
        }

        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]")
            ?.takeIf { it.isNotBlank() }
            ?: return ValidationResult.Invalid("URL is missing a hostname")

        if (isPrivateOrLocalHost(host)) {
            return ValidationResult.Invalid("Local or private network URLs are blocked")
        }

        if (!allowedHosts.isNullOrEmpty() && !hostMatchesAllowlist(host, allowedHosts)) {
            return ValidationResult.Invalid("Host is not in the authorized allowlist: $host")
        }

        return ValidationResult.Valid(normalizedUrl = trimmed, host = host)
    }

    fun isRedirectAuthorized(
        targetUrl: String?,
        allowedHosts: Set<String>? = null,
    ): Boolean = validate(targetUrl, allowedHosts) is ValidationResult.Valid

    fun hostMatchesAllowlist(host: String, allowedHosts: Set<String>): Boolean {
        val cleanHost = host.lowercase(Locale.ROOT).removePrefix("www.")
        return allowedHosts.any { entry ->
            val cleanEntry = entry.trim().lowercase(Locale.ROOT).removePrefix("www.")
            cleanEntry.isNotEmpty() && (cleanHost == cleanEntry || cleanHost.endsWith(".$cleanEntry"))
        }
    }

    fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host == "0.0.0.0" ||
            host == "::1"
        ) {
            return true
        }

        // Fast literal IP check without triggering slow DNS lookups on hostnames.
        val looksNumericIp = host.all { it.isDigit() || it == '.' } || host.contains(':')
        if (!looksNumericIp) return false

        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        return when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                // 10.0.0.0/8, 100.64.0.0/10 (CGNAT), 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16
                b0 == 10 ||
                    b0 == 127 ||
                    b0 == 0 ||
                    (b0 == 100 && b1 in 64..127) ||
                    (b0 == 169 && b1 == 254) ||
                    (b0 == 172 && b1 in 16..31) ||
                    (b0 == 192 && b1 == 168)
            }
            is Inet6Address -> {
                val b0 = addr.address[0].toInt() and 0xFF
                // fc00::/7 (Unique Local) & fe80::/10 (Link Local)
                (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (addr.address[1].toInt() and 0xC0) == 0x80)
            }
            else -> false
        }
    }
}

object SubtitleManager {

    private val subtitleExtensions = listOf(".vtt", ".srt", ".ass", ".ssa")

    fun inferFormat(url: String, explicitFormat: String? = null): String {
        val fmt = explicitFormat?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (fmt == "vtt" || fmt == "srt" || fmt == "ass" || fmt == "ssa") return fmt
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".srt") -> "srt"
            path.endsWith(".ass") -> "ass"
            path.endsWith(".ssa") -> "ssa"
            else -> "vtt"
        }
    }

    private val nonCaptionHints = listOf(
        "thumbnail",
        "thumbnails",
        "thumb",
        "storyboard",
        "sprite",
        "/bif",
    )

    fun isSubtitleUrl(url: String): Boolean {
        if (!MediaUrlClassifier.isHttpUrl(url) || MediaUrlClassifier.isAdOrTrackerUrl(url)) return false
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        if (!subtitleExtensions.any { path.endsWith(it) }) return false
        val lower = url.lowercase(Locale.ROOT)
        return nonCaptionHints.none { lower.contains(it) }
    }

    fun normalize(subtitles: List<Subtitle>): List<Subtitle> {
        val out = LinkedHashMap<String, Subtitle>()
        for (sub in subtitles) {
            val url = sub.url.trim()
            if (url.isEmpty()) continue
            if (MediaUrlClassifier.isHttpUrl(url) && MediaUrlClassifier.isAdOrTrackerUrl(url)) continue
            val lower = url.lowercase(Locale.ROOT)
            if (nonCaptionHints.any { lower.contains(it) }) continue
            val fmt = inferFormat(url, sub.format)
            val lang = sub.lang.trim().ifBlank { inferLanguageFromUrl(url) }
            val label = sub.label?.trim()?.takeIf { it.isNotBlank() } ?: lang.uppercase(Locale.ROOT)
            out.putIfAbsent(
                url,
                sub.copy(url = url, lang = lang, label = label, format = fmt),
            )
        }
        return out.values.toList()
    }

    fun fromUrls(urls: List<String>): List<Subtitle> {
        val raw = urls.mapNotNull { rawUrl ->
            val clean = rawUrl.trim()
            if (!isSubtitleUrl(clean)) return@mapNotNull null
            val lang = inferLanguageFromUrl(clean)
            Subtitle(
                url = clean,
                lang = lang,
                label = languageDisplayName(lang),
                format = inferFormat(clean),
            )
        }
        return normalize(raw)
    }

    fun inferLanguageFromUrl(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        return when {
            lower.contains("english") || lower.contains("/eng") || lower.contains(".en.") || lower.contains("_en") -> "en"
            lower.contains("hindi") || lower.contains("/hin") || lower.contains(".hi.") -> "hi"
            lower.contains("spanish") || lower.contains("/spa") || lower.contains(".es.") -> "es"
            lower.contains("portuguese") || lower.contains("/por") -> "pt"
            lower.contains("arabic") || lower.contains("/ara") -> "ar"
            lower.contains("japanese") || lower.contains("/jpn") -> "ja"
            else -> "en"
        }
    }

    private fun languageDisplayName(code: String): String = when (code.lowercase(Locale.ROOT)) {
        "en" -> "English"
        "hi" -> "Hindi"
        "es" -> "Spanish"
        "pt" -> "Portuguese"
        "ar" -> "Arabic"
        "ja" -> "Japanese"
        else -> code.uppercase(Locale.ROOT)
    }
}

object SourceNormalizer {

    fun parseQualityInt(quality: String?): Int? {
        if (quality.isNullOrBlank()) return null
        val lower = quality.lowercase(Locale.ROOT)
        if (lower.contains("4k") || lower.contains("2160")) return 2160
        val match = Regex("(\\d{3,4})p?", RegexOption.IGNORE_CASE).find(lower) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 144..4320 }
    }

    fun isDirectPlayableUrl(url: String, container: SourceContainer = SourceContainer.UNKNOWN): Boolean {
        if (container == SourceContainer.HLS || container == SourceContainer.MP4) return true
        if (MediaUrlClassifier.classifyDirectUrl(url) != null) return true
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".mov")
    }

    fun normalize(
        sources: List<VideoSource>,
        fallbackReferer: String? = null,
        fallbackHeaders: Map<String, String> = emptyMap(),
        extraSubtitles: List<Subtitle> = emptyList(),
    ): List<VideoSource> {
        val dedup = LinkedHashMap<String, VideoSource>()
        val normalizedExtras = SubtitleManager.normalize(extraSubtitles)

        for (src in sources) {
            val url = src.url.trim()
            if (url.isEmpty()) continue
            if (MediaUrlClassifier.isHttpUrl(url) && MediaUrlClassifier.isAdOrTrackerUrl(url)) continue

            val inferredType = MediaUrlClassifier.classifyDirectUrl(url)
            val container = when {
                src.container != SourceContainer.UNKNOWN -> src.container
                inferredType?.name == "HLS" -> SourceContainer.HLS
                inferredType?.name == "MP4" -> SourceContainer.MP4
                else -> SourceContainer.UNKNOWN
            }

            val mergedHeaders = LinkedHashMap<String, String>(fallbackHeaders).apply {
                src.headers?.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) put(k, v) }
                if (!containsKey("Referer") && !containsKey("referer") && !fallbackReferer.isNullOrBlank()) {
                    put("Referer", fallbackReferer)
                }
                val ref = entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                if (!containsKey("Origin") && !containsKey("origin") && !ref.isNullOrBlank()) {
                    MediaUrlClassifier.originFor(ref)?.let { put("Origin", it) }
                }
            }

            val combinedSubs = SubtitleManager.normalize(src.subtitles + normalizedExtras)
            val existing = dedup[url]
            val candidate = src.copy(
                url = url,
                container = container,
                headers = mergedHeaders.takeIf { it.isNotEmpty() },
                subtitles = combinedSubs,
            )
            if (existing == null) {
                dedup[url] = candidate
            } else {
                dedup[url] = existing.copy(
                    quality = existing.quality ?: candidate.quality,
                    label = existing.label ?: candidate.label,
                    subtitles = SubtitleManager.normalize(existing.subtitles + candidate.subtitles),
                )
            }
        }

        return dedup.values.sortedWith(
            compareByDescending<VideoSource> { if (isDirectPlayableUrl(it.url, it.container)) 1 else 0 }
                .thenByDescending { parseQualityInt(it.quality ?: it.label) ?: 0 }
                .thenBy { if (it.kind == AudioKind.SUB) 0 else 1 },
        )
    }
}

class StreamCache(
    private val defaultTtlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry(
        val result: CloudExtractorResult,
        val expiresAtMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val inflight = ConcurrentHashMap<String, CompletableDeferred<CloudExtractorResult>>()

    fun getIfFresh(key: String): CloudExtractorResult? {
        val entry = entries[key] ?: return null
        if (clockMs() >= entry.expiresAtMs) {
            entries.remove(key, entry)
            return null
        }
        return entry.result.copy(fromCache = true)
    }

    fun put(key: String, result: CloudExtractorResult) {
        if (!result.success || result.sources.isEmpty()) return
        if (entries.size >= maxEntries) {
            val now = clockMs()
            entries.entries.removeIf { it.value.expiresAtMs <= now }
            if (entries.size >= maxEntries) {
                entries.keys.firstOrNull()?.let { entries.remove(it) }
            }
        }
        val ttlTarget = clockMs() + defaultTtlMs
        val explicitExpiry = result.expiresAtMs?.takeIf { it > clockMs() }
        val expiresAt = if (explicitExpiry != null) minOf(ttlTarget, explicitExpiry) else ttlTarget
        entries[key] = Entry(result = result, expiresAtMs = expiresAt)
    }

    fun invalidate(key: String) {
        entries.remove(key)
    }

    fun clear() {
        entries.clear()
        inflight.clear()
    }

    suspend fun getOrResolve(
        key: String,
        forceRefresh: Boolean,
        resolver: suspend () -> CloudExtractorResult,
    ): CloudExtractorResult {
        if (!forceRefresh) {
            getIfFresh(key)?.let { return it }
        } else {
            entries.remove(key)
        }

        val mine = CompletableDeferred<CloudExtractorResult>()
        val existing = inflight.putIfAbsent(key, mine)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val resolved = resolver()
            if (resolved.success && resolved.sources.isNotEmpty()) {
                put(key, resolved)
            }
            mine.complete(resolved)
            resolved
        } catch (ce: CancellationException) {
            inflight.remove(key, mine)
            mine.cancel(ce)
            throw ce
        } catch (t: Throwable) {
            val err = CloudExtractorResult(
                success = false,
                fallbackEmbedUrl = key,
                error = t.message?.takeIf { it.isNotBlank() } ?: "Extraction failed",
            )
            mine.complete(err)
            err
        } finally {
            inflight.remove(key, mine)
        }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 15 * 60 * 1000L
        const val DEFAULT_MAX_ENTRIES: Int = 64
    }
}

class ExtractorRegistry {
    private val extractors = ArrayList<BaseExtractor>()
    private val lock = Any()

    fun register(extractor: BaseExtractor) {
        synchronized(lock) {
            extractors.removeAll { it.name == extractor.name }
            extractors.add(extractor)
            extractors.sortByDescending { it.priority }
        }
    }

    fun registered(): List<BaseExtractor> = synchronized(lock) { extractors.toList() }

    fun findMatching(url: String, context: ExtractorRequestContext): List<BaseExtractor> =
        registered().filter { it.canHandle(url, context) }
}

class ExtractorManager(
    val registry: ExtractorRegistry = ExtractorRegistry(),
    val cache: StreamCache = StreamCache(),
) {
    suspend fun resolve(
        rawUrl: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        allowedHosts: Set<String>? = null,
        forceRefresh: Boolean = false,
    ): CloudExtractorResult {
        val validation = URLValidator.validate(rawUrl, allowedHosts)
        if (validation is URLValidator.ValidationResult.Invalid) {
            return CloudExtractorResult(
                success = false,
                fallbackEmbedUrl = null,
                error = validation.reason,
            )
        }
        val cleanUrl = (validation as URLValidator.ValidationResult.Valid).normalizedUrl
        val ctx = ExtractorRequestContext(
            url = cleanUrl,
            referer = referer,
            headers = headers,
            allowedHosts = allowedHosts,
            forceRefresh = forceRefresh,
        )

        return cache.getOrResolve(cleanUrl, forceRefresh) {
            val matching = registry.findMatching(cleanUrl, ctx)
            if (matching.isEmpty()) {
                return@getOrResolve CloudExtractorResult(
                    success = false,
                    fallbackEmbedUrl = cleanUrl,
                    error = "No registered extractor handles host: ${validation.host}",
                )
            }

            var lastError: String? = null
            for (extractor in matching) {
                val res = try {
                    extractor.extract(ctx)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastError = t.message?.takeIf { it.isNotBlank() } ?: "${extractor.name} failed"
                    continue
                }

                if (res.success && res.sources.isNotEmpty()) {
                    val normalized = SourceNormalizer.normalize(
                        sources = res.sources,
                        fallbackReferer = referer ?: cleanUrl,
                        fallbackHeaders = headers,
                        extraSubtitles = res.subtitles,
                    )
                    if (normalized.isNotEmpty()) {
                        return@getOrResolve CloudExtractorResult(
                            success = true,
                            sources = normalized,
                            subtitles = SubtitleManager.normalize(
                                res.subtitles + normalized.flatMap { it.subtitles },
                            ),
                            fallbackEmbedUrl = res.fallbackEmbedUrl ?: cleanUrl,
                            expiresAtMs = res.expiresAtMs,
                        )
                    }
                }
                if (!res.error.isNullOrBlank()) {
                    lastError = res.error
                }
            }

            CloudExtractorResult(
                success = false,
                fallbackEmbedUrl = cleanUrl,
                error = lastError ?: "Direct video source unavailable; embed fallback recommended.",
            )
        }
    }
}
