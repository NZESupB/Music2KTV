package com.music2ktv.ui.ktv

import com.music2ktv.engine.ktv.LyricDisplayBudget
import com.music2ktv.engine.ktv.PlainLyricPagingState
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.ui.screens.KtvStatusBanner
import com.music2ktv.ui.screens.KtvStatusTone
import com.music2ktv.ui.screens.resolveKtvStatusBanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val withTrans355 =
            resolvePlainChunkBudget(
                requestedFontSizeSp = 72,
                availableHeightDp = 355f,
                fontScale = 2.0f,
                hasTranslation = true,
                measureTranslationDp = { transSp, maxLines -> transSp * 2.0f * 1.28f * minOf(maxLines, 1) },
            )
        assertEquals(1, withTrans355.maxLines)
        assertTrue(withTrans355.fontSizeSp >= 72f * 0.78f)
        val noTrans250 =
            resolvePlainChunkBudget(
                requestedFontSizeSp = 72,
                availableHeightDp = 250f,
                fontScale = 2.0f,
                hasTranslation = false,
            )
        assertEquals(1, noTrans250.maxLines)
        assertEquals(72f, noTrans250.fontSizeSp, 0.01f)
        val withTrans250 =
            resolvePlainChunkBudget(
                requestedFontSizeSp = 72,
                availableHeightDp = 250f,
                fontScale = 2.0f,
                hasTranslation = true,
                measureTranslationDp = { transSp, maxLines -> transSp * 2.0f * 1.28f * minOf(maxLines, 1) },
            )
        assertEquals(1, withTrans250.maxLines)
        assertTrue(withTrans250.fontSizeSp >= 72f * 0.78f)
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
    fun plainOverflowNeverUsesSyncedInternalPaginationAndZeroSpaceResetsPaging() {
        assertEquals(
            KaraokeOverflowMode.FIT_AS_IS,
            resolveKaraokeOverflowMode(hasVisualOverflow = false, isCurrent = true, synced = false),
        )
        assertEquals(
            KaraokeOverflowMode.PLAIN_SINGLE_PAGE_SHRINK,
            resolveKaraokeOverflowMode(hasVisualOverflow = true, isCurrent = true, synced = false),
        )
        assertEquals(
            KaraokeOverflowMode.CONTEXT_ELLIPSIS_SHRINK,
            resolveKaraokeOverflowMode(hasVisualOverflow = true, isCurrent = false, synced = false),
        )
        assertEquals(
            KaraokeOverflowMode.SYNCED_PAGINATED,
            resolveKaraokeOverflowMode(hasVisualOverflow = true, isCurrent = true, synced = true),
        )

        val plain = Lyrics(listOf(LyricLine(0L, 0L, "AAAAAA BBBBBB CCCCCC")), synced = false)
        var paging = PlainLyricPagingState().syncSource(1L, 0, plain).updatePageCount(2).step(1)
        assertEquals(2, paging.shownPageNumber)
        paging = paging.updatePageCount(0)
        assertFalse(paging.active)
        assertEquals(0, paging.pageCount)
        assertEquals(0, paging.shownPageNumber)
        paging = paging.updatePageCount(2)
        assertTrue(paging.active)
        assertEquals(2, paging.pageCount)
        assertEquals(1, paging.shownPageNumber)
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
