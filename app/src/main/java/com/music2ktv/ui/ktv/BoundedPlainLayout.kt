package com.music2ktv.ui.ktv

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.music2ktv.engine.ktv.BoundedPlainLyrics
import com.music2ktv.engine.ktv.LyricDisplayBudget
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.ktv.LyricPagePlanner
import com.music2ktv.engine.ktv.PlainPageBudget
import com.music2ktv.engine.lyrics.LyricLine

internal data class BoundedPlainLayout(
    val lines: List<LyricLine>,
    val truncated: Boolean,
)

internal fun layoutPlainLyrics(
    plain: BoundedPlainLyrics?,
    fontSizeSp: Int,
    fontFamily: FontFamily,
    widthPx: Int,
    availableHeightDp: Float,
    showTranslation: Boolean,
    density: Density,
    measurer: TextMeasurer,
): BoundedPlainLayout {
    if (plain == null) return BoundedPlainLayout(emptyList(), truncated = false)

    fun measureSampleLineDp(
        fontSp: Float,
        lines: Int,
    ): Float {
        val sample = if (lines <= 1) "月" else Array(lines) { "月" }.joinToString("\n")
        val measured =
            measurer.measure(
                text = AnnotatedString(sample),
                style = lyricTextStyle(fontSp, fontFamily, FontWeight.Bold),
                softWrap = false,
                maxLines = lines,
            )
        return with(density) {
            measured.size.height
                .toDp()
                .value
        }
    }

    fun measureTranslationDp(
        text: String,
        fontSp: Float,
        maxLines: Int,
    ): Float {
        if (text.isEmpty() || maxLines <= 0) return 0f
        val measured =
            measurer.measure(
                text = AnnotatedString(text),
                style = translationTextStyle(fontSp, fontFamily),
                softWrap = true,
                overflow = TextOverflow.Ellipsis,
                maxLines = maxLines,
                constraints = Constraints(maxWidth = widthPx),
            )
        return with(density) {
            measured.size.height
                .toDp()
                .value
        }
    }

    fun budget(translation: String?): PlainPageBudget =
        LyricLayoutMetrics.resolvePlainPageBudget(
            requestedSp = fontSizeSp,
            availableHeightDp = availableHeightDp,
            fontScale = density.fontScale,
            hasTranslation = translation != null,
            measureLineDp = ::measureSampleLineDp,
            measureTranslationDp = { translationSp, maxLines ->
                if (translation == null) 0f else measureTranslationDp(translation, translationSp, maxLines)
            },
        )

    fun paginateSlice(
        text: String,
        fontSp: Float,
        firstBudget: PlainPageBudget,
        restBudget: PlainPageBudget,
    ): List<Pair<Int, Int>> {
        val measured =
            measurer.measure(
                text = AnnotatedString(text),
                style = lyricTextStyle(fontSp, fontFamily, FontWeight.Bold),
                softWrap = true,
                overflow = TextOverflow.Clip,
                maxLines = Int.MAX_VALUE,
                constraints = Constraints(maxWidth = widthPx),
            )
        val count = measured.lineCount.coerceAtLeast(1)
        return LyricPagePlanner
            .paginateWithHeights(
                lineStarts = List(count) { measured.getLineStart(it) },
                lineTops = List(count) { measured.getLineTop(it) },
                lineBottoms = List(count) { measured.getLineBottom(it) },
                totalChars = text.length,
                firstPageMaxLines = firstBudget.maxLines,
                restPageMaxLines = restBudget.maxLines,
                firstPageMaxHeight = with(density) { firstBudget.maxLyricHeightDp.dp.toPx() },
                restPageMaxHeight = with(density) { restBudget.maxLyricHeightDp.dp.toPx() },
            ).map { it.charStart to it.charEndExclusive }
    }

    val baseBudget = budget(null)
    val output = ArrayList<LyricLine>(plain.lines.size)
    var wrapTruncated = false

    fun appendPages(
        text: String,
        ranges: List<Pair<Int, Int>>,
        translation: String?,
    ) {
        for ((pageIndex, range) in ranges.withIndex()) {
            if (output.size >= LyricDisplayBudget.MAX_PLAIN_PAGES) {
                wrapTruncated = true
                break
            }
            output +=
                LyricLine(
                    startMs = 0L,
                    endMs = 0L,
                    text = text.substring(range.first, range.second),
                    translation = if (pageIndex == 0) translation else null,
                )
        }
    }

    for (line in plain.lines) {
        if (output.size >= LyricDisplayBudget.MAX_PLAIN_PAGES) {
            wrapTruncated = true
            break
        }
        if (line.text.isEmpty()) {
            output += line
            continue
        }
        val translation = if (showTranslation) line.translation?.takeIf { it.isNotBlank() } else null
        val firstBudget = if (translation == null) baseBudget else budget(translation)
        val firstHeightPx = with(density) { firstBudget.maxLyricHeightDp.dp.toPx() }
        val probe =
            measurer.measure(
                text = AnnotatedString(line.text),
                style = lyricTextStyle(firstBudget.fontSizeSp, fontFamily, FontWeight.Bold),
                softWrap = true,
                overflow = TextOverflow.Clip,
                maxLines = firstBudget.maxLines,
                constraints = Constraints(maxWidth = widthPx),
            )
        if (!probe.hasVisualOverflow && probe.size.height <= firstHeightPx + 0.5f) {
            output += line
        } else if (firstBudget.fontSizeSp == baseBudget.fontSizeSp) {
            appendPages(line.text, paginateSlice(line.text, firstBudget.fontSizeSp, firstBudget, baseBudget), line.translation)
        } else {
            val firstRange = paginateSlice(line.text, firstBudget.fontSizeSp, firstBudget, baseBudget).first()
            appendPages(line.text, listOf(firstRange), line.translation)
            if (firstRange.second < line.text.length && !wrapTruncated) {
                val tail = line.text.substring(firstRange.second)
                appendPages(tail, paginateSlice(tail, baseBudget.fontSizeSp, baseBudget, baseBudget), null)
            }
        }
        if (wrapTruncated) break
    }
    return BoundedPlainLayout(output, plain.truncated || wrapTruncated)
}
