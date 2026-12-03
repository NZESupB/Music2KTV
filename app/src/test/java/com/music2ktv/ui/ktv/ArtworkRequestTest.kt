package com.music2ktv.ui.ktv

import com.music2ktv.data.db.SongEntity
import com.music2ktv.engine.template.BackgroundSpec
import com.music2ktv.engine.template.BackgroundType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtworkRequestTest {
    private fun song(
        id: Long = 1L,
        modifiedMs: Long = 100L,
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
        coverOffset = 0L,
        coverLength = 100,
        coverMime = "image/jpeg",
        addedAt = 1L,
    )

    @Test
    fun backgroundRequestOnlyChangesWhenBackgroundRequirementChanges() {
        val s1 = song(id = 1L, modifiedMs = 100L)
        val s2 = song(id = 2L, modifiedMs = 200L)
        val customSpec = BackgroundSpec(type = BackgroundType.IMAGE, imageUri = "https://example.com/bg.jpg")

        // 自定义图片背景不受切换歌曲或切换 loadCover（SIDE_COVER <-> 经典布局）影响
        val custom1 = resolveBackgroundRequest(s1, customSpec, loadCover = true)
        val custom2 = resolveBackgroundRequest(s2, customSpec, loadCover = false)
        assertEquals(BackgroundRequest.CustomImage("https://example.com/bg.jpg"), custom1)
        assertEquals(custom1, custom2)

        // SIDE_COVER 下（loadCover=true），渐变/纯色/模糊封面都不触发背景位图重建
        assertEquals(
            BackgroundRequest.None,
            resolveBackgroundRequest(s1, BackgroundSpec(type = BackgroundType.BLURRED_COVER), loadCover = true),
        )
        assertEquals(
            BackgroundRequest.None,
            resolveBackgroundRequest(s1, BackgroundSpec(type = BackgroundType.GRADIENT), loadCover = true),
        )

        // 非 SIDE_COVER 下（loadCover=false），模糊封面仅随歌曲变化
        val blurred1 = resolveBackgroundRequest(s1, BackgroundSpec(type = BackgroundType.BLURRED_COVER), loadCover = false)
        val blurred2 = resolveBackgroundRequest(s2, BackgroundSpec(type = BackgroundType.BLURRED_COVER), loadCover = false)
        assertEquals(BackgroundRequest.BlurredCover(1L, 100L), blurred1)
        assertEquals(BackgroundRequest.BlurredCover(2L, 200L), blurred2)
    }

    @Test
    fun artworkStateKeepsCoverAndBackgroundErrorsIndependent() {
        assertNull(combineArtworkErrors(null, null))
        assertEquals("封面超过 8MB", combineArtworkErrors(null, "封面超过 8MB"))
        assertEquals("图片读取失败 HTTP 404", combineArtworkErrors("图片读取失败 HTTP 404", null))
        assertEquals(
            "图片读取失败 HTTP 404；封面超过 8MB",
            combineArtworkErrors("图片读取失败 HTTP 404", "封面超过 8MB"),
        )
    }
}
