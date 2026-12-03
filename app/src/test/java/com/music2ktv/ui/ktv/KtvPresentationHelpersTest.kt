package com.music2ktv.ui.ktv

import com.music2ktv.engine.ktv.LyricDisplayBudget
import com.music2ktv.ui.screens.KtvStatusBanner
import com.music2ktv.ui.screens.KtvStatusTone
import com.music2ktv.ui.screens.resolveKtvStatusBanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KtvPresentationHelpersTest {
    @Test
    fun plainChunkMaxLinesRespectsHeightAndTranslationToggle() {
        assertEquals(3, resolvePlainChunkMaxLines(availableHeightDp = 300f, hasTranslation = false))
        assertEquals(2, resolvePlainChunkMaxLines(availableHeightDp = 300f, hasTranslation = true))
        assertEquals(2, resolvePlainChunkMaxLines(availableHeightDp = 180f, hasTranslation = false))
        assertEquals(1, resolvePlainChunkMaxLines(availableHeightDp = 180f, hasTranslation = true))
        assertEquals(1, resolvePlainChunkMaxLines(availableHeightDp = 100f, hasTranslation = false))
        assertEquals(1, resolvePlainChunkMaxLines(availableHeightDp = 100f, hasTranslation = true))
    }

    @Test
    fun ktvStatusBannerHighlightsTruncationNoticeWithoutSuppressingLyricMessage() {
        assertNull(
            resolveKtvStatusBanner(
                playbackError = null,
                buffering = false,
                bufferingBytesPerSec = null,
                lyricLoading = false,
                lyricMessage = null,
                displayNotice = null,
                artworkError = null,
                lanError = null,
            ),
        )

        assertEquals(
            KtvStatusBanner(LyricDisplayBudget.TRUNCATION_NOTICE, KtvStatusTone.WARNING),
            resolveKtvStatusBanner(
                playbackError = null,
                buffering = false,
                bufferingBytesPerSec = null,
                lyricLoading = false,
                lyricMessage = null,
                displayNotice = LyricDisplayBudget.TRUNCATION_NOTICE,
                artworkError = null,
                lanError = null,
            ),
        )

        assertEquals(
            KtvStatusBanner("${LyricDisplayBudget.TRUNCATION_NOTICE} · 部分在线来源暂不可用", KtvStatusTone.WARNING),
            resolveKtvStatusBanner(
                playbackError = null,
                buffering = false,
                bufferingBytesPerSec = null,
                lyricLoading = false,
                lyricMessage = "部分在线来源暂不可用",
                displayNotice = LyricDisplayBudget.TRUNCATION_NOTICE,
                artworkError = null,
                lanError = null,
            ),
        )

        assertEquals(
            KtvStatusBanner("读取失败", KtvStatusTone.DANGER),
            resolveKtvStatusBanner(
                playbackError = "读取失败",
                buffering = true,
                bufferingBytesPerSec = 10_240L,
                lyricLoading = true,
                lyricMessage = null,
                displayNotice = LyricDisplayBudget.TRUNCATION_NOTICE,
                artworkError = null,
                lanError = null,
            ),
        )
    }
}
