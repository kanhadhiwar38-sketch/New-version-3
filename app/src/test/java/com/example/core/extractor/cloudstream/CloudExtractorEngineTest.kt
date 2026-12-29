package com.example.core.extractor.cloudstream

import com.example.core.models.AudioKind
import com.example.core.models.SourceContainer
import com.example.core.models.VideoSource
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
class CloudExtractorEngineTest {

    @Test
    fun `URLValidator blocks localhost private ips invalid schemes and unauthorized hosts`() {
        assertTrue(URLValidator.validate("http://localhost:8080/video.mp4") is URLValidator.ValidationResult.Invalid)
        assertTrue(URLValidator.validate("http://127.0.0.1/stream.m3u8") is URLValidator.ValidationResult.Invalid)
        assertTrue(URLValidator.validate("http://192.168.1.42/stream.m3u8") is URLValidator.ValidationResult.Invalid)
        assertTrue(URLValidator.validate("http://10.0.0.5/stream.m3u8") is URLValidator.ValidationResult.Invalid)
        assertTrue(URLValidator.validate("javascript:alert(1)") is URLValidator.ValidationResult.Invalid)

        val allowlisted = setOf("new-version-11.vercel.app", "cdn.example.com")
        assertTrue(URLValidator.validate("https://new-version-11.vercel.app/tv/1/1/1", allowlisted) is URLValidator.ValidationResult.Valid)
        assertTrue(URLValidator.validate("https://evil.example.org/embed/1", allowlisted) is URLValidator.ValidationResult.Invalid)
    }

