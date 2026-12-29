package com.example.core.extractor

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource

import com.example.core.models.Subtitle
import java.io.File
import java.util.Locale

/**
 * Reusable handoff helper that converts an [ExtractedMedia] result (URL, media type,
 * and preserved Referer / Origin / User-Agent / Cookie headers) into a Media3
 * [MediaItem] / [MediaSource] ready for an existing [ExoPlayer] instance without
 * replacing existing controls, track selection, subtitles, or resume logic.
 */
@OptIn(UnstableApi::class)
object ExoPlayerMediaSourceFactory {

    fun toPlayableUri(rawUrl: String): Uri {
        val trimmed = rawUrl.trim()
        return if (trimmed.startsWith("/")) {
            Uri.fromFile(File(trimmed))
        } else {
            Uri.parse(trimmed)
        }
    }

    fun subtitleMimeType(subtitle: Subtitle): String {
        val format = subtitle.format?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val path = subtitle.url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            format == "srt" || path.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            format == "ass" || format == "ssa" || path.endsWith(".ass") || path.endsWith(".ssa") ->
                MimeTypes.TEXT_SSA
            else -> MimeTypes.TEXT_VTT
        }
    }

    fun buildSubtitleConfiguration(subtitle: Subtitle): MediaItem.SubtitleConfiguration {
        val builder = MediaItem.SubtitleConfiguration.Builder(toPlayableUri(subtitle.url))
            .setMimeType(subtitleMimeType(subtitle))
            .setLanguage(subtitle.lang)
            .setLabel(subtitle.displayLabel)
        if (subtitle.isDefault) {
            builder.setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
        }
        return builder.build()
    }

    fun mimeTypeFor(mediaType: ExtractedMediaType): String = when (mediaType) {
        ExtractedMediaType.HLS -> MimeTypes.APPLICATION_M3U8
        ExtractedMediaType.DASH -> MimeTypes.APPLICATION_MPD
        ExtractedMediaType.MP4 -> MimeTypes.VIDEO_MP4
    }

    fun buildHttpDataSourceFactory(
        headers: Map<String, String>,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 15_000,
        allowCrossProtocolRedirects: Boolean = true,
    ): DefaultHttpDataSource.Factory {
        val userAgent = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }

        val requestProperties = LinkedHashMap<String, String>()
        headers.forEach { (key, value) ->
            if (!key.equals("User-Agent", ignoreCase = true) &&
                key.isNotBlank() &&
                value.isNotBlank()
            ) {
                requestProperties[key] = value
            }
        }

        return DefaultHttpDataSource.Factory().apply {
            setConnectTimeoutMs(connectTimeoutMs)
            setReadTimeoutMs(readTimeoutMs)
            setAllowCrossProtocolRedirects(allowCrossProtocolRedirects)
            if (userAgent != null) {
                setUserAgent(userAgent)
            }
            if (requestProperties.isNotEmpty()) {
                setDefaultRequestProperties(requestProperties)
            }
        }
    }

    fun buildMediaItem(
        extracted: ExtractedMedia,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
    ): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(toPlayableUri(extracted.url))
            .setMimeType(mimeTypeFor(extracted.mediaType))
        if (subtitleConfigurations.isNotEmpty()) {
            builder.setSubtitleConfigurations(subtitleConfigurations)
        }
        return builder.build()
    }

    fun buildMediaSource(
        context: Context,
        extracted: ExtractedMedia,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
    ): MediaSource {
        val httpFactory = buildHttpDataSourceFactory(extracted.headers)
        val dataSourceFactory: DataSource.Factory = DefaultDataSource.Factory(context, httpFactory)
        val baseItem = buildMediaItem(extracted, emptyList())

        val baseSource: MediaSource = when (extracted.mediaType) {
            ExtractedMediaType.HLS -> HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(baseItem)

            ExtractedMediaType.DASH -> DashMediaSource.Factory(dataSourceFactory)
                .createMediaSource(baseItem)

            ExtractedMediaType.MP4 -> ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(baseItem)
        }

        if (subtitleConfigurations.isEmpty()) {
            return baseSource
        }

        val subHttpFactory = buildHttpDataSourceFactory(
            headers = extracted.headers.filterKeys { k ->
                k.equals("User-Agent", ignoreCase = true)
            },
        )
        val subDataSourceFactory: DataSource.Factory = DefaultDataSource.Factory(context, subHttpFactory)
        val singleSampleFactory = SingleSampleMediaSource.Factory(subDataSourceFactory)
            .setTreatLoadErrorsAsEndOfStream(true)

        val mergedSources = ArrayList<MediaSource>(1 + subtitleConfigurations.size).apply {
            add(baseSource)
            for (subConfig in subtitleConfigurations) {
                add(singleSampleFactory.createMediaSource(subConfig, androidx.media3.common.C.TIME_UNSET))
            }
        }
        return MergingMediaSource(*mergedSources.toTypedArray())
    }

    /**
     * Loads [extracted] into the caller's existing [ExoPlayer] while preserving resume
     * position (`startPositionMs`) and optional external subtitle configurations.
     */
    fun prepareInExistingPlayer(
        player: ExoPlayer,
        context: Context,
        extracted: ExtractedMedia,
        startPositionMs: Long = 0L,
        playWhenReady: Boolean = true,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
    ) {
        val mediaSource = buildMediaSource(
            context = context,
            extracted = extracted,
            subtitleConfigurations = subtitleConfigurations,
        )
        if (startPositionMs > 0L) {
            player.setMediaSource(mediaSource, startPositionMs)
        } else {
            player.setMediaSource(mediaSource)
        }
        player.playWhenReady = playWhenReady
        player.prepare()
    }
}
