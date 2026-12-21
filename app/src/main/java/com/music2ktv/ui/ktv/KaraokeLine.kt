package com.music2ktv.ui.ktv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import com.music2ktv.engine.ktv.LyricPage
import com.music2ktv.engine.ktv.LyricPagePlanner
import com.music2ktv.engine.lyrics.KaraokeProgress
import com.music2ktv.engine.lyrics.LyricLine
import kotlin.math.ceil

private data class MeasuredKaraokeText(
    val layout: TextLayoutResult,
    val pages: List<LyricPage>,
    val canvasHeightPx: Int,
)

internal enum class KaraokeOverflowMode {
    FIT_AS_IS,
    CONTEXT_ELLIPSIS_SHRINK,
    PLAIN_SINGLE_PAGE_SHRINK,
    SYNCED_PAGINATED,
}

internal fun resolveKaraokeOverflowMode(
    hasVisualOverflow: Boolean,
    isCurrent: Boolean,
    synced: Boolean,
): KaraokeOverflowMode =
    when {
        !hasVisualOverflow -> KaraokeOverflowMode.FIT_AS_IS
        !isCurrent -> KaraokeOverflowMode.CONTEXT_ELLIPSIS_SHRINK
        !synced -> KaraokeOverflowMode.PLAIN_SINGLE_PAGE_SHRINK
        else -> KaraokeOverflowMode.SYNCED_PAGINATED
    }

internal fun binarySearchFittingFontSize(
    minimumSp: Float,
    maximumSp: Float,
    iterations: Int,
    fits: (Float) -> Boolean,
): Float {
    require(minimumSp.isFinite() && maximumSp.isFinite() && minimumSp <= maximumSp)
    require(iterations >= 0)
    var lower = minimumSp
    var upper = maximumSp
    repeat(iterations) {
        val candidate = (lower + upper) * 0.5f
        if (fits(candidate)) lower = candidate else upper = candidate
    }
    return lower
}

private fun singlePageMeasured(
    layout: TextLayoutResult,
    textLength: Int,
): MeasuredKaraokeText =
    MeasuredKaraokeText(
        layout = layout,
        pages = listOf(LyricPage(0, layout.lineCount.coerceAtLeast(1), 0, textLength)),
        canvasHeightPx = layout.size.height,
    )

