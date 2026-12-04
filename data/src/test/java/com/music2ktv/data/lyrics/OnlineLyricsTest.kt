package com.music2ktv.data.lyrics

import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.SongQuery
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineLyricsTest {
    @Test
    fun neteasePrefersWordsAndMergesTranslation() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """{"yrc":{"lyric":"[100,600](100,300,0)春(400,300,0)风"},"lrc":{"lyric":"[00:00.100]春风"},"tlyric":{"lyric":"[00:00.100]spring breeze"}}""",
                    ).build(),
            )
            server.start()
            val provider = OnlineLyrics(netease = server.url("/").toString())
            val doc = provider.fetch(LyricCandidate("netease", "1", "春风", null, null))!!
            assertTrue(doc.lyrics.wordLevel)
            assertEquals(
                "spring breeze",
                doc.lyrics.lines
                    .single()
                    .translation,
            )
        }
    }

    @Test
    fun qqDecodesNumericEntitiesAndSearchDuration() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """{"data":{"song":{"list":[{"songmid":"m","songname":"春风","singer":[{"name":"歌手"}],"interval":100}]}}}""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"lyric":"[00:01.00]春&#x98ce;&#39;"}""").build())
            server.start()
            val provider = OnlineLyrics(qq = server.url("/").toString())
            val candidate = provider.search("qq", SongQuery("春风", "歌手", 100000)).single()
            assertEquals(100000L, candidate.durationMs)
            assertEquals(
                "春风'",
                provider
                    .fetch(candidate)!!
                    .lyrics.lines
                    .single()
                    .text,
            )
        }
    }

    @Test
    fun lrclibFallsBackFromExactNotFoundToSearch() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(404)
                    .body("{}")
                    .build(),
            )
            server.enqueue(MockResponse.Builder().body("""[{"id":12,"trackName":"春风","artistName":"歌手","duration":100}]""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"[00:01.00]春风"}""").build())
            server.start()
            val provider = OnlineLyrics(lrclib = server.url("/").toString())
            val candidate = provider.search("lrclib", SongQuery("春风", "歌手", 100000)).single()
            val fetched = provider.fetch(candidate)!!
            assertTrue(fetched.lyrics.synced)
            assertEquals(
                "春风",
                fetched.lyrics.lines
                    .single()
                    .text,
            )
            assertTrue(server.takeRequest().url.encodedPath == "/api/get")
        }
    }

    @Test
    fun malformedArrayAndArtistElementsThrowIllegalArgumentExceptionAcrossAllProviders() {
        val payloadsByProvider =
            listOf(
                "netease" to """{"result":{"songs":[null]}}""",
                "netease" to """{"result":{"songs":["not-object"]}}""",
                "netease" to """{"result":{"songs":[{"id":"1","name":"春风","artists":[null],"duration":1000}]}}""",
                "netease" to """{"result":{"songs":[{"id":"1","name":"春风","artists":["歌手"],"duration":1000}]}}""",
                "qq" to """{"data":{"song":{"list":[null]}}}""",
                "qq" to """{"data":{"song":{"list":["not-object"]}}}""",
                "qq" to """{"data":{"song":{"list":[{"songmid":"m","songname":"春风","singer":[null],"interval":100}]}}}""",
                "qq" to """{"data":{"song":{"list":[{"songmid":"m","songname":"春风","singer":["歌手"],"interval":100}]}}}""",
                "lrclib" to """[null]""",
                "lrclib" to """["not-object"]""",
                "lrclib" to """{"not":"an-array"}""",
            )
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/").toString()
            val provider = OnlineLyrics(netease = url, qq = url, lrclib = url)
            for ((name, body) in payloadsByProvider) {
                server.enqueue(MockResponse.Builder().body(body).build())
                val ex =
                    assertThrows("expected IllegalArgumentException for $name body=$body", IllegalArgumentException::class.java) {
                        provider.search(name, SongQuery("春风", null, null))
                    }
                assertEquals(IllegalArgumentException::class.java, ex::class.java)
            }
        }
    }
}
