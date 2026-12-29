package com.example.features.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.di.sl
import com.example.core.download.DownloadManager
import com.example.core.download.DownloadRecord
import com.example.core.download.DownloadStatus
import com.example.core.error.CloudflareRequiredException
import com.example.core.extractor.ExtractedMedia
import com.example.core.extractor.ExtractedMediaType
import com.example.core.extractor.MediaUrlClassifier
import com.example.core.extractor.cloudstream.URLValidator
import com.example.core.extractor.cloudstream.buildDefaultExtractorManager
import com.example.core.models.Episode
import com.example.core.models.MediaItem
import com.example.core.models.ProviderType
import com.example.core.models.SourceContainer
import com.example.core.models.VideoSource
import com.example.core.playback.HistoryEntry
import com.example.core.playback.ResumeStore
import com.example.core.playback.sortByQuality
import com.example.core.provider.ToonStreamProvider
import com.example.core.repository.CatalogueRepository
import com.example.core.theme.AppColors
import com.example.core.theme.AppText
import com.example.core.ui.MirrorSheet
import com.example.core.zmode.EpisodeNotAvailable
import com.example.core.zmode.NoSourceMatch
import com.example.features.downloads.downloadedVideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

data class PlaybackRequest(
    val item: MediaItem,
    val episode: Episode,
    val category: String = "sub",
    val initialPositionMs: Long? = null,
)

fun historyEntryToPlaybackRequest(entry: HistoryEntry): PlaybackRequest {
    val item = MediaItem(
        id = entry.showId,
        title = entry.showTitle.ifBlank { "Episode" },
        cover = entry.cover,
        coverHeaders = entry.coverHeaders,
        url = entry.showUrl.ifBlank { entry.episodeUrl },
        type = ProviderType.ANIME,
        sourceId = entry.sourceId,
        malId = entry.malId,
    )
    val epLabel = entry.episodeNumber?.let { n ->
        if (n % 1.0 == 0.0) "Episode ${n.toInt()}" else "Episode $n"
    } ?: "Episode"
    val episode = Episode(
        id = entry.episodeId,
        title = epLabel,
        number = entry.episodeNumber,
        url = entry.episodeUrl,
    )
    return PlaybackRequest(
        item = item,
        episode = episode,
        category = entry.category.ifBlank { "sub" },
        initialPositionMs = entry.positionMs.takeIf { it > 0L },
    )
}

internal fun guessMediaTypeForSource(
    url: String,
    container: SourceContainer,
): ExtractedMediaType {
    MediaUrlClassifier.classifyDirectUrl(url)?.let { return it }
    val clean = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        clean.endsWith(".m3u8") || container == SourceContainer.HLS -> ExtractedMediaType.HLS
        clean.endsWith(".mpd") -> ExtractedMediaType.DASH
        else -> ExtractedMediaType.MP4
    }
}

internal fun isLocalPlayableUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("/") ||
        trimmed.startsWith("file://", ignoreCase = true) ||
        trimmed.startsWith("content://", ignoreCase = true)
}

internal fun findDownloadedRecordForEpisode(
    records: List<DownloadRecord>,
    sourceId: String,
    showId: String,
    episode: Episode,
): DownloadRecord? = records.firstOrNull { rec ->
    rec.status == DownloadStatus.DONE &&
        !rec.filePath.isNullOrBlank() &&
        (sourceId.isBlank() || rec.sourceId == sourceId) &&
        (rec.episodeId == episode.id ||
            (episode.url.isNotBlank() && rec.episodeUrl == episode.url) ||
            (showId.isNotBlank() && rec.showId == showId && rec.episodeNumber != null && rec.episodeNumber == episode.number))
}

private data class ResolvedOutcome(
    val media: ExtractedMedia? = null,
    val activeSource: VideoSource,
    val variants: List<VideoSource> = emptyList(),
    val error: String? = null,
)

