package com.music2ktv.engine.ktv

enum class LyricFont { SANS, SERIF, MONOSPACE }

/** 关闭动画或暂停时将全部频段归零，确保画面静止。 */
object SpectrumLevels {
    fun effectiveEnergy(
        energy: Float,
        animate: Boolean,
    ): Float = if (animate) energy.coerceIn(0f, 1f) else 0f

    fun effectiveLevels(
        levels: List<Float>,
        animate: Boolean,
    ): List<Float> =
        if (animate) {
            levels.map { it.coerceIn(0f, 1f) }
        } else {
            List(levels.size) { 0f }
        }
}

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

data class KtvSceneVerticalSpace(
    val topPadDp: Float,
    val bottomPadDp: Float,
    val notesBaselineFromBottomDp: Float,
    val compactNotes: Boolean,
)

/** 换行后当前行或纯文本分页切片：字符区间为半开区间 `[charStart, charEndExclusive)`。 */
data class LyricPage(
    val lineStart: Int,
    val lineEndExclusive: Int,
    val charStart: Int,
    val charEndExclusive: Int,
)

/** 按可用行数上限切分已换行视觉行，并根据卡拉 OK 已唱字符进度定位当前可见子页。 */
object LyricPagePlanner {
    fun paginate(
        lineStarts: List<Int>,
        totalChars: Int,
        maxLinesPerPage: Int,
    ): List<LyricPage> {
        val safeTotal = totalChars.coerceAtLeast(0)
        if (lineStarts.isEmpty()) {
            return listOf(LyricPage(0, 1, 0, safeTotal))
        }
        val cap = maxLinesPerPage.coerceAtLeast(1)
        val pages = ArrayList<LyricPage>((lineStarts.size + cap - 1) / cap)
        var start = 0
        while (start < lineStarts.size) {
            val end = minOf(start + cap, lineStarts.size)
            val charStart = lineStarts[start].coerceIn(0, safeTotal)
            val charEnd =
                if (end < lineStarts.size) {
                    lineStarts[end].coerceIn(charStart, safeTotal)
                } else {
                    safeTotal
                }
            pages += LyricPage(start, end, charStart, charEnd)
            start = end
        }
        return pages
    }

    fun pageForChars(
        pages: List<LyricPage>,
        sungChars: Float,
    ): LyricPage {
        if (pages.isEmpty()) return LyricPage(0, 1, 0, 0)
        for (i in 0 until pages.lastIndex) {
            if (sungChars < pages[i].charEndExclusive) return pages[i]
        }
        return pages.last()
    }
}

/** 固定演唱布局的垂直留白与多行换行歌词预算规划。 */
object LyricLayoutMetrics {
    const val DEFAULT_FONT_SIZE_SP = 36
    const val MIN_FONT_SIZE_SP = 24
    const val MAX_FONT_SIZE_SP = 72
    const val FONT_SIZE_STEP_SP = 4
    const val LINE_HEIGHT_FACTOR = 1.35f

    fun clampFontSizeSp(sizeSp: Int): Int = sizeSp.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)

    fun translationFontSizeSp(activeFontSizeSp: Float): Float = (activeFontSizeSp * 0.50f).coerceIn(12f, 20f)

    fun verticalInsets(
        isTouch: Boolean,
        viewportHeightDp: Float,
        safeTopDp: Float = 0f,
        safeBottomDp: Float = 0f,
        measuredBottomHudDp: Float = 0f,
    ): KtvSceneVerticalSpace {
        val safeTop = safeTopDp.coerceAtLeast(0f)
        val safeBottom = safeBottomDp.coerceAtLeast(0f)
        val topPadDp = safeTop + (if (isTouch) 12f else 27f)
        val compactNotes = isTouch || viewportHeightDp < 380f
        val notePeakAboveBaselineDp = if (compactNotes) 24f else 36f
        val bottomHudFallback = if (isTouch) 64f else 66f
        val effectiveBottomHudDp = maxOf(measuredBottomHudDp, bottomHudFallback)
        val notesBaseline = safeBottom + effectiveBottomHudDp + 6f
        val bottomPadDp = notesBaseline + notePeakAboveBaselineDp + 6f
        return KtvSceneVerticalSpace(
            topPadDp = topPadDp,
            bottomPadDp = bottomPadDp,
            notesBaselineFromBottomDp = notesBaseline,
            compactNotes = compactNotes,
        )
    }

    /**
     * 按可用高度、字体缩放及换行后歌词/翻译真实高度分配可见行与字号。
     * 优先保留用户请求字号量级，空间不足时先裁减外围上下文行，再收紧换行上限或缩字号；
     * 极端窄高下仍优先保住当前行与当前行翻译。
     */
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
            return if (allowTransShrink) {
                minOf(normal, (activeSp * 0.65f).coerceAtLeast(minEmergencySp))
            } else {
                normal
            }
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
                        transSlots
                            .sumOf {
                                measureTranslationDp(it.lineIndex, transSp, maxTransLines).toDouble() + perTransGap
                            }.toFloat()
                    }
                return lyricsHeight + gaps + transHeight
            }

            if (totalHeight(maxReq) <= availableHeightDp + 0.01f) {
                return LyricLayoutPlan(
                    visibleIndices = slots.map { it.lineIndex },
                    activeFontSizeSp = maxReq,
                    translationFontSizeSp = transSpFor(maxReq, allowTransShrink),
                    lyricMaxLines = lyricMaxLines,
                    contextMaxLines = contextMaxLines,
                    translationMaxLines = if (transSlots.isNotEmpty()) maxTransLines else 0,
                    lineSpacingDp = spacingDp,
                )
            }
            if (floorSp > maxReq || totalHeight(floorSp) > availableHeightDp + 0.01f) return null
            var lo = floorSp
            var hi = maxReq
            repeat(14) {
                val mid = (lo + hi) * 0.5f
                if (totalHeight(mid) <= availableHeightDp + 0.01f) lo = mid else hi = mid
            }
            return LyricLayoutPlan(
                visibleIndices = slots.map { it.lineIndex },
                activeFontSizeSp = lo,
                translationFontSizeSp = transSpFor(lo, allowTransShrink),
                lyricMaxLines = lyricMaxLines,
                contextMaxLines = contextMaxLines,
                translationMaxLines = if (transSlots.isNotEmpty()) maxTransLines else 0,
                lineSpacingDp = spacingDp,
            )
        }

        // 先尝试保持用户请求字号量级（至多缩至 0.78x），不足时按子集裁减外围上下文行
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
                        listOf(3 to 1, 2 to 1)
                    } else {
                        listOf(3 to 2, 2 to 1)
                    }
                for ((lyricCap, ctxCap) in lineLimits) {
                    for (transCap in transCapOptions) {
                        val spacing =
                            if (subset.size == 1 && transCap <= 1) minOf(preferredSpacing, 4f) else preferredSpacing
                        fitAttempt(subset, lyricCap, ctxCap, transCap, spacing, floor, allowTransShrink = false)?.let {
                            return it
                        }
                    }
                }
            }
        }

        val primary = subsets.last()
        if (hasAnyTranslation) {
            for (transCap in listOf(2, 1)) {
                fitAttempt(primary, 2, 1, transCap, minOf(preferredSpacing, 2f), minEmergencySp, allowTransShrink = true)
                    ?.let { return it }
            }
        }
        fitAttempt(primary, 2, 1, 0, 0f, minEmergencySp, allowTransShrink = true)?.let { return it }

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
