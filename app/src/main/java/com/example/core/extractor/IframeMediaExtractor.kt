package com.example.core.extractor

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.core.extractor.cloudstream.SubtitleManager
import com.example.core.models.SourceContainer
import com.example.core.models.Subtitle
import com.example.core.models.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class ExtractedMediaType(val mimeType: String) {
    HLS("application/x-mpegURL"),
    DASH("application/dash+xml"),
    MP4("video/mp4"),
    ;

    fun toSourceContainer(): SourceContainer = when (this) {
        HLS -> SourceContainer.HLS
        MP4 -> SourceContainer.MP4
        DASH -> SourceContainer.UNKNOWN
    }
}

data class ExtractedMedia(
    val url: String,
    val mediaType: ExtractedMediaType,
    val headers: Map<String, String>,
    val sourcePageUrl: String,
    val subtitles: List<Subtitle> = emptyList(),
) {
    fun toVideoSource(
        quality: String? = null,
        label: String? = null,
    ): VideoSource = VideoSource(
        url = url,
        quality = quality,
        label = label,
        container = mediaType.toSourceContainer(),
        headers = headers.takeIf { it.isNotEmpty() },
        subtitles = subtitles,
    )
}

enum class ExtractionErrorReason {
    INVALID_URL,
    TIMEOUT,
    CANCELLED,
    NO_MEDIA_FOUND,
    LOAD_ERROR,
    ACCESS_RESTRICTED,
}

class IframeExtractionException(
    val reason: ExtractionErrorReason,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

sealed interface ExtractionResult {
    data class Success(val media: ExtractedMedia) : ExtractionResult
    data class Error(
        val reason: ExtractionErrorReason,
        val message: String,
        val cause: Throwable? = null,
    ) : ExtractionResult
}

data class ExtractorConfig(
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxIframeDepth: Int = DEFAULT_MAX_IFRAME_DEPTH,
    val settleAfterLoadMs: Long = DEFAULT_SETTLE_AFTER_LOAD_MS,
    val userAgent: String? = null,
    val initialHeaders: Map<String, String> = emptyMap(),
    val probeAmbiguousContentType: Boolean = false,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 25_000L
        const val DEFAULT_MAX_IFRAME_DEPTH: Int = 3
        const val DEFAULT_SETTLE_AFTER_LOAD_MS: Long = 6_500L
    }
}

/**
 * Pure URL/MIME classification, ad/tracker filtering, header normalization, and
 * nested iframe URL resolution helpers inspired by mrowser's WebView media sniffer.
 */
object MediaUrlClassifier {