@Composable
internal fun KaraokeLine(
    line: LyricLine,
    fontFamily: FontFamily,
    fontSizeSp: Float,
    maxLines: Int,
    widthPx: Int,
    positionMs: () -> Long,
    isCurrent: Boolean,
    synced: Boolean,
    contextAlpha: Float,
    accentColor: Color,
) {
    val measurer = rememberTextMeasurer(cacheSize = 12)
    val density = LocalDensity.current
    val text = line.text
    val presentation =
        remember(text, fontFamily, fontSizeSp, maxLines, widthPx, isCurrent, synced, density.fontScale, density.density) {
            val weight = if (isCurrent) FontWeight.Bold else FontWeight.Medium

            fun measureClipped(
                fontSp: Float,
                lineCap: Int,
                overflow: TextOverflow,
            ) = measurer.measure(
                text = AnnotatedString(text),
                style = lyricTextStyle(fontSp, fontFamily, weight),
                softWrap = true,
                overflow = overflow,
                maxLines = lineCap,
                constraints = Constraints(maxWidth = widthPx),
            )

            fun fittingSize(
                minimumSp: Float,
                iterations: Int,
                overflow: TextOverflow,
            ): Float =
                binarySearchFittingFontSize(minimumSp, fontSizeSp, iterations) { candidate ->
                    !measureClipped(candidate, maxLines, overflow).hasVisualOverflow
                }
            val first = measureClipped(fontSizeSp, maxLines, TextOverflow.Ellipsis)
            when (resolveKaraokeOverflowMode(first.hasVisualOverflow, isCurrent, synced)) {
                KaraokeOverflowMode.FIT_AS_IS -> singlePageMeasured(first, text.length)
                KaraokeOverflowMode.CONTEXT_ELLIPSIS_SHRINK -> {
                    val chosen =
                        if (fontSizeSp <= 14f) {
                            first
                        } else {
                            measureClipped(
                                fittingSize(maxOf(14f, fontSizeSp * 0.65f), 6, TextOverflow.Ellipsis),
                                maxLines,
                                TextOverflow.Ellipsis,
                            )
                        }
                    singlePageMeasured(chosen, text.length)
                }
                KaraokeOverflowMode.PLAIN_SINGLE_PAGE_SHRINK -> {
                    val minimumSp = minOf(4f, fontSizeSp)
                    val shrunkFits = fontSizeSp > minimumSp && !measureClipped(minimumSp, maxLines, TextOverflow.Clip).hasVisualOverflow
                    if (shrunkFits) {
                        singlePageMeasured(
                            measureClipped(fittingSize(minimumSp, 8, TextOverflow.Clip), maxLines, TextOverflow.Clip),
                            text.length,
                        )
                    } else {
                        val chosenSp = minOf(fontSizeSp, maxOf(8f, minOf(12f, fontSizeSp * 0.5f)))
                        val full = measureClipped(chosenSp, Int.MAX_VALUE, TextOverflow.Clip)
                        singlePageMeasured(full, text.length).copy(canvasHeightPx = full.size.height.coerceAtLeast(1))
                    }
                }
                KaraokeOverflowMode.SYNCED_PAGINATED -> {
                    val minimumSp = maxOf(14f, fontSizeSp * 0.65f)
                    val shrunkFits = fontSizeSp > minimumSp && !measureClipped(minimumSp, maxLines, TextOverflow.Ellipsis).hasVisualOverflow
                    if (shrunkFits) {
                        singlePageMeasured(
                            measureClipped(fittingSize(minimumSp, 6, TextOverflow.Ellipsis), maxLines, TextOverflow.Clip),
                            text.length,
                        )
                    } else {
                        val full = measureClipped(fontSizeSp, Int.MAX_VALUE, TextOverflow.Clip)
                        val pages = LyricPagePlanner.paginate(List(full.lineCount) { full.getLineStart(it) }, text.length, maxLines)
                        val pageHeight =
                            pages.maxOfOrNull { page ->
                                val top = full.getLineTop(page.lineStart)
                                val bottom = full.getLineBottom(page.lineEndExclusive - 1)
                                ceil((bottom - top).toDouble()).toInt()
                            } ?: full.size.height
                        MeasuredKaraokeText(full, pages, pageHeight.coerceAtLeast(1))
                    }
                }
            }
        }
    val unsungColor =
        remember(isCurrent, synced, contextAlpha) {
            when {
                !isCurrent -> Color.White.copy(alpha = contextAlpha)
                synced -> Color.White.copy(alpha = 0.62f)
                else -> Color.White
            }
        }
    val baseShadow = remember(isCurrent) { if (isCurrent) Shadow(Color.Black.copy(alpha = 0.45f), Offset(0f, 1.5f), 4f) else null }
    val sungGlow = remember(accentColor) { Shadow(accentColor.copy(alpha = 0.85f), blurRadius = 10f) }
    val canvasHeightDp = with(density) { presentation.canvasHeightPx.toDp() }
    val layout = presentation.layout
    val pages = presentation.pages
    Canvas(Modifier.fillMaxWidth().height(canvasHeightDp)) {
        val chars =
            if (isCurrent &&
                synced &&
                text.isNotEmpty()
            ) {
                KaraokeProgress.sungChars(line, positionMs()).coerceIn(0f, text.length.toFloat())
            } else {
                0f
            }
        val activePage = if (pages.size <= 1) pages.first() else LyricPagePlanner.pageForChars(pages, chars)
        val pageTop = layout.getLineTop(activePage.lineStart)
        val pageBottom = layout.getLineBottom(activePage.lineEndExclusive - 1)
        val clipTop = if (activePage.lineStart == 0) -16f else 0f
        val clipBottom = (pageBottom - pageTop) + if (activePage.lineEndExclusive == layout.lineCount) 16f else 0f
        clipRect(left = -16f, top = clipTop, right = size.width + 16f, bottom = clipBottom) {
            translate(top = -pageTop) {
                drawText(layout, unsungColor, topLeft = Offset.Zero, shadow = baseShadow, drawStyle = Fill)
                if (isCurrent && synced && text.isNotEmpty()) {
                    for (lineIndex in activePage.lineStart until activePage.lineEndExclusive) {
                        val lineStart = layout.getLineStart(lineIndex)
                        val lineEnd = layout.getLineEnd(lineIndex, visibleEnd = true)
                        if (chars <= lineStart) break
                        val top = layout.getLineTop(lineIndex)
                        val bottom = layout.getLineBottom(lineIndex)
                        val left = layout.getLineLeft(lineIndex)
                        val right = layout.getLineRight(lineIndex)
                        val sungRight =
                            if (chars >= lineEnd || lineEnd <= lineStart) {
                                right
                            } else {
                                val whole = chars.toInt().coerceIn(lineStart, (lineEnd - 1).coerceAtLeast(lineStart))
                                val fraction = (chars - whole).coerceIn(0f, 1f)
                                val startX = layout.getHorizontalPosition(whole, true)
                                val endX =
                                    if (whole + 1 < lineEnd &&
                                        whole + 1 <= text.length
                                    ) {
                                        layout.getHorizontalPosition(whole + 1, true)
                                    } else {
                                        right
                                    }
                                (startX + (endX - startX) * fraction).coerceIn(left, right)
                            }
                        if (sungRight > left) {
                            clipRect(left = left, top = top, right = sungRight, bottom = bottom) {
                                drawText(layout, Color.White, topLeft = Offset.Zero, shadow = sungGlow, drawStyle = Fill)
                            }
                        }
                    }
                }
            }
        }
    }
}
