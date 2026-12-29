package com.example.core.provider

import com.example.core.models.AudioKind
import com.example.core.models.Episode
import com.example.core.models.MediaItem
import com.example.core.models.ProviderType
import com.example.core.models.SourceContainer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ToonStreamProviderTest {

    @Test
    fun `parses new-version-11 and toonstream direct movie and tv urls`() {
        val movie = ToonStreamProvider.parseSiteUrl("https://new-version-11.vercel.app/movie/1311031")
        assertNotNull(movie)
        assertTrue(movie!!.isMovie)
        assertEquals("1311031", movie.rawId)

        val alTv = ToonStreamProvider.parseSiteUrl("https://new-version-11.vercel.app/tv/al-16498/1/5/")
        assertNotNull(alTv)
        assertFalse(alTv!!.isMovie)
        assertEquals("al-16498", alTv.rawId)
        assertEquals(1, alTv.season)
        assertEquals(5, alTv.episode)

        val malTv = ToonStreamProvider.parseSiteUrl("https://toonstream-seven.vercel.app/tv/mal-38000/2/12")
        assertNotNull(malTv)
        assertEquals("mal-38000", malTv!!.rawId)
        assertEquals(2, malTv.season)
        assertEquals(12, malTv.episode)

        assertNull(ToonStreamProvider.parseSiteUrl("https://new-version-11.vercel.app/"))
    }

    @Test
    fun `builds direct embed urls from zmode and tracker ids`() {
        val animeItem = MediaItem(
            id = "zm://anime/al:16498",
            title = "Solo Leveling",
            url = "zm://anime/al:16498",
            type = ProviderType.ANIME,
            sourceId = "zmode",
            anilistId = 16498,
            malId = 52299,
        )
        val ep = Episode(
            id = "ep-1",
            title = "Episode 1",
            number = 1.0,
            season = 1,
            url = "zm://anime/al:16498#ep=1",
        )
        val urls = ToonStreamProvider.buildDirectEmbedUrls(animeItem, ep)
        assertEquals(
            listOf(
                "https://new-version-11.vercel.app/tv/al-16498/1/1",
                "https://new-version-11.vercel.app/tv/mal-52299/1/1",
            ),
            urls,
        )

        val movieItem = MediaItem(
            id = "zm://movie/tmdb:1311031",
            title = "Demon Slayer Movie",
            url = "zm://movie/tmdb:1311031",
            type = ProviderType.MOVIE,
            sourceId = "zmode",
            tmdbId = 1311031,
            imdbId = "tt1234567",
        )
        val movieEp = Episode(id = "m-1", title = "Full Movie", number = 1.0, url = "zm://movie/tmdb:1311031")
        assertEquals(
            listOf(
                "https://new-version-11.vercel.app/movie/1311031",
                "https://new-version-11.vercel.app/movie/tt1234567",
            ),
            ToonStreamProvider.buildDirectEmbedUrls(movieItem, movieEp),
        )
    }

    @Test
    fun `parses home sections search results detail episodes and stream links`() {
        val homeJson = JSONObject(
            """
            {
              "sections": [
                {
                  "title": "Trending Now",
                  "items": [
                    {
                      "title": "Naruto",
                      "link": "https://toonstream.us/series/naruto/",
                      "image": "https://img.example/naruto.jpg",
                      "rating": "8.5"
                    }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        val sections = ToonStreamProvider.parseHomeSections(homeJson)
        assertEquals(1, sections.size)
        assertEquals("Trending Now", sections[0].title)
        assertEquals("Naruto", sections[0].items[0].title)
        assertEquals(85, sections[0].items[0].score)

        val searchJson = JSONObject(
            """
            {
              "results": [
                {
                  "title": "Jujutsu Kaisen",
                  "link": "https://toonstream.us/series/jujutsu-kaisen/",
                  "image": "https://img.example/jjk.jpg"
                }
              ]
            }
            """.trimIndent(),
        )
        val search = ToonStreamProvider.parseSearchResults(searchJson)
        assertEquals(1, search.size)
        assertEquals("https://toonstream.us/series/jujutsu-kaisen/", search[0].url)

        val detailJson = JSONObject(
            """
            {
              "metadata": {
                "title": "Jujutsu Kaisen",
                "poster": "https://img.example/jjk.jpg",
                "genres": ["Action", "Fantasy"]
              },
              "seasons": [
                {
                  "seasonNum": "1",
                  "episodes": [
                    {
                      "title": "Ryomen Sukuna",
                      "epNum": "1x1",
                      "link": "https://toonstream.us/episode/jujutsu-kaisen-1x1/"
                    }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        val detail = ToonStreamProvider.parseDetail("https://toonstream.us/series/jujutsu-kaisen/", detailJson)
        assertEquals("Jujutsu Kaisen", detail.title)
        assertEquals(1, detail.episodes.size)
        assertEquals(1, detail.episodes[0].season)
        assertEquals(1.0, detail.episodes[0].number)

        val streamsJson = JSONObject(
            """
            {
              "streams": [
                {
                  "server": "Ruby",
                  "language": "Hindi",
                  "link": "https://rubystm.com/e/abc123"
                },
                {
                  "server": "Direct",
                  "language": "Sub",
                  "link": "https://cdn.example/video/master.m3u8"
                }
              ]
            }
            """.trimIndent(),
        )
        val streams = ToonStreamProvider.parseStreamList(streamsJson)
        assertEquals(2, streams.size)
        assertEquals("Ruby (Hindi)", streams[0].label)
        assertEquals(AudioKind.DUB, streams[0].kind)
        assertEquals("https://new-version-11.vercel.app/", streams[0].headers?.get("Referer"))
        assertEquals(SourceContainer.HLS, streams[1].container)
        assertEquals(AudioKind.SUB, streams[1].kind)
    }

    @Test
    fun `rejects unrelated toonstream search fallbacks and accepts close title matches`() {
        val unrelated = listOf(
            MediaItem(
                id = "https://toonstream.us/series/phineas-and-ferb/",
                title = "Phineas and Ferb",
                url = "https://toonstream.us/series/phineas-and-ferb/",
                type = ProviderType.ANIME,
                sourceId = ToonStreamProvider.SOURCE_ID,
            ),
            MediaItem(
                id = "https://toonstream.us/series/one-punch-man/",
                title = "One Punch Man",
                url = "https://toonstream.us/series/one-punch-man/",
                type = ProviderType.ANIME,
                sourceId = ToonStreamProvider.SOURCE_ID,
            ),
        )
        assertNull(
            ToonStreamProvider.pickBestSearchHit(
                unrelated,
                listOf("Tempal: Item no Chikara", "Overgeared"),
            ),
        )

        val closeMatch = unrelated + MediaItem(
            id = "https://toonstream.us/series/overgeared/",
            title = "Overgeared [Eng-Jap] (Hindi Dub)",
            url = "https://toonstream.us/series/overgeared/",
            type = ProviderType.ANIME,
            sourceId = ToonStreamProvider.SOURCE_ID,
        )
        val picked = ToonStreamProvider.pickBestSearchHit(
            closeMatch,
            listOf("Tempal: Item no Chikara", "Overgeared"),
        )
        assertNotNull(picked)
        assertEquals("https://toonstream.us/series/overgeared/", picked?.url)
    }

    @Test
    fun `pickBestHitsPerSource retains best hit from both toonstream and animesalt`() {
        val hits = listOf(
            MediaItem(
                id = "ts-1",
                title = "Solo Leveling",
                url = "https://toonstream.us/series/solo-leveling/",
                type = ProviderType.ANIME,
                sourceId = ToonStreamProvider.SOURCE_ID,
            ),
            MediaItem(
                id = "ts-2",
                title = "Solo Leveling -ReAwakening-",
                url = "https://toonstream.us/movies/solo-leveling-reawakening/",
                type = ProviderType.MOVIE,
                sourceId = ToonStreamProvider.SOURCE_ID,
            ),
            MediaItem(
                id = "as-1",
                title = "Solo Leveling",
                url = "https://animesalt.pw/series/solo-leveling/",
                type = ProviderType.ANIME,
                sourceId = ToonStreamProvider.SOURCE_ID,
            ),
        )
        val picked = ToonStreamProvider.pickBestHitsPerSource(hits, listOf("Solo Leveling"))
        assertEquals(2, picked.size)
        assertTrue(picked.any { it.url == "https://toonstream.us/series/solo-leveling/" })
        assertTrue(picked.any { it.url == "https://animesalt.pw/series/solo-leveling/" })
    }
}

