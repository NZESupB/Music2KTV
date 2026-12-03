package com.music2ktv.engine.ktv

import com.music2ktv.engine.lyrics.KaraokeProgress
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.LyricWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KtvLayoutMetricsTest {
    @Test
    fun spectrumLevelsZeroAllBandsWhenAnimationDisabled() {
        val raw = listOf(0.2f, 0.8f, 1.4f, -0.1f)
        assertEquals(listOf(0.2f, 0.8f, 1.0f, 0.0f), SpectrumLevels.effectiveLevels(raw, animate = true))
        assertEquals(listOf(0f, 0f, 0f, 0f), SpectrumLevels.effectiveLevels(raw, animate = false))
        assertEquals(0f, SpectrumLevels.effectiveEnergy(0.95f, animate = false), 0.0001f)
    }

    @Test
    fun fontSizeClampCoversAllowedRange() {
        assertEquals(LyricLayoutMetrics.MIN_FONT_SIZE_SP, LyricLayoutMetrics.clampFontSizeSp(10))
        assertEquals(36, LyricLayoutMetrics.clampFontSizeSp(36))
        assertEquals(LyricLayoutMetrics.MAX_FONT_SIZE_SP, LyricLayoutMetrics.clampFontSizeSp(120))
    }

    @Test
    fun verticalInsetsRespectSafeAreaAndMeasuredBottomHud() {
        val phoneSpace =
            LyricLayoutMetrics.verticalInsets(
                isTouch = true,
                viewportHeightDp = 411f,
                safeTopDp = 8f,
                safeBottomDp = 16f,
                measuredBottomHudDp = 64f,
            )
        assertEquals(20f, phoneSpace.topPadDp, 0.01f)
        assertTrue(phoneSpace.notesBaselineFromBottomDp >= 16f + 64f + 6f)
        assertTrue(phoneSpace.bottomPadDp > phoneSpace.notesBaselineFromBottomDp)

        val tvSpace =
            LyricLayoutMetrics.verticalInsets(
                isTouch = false,
                viewportHeightDp = 540f,
                measuredBottomHudDp = 68f,
            )
        assertEquals(27f, tvSpace.topPadDp, 0.01f)
        assertEquals(false, tvSpace.compactNotes)
        assertTrue(tvSpace.bottomPadDp >= 68f + 36f)
    }

    @Test
    fun planHandlesWrappedLongLinesTranslationFontSizesAndTinyViewports() {
        val candidates =
            listOf(
                LyricLineSlot(0, isCurrent = false, weight = 0.70f, hasTranslation = false),
                LyricLineSlot(1, isCurrent = true, weight = 1.0f, hasTranslation = true),
                LyricLineSlot(2, isCurrent = false, weight = 0.70f, hasTranslation = false),
                LyricLineSlot(3, isCurrent = false, weight = 0.64f, hasTranslation = false),
            )

        fun fakeWrapMeasure(
            charsByIndex: Map<Int, Int>,
            maxWidthDp: Float,
            fontScale: Float,
            lineFactor: Float,
        ): (Int, Float, Int) -> Float =
            { idx, sp, maxLines ->
                val chars = charsByIndex[idx] ?: 10
                val charsPerLine = (maxWidthDp / (sp * fontScale * 0.9f)).toInt().coerceAtLeast(4)
                val lines = ((chars + charsPerLine - 1) / charsPerLine).coerceIn(1, maxLines)
                lines * sp * fontScale * lineFactor
            }

        val longChars = mapOf(0 to 14, 1 to 46, 2 to 18, 3 to 18)
        val lineMeasure = fakeWrapMeasure(longChars, maxWidthDp = 420f, fontScale = 1f, lineFactor = 1.35f)
        val transMeasure = fakeWrapMeasure(mapOf(1 to 55), maxWidthDp = 420f, fontScale = 1f, lineFactor = 1.28f)

        fun usedHeight(
            plan: LyricLayoutPlan,
            scale: Float,
            lm: (Int, Float, Int) -> Float,
            tm: (Int, Float, Int) -> Float,
        ): Float {
            val shown = candidates.filter { it.lineIndex in plan.visibleIndices }
            val lh =
                shown.sumOf { slot ->
                    val sp = plan.activeFontSizeSp * slot.weight
                    val maxL = if (slot.isCurrent) plan.lyricMaxLines else plan.contextMaxLines
                    lm(slot.lineIndex, sp, maxL).toDouble()
                }
            val gaps = (shown.size - 1).coerceAtLeast(0) * plan.lineSpacingDp
            val th =
                if (plan.translationMaxLines == 0) {
                    0.0
                } else {
                    val transGap = (plan.lineSpacingDp * 0.6f).coerceAtLeast(2f)
                    shown
                        .filter { it.hasTranslation }
                        .sumOf { tm(it.lineIndex, plan.translationFontSizeSp, plan.translationMaxLines).toDouble() + transGap }
                }
            return (lh + gaps + th).toFloat()
        }

        // 1) 默认 36sp + 长句 + 长翻译在 220dp 高度内不溢出
        val planDefault =
            LyricLayoutMetrics.plan(
                requestedSp = 36,
                availableHeightDp = 220f,
                fontScale = 1f,
                candidates = candidates,
                measureLineDp = { idx, sp, _, maxL -> lineMeasure(idx, sp, maxL) },
                measureTranslationDp = transMeasure,
            )
        assertTrue(1 in planDefault.visibleIndices)
        assertTrue(planDefault.translationMaxLines >= 2)
        assertTrue(usedHeight(planDefault, 1f, lineMeasure, transMeasure) <= 220.5f)

        // 2) 大字号 72sp 优先裁减外围上下文以保持较大字号，不溢出
        val planLarge =
            LyricLayoutMetrics.plan(
                requestedSp = 72,
                availableHeightDp = 220f,
                fontScale = 1f,
                candidates = candidates,
                measureLineDp = { idx, sp, _, maxL -> lineMeasure(idx, sp, maxL) },
                measureTranslationDp = transMeasure,
            )
        assertTrue(1 in planLarge.visibleIndices)
        assertTrue(planLarge.activeFontSizeSp > planDefault.activeFontSizeSp)
        assertTrue(usedHeight(planLarge, 1f, lineMeasure, transMeasure) <= 220.5f)

        // 3) 极小视口 + 2.0x 系统字体放大：优先保住当前行与翻译
        val scaledLine = fakeWrapMeasure(longChars, maxWidthDp = 360f, fontScale = 2f, lineFactor = 1.35f)
        val scaledTrans = fakeWrapMeasure(mapOf(1 to 40), maxWidthDp = 360f, fontScale = 2f, lineFactor = 1.28f)
        val planTiny =
            LyricLayoutMetrics.plan(
                requestedSp = 36,
                availableHeightDp = 88f,
                fontScale = 2f,
                candidates = candidates,
                measureLineDp = { idx, sp, _, maxL -> scaledLine(idx, sp, maxL) },
                measureTranslationDp = scaledTrans,
            )
        assertEquals(listOf(1), planTiny.visibleIndices)
        assertTrue(planTiny.translationMaxLines >= 1)
        assertTrue(usedHeight(planTiny, 2f, scaledLine, scaledTrans) <= 88.5f)
    }

    @Test
    fun longSyncedCurrentLinePagesReachFinalCharacterWithoutTruncationInNarrow340dpColumn() {
        // 340dp 窄歌词栏、36sp 字号（即使缩到 65%=23.4sp，全角字每行约 14 字，80 字需 ~6 行 > maxLines=3）
        val narrowWidthDp = 340f
        val baseSp = 36f
        val shrunkSp = maxOf(14f, baseSp * 0.65f)
        val maxLines = 3
        val long80 = "晚".repeat(79) + "角"
        val long600 = "星".repeat(599) + "末"

        fun wrapLineStarts(
            text: String,
            sp: Float,
            widthDp: Float,
        ): List<Int> {
            val charsPerLine = (widthDp / sp).toInt().coerceAtLeast(1)
            val starts = ArrayList<Int>()
            var pos = 0
            while (pos < text.length) {
                starts += pos
                pos += charsPerLine
            }
            return starts
        }

        // 先证实在 340dp 窄栏下即使缩到 65%（23.4sp），80 个全角字也超过 3 行（无法靠单页缩字完整显示）
        assertTrue(wrapLineStarts(long80, shrunkSp, narrowWidthDp).size > maxLines)

        for (sample in listOf(long80, long600)) {
            val lineStarts = wrapLineStarts(sample, baseSp, narrowWidthDp)
            assertTrue("expected multi-page wrap for len=${sample.length}", lineStarts.size > maxLines)

            val pages = LyricPagePlanner.paginate(lineStarts, sample.length, maxLines)
            assertTrue(pages.size >= 3)
            assertEquals(0, pages.first().charStart)
            assertEquals(sample.length, pages.last().charEndExclusive)
            // 验证所有页连续拼接覆盖完整全文，无任何截断字符
            val reconstructed = pages.joinToString("") { sample.substring(it.charStart, it.charEndExclusive) }
            assertEquals(sample, reconstructed)
            assertTrue(pages.all { (it.lineEndExclusive - it.lineStart) <= maxLines })

            val lineTimed = LyricLine(startMs = 1_000L, endMs = 11_000L, text = sample)
            // 起始时刻：显示第 0 页，尚未切换到末尾页
            val startPage = LyricPagePlanner.pageForChars(pages, KaraokeProgress.sungChars(lineTimed, 1_000L))
            assertEquals(pages.first(), startPage)

            // 临近末尾时刻与结束时刻：可见子页已切换到末页，最后一个字落入可见区间内并可完成染色
            val nearEndChars = KaraokeProgress.sungChars(lineTimed, 10_985L)
            val nearEndPage = LyricPagePlanner.pageForChars(pages, nearEndChars)
            val lastCharIndex = sample.length - 1
            assertTrue(lastCharIndex in nearEndPage.charStart until nearEndPage.charEndExclusive)
            assertEquals(sample.last(), sample[lastCharIndex])
            assertTrue(nearEndChars > nearEndPage.charStart)
            assertTrue(nearEndChars < sample.length)

            // 全行时间轴推演至少命中首页与末页，不会跳过任何分页字符区间
            val visitedPages =
                (1_000L..11_000L step 50L)
                    .map { pos -> LyricPagePlanner.pageForChars(pages, KaraokeProgress.sungChars(lineTimed, pos)) }
                    .toSet()
            assertEquals(pages.toSet(), visitedPages)

            val endChars = KaraokeProgress.sungChars(lineTimed, 11_000L)
            val endPage = LyricPagePlanner.pageForChars(pages, endChars)
            assertEquals(pages.last(), endPage)
            assertEquals(sample.length.toFloat(), endChars, 0.001f)
        }

        // 逐字时间轴（YRC/增强 LRC）同样在对应字时间点切入末页并覆盖最后一个字
        val wordText = "风".repeat(79) + "尾"
        val words =
            wordText.mapIndexed { idx, ch ->
                LyricWord(startMs = idx * 100L, endMs = (idx + 1) * 100L, text = ch.toString())
            }
        val wordLine = LyricLine(startMs = 0L, endMs = 8_000L, text = wordText, words = words)
        val wordPages = LyricPagePlanner.paginate(wrapLineStarts(wordText, baseSp, narrowWidthDp), wordText.length, maxLines)
        val atLastWord = LyricPagePlanner.pageForChars(wordPages, KaraokeProgress.sungChars(wordLine, 7_950L))
        assertEquals(wordPages.last(), atLastWord)
        assertTrue((wordText.length - 1) in atLastWord.charStart until atLastWord.charEndExclusive)
    }

    @Test
    fun plainTextPaginationSplitsOverlongLinesWithoutDroppingCharacters() {
        val text = "甲".repeat(80) + "终"
        val charsPerLine = 9 // ~340dp / 36sp
        val starts = (0 until text.length step charsPerLine).toList()
        val pages = LyricPagePlanner.paginate(starts, text.length, maxLinesPerPage = 2)
        assertTrue(pages.size >= 4)
        val slices = pages.map { text.substring(it.charStart, it.charEndExclusive) }
        assertEquals(text, slices.joinToString(""))
        assertEquals('终', slices.last().last())
    }
}