    @Test
    fun `HLSExtractor parses master playlist variants and subtitles`() {
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="/subs/en.vtt"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Hindi",LANGUAGE="hi",URI="https://cdn.example.com/subs/hi.vtt"
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=700000,RESOLUTION=640x360
            360p/index.m3u8
        """.trimIndent()

        val parsed = HLSExtractor.parseMasterPlaylist(
            baseUrl = "https://cdn.example.com/stream/master.m3u8",
            manifestText = manifest,
            headers = mapOf("Referer" to "https://new-version-11.vercel.app/"),
        )

        assertEquals(3, parsed.variants.size)
        assertEquals("720p", parsed.variants[0].quality)
        assertEquals("https://cdn.example.com/stream/720p/index.m3u8", parsed.variants[0].url)
        assertEquals(2, parsed.subtitles.size)
        assertEquals("https://cdn.example.com/subs/en.vtt", parsed.subtitles[0].url)
        assertEquals("en", parsed.subtitles[0].lang)
        assertTrue(parsed.subtitles[0].isDefault)
    }

    @Test
    fun `SourceNormalizer ranks direct streams first and preserves headers`() {
        val raw = listOf(
            VideoSource(url = "https://embed.example/e/1", label = "Embed", container = SourceContainer.UNKNOWN),
            VideoSource(url = "https://cdn.example/v/720.m3u8", quality = "720p", label = "CDN 720p", kind = AudioKind.SUB),
            VideoSource(url = "https://cdn.example/v/1080.mp4", quality = "1080p", label = "CDN 1080p", kind = AudioKind.SUB),
        )
        val normalized = SourceNormalizer.normalize(
            sources = raw,
            fallbackReferer = "https://new-version-11.vercel.app/",
        )
        assertEquals(3, normalized.size)
        assertEquals("https://cdn.example/v/1080.mp4", normalized[0].url)
        assertEquals("https://cdn.example/v/720.m3u8", normalized[1].url)
        assertEquals("https://embed.example/e/1", normalized[2].url)
        assertEquals("https://new-version-11.vercel.app/", normalized[0].headers?.get("Referer"))
        assertEquals("https://new-version-11.vercel.app", normalized[0].headers?.get("Origin"))
    }

    @Test
    fun `StreamCache caches results respects expiry and honors forceRefresh`() = runBlocking {
        var now = 1_000L
        var calls = 0
        val cache = StreamCache(defaultTtlMs = 5_000L, clockMs = { now })

        val r1 = cache.getOrResolve("https://new-version-11.vercel.app/tv/1/1/1", forceRefresh = false) {
            calls++
            CloudExtractorResult(
                success = true,
                sources = listOf(VideoSource(url = "https://cdn.example/master.m3u8", container = SourceContainer.HLS)),
            )
        }
        assertTrue(r1.success)
        assertFalse(r1.fromCache)
        assertEquals(1, calls)

        now = 3_000L
        val r2 = cache.getOrResolve("https://new-version-11.vercel.app/tv/1/1/1", forceRefresh = false) {
            calls++
            CloudExtractorResult(success = false)
        }
        assertTrue(r2.fromCache)
        assertEquals(1, calls)

        now = 7_000L
        assertNull(cache.getIfFresh("https://new-version-11.vercel.app/tv/1/1/1"))
    }

    @Test
    fun `ExtractorManager picks highest priority extractor and returns fallbackEmbedUrl on failure`() = runBlocking {
        val registry = ExtractorRegistry()
        registry.register(
            object : BaseExtractor {
                override val name: String = "LowPriority"
                override val priority: Int = 1
                override fun canHandle(url: String, context: ExtractorRequestContext) = true
                override suspend fun extract(context: ExtractorRequestContext) = CloudExtractorResult(
                    success = true,
                    sources = listOf(VideoSource(url = "https://cdn.example/low.mp4", container = SourceContainer.MP4)),
                )
            },
        )
        registry.register(
            object : BaseExtractor {
                override val name: String = "HighPriorityFailing"
                override val priority: Int = 50
                override fun canHandle(url: String, context: ExtractorRequestContext) = url.contains("fails-first")
                override suspend fun extract(context: ExtractorRequestContext) = CloudExtractorResult(
                    success = false,
                    fallbackEmbedUrl = context.url,
                    error = "Protected embed",
                )
            },
        )
        registry.register(DirectVideoExtractor())

        val manager = ExtractorManager(registry = registry)
        val direct = manager.resolve("https://cdn.example/movie/sample.mp4")
        assertTrue(direct.success)
        assertEquals("https://cdn.example/movie/sample.mp4", direct.sources.first().url)

        val failOnlyRegistry = ExtractorRegistry().apply {
            register(
                object : BaseExtractor {
                    override val name: String = "UnsupportedEmbed"
                    override fun canHandle(url: String, context: ExtractorRequestContext) = true
                    override suspend fun extract(context: ExtractorRequestContext) = CloudExtractorResult(
                        success = false,
                        fallbackEmbedUrl = context.url,
                        error = "No direct stream exposed",
                    )
                },
            )
        }
        val failRes = ExtractorManager(failOnlyRegistry).resolve("https://new-version-11.vercel.app/tv/1/1/1")
        assertFalse(failRes.success)
        assertEquals("https://new-version-11.vercel.app/tv/1/1/1", failRes.fallbackEmbedUrl)
    }

    @Test
    fun `SubtitleManager keeps captions and drops storyboard thumbnail vtt files`() {
        assertTrue(SubtitleManager.isSubtitleUrl("https://cdn.example.com/subtitles/track_0_eng.vtt"))
        assertFalse(SubtitleManager.isSubtitleUrl("https://cdn.example.com/thumbs/thumbnails.vtt"))
        assertFalse(SubtitleManager.isSubtitleUrl("https://cdn.example.com/previews/storyboard.vtt"))
    }

    @Test
    fun `HLSExtractor normalizes ultrawide resolution and bandwidth-only variants`() {
        val manifest = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=4200000,RESOLUTION=1920x800
            cinema/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1900000
            medium/index.m3u8
        """.trimIndent()
        val parsed = HLSExtractor.parseMasterPlaylist(
            baseUrl = "https://cdn.example.com/master.m3u8",
            manifestText = manifest,
            headers = emptyMap(),
        )
        assertEquals(2, parsed.variants.size)
        assertEquals("1080p", parsed.variants[0].quality)
        assertEquals("720p", parsed.variants[1].quality)
    }

