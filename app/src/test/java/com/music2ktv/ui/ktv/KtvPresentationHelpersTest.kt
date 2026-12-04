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
    fun plainChunkMaxLinesRespectsFontSizeScaleHeightAndTranslationToggle() {
        assertEquals(
            3,
            resolvePlainChunkMaxLines(
                requestedFontSizeSp = 36,
                availableHeightDp = 300f,
                fontScale = 1.0f,
                hasTranslation = false,
            ),
        )
        assertEquals(
            2,
            resolvePlainChunkMaxLines(
                requestedFontSizeSp = 72,
                availableHeightDp = 355f,
                fontScale = 2.0f,
                hasTranslation = false,
            ),
        )
        assertEquals(
            3,
            resolvePlainChunkMaxLines(
                requestedFontSizeSp = 72,
                availableHeightDp = 355f,
                fontScale = 2.0f,
                hasTranslation = true,
                measureTranslationDp = { transSp, maxLines -> transSp * 2.0f * 1.28f * minOf(maxLines, 1) },
            ),
        )
        assertEquals(
            2,
            resolvePlainChunkMaxLines(
                requestedFontSizeSp = 72,
                availableHeightDp = 390f,
                fontScale = 2.0f,
                hasTranslation = true,
                measureTranslationDp = { transSp, maxLines -> transSp * 2.0f * 1.28f * minOf(maxLines, 1) },
            ),
        )
        assertEquals(
            1,
            resolvePlainChunkMaxLines(
                requestedFontSizeSp = 72,
                availableHeightDp = 40f,
                fontScale = 2.0f,
                hasTranslation = false,
            ),
        )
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