    private val adHostSuffixes = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "adservice.google.com",
        "adnxs.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "exoclick.com",
        "juicyads.com",
        "trafficjunky.net",
        "adsterra.com",
        "highperformanceformat.com",
        "outbrain.com",
        "taboola.com",
        "pubmatic.com",
        "rubiconproject.com",
        "criteo.com",
        "openx.net",
        "amazon-adsystem.com",
        "mc.yandex.ru",
        "scorecardresearch.com",
        "histats.com",
        "onclickalgo.com",
        "acscdn.com",
        "monetag.com",
        "betterbannerscloud.com",
        "realsrv.com",
        "tsyndicate.com",
        "clarity.ms",
        "hotjar.com",
        "sentry.io",
        "newrelic.com",
    )

    private val adPathMarkers = listOf(
        "/vast",
        "vast.xml",
        "vmap",
        "/preroll",
        "/midroll",
        "/postroll",
        "ad_tag",
        "adtag",
        "adsystem",
        "pagead/",
        "/ads/",
        "/telemetry",
        "/analytics",
        "/pixel",
    )

    private val ignoredStaticExtensions = setOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp", ".avif",
        ".css", ".woff", ".woff2", ".ttf", ".otf", ".eot",
        ".js", ".mjs", ".map",
        ".vtt", ".srt", ".ass", ".ssa",
        ".ts", ".m4s", ".aac", ".m4a",
    )

    private val ambiguousStreamHints = listOf(
        "/manifest",
        "/master",
        "/playlist",
        "/stream",
        "/hls",
        "/dash",
        "playback",
    )

    fun isHttpUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        return runCatching {
            val uri = URI(trimmed)
            !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    fun isAdOrTrackerUrl(rawUrl: String): Boolean {
        if (!isHttpUrl(rawUrl)) return false
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return false
        if (adHostSuffixes.any { suffix -> host == suffix || host.endsWith(".$suffix") }) {
            return true
        }
        val lower = rawUrl.lowercase(Locale.ROOT)
        return adPathMarkers.any { marker -> lower.contains(marker) }
    }

    fun isIgnoredStaticAsset(rawUrl: String): Boolean {
        val cleanPath = stripQueryAndFragment(rawUrl).lowercase(Locale.ROOT)
        return ignoredStaticExtensions.any { ext -> cleanPath.endsWith(ext) }
    }

    fun hasAmbiguousStreamHint(rawUrl: String): Boolean {
        if (!isHttpUrl(rawUrl) || isAdOrTrackerUrl(rawUrl) || isIgnoredStaticAsset(rawUrl)) {
            return false
        }
        val lower = rawUrl.lowercase(Locale.ROOT)
        return ambiguousStreamHints.any { hint -> lower.contains(hint) }
    }

    fun classifyDirectUrl(rawUrl: String): ExtractedMediaType? {
        if (!isHttpUrl(rawUrl) || isAdOrTrackerUrl(rawUrl) || isIgnoredStaticAsset(rawUrl)) {
            return null
        }
        val cleanPath = stripQueryAndFragment(rawUrl).lowercase(Locale.ROOT)
        when {
            cleanPath.endsWith(".m3u8") -> return ExtractedMediaType.HLS
            cleanPath.endsWith(".mpd") -> return ExtractedMediaType.DASH
            cleanPath.endsWith(".mp4") || cleanPath.endsWith(".m4v") -> return ExtractedMediaType.MP4
        }

        val query = runCatching { URI(rawUrl.trim()).rawQuery?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        if (query.isNotEmpty()) {
            when {
                query.contains("mime=application/vnd.apple.mpegurl") ||
                    query.contains("mime=application/x-mpegurl") ||
                    query.contains("type=hls") ||
                    query.contains("format=m3u8") -> return ExtractedMediaType.HLS
                query.contains("mime=application/dash+xml") ||
                    query.contains("type=dash") ||
                    query.contains("format=mpd") -> return ExtractedMediaType.DASH
                query.contains("mime=video/mp4") ||
                    query.contains("format=mp4") -> return ExtractedMediaType.MP4
            }
        }
        return null
    }

    fun classifyContentType(contentType: String?): ExtractedMediaType? {
        val normalized = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
        return when (normalized) {
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
            -> ExtractedMediaType.HLS

            "application/dash+xml" -> ExtractedMediaType.DASH

            "video/mp4",
            "video/x-m4v",
            -> ExtractedMediaType.MP4

            else -> null
        }
    }

    fun originFor(rawUrl: String?): String? {
        if (!isHttpUrl(rawUrl)) return null
        val uri = runCatching { URI(rawUrl!!.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host ?: return null
        val port = uri.port
        return if (port > 0 && !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))) {
            "$scheme://$host:$port"
        } else {
            "$scheme://$host"
        }
    }

    fun buildPreservedHeaders(
        streamUrl: String,
        requestHeaders: Map<String, String>,
        activeFrameUrl: String,
        userAgent: String,
        cookies: String? = null,
        initialHeaders: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        initialHeaders.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) {
                merged[canonicalHeaderName(key)] = value
            }
        }

        val reqReferer = headerValueIgnoreCase(requestHeaders, "Referer")
        val reqOrigin = headerValueIgnoreCase(requestHeaders, "Origin")
        val reqUserAgent = headerValueIgnoreCase(requestHeaders, "User-Agent")
        val reqCookie = headerValueIgnoreCase(requestHeaders, "Cookie")

        val referer = reqReferer?.takeIf { isHttpUrl(it) }
            ?: activeFrameUrl.takeIf { isHttpUrl(it) }
            ?: merged["Referer"]
        if (!referer.isNullOrBlank()) {
            merged["Referer"] = referer
        }

        val origin = reqOrigin?.takeIf { it.isNotBlank() }
            ?: originFor(referer)
            ?: merged["Origin"]
        if (!origin.isNullOrBlank()) {
            merged["Origin"] = origin
        }

        val effectiveUa = reqUserAgent?.takeIf { it.isNotBlank() }
            ?: userAgent.takeIf { it.isNotBlank() }
            ?: merged["User-Agent"]
        if (!effectiveUa.isNullOrBlank()) {
            merged["User-Agent"] = effectiveUa
        }

        val effectiveCookie = cookies?.takeIf { it.isNotBlank() }
            ?: reqCookie?.takeIf { it.isNotBlank() }
            ?: merged["Cookie"]
        if (!effectiveCookie.isNullOrBlank()) {
            merged["Cookie"] = effectiveCookie
        }

        // Preserve any non-empty custom headers observed on the stream request itself
        requestHeaders.forEach { (key, value) ->
            val canonical = canonicalHeaderName(key)
            if (canonical !in setOf("Referer", "Origin", "User-Agent", "Cookie", "Accept-Encoding") &&
                key.isNotBlank() &&
                value.isNotBlank() &&
                !merged.containsKey(canonical)
            ) {
                merged[canonical] = value
            }
        }

        return merged
    }

    fun resolveNestedIframeUrls(
        parentUrl: String,
        rawCandidates: List<String>,
        visited: Set<String>,
    ): List<String> {
        if (!isHttpUrl(parentUrl)) return emptyList()
        val base = runCatching { URI(parentUrl) }.getOrNull() ?: return emptyList()
        val resolved = ArrayList<String>()
        val seen = HashSet(visited)
        for (raw in rawCandidates) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() ||
                trimmed.startsWith("about:", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true) ||
                trimmed.startsWith("data:", ignoreCase = true) ||
                trimmed.startsWith("blob:", ignoreCase = true)
            ) {
                continue
            }
            val absolute = runCatching { base.resolve(trimmed).toString() }.getOrNull() ?: continue
            if (!isHttpUrl(absolute) || isAdOrTrackerUrl(absolute)) continue
            if (seen.add(absolute)) {
                resolved.add(absolute)
            }
        }
        return resolved
    }

    fun resolveRelativeUrl(baseUrl: String, candidate: String): String? {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return null
        val base = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return null
        return runCatching { base.resolve(trimmed).toString() }.getOrNull()?.takeIf { isHttpUrl(it) }
    }

    private fun stripQueryAndFragment(url: String): String {
        val noFragment = url.substringBefore('#')
        return noFragment.substringBefore('?')
    }

    private fun headerValueIgnoreCase(headers: Map<String, String>, target: String): String? =
        headers.entries.firstOrNull { it.key.equals(target, ignoreCase = true) }?.value

    private fun canonicalHeaderName(name: String): String = when {
        name.equals("referer", ignoreCase = true) -> "Referer"
        name.equals("origin", ignoreCase = true) -> "Origin"
        name.equals("user-agent", ignoreCase = true) -> "User-Agent"
        name.equals("cookie", ignoreCase = true) -> "Cookie"
        else -> name
    }
}

