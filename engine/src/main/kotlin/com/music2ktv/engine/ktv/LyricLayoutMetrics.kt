package com.music2ktv.engine.ktv

data class LyricLineSlot(
    val lineIndex: Int,
    val isCurrent: Boolean,
    val weight: Float,
    val hasTranslation: Boolean,
)

data class LyricLayoutPlan(
    val visibleIndices: List<Int>,
    val activeFontSizeSp: Float,
    val translationFontSizeSp: Float,
    val lyricMaxLines: Int,
    val contextMaxLines: Int,
    val translationMaxLines: Int,
    val lineSpacingDp: Float,
)

data class PlainPageBudget(
    val maxLines: Int,
    val fontSizeSp: Float,
    val maxLyricHeightDp: Float,
)

/** 按可用高度与测量回调规划多行歌词预算。 */
object LyricLayoutMetrics {
    const val DEFAULT_FONT_SIZE_SP = 36
    const val MIN_FONT_SIZE_SP = 24
    const val MAX_FONT_SIZE_SP = 72
    const val FONT_SIZE_STEP_SP = 4
    const val LINE_HEIGHT_FACTOR = 1.35f

    fun clampFontSizeSp(sizeSp: Int): Int = sizeSp.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)

    fun translationFontSizeSp(activeFontSizeSp: Float): Float = (activeFontSizeSp * 0.50f).coerceIn(12f, 20f)

    fun resolvePlainPageBudget(
        requestedSp: Int,
        availableHeightDp: Float,
        fontScale: Float = 1f,
        hasTranslation: Boolean = false,
        measureLineDp: (fontSizeSp: Float, maxLines: Int) -> Float = { sp, lines ->
            lines * sp * fontScale.coerceAtLeast(0.5f) * LINE_HEIGHT_FACTOR
        },
        measureTranslationDp: (translationSp: Float, maxLines: Int) -> Float = { _, _ -> 0f },
    ): PlainPageBudget {
        if (availableHeightDp <= 0f) return PlainPageBudget(maxLines = 1, fontSizeSp = 1f, maxLyricHeightDp = 0f)
        val planned =
            plan(
                requestedSp = requestedSp,
                availableHeightDp = availableHeightDp,
                fontScale = fontScale,
                candidates = listOf(LyricLineSlot(lineIndex = 0, isCurrent = true, weight = 1f, hasTranslation = hasTranslation)),
                measureLineDp = { _, sp, _, cap -> measureLineDp(sp, minOf(cap, 3)) },
                measureTranslationDp = { _, transSp, cap -> measureTranslationDp(transSp, cap) },
            )
        val transReserve =
            if (!hasTranslation || planned.translationMaxLines <= 0) {
                0f
            } else {
                val perTransGap = (planned.lineSpacingDp * 0.6f).coerceAtLeast(2f)
                measureTranslationDp(planned.translationFontSizeSp, planned.translationMaxLines) + perTransGap + planned.lineSpacingDp
            }
        return PlainPageBudget(
            maxLines = planned.lyricMaxLines.coerceIn(1, 3),
            fontSizeSp = planned.activeFontSizeSp,
            maxLyricHeightDp = (availableHeightDp - transReserve).coerceAtLeast(1f),
        )
    }

    fun plan(
        requestedSp: Int,
        availableHeightDp: Float,
        fontScale: Float = 1f,
        candidates: List<LyricLineSlot>,
        minReadableSp: Float = 14f,
        minEmergencySp: Float = 8f,
        measureLineDp: (lineIndex: Int, fontSizeSp: Float, isCurrent: Boolean, maxLines: Int) -> Float =
            { _, lineSp, _, _ -> lineSp * fontScale.coerceAtLeast(0.5f) * LINE_HEIGHT_FACTOR },
        measureTranslationDp: (lineIndex: Int, translationSp: Float, maxLines: Int) -> Float = { _, _, _ -> 0f },
        canCurrentFitCompletely: (fontSizeSp: Float, maxLines: Int) -> Boolean = { _, _ -> true },
    ): LyricLayoutPlan {
        if (candidates.isEmpty() || availableHeightDp <= 0f) {
            return LyricLayoutPlan(emptyList(), minReadableSp, 12f, 2, 1, 0, 0f)
        }
        val scale = fontScale.coerceAtLeast(0.5f)
        val preferredSpacing = if (availableHeightDp < 160f) 6f else 10f
        val subsets = candidateSubsets(candidates)
        val hasAnyTranslation = candidates.any { it.hasTranslation }
        val maxReq = requestedSp.toFloat().coerceAtLeast(minReadableSp)
        val preferredFloor = maxOf(minReadableSp, maxReq * 0.78f)

        fun transSpFor(
            activeSp: Float,
            allowTransShrink: Boolean,
        ): Float {
            val normal = translationFontSizeSp(activeSp)
            return if (allowTransShrink) minOf(normal, (activeSp * 0.65f).coerceAtLeast(minEmergencySp)) else normal
        }

        fun fitAttempt(
            slots: List<LyricLineSlot>,
            lyricMaxLines: Int,
            contextMaxLines: Int,
            maxTransLines: Int,
            spacingDp: Float,
            floorSp: Float,
            allowTransShrink: Boolean,
        ): LyricLayoutPlan? {
            val gaps = (slots.size - 1).coerceAtLeast(0) * spacingDp.coerceAtLeast(0f)
            val transSlots = if (maxTransLines > 0) slots.filter { it.hasTranslation } else emptyList()

            fun totalHeight(activeSp: Float): Float {
                val transSp = transSpFor(activeSp, allowTransShrink)
                val lyricsHeight =
                    slots
                        .sumOf { slot ->
                            val lineSp = activeSp * slot.weight
                            val maxLines = if (slot.isCurrent) lyricMaxLines else contextMaxLines
                            measureLineDp(slot.lineIndex, lineSp, slot.isCurrent, maxLines).toDouble()
                        }.toFloat()
                val transHeight =
                    if (transSlots.isEmpty()) {
                        0f
                    } else {
                        val perTransGap = (spacingDp * 0.6f).coerceAtLeast(2f)
                        transSlots.sumOf { measureTranslationDp(it.lineIndex, transSp, maxTransLines).toDouble() + perTransGap }.toFloat()
                    }
                return lyricsHeight + gaps + transHeight
            }

            fun trialFits(activeSp: Float): Boolean =
                totalHeight(activeSp) <= availableHeightDp + 0.01f &&
                    (slots.size <= 1 || canCurrentFitCompletely(activeSp, lyricMaxLines))

            fun result(activeSp: Float): LyricLayoutPlan =
                LyricLayoutPlan(
                    visibleIndices = slots.map { it.lineIndex },
                    activeFontSizeSp = activeSp,
                    translationFontSizeSp = transSpFor(activeSp, allowTransShrink),
                    lyricMaxLines = lyricMaxLines,
                    contextMaxLines = contextMaxLines,
                    translationMaxLines = if (transSlots.isNotEmpty()) maxTransLines else 0,
                    lineSpacingDp = spacingDp,
                )

            if (trialFits(maxReq)) return result(maxReq)
            if (floorSp > maxReq || !trialFits(floorSp)) return null
            var lower = floorSp
            var upper = maxReq
            repeat(14) {
                val middle = (lower + upper) * 0.5f
                if (trialFits(middle)) lower = middle else upper = middle
            }
            return result(lower)
        }

        for (floor in listOf(preferredFloor, minReadableSp)) {
            for (subset in subsets) {
                val transCapOptions =
                    if (!hasAnyTranslation || subset.none { it.hasTranslation }) {
                        listOf(0)
                    } else if (subset.size == 1) {
                        listOf(3, 2, 1)
                    } else {
                        listOf(3, 2)
                    }
                val lineLimits =
                    if (subset.size == 1) {
                        if (floor >= preferredFloor) listOf(3 to 1, 2 to 1, 1 to 1) else listOf(1 to 1, 2 to 1, 3 to 1)
                    } else {
                        listOf(3 to 2, 2 to 1)
                    }
                for ((lyricCap, ctxCap) in lineLimits) {
                    for (transCap in transCapOptions) {
                        val spacing = if (subset.size == 1 && transCap <= 1) minOf(preferredSpacing, 4f) else preferredSpacing
                        fitAttempt(subset, lyricCap, ctxCap, transCap, spacing, floor, allowTransShrink = false)?.let { return it }
                    }
                }
            }
        }
        val primary = subsets.last()
        if (hasAnyTranslation) {
            for (lyricCap in listOf(1, 2)) {
                for (transCap in listOf(2, 1)) {
                    fitAttempt(primary, lyricCap, 1, transCap, minOf(preferredSpacing, 2f), minEmergencySp, allowTransShrink = true)
                        ?.let { return it }
                }
            }
        }
        for (lyricCap in listOf(1, 2)) {
            fitAttempt(primary, lyricCap, 1, 0, 0f, minEmergencySp, allowTransShrink = true)?.let { return it }
        }
        val weightSum = primary.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(0.5f)
        val emergencySp = (availableHeightDp / (scale * LINE_HEIGHT_FACTOR * weightSum)).coerceAtLeast(1f)
        return LyricLayoutPlan(
            visibleIndices = primary.map { it.lineIndex },
            activeFontSizeSp = emergencySp,
            translationFontSizeSp = minEmergencySp,
            lyricMaxLines = 1,
            contextMaxLines = 1,
            translationMaxLines = 0,
            lineSpacingDp = 0f,
        )
    }

    private fun candidateSubsets(candidates: List<LyricLineSlot>): List<List<LyricLineSlot>> {
        val currentIdx = candidates.indexOfFirst { it.isCurrent }
        if (currentIdx < 0) return listOf(candidates, candidates.take(1))
        val current = candidates[currentIdx]
        val prev = candidates.getOrNull(currentIdx - 1)
        val next1 = candidates.getOrNull(currentIdx + 1)
        val result = ArrayList<List<LyricLineSlot>>(4)
        result += candidates
        if (candidates.size > 3 && prev != null && next1 != null) {
            result += listOf(prev, current, next1)
        } else if (candidates.size == 3 && currentIdx == 0 && next1 != null) {
            result += listOf(current, next1)
        }
        if (next1 != null) {
            val pair = listOf(current, next1)
            if (pair != result.last()) result += pair
        }
        val single = listOf(current)
        if (single != result.last()) result += single
        return result
    }
}
