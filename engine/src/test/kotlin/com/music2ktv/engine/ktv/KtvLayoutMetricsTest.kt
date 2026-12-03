package com.music2ktv.engine.ktv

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
}