/**
 * Extracts playable `.m3u8`, `.mpd`, or `.mp4` stream URLs and required HTTP headers
 * from an embed/iframe page using an off-screen Android [WebView].
 *
 * Does not bypass DRM, authentication, or access restrictions.
 */
class IframeMediaExtractor(
    context: Context,
    private val okHttpClient: OkHttpClient? = null,
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun extractResult(
        inputUrl: String,
        config: ExtractorConfig = ExtractorConfig(),
    ): ExtractionResult {
        return try {
            ExtractionResult.Success(extract(inputUrl, config))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IframeExtractionException) {
            ExtractionResult.Error(e.reason, e.message, e.cause)
        } catch (t: Throwable) {
            ExtractionResult.Error(
                reason = ExtractionErrorReason.LOAD_ERROR,
                message = t.message ?: "Extraction failed",
                cause = t,
            )
        }
    }

    suspend fun extract(
        inputUrl: String,
        config: ExtractorConfig = ExtractorConfig(),
    ): ExtractedMedia {
        val normalizedInput = inputUrl.trim()
        if (!MediaUrlClassifier.isHttpUrl(normalizedInput)) {
            throw IframeExtractionException(
                reason = ExtractionErrorReason.INVALID_URL,
                message = "Expected an http/https iframe or media URL",
            )
        }

        // Fast-path: caller already passed a direct playable stream URL.
        val directType = MediaUrlClassifier.classifyDirectUrl(normalizedInput)
        if (directType != null) {
            val userAgent = config.userAgent?.takeIf { it.isNotBlank() } ?: defaultUserAgent()
            val headers = MediaUrlClassifier.buildPreservedHeaders(
                streamUrl = normalizedInput,
                requestHeaders = emptyMap(),
                activeFrameUrl = "",
                userAgent = userAgent,
                initialHeaders = config.initialHeaders,
            )
            return ExtractedMedia(
                url = normalizedInput,
                mediaType = directType,
                headers = headers,
                sourcePageUrl = normalizedInput,
            )
        }

        return try {
            withTimeout(config.timeoutMs) {
                withContext(Dispatchers.Main.immediate) {
                    extractInWebView(normalizedInput, config)
                }
            }
        } catch (t: TimeoutCancellationException) {
            throw IframeExtractionException(
                reason = ExtractionErrorReason.TIMEOUT,
                message = "Timed out after ${config.timeoutMs} ms waiting for a playable stream",
                cause = t,
            )
        } catch (ce: CancellationException) {
            throw ce
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractInWebView(
        initialUrl: String,
        config: ExtractorConfig,
    ): ExtractedMedia = suspendCancellableCoroutine { continuation ->
        val completed = AtomicBoolean(false)
        val visitedFrames = LinkedHashSet<String>().apply { add(initialUrl) }
        val pendingIframes = ArrayDeque<Pair<String, Int>>() // (iframeUrl, depth)
        val detectedSubtitles = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val probeJobs = mutableListOf<Job>()

        val currentFrameUrl = AtomicReference(initialUrl)
        val currentDepth = AtomicInteger(0)
        val settleJob = AtomicReference<Job?>(null)

        val webView = WebView(appContext)
        val effectiveUserAgent = config.userAgent?.takeIf { it.isNotBlank() }
            ?: webView.settings.userAgentString
            ?: defaultUserAgent()

        fun cleanupWebView() {
            settleJob.getAndSet(null)?.cancel()
            probeJobs.forEach { it.cancel() }
            probeJobs.clear()
            val destroyAction = Runnable {
                runCatching {
                    webView.stopLoading()
                    webView.webChromeClient = null
                    webView.loadUrl("about:blank")
                    webView.clearHistory()
                    webView.removeAllViews()
                    webView.destroy()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                destroyAction.run()
            } else {
                mainHandler.post(destroyAction)
            }
        }

        fun succeed(
            streamUrl: String,
            mediaType: ExtractedMediaType,
            requestHeaders: Map<String, String>,
        ) {
            if (!completed.compareAndSet(false, true)) return
            val activeFrame = currentFrameUrl.get()
            val cookies = readCookiesSafely(streamUrl, activeFrame)
            val headers = MediaUrlClassifier.buildPreservedHeaders(
                streamUrl = streamUrl,
                requestHeaders = requestHeaders,
                activeFrameUrl = activeFrame,
                userAgent = effectiveUserAgent,
                cookies = cookies,
                initialHeaders = config.initialHeaders,
            )
            val result = ExtractedMedia(
                url = streamUrl,
                mediaType = mediaType,
                headers = headers,
                sourcePageUrl = activeFrame,
                subtitles = SubtitleManager.fromUrls(detectedSubtitles.toList()),
            )
            cleanupWebView()
            if (continuation.isActive) {
                continuation.resume(result)
            }
        }

        fun fail(reason: ExtractionErrorReason, message: String, cause: Throwable? = null) {
            if (!completed.compareAndSet(false, true)) return
            cleanupWebView()
            if (continuation.isActive) {
                continuation.resumeWithException(IframeExtractionException(reason, message, cause))
            }
        }

        fun loadNextNestedIframeOrFail(failureMessage: String) {
            if (completed.get()) return
            while (pendingIframes.isNotEmpty()) {
                val (nextUrl, depth) = pendingIframes.removeFirst()
                if (depth > config.maxIframeDepth) continue
                val referer = currentFrameUrl.get()
                currentFrameUrl.set(nextUrl)
                currentDepth.set(depth)
                val headers = LinkedHashMap(config.initialHeaders).apply {
                    put("Referer", referer)
                    MediaUrlClassifier.originFor(referer)?.let { put("Origin", it) }
                }
                mainHandler.post {
                    if (!completed.get()) {
                        webView.loadUrl(nextUrl, headers)
                    }
                }
                return
            }
            fail(ExtractionErrorReason.NO_MEDIA_FOUND, failureMessage)
        }

        fun evaluateDomOnce(loadedUrl: String, onOutcome: (discoveredVideo: Boolean, discoveredIframe: Boolean) -> Unit) {
            if (completed.get()) return
            webView.evaluateJavascript(DOM_INSPECTION_JS) { rawJson ->
                if (completed.get()) return@evaluateJavascript
                val parsed = parseDomInspection(rawJson)
                for (subUrl in parsed.subtitleUrls) {
                    val resolvedSub = MediaUrlClassifier.resolveRelativeUrl(loadedUrl, subUrl)
                    if (resolvedSub != null && SubtitleManager.isSubtitleUrl(resolvedSub)) {
                        detectedSubtitles.add(resolvedSub)
                    }
                }
                for (videoUrl in parsed.videoUrls) {
                    val direct = MediaUrlClassifier.classifyDirectUrl(videoUrl)
                    if (direct != null) {
                        succeed(
                            streamUrl = videoUrl,
                            mediaType = direct,
                            requestHeaders = mapOf("Referer" to loadedUrl),
                        )
                        onOutcome(true, false)
                        return@evaluateJavascript
                    }
                }

                var addedIframe = false
                if (currentDepth.get() < config.maxIframeDepth && parsed.iframeUrls.isNotEmpty()) {
                    val nested = MediaUrlClassifier.resolveNestedIframeUrls(
                        parentUrl = loadedUrl,
                        rawCandidates = parsed.iframeUrls,
                        visited = visitedFrames,
                    )
                    for (candidate in nested) {
                        visitedFrames.add(candidate)
                        pendingIframes.addLast(candidate to (currentDepth.get() + 1))
                        addedIframe = true
                    }
                }
                onOutcome(false, addedIframe)
            }
        }

        fun inspectDomAfterLoad(loadedUrl: String) {
            if (completed.get()) return
            settleJob.getAndSet(
                probeScope.launch {
                    val totalWaitMs = config.settleAfterLoadMs.coerceAtLeast(500L)
                    val pollStepMs = 650L
                    var elapsedMs = 0L
                    var iframeGraceRemainingMs: Long? = null

                    while (!completed.get() && elapsedMs <= totalWaitMs) {
                        val foundNestedThisPoll = AtomicBoolean(false)
                        val doneEval = AtomicBoolean(false)
                        mainHandler.post {
                            if (completed.get()) {
                                doneEval.set(true)
                            } else {
                                evaluateDomOnce(loadedUrl) { foundVideo, foundIframe ->
                                    if (!foundVideo && foundIframe) {
                                        foundNestedThisPoll.set(true)
                                    }
                                    doneEval.set(true)
                                }
                            }
                        }
                        // Wait briefly for evaluateJavascript callback on main thread.
                        var waitEval = 0L
                        while (!doneEval.get() && !completed.get() && waitEval < 400L) {
                            delay(50L)
                            waitEval += 50L
                        }
                        if (completed.get()) return@launch
                        if (foundNestedThisPoll.get() && iframeGraceRemainingMs == null) {
                            // Give embedded sub-frame ~1.8s to trigger stream requests before stepping directly into it.
                            iframeGraceRemainingMs = 1_800L
                        } else if (iframeGraceRemainingMs != null) {
                            iframeGraceRemainingMs = iframeGraceRemainingMs - pollStepMs
                            if (iframeGraceRemainingMs <= 0L && pendingIframes.isNotEmpty()) {
                                break
                            }
                        }
                        if (elapsedMs >= totalWaitMs) break
                        val step = minOf(pollStepMs, totalWaitMs - elapsedMs)
                        delay(step)
                        elapsedMs += step
                    }
                    if (!completed.get()) {
                        loadNextNestedIframeOrFail(
                            "No accessible .m3u8, .mp4, or .mpd video stream detected",
                        )
                    }
                },
            )?.cancel()
        }

        fun maybeProbeAmbiguousUrl(
            candidateUrl: String,
            requestHeaders: Map<String, String>,
        ) {
            val client = okHttpClient ?: return
            if (!config.probeAmbiguousContentType || completed.get()) return
            if (!MediaUrlClassifier.hasAmbiguousStreamHint(candidateUrl)) return

            val activeFrame = currentFrameUrl.get()
            val job = probeScope.launch {
                val headers = MediaUrlClassifier.buildPreservedHeaders(
                    streamUrl = candidateUrl,
                    requestHeaders = requestHeaders,
                    activeFrameUrl = activeFrame,
                    userAgent = effectiveUserAgent,
                    cookies = readCookiesSafely(candidateUrl, activeFrame),
                    initialHeaders = config.initialHeaders,
                )
                val reqBuilder = Request.Builder().url(candidateUrl).head()
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                runCatching {
                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val type = MediaUrlClassifier.classifyContentType(
                                resp.header("Content-Type"),
                            )
                            if (type != null) {
                                succeed(candidateUrl, type, requestHeaders)
                            }
                        }
                    }
                }
            }
            probeJobs.add(job)
        }

        continuation.invokeOnCancellation {
            completed.set(true)
            cleanupWebView()
        }

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = effectiveUserAgent
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?,
            ): Boolean = false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val target = request?.url?.toString() ?: return false
                if (!MediaUrlClassifier.isHttpUrl(target) || MediaUrlClassifier.isAdOrTrackerUrl(target)) {
                    return true
                }
                if (request.isForMainFrame) {
                    currentFrameUrl.set(target)
                    visitedFrames.add(target)
                }
                val direct = MediaUrlClassifier.classifyDirectUrl(target)
                if (direct != null) {
                    succeed(target, direct, request.requestHeaders ?: emptyMap())
                    return true
                }
                return false
            }

            override fun onPageStarted(
                view: WebView?,
                url: String?,
                favicon: android.graphics.Bitmap?,
            ) {
                if (!url.isNullOrBlank() && MediaUrlClassifier.isHttpUrl(url)) {
                    currentFrameUrl.set(url)
                    visitedFrames.add(url)
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                if (completed.get()) return emptyWebResourceResponse()
                val reqUrl = request?.url?.toString() ?: return null
                if (!MediaUrlClassifier.isHttpUrl(reqUrl)) return null

                if (MediaUrlClassifier.isAdOrTrackerUrl(reqUrl)) {
                    return emptyWebResourceResponse()
                }
                if (SubtitleManager.isSubtitleUrl(reqUrl)) {
                    detectedSubtitles.add(reqUrl)
                    return null
                }

                val headers = request.requestHeaders ?: emptyMap()
                val mediaType = MediaUrlClassifier.classifyDirectUrl(reqUrl)
                if (mediaType != null) {
                    succeed(reqUrl, mediaType, headers)
                    return emptyWebResourceResponse()
                }

                maybeProbeAmbiguousUrl(reqUrl, headers)
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (completed.get()) return
                val activeUrl = url?.takeIf { MediaUrlClassifier.isHttpUrl(it) } ?: currentFrameUrl.get()
                currentFrameUrl.set(activeUrl)
                inspectDomAfterLoad(activeUrl)
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (request?.isForMainFrame == true && !completed.get()) {
                    val code = errorResponse?.statusCode ?: 0
                    if (code == 401 || code == 403) {
                        if (pendingIframes.isNotEmpty()) {
                            loadNextNestedIframeOrFail("Access restricted ($code)")
                        } else {
                            fail(
                                ExtractionErrorReason.ACCESS_RESTRICTED,
                                "Source returned HTTP $code",
                            )
                        }
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?,
            ) {
                if (request?.isForMainFrame == true && !completed.get()) {
                    val desc = error?.description?.toString().orEmpty()
                    if (pendingIframes.isNotEmpty()) {
                        loadNextNestedIframeOrFail("Failed to load iframe: $desc")
                    } else {
                        fail(
                            ExtractionErrorReason.LOAD_ERROR,
                            if (desc.isNotBlank()) desc else "Failed to load embed URL",
                        )
                    }
                }
            }
        }

        if (config.initialHeaders.isNotEmpty()) {
            webView.loadUrl(initialUrl, config.initialHeaders)
        } else {
            webView.loadUrl(initialUrl)
        }
    }

    private fun readCookiesSafely(streamUrl: String, frameUrl: String): String? = runCatching {
        val cm = CookieManager.getInstance()
        val streamCookies = cm.getCookie(streamUrl)
        if (!streamCookies.isNullOrBlank()) {
            streamCookies
        } else {
            cm.getCookie(frameUrl)?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    private fun defaultUserAgent(): String = runCatching {
        WebSettings.getDefaultUserAgent(appContext)
    }.getOrElse {
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }

    private fun emptyWebResourceResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    internal data class DomInspectionResult(
        val videoUrls: List<String>,
        val iframeUrls: List<String>,
        val subtitleUrls: List<String> = emptyList(),
    )

    internal fun parseDomInspection(rawJsonResult: String?): DomInspectionResult {
        if (rawJsonResult.isNullOrBlank() || rawJsonResult == "null") {
            return DomInspectionResult(emptyList(), emptyList(), emptyList())
        }
        return runCatching {
            // evaluateJavascript returns a JSON-encoded string when JS returns JSON.stringify(...)
            val jsonText = if (rawJsonResult.startsWith("\"")) {
                org.json.JSONTokener(rawJsonResult).nextValue() as? String ?: rawJsonResult
            } else {
                rawJsonResult
            }
            val obj = JSONObject(jsonText)
            val videos = obj.optJSONArray("videos").toStringList()
            val iframes = obj.optJSONArray("iframes").toStringList()
            val subs = obj.optJSONArray("subtitles").toStringList()
            DomInspectionResult(videoUrls = videos, iframeUrls = iframes, subtitleUrls = subs)
        }.getOrElse {
            DomInspectionResult(emptyList(), emptyList(), emptyList())
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val list = ArrayList<String>(length())
        for (i in 0 until length()) {
            val v = optString(i)
            if (v.isNotBlank()) list.add(v)
        }
        return list
    }

    companion object {
        private val DOM_INSPECTION_JS = """
            (function() {
              try {
                var videos = [];
                var iframes = [];
                var subtitles = [];
                document.querySelectorAll('video, video source').forEach(function(el) {
                  var src = el.currentSrc || el.src || el.getAttribute('src');
                  if (src) videos.push(src);
                  if (el.tagName === 'VIDEO' && el.paused && typeof el.play === 'function') {
                    try { el.muted = true; el.play(); } catch (_) {}
                  }
                });
                document.querySelectorAll('video track, track').forEach(function(t) {
                  var src = t.getAttribute('src') || t.src;
                  if (src) subtitles.push(src);
                });
                document.querySelectorAll('iframe').forEach(function(f) {
                  var src = f.getAttribute('src') || f.src || f.getAttribute('data-src') || f.getAttribute('data-lazy-src');
                  if (src) iframes.push(src);
                });
                return JSON.stringify({ videos: videos, iframes: iframes, subtitles: subtitles });
              } catch (e) {
                return JSON.stringify({ videos: [], iframes: [], subtitles: [] });
              }
            })();
        """.trimIndent()
    }
}
