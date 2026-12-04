package com.music2ktv.engine.ktv

import com.music2ktv.engine.lyrics.KaraokeProgress
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.LyricWord
import com.music2ktv.engine.lyrics.Lyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun displayBudgetProtectsUnicodeBoundariesAcrossOversizedSingleLineWithoutMutatingInput() {
        // 1999 个 ASCII + '😀'（代理对占 2 个 UTF-16 code unit）：在 2000 上限处不得留下孤立高代理项
        val boundaryEmoji = "a".repeat(LyricDisplayBudget.MAX_LINE_DISPLAY_CHARS - 1) + "😀" + "x".repeat(50_000)
        val rawPlain = Lyrics(listOf(LyricLine(0L, 0L, boundaryEmoji)), synced = false)
        val boundedPlain = LyricDisplayBudget.preparePlain(rawPlain)
        assertTrue(boundedPlain.truncated)
        assertEquals(1, boundedPlain.lines.size)
        val cutText = boundedPlain.lines.first().text
        assertTrue(cutText.length <= LyricDisplayBudget.MAX_LINE_DISPLAY_CHARS - 1)
        assertFalse(Character.isHighSurrogate(cutText.last()))
        // 上游与存储原文对象保持原样，不原地改写
        assertEquals(boundaryEmoji, rawPlain.lines.first().text)

        // 组合附加符号（'e' + U+0301）跨界也不得把基底字符和音标拆开
        val combiningText = "b".repeat(LyricDisplayBudget.MAX_LINE_DISPLAY_CHARS - 1) + "e\u0301" + "tail"
        val combiningCut = LyricDisplayBudget.safeTextCut(combiningText, LyricDisplayBudget.MAX_LINE_DISPLAY_CHARS)
        assertEquals(LyricDisplayBudget.MAX_LINE_DISPLAY_CHARS - 1, combiningCut)

        // 同步超长单行同样只在视窗内限制为 <= 2000 字符且提示截断
        val rawSynced = Lyrics(listOf(LyricLine(0L, 10_000L, boundaryEmoji)), synced = true)
        val window = LyricDisplayBudget.prepareSyncedWindow(rawSynced, currentIndex = 0)
        assertTrue(window.truncated)
        assertEquals(cutText, window.visibleLines[0]?.text)
    }

    @Test
    fun displayBudgetCapsManyShortLinesAndLargeTranslationsAndWordSegments() {
        val rawManyPlain = Lyrics(List(25_000) { i -> LyricLine(0L, 0L, "第 $i 行短词") }, synced = false)
        val boundedPlain = LyricDisplayBudget.preparePlain(rawManyPlain)
        assertTrue(boundedPlain.truncated)
        assertEquals(LyricDisplayBudget.MAX_PLAIN_LINES, boundedPlain.lines.size)
        assertEquals(25_000, boundedPlain.totalInputLines)

        val rawManySynced = Lyrics(List(25_000) { i -> LyricLine(i * 1_000L, (i + 1) * 1_000L, "行$i") }, synced = true)
        val idxAtEnd = LyricDisplayBudget.syncedIndexAt(rawManySynced, 24_000_000L)
        assertEquals(LyricDisplayBudget.MAX_SYNCED_LINES - 1, idxAtEnd)
        val syncedWindow = LyricDisplayBudget.prepareSyncedWindow(rawManySynced, idxAtEnd)
        assertTrue(syncedWindow.truncated)
        assertTrue(syncedWindow.indices.all { it < LyricDisplayBudget.MAX_SYNCED_LINES })

        // 超大分词数（10000 词）与超大翻译（5000 字）须截断到阈值内，且保留逐字拼接与时间轴一致性
        val hugeWords = List(10_000) { idx -> LyricWord(idx * 10L, (idx + 1) * 10L, "字") }
        val hugeTrans = "译".repeat(5_000)
        val monsterLine = LyricLine(0L, 100_000L, hugeWords.joinToString("") { it.text }, hugeWords, translation = hugeTrans)
        val limited = LyricDisplayBudget.limitLine(monsterLine)
        assertTrue(limited.clipped)
        assertEquals(LyricDisplayBudget.MAX_WORDS_PER_LINE, limited.line.words.size)
        assertEquals(limited.line.words.joinToString("") { it.text }, limited.line.text)
        assertEquals(LyricDisplayBudget.MAX_WORDS_PER_LINE * 10L, limited.line.endMs)
        assertEquals(LyricDisplayBudget.MAX_TRANSLATION_DISPLAY_CHARS, limited.line.translation?.length)
        assertEquals(500.5f, KaraokeProgress.sungChars(limited.line, 5_005L), 0.01f)
    }

    @Test
    fun legitimate600CharLinesPassThroughBudgetUntruncatedAndReachFinalCharacter() {
        val text600 = "星".repeat(599) + "末"
        val words600 = text600.mapIndexed { i, ch -> LyricWord(i * 100L, (i + 1) * 100L, ch.toString()) }
        val synced600 = Lyrics(listOf(LyricLine(0L, 60_000L, text600, words600)), synced = true)
        val window = LyricDisplayBudget.prepareSyncedWindow(synced600, 0)
        assertFalse(window.truncated)
        assertEquals(600, window.visibleLines[0]?.text?.length)
        assertEquals('末', window.visibleLines[0]?.text?.last())
        assertEquals(600, window.visibleLines[0]?.words?.size)

        val plain600 = Lyrics(listOf(LyricLine(0L, 0L, text600)), synced = false)
        val boundedPlain = LyricDisplayBudget.preparePlain(plain600)
        assertFalse(boundedPlain.truncated)
        assertEquals(text600, boundedPlain.lines.single().text)
    }

    @Test
    fun plainLyricPagingStateResetsOnSamePageCountCandidateSwitchAndClampsOnResizeOrEmpty() {
        val candA = Lyrics(List(5) { LyricLine(0L, 0L, "候选 A 行 $it") }, synced = false)
        val candB = Lyrics(List(5) { LyricLine(0L, 0L, "候选 B 行 $it") }, synced = false)
        val candBSameContent = Lyrics(List(5) { LyricLine(0L, 0L, "候选 B 行 $it") }, synced = false)
        val syncedC = Lyrics(listOf(LyricLine(0L, 5_000L, "同步歌词")), synced = true)

        var state = PlainLyricPagingState().syncSource(songId = 1L, selectedCandidate = 0, lyrics = candA)
        state = state.updatePageCount(5).step(3)
        assertTrue(state.active)
        assertEquals(3, state.pageIndex)
        assertEquals(4, state.shownPageNumber)

        // 同一首歌切换到同页数（5 页）的不同纯文本候选：offset 复位至 0，且允许回传新候选真实页数
        state = state.syncSource(songId = 1L, selectedCandidate = 1, lyrics = candB)
        assertEquals(0, state.pageIndex)
        assertEquals(0, state.pageCount)
        state = state.updatePageCount(5)
        assertEquals(5, state.pageCount)
        assertEquals(0, state.pageIndex)
        assertEquals(1, state.shownPageNumber)

        // 同页数甚至文本内容相同但候选序号变更时也必须复位
        state = state.step(4)
        assertEquals(4, state.pageIndex)
        state = state.syncSource(songId = 1L, selectedCandidate = 2, lyrics = candBSameContent).updatePageCount(5)
        assertEquals(0, state.pageIndex)
        assertEquals(5, state.pageCount)

        // 字号变大页数变为 8：当前在第 3 页（idx=2）保持 idx=2；字号变小页数缩为 2：夹紧到末页 idx=1
        state = state.updatePageCount(8).step(2)
        assertEquals(2, state.pageIndex)
        state = state.updatePageCount(2)
        assertEquals(1, state.pageIndex)
        assertEquals(2, state.shownPageNumber)

        // 切至同步歌词候选与空歌词时，active=false、页码归 0
        state = state.syncSource(songId = 1L, selectedCandidate = 3, lyrics = syncedC).updatePageCount(5)
        assertFalse(state.active)
        assertEquals(0, state.pageCount)
        assertEquals(0, state.pageIndex)

        state = state.syncSource(songId = 1L, selectedCandidate = 0, lyrics = Lyrics.EMPTY).updatePageCount(3)
        assertFalse(state.active)
        assertEquals(0, state.pageCount)
        assertEquals(0, state.shownPageNumber)
    }

    @Test
    fun resolvePlainPageMaxLinesAndCanCurrentFitPreventUnreachablePlainSubpages() {
        // 复现线性 fontScale=2.0 场景：540dp x 355dp、72sp、无翻译 -> 2 行（~65.7sp >= preferredFloor=56.16sp）
        val budgetNoTrans355 =
            LyricLayoutMetrics.resolvePlainPageBudget(
                requestedSp = 72,
                availableHeightDp = 355f,
                fontScale = 2.0f,
                hasTranslation = false,
            )
        assertEquals(2, budgetNoTrans355.maxLines)
        assertTrue(budgetNoTrans355.fontSizeSp >= 72f * 0.78f)

        // 355dp 开启翻译（单行译文约 51.2dp）后 2 行无法保持 preferredFloor，应优先选 1 行并保住接近 72sp 大字号（而非降半退回 3 行）
        val budgetWithTrans355 =
            LyricLayoutMetrics.resolvePlainPageBudget(
                requestedSp = 72,
                availableHeightDp = 355f,
                fontScale = 2.0f,
                hasTranslation = true,
                measureTranslationDp = { transSp, maxLines -> transSp * 2.0f * 1.28f * minOf(maxLines, 1) },
            )
        assertEquals(1, budgetWithTrans355.maxLines)
        assertTrue("expected near-requested font, was ${budgetWithTrans355.fontSizeSp}", budgetWithTrans355.fontSizeSp >= 72f * 0.78f)

        // 250dp、72sp、fontScale=2.0：无论是否开启翻译，均应保住 1 行接近请求字号（72sp/近72sp），而非跌落到半字号 3 行
        val budget250NoTrans =
            LyricLayoutMetrics.resolvePlainPageBudget(
                requestedSp = 72,
                availableHeightDp = 250f,
                fontScale = 2.0f,
                hasTranslation = false,
            )
        assertEquals(1, budget250NoTrans.maxLines)
        assertEquals(72f, budget250NoTrans.fontSizeSp, 0.01f)

        val budget250Trans =
            LyricLayoutMetrics.resolvePlainPageBudget(
                requestedSp = 72,
                availableHeightDp = 250f,
                fontScale = 2.0f,
                hasTranslation = true,
                measureTranslationDp = { transSp, maxLines -> transSp * 2.0f * 1.28f * minOf(maxLines, 1) },
            )
        assertEquals(1, budget250Trans.maxLines)
        assertTrue(budget250Trans.fontSizeSp >= 72f * 0.78f)

        val text = "AAAAAA BBBBBB CCCCCC"
        val starts = listOf(0, 7, 14) // 模拟在 72sp * 2.0 下每词折一行的 3 行起止索引
        val pages = LyricPagePlanner.paginate(starts, text.length, budgetNoTrans355.maxLines)
        assertEquals(2, pages.size)
        assertEquals("AAAAAA BBBBBB ", text.substring(pages[0].charStart, pages[0].charEndExclusive))
        assertEquals("CCCCCC", text.substring(pages[1].charStart, pages[1].charEndExclusive))

        // 验证 520dp 高度下（单独可显示 3 行，但加上下句后只能放 2 行）：canCurrentFitCompletely 禁止为塞入下一句而裁掉第 3 行
        val threeLineCap =
            LyricLayoutMetrics.resolvePlainPageMaxLines(
                requestedSp = 72,
                availableHeightDp = 520f,
                fontScale = 2.0f,
                hasTranslation = false,
            )
        assertEquals(3, threeLineCap)

        val plan =
            LyricLayoutMetrics.plan(
                requestedSp = 72,
                availableHeightDp = 520f,
                fontScale = 2.0f,
                candidates =
                    listOf(
                        LyricLineSlot(0, isCurrent = true, weight = 1f, hasTranslation = false),
                        LyricLineSlot(1, isCurrent = false, weight = 0.72f, hasTranslation = false),
                    ),
                measureLineDp = { idx, sp, _, cap ->
                    val actualLines = if (idx == 0) 3 else 1
                    minOf(actualLines, cap) * sp * 2.0f * LyricLayoutMetrics.LINE_HEIGHT_FACTOR
                },
                canCurrentFitCompletely = { _, maxLines -> maxLines >= 3 },
            )
        assertEquals(listOf(0), plan.visibleIndices)
        assertEquals(3, plan.lyricMaxLines)

        // 首行带译文收紧 firstPageMaxLines=1、后续页保持 restPageMaxLines=2 的分段切分
        val transPages = LyricPagePlanner.paginate(listOf(0, 10, 20, 30), 40, firstPageMaxLines = 1, restPageMaxLines = 2)
        assertEquals(
            listOf(
                LyricPage(0, 1, 0, 10),
                LyricPage(1, 3, 10, 30),
                LyricPage(3, 4, 30, 40),
            ),
            transPages,
        )

        // 高字形超出 sample 预期行高时，paginateWithHeights 必须提前按真实垂直像素上限切页，且至少每页推进 1 行
        val tallPages =
            LyricPagePlanner.paginateWithHeights(
                lineStarts = listOf(0, 5, 10),
                lineTops = listOf(0f, 180f, 360f),
                lineBottoms = listOf(180f, 360f, 540f),
                totalChars = 15,
                firstPageMaxLines = 2,
                restPageMaxLines = 2,
                firstPageMaxHeight = 300f,
                restPageMaxHeight = 300f,
            )
        assertEquals(
            listOf(
                LyricPage(0, 1, 0, 5),
                LyricPage(1, 2, 5, 10),
                LyricPage(2, 3, 10, 15),
            ),
            tallPages,
        )
    }
}
