package com.music2ktv.engine.ktv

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
    ): List<LyricPage> =
        paginateWithHeights(
            lineStarts = lineStarts,
            lineTops = emptyList(),
            lineBottoms = emptyList(),
            totalChars = totalChars,
            firstPageMaxLines = maxLinesPerPage,
            restPageMaxLines = maxLinesPerPage,
            firstPageMaxHeight = 0f,
            restPageMaxHeight = 0f,
        )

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
        for (index in 0 until pages.lastIndex) {
            if (sungChars < pages[index].charEndExclusive) return pages[index]
        }
        return pages.last()
    }
}