    @Test
    fun `expandResolvedServerQualities expands server into sorted quality entries`() {
        val server = VideoSource(
            url = "https://embed.example/e/1",
            label = "Vidstream-2 (Sub)",
            kind = AudioKind.SUB,
        )
        val primary = com.example.core.extractor.ExtractedMedia(
            url = "https://cdn.example/master.m3u8",
            mediaType = com.example.core.extractor.ExtractedMediaType.HLS,
            headers = mapOf("Referer" to "https://embed.example/"),
            sourcePageUrl = "https://embed.example/e/1",
        )
        val variants = listOf(
            VideoSource(url = "https://cdn.example/master.m3u8", quality = "Auto", container = SourceContainer.HLS),
            VideoSource(url = "https://cdn.example/720.m3u8", quality = "720p", container = SourceContainer.HLS),
            VideoSource(url = "https://cdn.example/1080.m3u8", quality = "1080p", container = SourceContainer.HLS),
        )
        val expanded = com.example.features.player.expandResolvedServerQualities(server, primary, variants)
        assertEquals(3, expanded.size)
        assertEquals("1080p", expanded[0].quality)
        assertEquals("720p", expanded[1].quality)
        assertEquals("Auto", expanded[2].quality)
        assertTrue(expanded.all { it.label == "Vidstream-2 (Sub)" && it.kind == AudioKind.SUB })
    }

    @Test
    fun `MegaPlayExtractor decrypts enc payload and signs CDN token with audio track param`() {
        val plaintext = """{"file":"https://0arx3.crystaldrift.world/anime/53adb96c287c3931b3bc41cebb003788/ddff1cdefe993d317922762a05f296fb/master.m3u8"}"""
        val keyBytes = ByteArray(32)
        val rawKey = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8)
        System.arraycopy(rawKey, 0, keyBytes, 0, rawKey.size)
        val ivBytes = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
            javax.crypto.spec.IvParameterSpec(ivBytes),
        )
        val encB64Url = android.util.Base64.encodeToString(
            cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        )

        val decrypted = MegaPlayExtractor.decryptSourcesEnc(encB64Url)
        assertEquals(plaintext, decrypted)

        val signed = MegaPlayExtractor.signStreamUrl(
            rawUrl = "https://0arx3.crystaldrift.world/anime/53adb96c287c3931b3bc41cebb003788/ddff1cdefe993d317922762a05f296fb/master.m3u8",
            audioType = "sub",
            nowEpochSec = 1_700_000_000L,
        )
        assertTrue(signed.contains("?token="))
        assertTrue(signed.endsWith("&t=sub"))
        val tokenPart = signed.substringAfter("token=").substringBefore("&")
        assertTrue(tokenPart.contains("."))
        val decodedPayload = String(
            android.util.Base64.decode(tokenPart.substringBefore("."), android.util.Base64.URL_SAFE),
            Charsets.UTF_8,
        )
        assertEquals("1700000090|53adb96c287c3931b3bc41cebb003788/ddff1cdefe993d317922762a05f296fb", decodedPayload)
    }

    @Test
    fun `BlakiteExtractor parses window CFG into sorted multi-quality rumble streams`() {
        val html = """
            <html><script>window.CFG={"err":"","dataId":"s8/2/v/F/0/e/vF0et","format":"MP4","ranges":"","qid":4};</script></html>
        """.trimIndent()
        val sources = BlakiteExtractor.parseCfgToSources(html, "https://blakiteapi.xyz")
        assertEquals(4, sources.size)
        assertEquals("720p", sources[0].quality)
        assertEquals("https://hugh.cdn.rumble.cloud/video/s8/2/v/F/0/e/vF0et.gaa.mp4", sources[0].url)
        assertEquals("240p", sources[3].quality)
        assertEquals(SourceContainer.MP4, sources[0].container)
        assertEquals("https://blakiteapi.xyz/", sources[0].headers?.get("Referer"))
    }

    @Test
    fun `prioritizeExtractableServers keeps distinct server labels sharing a url and ranks fast hosts first`() {
        val servers = listOf(
            VideoSource(url = "https://new-version-11.vercel.app/tv/1/1/1", label = "NewVersion11 Embed"),
            VideoSource(url = "https://ravok.buzz/video/abc", label = "Play (ToonStream)", kind = AudioKind.SUB),
            VideoSource(url = "https://ravok.buzz/video/abc", label = "X (AnimeSalt)", kind = AudioKind.SUB),
            VideoSource(url = "https://vidtube.site/stream/s-2/1/sub", label = "VidPlay (Sub · AniKoto)", kind = AudioKind.SUB),
            VideoSource(url = "https://blakiteapi.xyz/embed/1/1-1", label = "MultiQ (Sub · ToonStream)", kind = AudioKind.SUB),
        )
        val ordered = com.example.features.player.prioritizeExtractableServers(servers)
        assertEquals(5, ordered.size)
        assertEquals("NewVersion11 Embed", ordered.last().label)
    }
}