internal fun expandResolvedServerQualities(
    server: VideoSource,
    primaryMedia: ExtractedMedia,
    variants: List<VideoSource>,
): List<VideoSource> {
    val baseLabel = server.label?.trim()?.takeIf { it.isNotBlank() } ?: "Server"
    val mergedSubs = (primaryMedia.subtitles + server.subtitles).distinctBy { it.url }
    val out = ArrayList<VideoSource>()
    val seenUrls = HashSet<String>()

    for (variant in variants) {
        if (!seenUrls.add(variant.url)) continue
        val qLabel = variant.quality?.trim()?.takeIf { it.isNotBlank() } ?: "Auto"
        out.add(
            VideoSource(
                url = variant.url,
                quality = qLabel,
                label = baseLabel,
                container = variant.container.takeIf { it != SourceContainer.UNKNOWN }
                    ?: guessMediaTypeForSource(variant.url, server.container).toSourceContainer(),
                headers = variant.headers ?: primaryMedia.headers.takeIf { it.isNotEmpty() },
                kind = server.kind,
                subtitles = (variant.subtitles + mergedSubs).distinctBy { it.url },
            ),
        )
    }

    if (out.isEmpty() || seenUrls.add(primaryMedia.url)) {
        val fallbackQuality = server.quality?.takeIf { it.isNotBlank() }
            ?: when (primaryMedia.mediaType) {
                ExtractedMediaType.HLS -> "Auto"
                ExtractedMediaType.MP4 -> "Direct"
                ExtractedMediaType.DASH -> "DASH"
            }
        out.add(
            VideoSource(
                url = primaryMedia.url,
                quality = fallbackQuality,
                label = baseLabel,
                container = primaryMedia.mediaType.toSourceContainer(),
                headers = primaryMedia.headers.takeIf { it.isNotEmpty() },
                kind = server.kind,
                subtitles = mergedSubs,
            ),
        )
    }
    return sortByQuality(out)
}

internal fun serverIdentityKey(source: VideoSource): String =
    "${source.label?.trim()?.lowercase().orEmpty()}|${source.kind.name}|${source.url.trim()}"

internal fun prioritizeExtractableServers(sources: List<VideoSource>): List<VideoSource> {
    fun hostPriority(src: VideoSource): Int {
        val u = src.url.lowercase()
        return when {
            MediaUrlClassifier.classifyDirectUrl(u) != null -> 0
            u.contains("vidtube.site") || u.contains("blakiteapi.") || u.contains("ravok.") -> 1
            u.contains("megaplay.buzz") -> 2
            u.contains("new-version-11.vercel.app") || u.contains("toonstream-seven.vercel.app") -> 4
            else -> 3
        }
    }
    return sortByQuality(sources)
        .withIndex()
        .sortedWith(compareBy<IndexedValue<VideoSource>> { hostPriority(it.value) }.thenBy { it.index })
        .map { it.value }
        .distinctBy { serverIdentityKey(it) }
}

private sealed interface PlaybackOverlayState {
    data class Resolving(val status: String) : PlaybackOverlayState
    data class NeedsStream(
        val reason: String,
        val hasInstalledSources: Boolean,
        val urlError: String? = null,
        val isExtractingUrl: Boolean = false,
    ) : PlaybackOverlayState

    data class Playing(
        val media: ExtractedMedia,
        val activeSource: VideoSource,
        val allSources: List<VideoSource>,
        val qualityVariants: List<VideoSource> = emptyList(),
        val startPositionMs: Long,
    ) : PlaybackOverlayState
}

