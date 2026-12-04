package com.music2ktv.engine.ktv

import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.LyricWord
import com.music2ktv.engine.lyrics.Lyrics
import java.text.BreakIterator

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

/** 纯文本外层单页视觉预算：给出该页允许的最多视觉行数与匹配的目标字号。 */
data class PlainPageBudget(
    val maxLines: Int,
    val fontSizeSp: Float,
    val maxLyricHeightDp: Float,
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
    ): List<LyricPage> = paginate(lineStarts, totalChars, maxLinesPerPage, maxLinesPerPage)

    /** 按可用行数上限切分已换行视觉行，并根据卡拉 OK 已唱字符进度定位当前可见子页。 */
    fun paginate(
        lineStarts: List<Int>,
        totalChars: Int,
        firstPageMaxLines: Int,
        restPageMaxLines: Int,
    ): List<LyricPage> =
        paginateWithHeights(
            lineStarts = lineStarts,
            lineTops = emptyList(),
            lineBottoms = emptyList(),
            totalChars = totalChars,
            firstPageMaxLines = firstPageMaxLines,
            restPageMaxLines = restPageMaxLines,
            firstPageMaxHeight = 0f,
            restPageMaxHeight = 0f,
        )

    /**
     * 同时按视觉行数上限与垂直像素/高度上限切分纯文本视觉行；
     * 遇高字形时在未达行数上限前提前换行分页，且每页至少前进 1 行避免死循环。
     */
    fun paginateWithHeights(
        lineStarts: List<Int>,
        lineTops: List<Float>,
        lineBottoms: List<Float>,
        totalChars: Int,
        firstPageMaxLines: Int,
        restPageMaxLines: Int,
        firstPageMaxHeight: Float,
        restPageMaxHeight: Float,
    ): List<LyricPage> {
        val safeTotal = totalChars.coerceAtLeast(0)
        if (lineStarts.isEmpty()) {
            return listOf(LyricPage(0, 1, 0, safeTotal))
        }
        val firstCap = firstPageMaxLines.coerceAtLeast(1)
        val restCap = restPageMaxLines.coerceAtLeast(1)
        val pages = ArrayList<LyricPage>((lineStarts.size + restCap - 1) / restCap + 1)
        var start = 0
        while (start < lineStarts.size) {
            val isFirst = pages.isEmpty()
            val cap = if (isFirst) firstCap else restCap
            val heightCap = if (isFirst) firstPageMaxHeight else restPageMaxHeight
            var end = start + 1
            if (heightCap > 0f && lineTops.size == lineStarts.size && lineBottoms.size == lineStarts.size) {
                val pageTop = lineTops[start]
                while (end < lineStarts.size && (end - start) < cap) {
                    if ((lineBottoms[end] - pageTop) > heightCap + 0.5f) {
                        break
                    }
                    end++
                }
            } else {
                end = minOf(start + cap, lineStarts.size)
            }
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

/** 单行受限映射结果。 */
data class BoundedLyricLine(
    val line: LyricLine,
    val clipped: Boolean,
)

/** 纯文本歌词经展示预算裁限后的结果；不修改上游或存储原文。 */
data class BoundedPlainLyrics(
    val lines: List<LyricLine>,
    val truncated: Boolean,
    val totalInputLines: Int,
)

/** 同步歌词在当前播放位置附近的受限窗口。 */
data class BoundedSyncedWindow(
    val indices: List<Int>,
    val visibleLines: Map<Int, LyricLine>,
    val truncated: Boolean,
)

/**
 * UI 展示前歌词规模预算与安全切片器：
 * - 单行正上限 [MAX_LINE_DISPLAY_CHARS]=2000 字符（兼容 600 字长句及极长说唱段落，同时把单次 TextMeasurer 排版控制在 ~15ms 内）；
 * - 逐字片段上限 [MAX_WORDS_PER_LINE]=1000 段，限制逐帧染色遍历耗时；
 * - 翻译上限 [MAX_TRANSLATION_DISPLAY_CHARS]=500 字符（UI 最多显示 3 行）；
 * - 同步歌词仅在 [MAX_SYNCED_LINES]=2000 行索引内做二分并仅对当前视窗 ±2 行限长；
 * - 纯文本预先限定最多 [MAX_PLAIN_LINES]=200 行且总计 [MAX_PLAIN_TOTAL_CHARS]=12000 字符，避免万行/兆字节输入在主线程全量排版。
 */
object LyricDisplayBudget {
    const val MAX_LINE_DISPLAY_CHARS = 2_000
    const val MAX_WORDS_PER_LINE = 1_000
    const val MAX_TRANSLATION_DISPLAY_CHARS = 500
    const val MAX_SYNCED_LINES = 2_000
    const val MAX_PLAIN_LINES = 200
    const val MAX_PLAIN_TOTAL_CHARS = 12_000
    const val MAX_PLAIN_PAGES = 600
    const val TRUNCATION_NOTICE = "歌词内容异常过长，已仅展示前段，建议切换其他歌词"

    private const val UNICODE_LOOKBACK_CHARS = 32
    private const val UNICODE_LOOKAHEAD_CHARS = 16

    /** 在 [maxChars] 内返回不撕裂代理对与局部字素簇的截断下标；超长输入仅检查局部窗口，O(1) 时间。 */
    fun safeTextCut(
        text: String,
        maxChars: Int,
    ): Int {
        if (maxChars <= 0 || text.isEmpty()) return 0
        if (text.length <= maxChars) return text.length
        val windowStart = (maxChars - UNICODE_LOOKBACK_CHARS).coerceAtLeast(0)
        val windowEnd = (maxChars + UNICODE_LOOKAHEAD_CHARS).coerceAtMost(text.length)
        val slice = text.substring(windowStart, windowEnd)
        val localTarget = maxChars - windowStart
        val bi = BreakIterator.getCharacterInstance()
        bi.setText(slice)
        val cut =
            if (bi.isBoundary(localTarget)) {
                maxChars
            } else {
                val prev = bi.preceding(localTarget)
                if (prev > 0) windowStart + prev else surrogateSafeCut(text, maxChars)
            }
        return surrogateSafeCut(text, cut)
    }

    private fun surrogateSafeCut(
        text: String,
        limit: Int,
    ): Int {
        var end = limit.coerceIn(0, text.length)
        if (end > 0 && end < text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
            end -= 1
        }
        return end
    }

    fun limitLine(
        line: LyricLine,
        maxChars: Int = MAX_LINE_DISPLAY_CHARS,
        maxWords: Int = MAX_WORDS_PER_LINE,
        maxTranslationChars: Int = MAX_TRANSLATION_DISPLAY_CHARS,
        keepWords: Boolean = true,
    ): BoundedLyricLine {
        val rawTrans = line.translation
        val transClipped = rawTrans != null && rawTrans.length > maxTranslationChars
        val safeTrans =
            if (transClipped) {
                rawTrans.substring(0, safeTextCut(rawTrans, maxTranslationChars))
            } else {
                rawTrans
            }

        if (!keepWords || line.words.isEmpty()) {
            val textClipped = line.text.length > maxChars
            val safeText =
                if (textClipped) {
                    line.text.substring(0, safeTextCut(line.text, maxChars))
                } else {
                    line.text
                }
            val clearedWords = !keepWords && line.words.isNotEmpty()
            val out =
                if (!textClipped && !transClipped && !clearedWords) {
                    line
                } else {
                    line.copy(
                        text = safeText,
                        words = if (keepWords) line.words else emptyList(),
                        translation = safeTrans,
                    )
                }
            return BoundedLyricLine(out, clipped = textClipped || transClipped)
        }

        val keptWords = ArrayList<LyricWord>(minOf(line.words.size, maxWords))
        var accChars = 0
        var textClipped = false
        for (w in line.words) {
            if (keptWords.size >= maxWords) {
                textClipped = true
                break
            }
            val remaining = maxChars - accChars
            if (remaining <= 0) {
                textClipped = true
                break
            }
            if (w.text.length <= remaining) {
                keptWords += w
                accChars += w.text.length
            } else {
                val cut = safeTextCut(w.text, remaining)
                if (cut > 0) {
                    val span = (w.endMs - w.startMs).coerceAtLeast(0L)
                    val partEnd = w.startMs + (span * cut) / w.text.length
                    keptWords += w.copy(endMs = partEnd, text = w.text.substring(0, cut))
                    accChars += cut
                }
                textClipped = true
                break
            }
        }

        // 若单字片段数本身未对齐 text 长度导致 text 仍超限，兜底再对拼接文本裁切以保持一致性
        val joined = if (!textClipped && accChars == line.text.length) line.text else keptWords.joinToString("") { it.text }
        val finalText =
            if (joined.length <= maxChars) {
                joined
            } else {
                textClipped = true
                joined.substring(0, safeTextCut(joined, maxChars))
            }
        val finalEndMs =
            if (!textClipped) {
                line.endMs
            } else {
                keptWords.lastOrNull()?.endMs?.coerceAtLeast(line.startMs) ?: line.endMs
            }
        val out =
            if (!textClipped && !transClipped) {
                line
            } else {
                line.copy(
                    endMs = finalEndMs,
                    text = finalText,
                    words = keptWords,
                    translation = safeTrans,
                )
            }
        return BoundedLyricLine(out, clipped = textClipped || transClipped)
    }

    /** 仅为纯文本准备有界输入列表：至多取 [MAX_PLAIN_LINES] 行且总字符不超过 [MAX_PLAIN_TOTAL_CHARS]。 */
    fun preparePlain(lyrics: Lyrics): BoundedPlainLyrics {
        if (lyrics.lines.isEmpty()) return BoundedPlainLyrics(emptyList(), truncated = false, totalInputLines = 0)
        val lineLimit = minOf(lyrics.lines.size, MAX_PLAIN_LINES)
        val out = ArrayList<LyricLine>(minOf(lineLimit, 64))
        var totalChars = 0
        var truncated = lyrics.lines.size > MAX_PLAIN_LINES
        for (i in 0 until lineLimit) {
            val remaining = MAX_PLAIN_TOTAL_CHARS - totalChars
            if (remaining <= 0) {
                truncated = true
                break
            }
            val bounded =
                limitLine(
                    line = lyrics.lines[i],
                    maxChars = minOf(MAX_LINE_DISPLAY_CHARS, remaining),
                    maxWords = 0,
                    maxTranslationChars = MAX_TRANSLATION_DISPLAY_CHARS,
                    keepWords = false,
                )
            if (bounded.clipped) truncated = true
            out += bounded.line
            totalChars += bounded.line.text.length
        }
        return BoundedPlainLyrics(
            lines = out,
            truncated = truncated,
            totalInputLines = lyrics.lines.size,
        )
    }

    /** 在 [MAX_SYNCED_LINES] 上限内二分定位当前播放行下标；未开唱返回 -1。 */
    fun syncedIndexAt(
        lyrics: Lyrics,
        positionMs: Long,
    ): Int {
        if (!lyrics.synced || lyrics.lines.isEmpty()) return -1
        var lo = 0
        var hi = minOf(lyrics.lines.size, MAX_SYNCED_LINES) - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lyrics.lines[mid].startMs <= positionMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    /** 仅提取当前播放位置附近的 [currentIndex - 1 .. currentIndex + 2] 并就地限长，O(1) 视窗。 */
    fun prepareSyncedWindow(
        lyrics: Lyrics,
        currentIndex: Int,
    ): BoundedSyncedWindow {
        if (lyrics.lines.isEmpty()) return BoundedSyncedWindow(emptyList(), emptyMap(), truncated = false)
        val lineCapExceeded = lyrics.lines.size > MAX_SYNCED_LINES
        val searchableCount = minOf(lyrics.lines.size, MAX_SYNCED_LINES)
        val clampedCurrent = currentIndex.coerceIn(0, searchableCount - 1)
        val indices =
            listOf(clampedCurrent - 1, clampedCurrent, clampedCurrent + 1, clampedCurrent + 2)
                .filter { it in 0 until searchableCount }
        val visible = HashMap<Int, LyricLine>(indices.size)
        var clippedAny = false
        for (idx in indices) {
            val bounded = limitLine(lyrics.lines[idx])
            if (bounded.clipped) clippedAny = true
            visible[idx] = bounded.line
        }
        return BoundedSyncedWindow(
            indices = indices,
            visibleLines = visible,
            truncated = lineCapExceeded || clippedAny,
        )
    }
}

/**
 * 纯文本歌词翻页状态：负责切换歌曲或切换歌词候选时重置页偏移，
 * 并在字号、字体或翻译开关变化导致真实页数变化后把偏移夹紧到 `[0, pageCount - 1]`。
 */
data class PlainLyricPagingState(
    val songId: Long? = null,
    val selectedCandidate: Int = 0,
    val lyrics: Lyrics = Lyrics.EMPTY,
    val pageCount: Int = 0,
    val pageIndex: Int = 0,
) {
    val active: Boolean get() = !lyrics.synced && pageCount > 0

    val shownPageNumber: Int get() = if (pageCount <= 0) 0 else (pageIndex + 1).coerceIn(1, pageCount)

    fun syncSource(
        songId: Long?,
        selectedCandidate: Int,
        lyrics: Lyrics,
    ): PlainLyricPagingState {
        if (this.songId == songId && this.selectedCandidate == selectedCandidate && this.lyrics == lyrics) {
            return this
        }
        return PlainLyricPagingState(
            songId = songId,
            selectedCandidate = selectedCandidate,
            lyrics = lyrics,
            pageCount = 0,
            pageIndex = 0,
        )
    }

    fun updatePageCount(reportedCount: Int): PlainLyricPagingState {
        val safeCount = if (lyrics.synced || lyrics.lines.isEmpty()) 0 else reportedCount.coerceAtLeast(0)
        val clampedIndex = if (safeCount <= 0) 0 else pageIndex.coerceIn(0, safeCount - 1)
        if (safeCount == pageCount && clampedIndex == pageIndex) return this
        return copy(pageCount = safeCount, pageIndex = clampedIndex)
    }

    fun step(delta: Int): PlainLyricPagingState {
        if (!active || delta == 0) return this
        val next = (pageIndex + delta).coerceIn(0, pageCount - 1)
        return if (next == pageIndex) this else copy(pageIndex = next)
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

    /** 计算纯文本歌词按当前视口、字号、字体缩放与译文占位可完整显示的单页最大视觉行数（1..3）及对应预算。 */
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
                measureTranslationDp(planned.translationFontSizeSp, planned.translationMaxLines) +
                    perTransGap +
                    planned.lineSpacingDp
            }
        return PlainPageBudget(
            maxLines = planned.lyricMaxLines.coerceIn(1, 3),
            fontSizeSp = planned.activeFontSizeSp,
            maxLyricHeightDp = (availableHeightDp - transReserve).coerceAtLeast(1f),
        )
    }

    /** 计算纯文本歌词按当前视口、字号、字体缩放与译文占位可完整显示的单页最大视觉行数（1..3）。 */
    fun resolvePlainPageMaxLines(
        requestedSp: Int,
        availableHeightDp: Float,
        fontScale: Float = 1f,
        hasTranslation: Boolean = false,
        measureLineDp: (fontSizeSp: Float, maxLines: Int) -> Float = { sp, lines ->
            lines * sp * fontScale.coerceAtLeast(0.5f) * LINE_HEIGHT_FACTOR
        },
        measureTranslationDp: (translationSp: Float, maxLines: Int) -> Float = { _, _ -> 0f },
    ): Int =
        resolvePlainPageBudget(
            requestedSp = requestedSp,
            availableHeightDp = availableHeightDp,
            fontScale = fontScale,
            hasTranslation = hasTranslation,
            measureLineDp = measureLineDp,
            measureTranslationDp = measureTranslationDp,
        ).maxLines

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

            fun trialFits(activeSp: Float): Boolean =
                totalHeight(activeSp) <= availableHeightDp + 0.01f &&
                    (slots.size <= 1 || canCurrentFitCompletely(activeSp, lyricMaxLines))

            if (trialFits(maxReq)) {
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
            if (floorSp > maxReq || !trialFits(floorSp)) return null
            var lo = floorSp
            var hi = maxReq
            repeat(14) {
                val mid = (lo + hi) * 0.5f
                if (trialFits(mid)) lo = mid else hi = mid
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
                        // 在近请求字号(preferredFloor)下先尝试 3/2 行，容不下 2 行时优先尝试 1 行保住大字号与译文，再按必要缩字
                        if (floor >= preferredFloor) {
                            listOf(3 to 1, 2 to 1, 1 to 1)
                        } else {
                            listOf(1 to 1, 2 to 1, 3 to 1)
                        }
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
