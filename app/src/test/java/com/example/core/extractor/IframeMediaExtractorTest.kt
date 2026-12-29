package com.example.core.extractor

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ApplicationProvider
import com.example.core.download.DownloadRecord
import com.example.core.download.DownloadStatus
import com.example.core.models.Episode
import com.example.core.models.SourceContainer
import com.example.core.models.Subtitle
import com.example.core.playback.HistoryEntry
import com.example.features.player.findDownloadedRecordForEpisode
import com.example.features.player.guessMediaTypeForSource
import com.example.features.player.historyEntryToPlaybackRequest
import com.example.features.player.isLocalPlayableUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IframeMediaExtractorTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `classifies direct m3u8 mp4 and mpd urls ignoring query and case`() {
        assertEquals(
            ExtractedMediaType.HLS,
            MediaUrlClassifier.classifyDirectUrl("https://cdn.example.com/hls/master.M3U8?token=abc#t=10"),
        )
        assertEquals(
            ExtractedMediaType.MP4,
            MediaUrlClassifier.classifyDirectUrl("https://cdn.example.com/video/1080p.mp4?expires=123"),
        )
        assertEquals(
            ExtractedMediaType.DASH,
            MediaUrlClassifier.classifyDirectUrl("https://cdn.example.com/dash/manifest.mpd?session=xyz"),
        )
        assertNull(
            MediaUrlClassifier.classifyDirectUrl("https://cdn.example.com/hls/seg_001.ts"),
        )
        assertNull(
            MediaUrlClassifier.classifyDirectUrl("https://cdn.example.com/assets/poster.jpg"),
        )
    }

    @Test
    fun `ignores ads trackers and static assets`() {
        assertTrue(MediaUrlClassifier.isAdOrTrackerUrl("https://googleads.g.doubleclick.net/pagead/ads.mp4"))
        assertTrue(MediaUrlClassifier.isAdOrTrackerUrl("https://cdn.adsterra.com/vast.xml"))
        assertTrue(MediaUrlClassifier.isAdOrTrackerUrl("https://example.org/video/preroll/ad.mp4"))
        assertFalse(MediaUrlClassifier.isAdOrTrackerUrl("https://stream.example.org/anime/ep1/index.m3u8"))

        assertNull(MediaUrlClassifier.classifyDirectUrl("https://googleads.g.doubleclick.net/ad.mp4"))
        assertTrue(MediaUrlClassifier.isIgnoredStaticAsset("https://example.org/styles/main.css?v=2"))
        assertTrue(MediaUrlClassifier.isIgnoredStaticAsset("https://example.org/subs/en.vtt"))
    }

    @Test
    fun `preserves referer origin user-agent and cookies`() {
        val headers = MediaUrlClassifier.buildPreservedHeaders(
            streamUrl = "https://edge01.streamhost.example/hls/master.m3u8",
            requestHeaders = mapOf(
                "referer" to "https://embed.provider.example:8443/e/123",
                "X-Custom" to "val",
            ),
            activeFrameUrl = "https://fallback.example/embed",
            userAgent = "CustomAgent/1.0",
            cookies = "cf_clearance=ok",
            initialHeaders = mapOf("Accept-Language" to "en-US"),
        )

        assertEquals("https://embed.provider.example:8443/e/123", headers["Referer"])
        assertEquals("https://embed.provider.example:8443", headers["Origin"])
        assertEquals("CustomAgent/1.0", headers["User-Agent"])
        assertEquals("cf_clearance=ok", headers["Cookie"])
        assertEquals("val", headers["X-Custom"])
        assertEquals("en-US", headers["Accept-Language"])
    }

    @Test
    fun `resolves nested iframe urls safely and skips ads and blank schemes`() {
        val resolved = MediaUrlClassifier.resolveNestedIframeUrls(
            parentUrl = "https://toonstream.example/watch/ep-1",
            rawCandidates = listOf(
                "about:blank",
                "javascript:void(0)",
                "//player.example/embed/99",
                "/mirror/frame2.html",
                "https://doubleclick.net/adframe.html",
                "https://toonstream.example/watch/ep-1",
            ),
            visited = setOf("https://toonstream.example/watch/ep-1"),
        )

        assertEquals(
            listOf(
                "https://player.example/embed/99",
                "https://toonstream.example/mirror/frame2.html",
            ),
            resolved,
        )
    }

    @Test
    fun `parses escaped dom inspection json from WebView evaluateJavascript`() {
        val extractor = IframeMediaExtractor(context)
        val escaped = "\"{\\\"videos\\\":[\\\"https://cdn.example/video.m3u8\\\"],\\\"iframes\\\":[\\\"/embed/2\\\"]}\""
        val parsed = extractor.parseDomInspection(escaped)
        assertEquals(listOf("https://cdn.example/video.m3u8"), parsed.videoUrls)
        assertEquals(listOf("/embed/2"), parsed.iframeUrls)
    }

    @Test
    fun `extractResult fast-paths direct stream url and preserves headers`() = runBlocking {
        val extractor = IframeMediaExtractor(context)
        val result = extractor.extractResult(
            inputUrl = "https://media.example.com/streams/ep01/master.m3u8?token=123",
            config = ExtractorConfig(
                userAgent = "TestUA/2.0",
                initialHeaders = mapOf("Referer" to "https://embed.example.com/player"),
            ),
        )

        assertTrue(result is ExtractionResult.Success)
        val media = (result as ExtractionResult.Success).media
        assertEquals(ExtractedMediaType.HLS, media.mediaType)
        assertEquals("https://embed.example.com/player", media.headers["Referer"])
        assertEquals("https://embed.example.com", media.headers["Origin"])
        assertEquals("TestUA/2.0", media.headers["User-Agent"])

        val videoSource = media.toVideoSource(quality = "1080p", label = "HLS")
        assertEquals(SourceContainer.HLS, videoSource.container)
        assertEquals("1080p", videoSource.quality)
        assertEquals("https://embed.example.com/player", videoSource.headers?.get("Referer"))
    }

    @Test
    fun `extractResult rejects non-http urls cleanly`() = runBlocking {
        val extractor = IframeMediaExtractor(context)
        val result = extractor.extractResult("javascript:alert(1)")
        assertTrue(result is ExtractionResult.Error)
        assertEquals(ExtractionErrorReason.INVALID_URL, (result as ExtractionResult.Error).reason)
    }

    @Test
    fun `cancellation propagates cleanly when extraction coroutine is cancelled`() = runBlocking {
        val extractor = IframeMediaExtractor(context)
        val job = async {
            extractor.extract("https://example.com/embed/slow")
        }
        job.cancel()
        var cancelled = false
        try {
            job.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `ExoPlayerMediaSourceFactory builds typed MediaSource and prepares existing ExoPlayer`() {
        val hlsMedia = ExtractedMedia(
            url = "https://cdn.example.com/stream/master.m3u8",
            mediaType = ExtractedMediaType.HLS,
            headers = mapOf(
                "Referer" to "https://embed.example.com/",
                "Origin" to "https://embed.example.com",
                "User-Agent" to "TestUA/3.0",
            ),
            sourcePageUrl = "https://embed.example.com/1",
        )
        val dashMedia = hlsMedia.copy(
            url = "https://cdn.example.com/stream/manifest.mpd",
            mediaType = ExtractedMediaType.DASH,
        )
        val mp4Media = hlsMedia.copy(
            url = "https://cdn.example.com/stream/video.mp4",
            mediaType = ExtractedMediaType.MP4,
        )

        val hlsItem = ExoPlayerMediaSourceFactory.buildMediaItem(
            hlsMedia,
            subtitleConfigurations = listOf(
                MediaItem.SubtitleConfiguration.Builder(Uri.parse("https://cdn.example.com/subs/en.vtt"))
                    .setMimeType(MimeTypes.TEXT_VTT)
                    .setLanguage("en")
                    .build(),
            ),
        )
        assertEquals(MimeTypes.APPLICATION_M3U8, hlsItem.localConfiguration?.mimeType)
        assertEquals(1, hlsItem.localConfiguration?.subtitleConfigurations?.size)

        assertTrue(ExoPlayerMediaSourceFactory.buildMediaSource(context, hlsMedia) is HlsMediaSource)
        assertTrue(
            ExoPlayerMediaSourceFactory.buildMediaSource(
                context,
                hlsMedia,
                subtitleConfigurations = hlsItem.localConfiguration?.subtitleConfigurations.orEmpty(),
            ) is androidx.media3.exoplayer.source.MergingMediaSource,
        )
        assertTrue(ExoPlayerMediaSourceFactory.buildMediaSource(context, dashMedia) is DashMediaSource)
        assertTrue(ExoPlayerMediaSourceFactory.buildMediaSource(context, mp4Media) is ProgressiveMediaSource)

        val player = ExoPlayer.Builder(context).build()
        try {
            ExoPlayerMediaSourceFactory.prepareInExistingPlayer(
                player = player,
                context = context,
                extracted = hlsMedia,
                startPositionMs = 45_000L,
                playWhenReady = false,
            )
            assertEquals(1, player.mediaItemCount)
            assertFalse(player.playWhenReady)
            assertEquals(
                Uri.parse("https://cdn.example.com/stream/master.m3u8"),
                player.currentMediaItem?.localConfiguration?.uri,
            )
        } finally {
            player.release()
        }
    }

    @Test
    fun `ExoPlayerMediaSourceFactory converts local file paths and subtitles cleanly`() {
        val localUri = ExoPlayerMediaSourceFactory.toPlayableUri("/storage/emulated/0/Movies/ep1.mp4")
        assertEquals("file", localUri.scheme)
        assertEquals("/storage/emulated/0/Movies/ep1.mp4", localUri.path)

        val srtConfig = ExoPlayerMediaSourceFactory.buildSubtitleConfiguration(
            Subtitle(
                url = "/data/user/0/com.example/files/ep1.srt",
                lang = "en",
                label = "English",
                isDefault = true,
            ),
        )
        assertEquals("file", srtConfig.uri.scheme)
        assertEquals(MimeTypes.APPLICATION_SUBRIP, srtConfig.mimeType)
        assertEquals("en", srtConfig.language)
    }

    @Test
    fun `playback coordinator helpers map history entries and match finished downloads`() {
        val entry = HistoryEntry(
            sourceId = "stremio-1",
            showId = "show-42",
            showTitle = "Demo Show",
            showUrl = "https://example.com/show/42",
            category = "sub",
            episodeId = "ep-3",
            episodeNumber = 3.0,
            episodeUrl = "https://example.com/watch/42/3",
            positionMs = 123_000L,
            durationMs = 1_400_000L,
            updatedAt = 1000L,
        )
        val req = historyEntryToPlaybackRequest(entry)
        assertEquals("Demo Show", req.item.title)
        assertEquals("ep-3", req.episode.id)
        assertEquals(123_000L, req.initialPositionMs)

        val ep = Episode(id = "ep-3", title = "Episode 3", number = 3.0, url = "https://example.com/watch/42/3")
        val doneRec = DownloadRecord(
            id = "dl-1",
            sourceId = "stremio-1",
            showId = "show-42",
            showTitle = "Demo Show",
            showUrl = "https://example.com/show/42",
            episodeId = "ep-3",
            episodeUrl = "https://example.com/watch/42/3",
            episodeNumber = 3.0,
            episodeTitle = "Episode 3",
            category = "sub",
            quality = "1080p",
            status = DownloadStatus.DONE,
            filePath = "/data/local/ep3.mp4",
            createdAt = 1L,
        )
        val matched = findDownloadedRecordForEpisode(listOf(doneRec), "stremio-1", "show-42", ep)
        assertEquals("dl-1", matched?.id)
        assertTrue(isLocalPlayableUrl("/data/local/ep3.mp4"))
        assertEquals(ExtractedMediaType.MP4, guessMediaTypeForSource("/data/local/ep3.mp4", SourceContainer.UNKNOWN))
    }
}