@Composable
fun EpisodePlaybackHost(
    request: PlaybackRequest?,
    onDismiss: () -> Unit,
    onOpenSources: () -> Unit,
) {
    if (request == null) return

    BackHandler(onBack = onDismiss)

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val extractorClient = remember {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
    val extractorManager = remember(context) {
        buildDefaultExtractorManager(context = context, okHttpClient = extractorClient)
    }

    var uiState by remember(request) {
        mutableStateOf<PlaybackOverlayState>(PlaybackOverlayState.Resolving("Finding streams…"))
    }
    var customUrlInput by remember(request) { mutableStateOf("") }
    val resolvedSourcesFlow = remember(request) { MutableStateFlow<List<VideoSource>>(emptyList()) }
    val extractingMoreFlow = remember(request) { MutableStateFlow(false) }
    var backgroundResolveJob by remember(request) { mutableStateOf<Job?>(null) }

    suspend fun resolveSourceOutcome(
        source: VideoSource,
        forceRefresh: Boolean = false,
    ): ResolvedOutcome {
        val url = source.url.trim()
        if (url.isBlank()) return ResolvedOutcome(activeSource = source, error = "Empty stream URL")
        if (isLocalPlayableUrl(url)) {
            val media = ExtractedMedia(
                url = url,
                mediaType = guessMediaTypeForSource(url, source.container),
                headers = source.headers.orEmpty(),
                sourcePageUrl = url,
                subtitles = source.subtitles,
            )
            return ResolvedOutcome(media = media, activeSource = source)
        }

        val validation = URLValidator.validate(url)
        if (validation is URLValidator.ValidationResult.Invalid) {
            return ResolvedOutcome(activeSource = source, error = validation.reason)
        }

        val result = extractorManager.resolve(
            rawUrl = url,
            referer = source.headers?.get("Referer"),
            headers = source.headers.orEmpty(),
            forceRefresh = forceRefresh,
        )
        if (!result.success || result.sources.isEmpty()) {
            return ResolvedOutcome(
                activeSource = source,
                error = result.error ?: "Direct video source unavailable",
            )
        }
        val primary = result.sources.first()
        val media = ExtractedMedia(
            url = primary.url,
            mediaType = guessMediaTypeForSource(primary.url, primary.container),
            headers = primary.headers.orEmpty(),
            sourcePageUrl = result.fallbackEmbedUrl ?: url,
            subtitles = (primary.subtitles + result.subtitles + source.subtitles).distinctBy { it.url },
        )
        val mergedSource = source.copy(
            quality = primary.quality ?: source.quality,
            subtitles = media.subtitles,
        )
        return ResolvedOutcome(
            media = media,
            activeSource = mergedSource,
            variants = result.sources,
        )
    }

    val resolvedSourcesMutex = remember(request) { Mutex() }

    fun startBackgroundServerExtraction(remainingServers: List<VideoSource>) {
        backgroundResolveJob?.cancel()
        val candidates = prioritizeExtractableServers(remainingServers).take(16)
        if (candidates.isEmpty()) {
            extractingMoreFlow.value = false
            return
        }
        extractingMoreFlow.value = true
        backgroundResolveJob = scope.launch {
            try {
                val limiter = Semaphore(4)
                coroutineScope {
                    candidates.map { server ->
                        async(Dispatchers.IO) {
                            limiter.withPermit {
                                val outcome = resolveSourceOutcome(server)
                                val media = outcome.media ?: return@withPermit
                                val expanded = expandResolvedServerQualities(
                                    server = outcome.activeSource,
                                    primaryMedia = media,
                                    variants = outcome.variants,
                                )
                                resolvedSourcesMutex.withLock {
                                    val current = resolvedSourcesFlow.value
                                    val existingKeys = current.mapTo(HashSet()) { serverIdentityKey(it) }
                                    val fresh = expanded.filter { existingKeys.add(serverIdentityKey(it)) }
                                    if (fresh.isNotEmpty()) {
                                        resolvedSourcesFlow.value = current + fresh
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                extractingMoreFlow.value = false
            }
        }
    }

    fun initialPositionFor(request: PlaybackRequest): Long {
        request.initialPositionMs?.let { if (it > 0L) return it }
        val store = sl.getOrNull<ResumeStore>() ?: return 0L
        val mark = store.get(request.item.sourceId, request.item.url, request.episode.id)
            ?: store.get(request.item.sourceId, request.item.id, request.episode.id)
        if (mark == null || mark.finished) return 0L
        return mark.positionMs.coerceAtLeast(0L)
    }

    LaunchedEffect(request) {
        uiState = PlaybackOverlayState.Resolving("Checking offline downloads…")

        val downloadManager = sl.getOrNull<DownloadManager>()
        val downloadedRec = downloadManager?.let { dm ->
            val candidate = findDownloadedRecordForEpisode(
                records = dm.recordsFlow.value,
                sourceId = request.item.sourceId,
                showId = request.item.id,
                episode = request.episode,
            )
            if (candidate != null && dm.filePresent(candidate)) candidate else null
        }

        if (downloadedRec != null) {
            val localSource = downloadedVideoSource(downloadedRec)
            val outcome = resolveSourceOutcome(localSource)
            if (outcome.media != null) {
                uiState = PlaybackOverlayState.Playing(
                    media = outcome.media,
                    activeSource = outcome.activeSource,
                    allSources = listOf(outcome.activeSource),
                    startPositionMs = initialPositionFor(request),
                )
                return@LaunchedEffect
            } else {
                uiState = PlaybackOverlayState.NeedsStream(
                    reason = outcome.error ?: "Could not open downloaded file.",
                    hasInstalledSources = true,
                )
                return@LaunchedEffect
            }
        }

        val repo = sl.getOrNull<CatalogueRepository>()
        val toonStream = sl.getOrNull<ToonStreamProvider>()
        val hasInstalled = repo?.loadedSources?.isNotEmpty() == true || toonStream != null
        val epUrl = request.episode.url.ifBlank { request.item.url }

        uiState = PlaybackOverlayState.Resolving("Loading video sources…")
        var fetchError: String? = null
        val (repoSources, toonStreamSources) = coroutineScope {
            val repoDeferred = async(Dispatchers.IO) {
                if (repo != null && epUrl.isNotBlank()) {
                    try {
                        repo.sources(
                            episodeUrl = epUrl,
                            sourceId = request.item.sourceId.takeIf { it.isNotBlank() },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: NoSourceMatch) {
                        fetchError = "Could not find a matching stream on primary sources."
                        emptyList()
                    } catch (_: EpisodeNotAvailable) {
                        fetchError = "This episode is not available on the matched source yet."
                        emptyList()
                    } catch (cf: CloudflareRequiredException) {
                        fetchError = "Source blocked by Cloudflare (${cf.url})."
                        emptyList()
                    } catch (t: Throwable) {
                        fetchError = t.message?.takeIf { it.isNotBlank() } ?: "Failed to fetch streams."
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            }
            val tsDeferred = async(Dispatchers.IO) {
                if (toonStream != null) {
                    try {
                        toonStream.resolvePlaybackSources(request.item, request.episode, request.category)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            }
            repoDeferred.await() to tsDeferred.await()
        }

        var sources: List<VideoSource> = (repoSources + toonStreamSources).distinctBy { it.url }

        if (sources.isEmpty() && MediaUrlClassifier.isHttpUrl(epUrl) && !isRootSiteUrl(epUrl)) {
            sources = listOf(VideoSource(url = epUrl, label = "Embed / Direct"))
        }

        if (sources.isEmpty()) {
            if (customUrlInput.isBlank()) {
                customUrlInput = ToonStreamProvider.buildDirectEmbedUrls(request.item, request.episode)
                    .firstOrNull()
                    .orEmpty()
            }
            uiState = PlaybackOverlayState.NeedsStream(
                reason = fetchError ?: "No playable streams were found automatically for this episode.",
                hasInstalledSources = hasInstalled,
            )
            return@LaunchedEffect
        }

        val ordered = prioritizeExtractableServers(sources)
        uiState = PlaybackOverlayState.Resolving("Extracting direct streams…")
        var lastError: String? = null
        for ((index, candidate) in ordered.withIndex()) {
            val outcome = resolveSourceOutcome(candidate)
            if (outcome.media != null) {
                val expandedFirst = expandResolvedServerQualities(
                    server = outcome.activeSource,
                    primaryMedia = outcome.media,
                    variants = outcome.variants,
                )
                resolvedSourcesFlow.value = expandedFirst
                uiState = PlaybackOverlayState.Playing(
                    media = outcome.media,
                    activeSource = outcome.activeSource,
                    allSources = expandedFirst,
                    qualityVariants = outcome.variants,
                    startPositionMs = initialPositionFor(request),
                )
                startBackgroundServerExtraction(ordered.drop(index + 1))
                return@LaunchedEffect
            }
            lastError = outcome.error
        }

        if (customUrlInput.isBlank()) {
            customUrlInput = ToonStreamProvider.buildDirectEmbedUrls(request.item, request.episode)
                .firstOrNull()
                .orEmpty()
        }
        uiState = PlaybackOverlayState.NeedsStream(
            reason = lastError ?: "Could not extract a direct playable stream from available servers.",
            hasInstalledSources = hasInstalled,
        )
    }

    when (val state = uiState) {
        is PlaybackOverlayState.Resolving -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(AppColors.bg.copy(alpha = 0.96f))
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                        .testTag("playback_loading_close"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close player",
                        tint = AppColors.textPrimary,
                    )
                }
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(
                        color = AppColors.accent,
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = request.item.title,
                        style = AppText.headline.copy(color = AppColors.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = state.status,
                        style = AppText.body.copy(color = AppColors.textSecondary),
                    )
                }
            }
        }

        is PlaybackOverlayState.NeedsStream -> {
            NoStreamFallbackScreen(
                item = request.item,
                episode = request.episode,
                reason = state.reason,
                customUrl = customUrlInput,
                onCustomUrlChange = { customUrlInput = it },
                urlError = state.urlError,
                isExtracting = state.isExtractingUrl,
                onExtractAndPlay = {
                    val url = customUrlInput.trim()
                    if (!MediaUrlClassifier.isHttpUrl(url)) {
                        uiState = state.copy(urlError = "Enter a valid http/https embed or video URL.")
                        return@NoStreamFallbackScreen
                    }
                    uiState = state.copy(isExtractingUrl = true, urlError = null)
                    scope.launch {
                        val toonStream = sl.getOrNull<ToonStreamProvider>()
                        val candidates: List<VideoSource> = when {
                            isRootSiteUrl(url) -> toonStream
                                ?.resolvePlaybackSources(request.item, request.episode, request.category)
                                .orEmpty()
                            ToonStreamProvider.isToonStreamOrMirrorUrl(url) && toonStream != null -> {
                                val resolved = toonStream.getVideoSources(url)
                                if (resolved.isNotEmpty()) resolved else listOf(VideoSource(url = url, label = "ToonStream Embed", headers = ToonStreamProvider.SITE_HEADERS))
                            }
                            else -> listOf(VideoSource(url = url, label = "Embed / Custom URL"))
                        }
                        if (candidates.isEmpty() && isRootSiteUrl(url)) {
                            uiState = state.copy(
                                isExtractingUrl = false,
                                urlError = "Homepage link has no single video. Use /movie/{id} or /tv/{id}/{season}/{ep} (e.g. ${ToonStreamProvider.SITE_URL}/tv/1396/1/1) or a direct .m3u8 / .mp4 URL.",
                            )
                            return@launch
                        }
                        var played = false
                        var lastErr: String? = null
                        val distinctCandidates = candidates.distinctBy { it.url }
                        for ((idx, src) in distinctCandidates.withIndex()) {
                            val outcome = resolveSourceOutcome(src)
                            if (outcome.media != null) {
                                val expandedFirst = expandResolvedServerQualities(
                                    server = outcome.activeSource,
                                    primaryMedia = outcome.media,
                                    variants = outcome.variants,
                                )
                                resolvedSourcesFlow.value = expandedFirst
                                uiState = PlaybackOverlayState.Playing(
                                    media = outcome.media,
                                    activeSource = outcome.activeSource,
                                    allSources = expandedFirst,
                                    qualityVariants = outcome.variants,
                                    startPositionMs = initialPositionFor(request),
                                )
                                startBackgroundServerExtraction(distinctCandidates.drop(idx + 1))
                                played = true
                                break
                            }
                            lastErr = outcome.error
                        }
                        if (!played) {
                            uiState = state.copy(
                                isExtractingUrl = false,
                                urlError = lastErr ?: "No .m3u8, .mp4, or .mpd video stream detected.",
                            )
                        }
                    }
                },
                onOpenSources = onOpenSources,
                onClose = onDismiss,
            )
        }

        is PlaybackOverlayState.Playing -> {
            val switchToSource: (VideoSource, Long) -> Unit = { chosen, resumePosMs ->
                scope.launch {
                    val isDirectKnown = chosen.container == SourceContainer.HLS ||
                        chosen.container == SourceContainer.MP4 ||
                        MediaUrlClassifier.classifyDirectUrl(chosen.url) != null
                    if (isDirectKnown) {
                        val directMedia = ExtractedMedia(
                            url = chosen.url,
                            mediaType = guessMediaTypeForSource(chosen.url, chosen.container),
                            headers = chosen.headers.orEmpty(),
                            sourcePageUrl = state.media.sourcePageUrl,
                            subtitles = (chosen.subtitles + state.media.subtitles).distinctBy { it.url },
                        )
                        val siblings = resolvedSourcesFlow.value.filter {
                            it.label.equals(chosen.label, ignoreCase = true) && it.kind == chosen.kind
                        }
                        uiState = state.copy(
                            media = directMedia,
                            activeSource = chosen,
                            qualityVariants = siblings.ifEmpty { state.qualityVariants },
                            startPositionMs = resumePosMs.coerceAtLeast(0L),
                        )
                        return@launch
                    }
                    uiState = PlaybackOverlayState.Resolving("Switching to ${chosen.label}…")
                    val outcome = resolveSourceOutcome(chosen)
                    if (outcome.media != null) {
                        uiState = state.copy(
                            media = outcome.media,
                            activeSource = outcome.activeSource,
                            qualityVariants = outcome.variants,
                            startPositionMs = resumePosMs.coerceAtLeast(0L),
                        )
                    } else {
                        uiState = PlaybackOverlayState.NeedsStream(
                            reason = outcome.error ?: "Selected server did not expose a direct video stream.",
                            hasInstalledSources = true,
                        )
                    }
                }
            }
            val currentPool = resolvedSourcesFlow.value.ifEmpty { state.allSources }
            val nextSource = currentPool.firstOrNull {
                it.url != state.activeSource.url &&
                    !it.label.equals(state.activeSource.label, ignoreCase = true)
            } ?: currentPool.firstOrNull { it.url != state.activeSource.url }

            EpisodeExoPlayerOverlay(
                request = request,
                media = state.media,
                activeSource = state.activeSource,
                allSources = currentPool,
                liveSourcesFlow = resolvedSourcesFlow,
                loadingMoreFlow = extractingMoreFlow,
                qualityVariants = state.qualityVariants,
                startPositionMs = state.startPositionMs,
                onSwitchSource = switchToSource,
                onTryNextSource = nextSource?.let { next ->
                    { switchToSource(next, state.startPositionMs) }
                },
                onClose = {
                    backgroundResolveJob?.cancel()
                    onDismiss()
                },
            )
        }
    }
}

private fun isRootSiteUrl(url: String): Boolean {
    val clean = url.trim().substringBefore('?').substringBefore('#').trimEnd('/')
    return clean.equals(ToonStreamProvider.SITE_URL, ignoreCase = true) ||
        clean.equals(ToonStreamProvider.ALT_SITE_URL, ignoreCase = true) ||
        clean.equals("https://toonstream.us", ignoreCase = true)
}
