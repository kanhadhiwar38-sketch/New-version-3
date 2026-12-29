package com.example.features.player

import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.example.core.di.sl
import com.example.core.extractor.ExoPlayerMediaSourceFactory
import com.example.core.extractor.ExtractedMedia
import com.example.core.models.Episode
import com.example.core.models.MediaItem
import com.example.core.models.VideoSource
import com.example.core.playback.HistoryEntry
import com.example.core.playback.ResumeStore
import com.example.core.playback.WatchHistory
import com.example.core.privacy.IncognitoMode
import com.example.core.theme.AppColors
import com.example.core.theme.AppText
import com.example.core.ui.MirrorSheet
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
internal fun NoStreamFallbackScreen(
    item: MediaItem,
    episode: Episode,
    reason: String,
    customUrl: String,
    onCustomUrlChange: (String) -> Unit,
    urlError: String?,
    isExtracting: Boolean,
    onExtractAndPlay: () -> Unit,
    onOpenSources: () -> Unit,
    onClose: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AppColors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("playback_fallback_close"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = AppColors.textPrimary,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = AppText.headline.copy(color = AppColors.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (episode.title.isNotBlank()) {
                        Text(
                            text = episode.title,
                            style = AppText.caption.copy(color = AppColors.textSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))

            Surface(
                color = AppColors.surface,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text(
                        text = "Unable to load stream automatically",
                        style = AppText.headline.copy(color = AppColors.textPrimary),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = reason,
                        style = AppText.body.copy(color = AppColors.textSecondary),
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onOpenSources,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.surface2,
                            contentColor = AppColors.textPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("playback_open_sources"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Extension,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Open Sources")
                    }

                    Spacer(Modifier.height(20.dp))
                    HorizontalDivider(color = AppColors.hairline)
                    Spacer(Modifier.height(20.dp))

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Link,
                            contentDescription = null,
                            tint = AppColors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Play from iframe / embed or video URL",
                            style = AppText.body.copy(
                                color = AppColors.textPrimary,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = customUrl,
                        onValueChange = onCustomUrlChange,
                        singleLine = true,
                        placeholder = {
                            Text(
                                "https://.../embed/... or .m3u8 / .mp4",
                                color = AppColors.textTertiary,
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = AppColors.textPrimary,
                            unfocusedTextColor = AppColors.textPrimary,
                            focusedBorderColor = AppColors.accent,
                            unfocusedBorderColor = AppColors.hairline,
                            cursorColor = AppColors.accent,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("playback_custom_url_input"),
                    )
                    if (!urlError.isNullOrBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = urlError,
                            style = AppText.caption.copy(color = AppColors.accent),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = onExtractAndPlay,
                        enabled = !isExtracting,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("playback_extract_and_play"),
                    ) {
                        if (isExtracting) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Extracting stream…")
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Extract & Play")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun EpisodeExoPlayerOverlay(
    request: PlaybackRequest,
    media: ExtractedMedia,
    activeSource: VideoSource,
    allSources: List<VideoSource>,
    liveSourcesFlow: StateFlow<List<VideoSource>>? = null,
    loadingMoreFlow: StateFlow<Boolean>? = null,
    qualityVariants: List<VideoSource> = emptyList(),
    startPositionMs: Long,
    onSwitchSource: (VideoSource, Long) -> Unit,
    onTryNextSource: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val player = remember(context) { ExoPlayer.Builder(context).build() }
    val saveScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val liveSources by liveSourcesFlow?.collectAsStateWithLifecycle()
        ?: remember(allSources) { mutableStateOf(allSources) }
    val loadingMore by loadingMoreFlow?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(false) }

    var showMirrors by remember { mutableStateOf(false) }
    var showQualitySheet by remember { mutableStateOf(false) }
    var showSubtitleSheet by remember { mutableStateOf(false) }
    var selectedQualityLabel by remember(activeSource.url) {
        mutableStateOf(activeSource.quality?.takeIf { it.isNotBlank() } ?: "Auto")
    }
    var qualityOptions by remember(qualityVariants) {
        mutableStateOf(extractPlayerQualityOptions(player, qualityVariants))
    }
    var subtitleOptions by remember { mutableStateOf(extractPlayerSubtitleOptions(player)) }
    var playbackError by remember { mutableStateOf<String?>(null) }
    var playbackState by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var hasStartedPlayback by remember(media.url, activeSource.url) { mutableStateOf(false) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    fun persistProgress(flush: Boolean) {
        if (IncognitoMode.on) return
        val durationMs = player.duration.takeIf { it > 0L } ?: 0L
        val positionMs = player.currentPosition.coerceAtLeast(0L)
        if (positionMs <= 0L && durationMs <= 0L) return

        val resumeStore = sl.getOrNull<ResumeStore>()
        val watchHistory = sl.getOrNull<WatchHistory>()
        val showKey = request.item.url.ifBlank { request.item.id }

        saveScope.launch {
            runCatching {
                resumeStore?.save(
                    sourceId = request.item.sourceId,
                    showId = showKey,
                    episodeId = request.episode.id,
                    positionMs = positionMs,
                    durationMs = durationMs,
                )
            }
            runCatching {
                watchHistory?.save(
                    HistoryEntry(
                        sourceId = request.item.sourceId,
                        showId = request.item.id,
                        showTitle = request.item.title,
                        cover = request.item.cover,
                        coverHeaders = request.item.coverHeaders,
                        showUrl = request.item.url,
                        category = request.category,
                        episodeId = request.episode.id,
                        episodeNumber = request.episode.number,
                        episodeUrl = request.episode.url,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        updatedAt = System.currentTimeMillis(),
                        malId = request.item.malId,
                    ),
                    flush = flush,
                )
            }
        }
    }

    LaunchedEffect(media, activeSource, reloadNonce) {
        playbackError = null
        hasStartedPlayback = false
        playbackState = Player.STATE_BUFFERING
        val subtitles = (activeSource.subtitles + media.subtitles)
            .distinctBy { it.url }
            .map { ExoPlayerMediaSourceFactory.buildSubtitleConfiguration(it) }
        val wasPlaying = player.playWhenReady
        ExoPlayerMediaSourceFactory.prepareInExistingPlayer(
            player = player,
            context = context,
            extracted = media,
            startPositionMs = startPositionMs,
            playWhenReady = if (startPositionMs > 0L) wasPlaying || true else true,
            subtitleConfigurations = subtitles,
        )

        var stalledMs = 0L
        while (playbackError == null && !hasStartedPlayback) {
            delay(500L)
            val dur = player.duration
            val pos = player.currentPosition
            if ((dur > 0L && player.playbackState == Player.STATE_READY) || pos > 0L) {
                hasStartedPlayback = true
                break
            }
            if (player.playbackState == Player.STATE_ENDED && dur <= 0L && pos <= 0L) {
                playbackError = "Stream returned no playable video segments (00:00)."
                break
            }
            if (player.playWhenReady) {
                stalledMs += 500L
                if (stalledMs >= 12_000L) {
                    playbackError = "Stream stalled at 00:00 without loading video. Switch server or retry."
                    break
                }
            }
        }
    }

    LaunchedEffect(player) {
        while (true) {
            delay(10_000L)
            if (player.isPlaying) {
                persistProgress(flush = false)
            }
        }
    }

    DisposableEffect(player, qualityVariants) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                qualityOptions = extractPlayerQualityOptions(player, qualityVariants)
                subtitleOptions = extractPlayerSubtitleOptions(player)
            }

            override fun onPlaybackStateChanged(state: Int) {
                playbackState = state
                if (state == Player.STATE_READY) {
                    qualityOptions = extractPlayerQualityOptions(player, qualityVariants)
                    subtitleOptions = extractPlayerSubtitleOptions(player)
                    if (player.duration > 0L) {
                        hasStartedPlayback = true
                    }
                } else if (state == Player.STATE_ENDED && player.duration <= 0L && player.currentPosition <= 0L) {
                    playbackError = "Stream returned no playable video segments (00:00)."
                }
            }

            override fun onRenderedFirstFrame() {
                hasStartedPlayback = true
            }

            override fun onPlayerError(error: PlaybackException) {
                playbackError = error.localizedMessage ?: "Playback failed (${error.errorCodeName})"
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    hasStartedPlayback = true
                } else {
                    persistProgress(flush = true)
                }
            }
        }
        player.addListener(listener)
        onDispose {
            persistProgress(flush = true)
            player.removeListener(listener)
            player.release()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    useController = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setShowSubtitleButton(true)
                    this.player = player
                }
            },
            update = { view ->
                if (view.player !== player) {
                    view.player = player
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = {
                    persistProgress(flush = true)
                    onClose()
                },
                modifier = Modifier.testTag("player_close_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Exit player",
                    tint = Color.White,
                )
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
                Text(
                    text = request.item.title,
                    style = AppText.body.copy(
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (request.episode.title.isNotBlank()) {
                    Text(
                        text = request.episode.title,
                        style = AppText.caption.copy(color = Color.White.copy(alpha = 0.78f)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Surface(
                color = Color.White.copy(alpha = 0.14f),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = "${media.mediaType.name} · $selectedQualityLabel",
                    style = AppText.caption.copy(
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    ),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            if (qualityOptions.size > 1) {
                IconButton(
                    onClick = {
                        qualityOptions = extractPlayerQualityOptions(player, qualityVariants)
                        showQualitySheet = true
                    },
                    modifier = Modifier.testTag("player_quality_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.HighQuality,
                        contentDescription = "Select video quality ($selectedQualityLabel)",
                        tint = Color.White,
                    )
                }
            }
            if (subtitleOptions.size > 1) {
                IconButton(
                    onClick = {
                        subtitleOptions = extractPlayerSubtitleOptions(player)
                        showSubtitleSheet = true
                    },
                    modifier = Modifier.testTag("player_subtitles_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ClosedCaption,
                        contentDescription = "Select subtitles",
                        tint = Color.White,
                    )
                }
            }
            IconButton(
                onClick = { showMirrors = true },
                modifier = Modifier.testTag("player_mirrors_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SwapHoriz,
                    contentDescription = "Switch server or quality",
                    tint = Color.White,
                )
            }
        }

        if (playbackError == null && playbackState == Player.STATE_BUFFERING && !hasStartedPlayback) {
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 66.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = AppColors.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Loading stream… (${activeSource.label})",
                        style = AppText.caption.copy(color = Color.White),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        playbackError?.let { msg ->
            Surface(
                color = AppColors.surface.copy(alpha = 0.94f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 420.dp),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Playback issue",
                        style = AppText.headline.copy(color = AppColors.textPrimary),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = msg,
                        style = AppText.caption.copy(color = AppColors.textSecondary),
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { reloadNonce++ }) {
                            Text("Retry", color = AppColors.textPrimary)
                        }
                        if (onTryNextSource != null) {
                            Button(
                                onClick = onTryNextSource,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AppColors.accent,
                                    contentColor = Color.White,
                                ),
                            ) {
                                Text("Next Server")
                            }
                        }
                        if (liveSources.isNotEmpty() || allSources.isNotEmpty()) {
                            OutlinedButton(onClick = { showMirrors = true }) {
                                Text("Servers", color = AppColors.textPrimary)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMirrors) {
        MirrorSheet(
            episodeLabel = request.episode.title.ifBlank { request.item.title },
            initialSources = liveSources.ifEmpty { allSources },
            liveSourcesFlow = liveSourcesFlow,
            loadingMoreFlow = loadingMoreFlow,
            lastUsedLabel = activeSource.label,
            onSelect = { chosen ->
                showMirrors = false
                onSwitchSource(chosen, player.currentPosition.coerceAtLeast(0L))
            },
            onDismiss = { showMirrors = false },
        )
    }
    if (showQualitySheet) {
        QualityPickerSheet(
            options = qualityOptions,
            selectedLabel = selectedQualityLabel,
            onSelect = { chosen ->
                selectedQualityLabel = chosen.label
                showQualitySheet = false
                applyQualitySelection(player, chosen, activeSource, onSwitchSource)
            },
            onDismiss = { showQualitySheet = false },
        )
    }
    if (showSubtitleSheet) {
        SubtitlePickerSheet(
            options = subtitleOptions,
            onSelect = { chosen ->
                showSubtitleSheet = false
                applySubtitleSelection(player, chosen)
                subtitleOptions = extractPlayerSubtitleOptions(player)
            },
            onDismiss = { showSubtitleSheet = false },
        )
    }
}
