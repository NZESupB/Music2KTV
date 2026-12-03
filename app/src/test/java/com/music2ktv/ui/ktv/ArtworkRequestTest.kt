package com.music2ktv.ui.ktv

import com.music2ktv.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtworkRequestTest {
    private fun song(
        id: Long = 1L,
        modifiedMs: Long = 100L,
        hasCover: Boolean = true,
    ) = SongEntity(
        id = id,
        sourceId = 1L,
        path = "a.mp3",
        size = 1024L,
        modifiedMs = modifiedMs,
        title = "歌名",
        artist = "歌手",
        album = null,
        durationMs = 180_000L,
        format = "MP3",
        titleInitials = "GM",
        artistInitials = "GS",
        hasLyrics = false,
        coverOffset = if (hasCover) 0L else null,
        coverLength = if (hasCover) 100 else null,
        coverMime = if (hasCover) "image/jpeg" else null,
        addedAt = 1L,
    )

    @Test
    fun coverRequestTracksSongIdentityAndCoverPresence() {
        assertNull(resolveCoverRequest(null))
        assertNull(resolveCoverRequest(song(hasCover = false)))
        assertEquals(CoverRequest(1L, 100L), resolveCoverRequest(song(id = 1L, modifiedMs = 100L)))
        assertEquals(CoverRequest(2L, 200L), resolveCoverRequest(song(id = 2L, modifiedMs = 200L)))
    }
}
