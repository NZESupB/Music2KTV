package com.music2ktv.engine.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricDocumentCodecTest {
    @Test
    fun roundTripPreservesWordsAndTranslation() {
        val lyrics =
            Lyrics(listOf(LyricLine(100, 500, "春风", listOf(LyricWord(100, 200, "春"), LyricWord(200, 500, "风")), "spring breeze")), true)
        val original = listOf(LyricDocument(LyricCandidate("embedded", "1", "春风", "歌手", 1000), lyrics))
        assertEquals(original, LyricDocumentCodec.decode(LyricDocumentCodec.encode(original)))
    }

    @Test
    fun incompatibleCacheBodyIsReportedAsFormatException() {
        for (bad in listOf("not json", "{}", "[{\"candidate\":\"oops\"}]", "[]extra")) {
            val error =
                runCatching { LyricDocumentCodec.decode(bad) }.exceptionOrNull()
            assertTrue("$bad -> $error", error is LyricsCacheFormatException)
        }
    }
}
