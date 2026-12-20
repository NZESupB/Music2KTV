package com.music2ktv.ui.ktv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.music2ktv.engine.ktv.LyricDisplayBudget
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.ktv.LyricLineSlot
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics

@Composable
internal fun LyricColumn(
    lyrics: Lyrics,
    fontSizeSp: Int,
    font: LyricFont,
    showTranslation: Boolean,
    index: Int,
    plainOffset: Int,
    candidateKey: Any,
    onPlainPageCount: (Int) -> Unit,
    onDisplayNotice: (String?) -> Unit,
    positionMs: () -> Long,
    availableWidth: Dp,
    availableHeight: Dp,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    if (availableHeight <= 0.dp || availableWidth <= 0.dp) {
        LaunchedEffect(candidateKey, lyrics) {
            onPlainPageCount(0)
            onDisplayNotice(null)
        }
        return
    }
    val density = LocalDensity.current
    if (lyrics.lines.isEmpty()) {
        LaunchedEffect(candidateKey, lyrics) {
            onPlainPageCount(0)
            onDisplayNotice(null)
        }
        val symbolSize = minOf(64f, (availableHeight.value * 0.34f) / density.fontScale.coerceAtLeast(1f)).coerceAtLeast(18f).sp
        Box(modifier, contentAlignment = Alignment.CenterStart) {
            Text("♪", color = Color.White.copy(alpha = 0.55f), fontSize = symbolSize)
        }
        return
    }
    val fontFamily = font.fontFamily()
    val measurer = rememberTextMeasurer(cacheSize = 24)
    val widthPx = with(density) { availableWidth.roundToPx().coerceAtLeast(1) }
    val boundedPlain = remember(lyrics) { if (lyrics.synced) null else LyricDisplayBudget.preparePlain(lyrics) }
    val plainLayout =
        remember(
            boundedPlain,
            fontSizeSp,
            fontFamily,
            widthPx,
            availableHeight.value,
            showTranslation,
            density.fontScale,
            density.density,
        ) {
            layoutPlainLyrics(boundedPlain, fontSizeSp, fontFamily, widthPx, availableHeight.value, showTranslation, density, measurer)
        }
    val syncedWindow = remember(lyrics, index) { if (lyrics.synced) LyricDisplayBudget.prepareSyncedWindow(lyrics, index) else null }
    if (lyrics.synced) {
        val truncated = syncedWindow?.truncated == true
        LaunchedEffect(candidateKey, lyrics) { onPlainPageCount(0) }
        LaunchedEffect(candidateKey, lyrics, truncated) { onDisplayNotice(if (truncated) LYRIC_TRUNCATION_NOTICE else null) }
    } else {
        LaunchedEffect(candidateKey, lyrics, plainLayout.lines) { onPlainPageCount(plainLayout.lines.size) }
        LaunchedEffect(candidateKey, lyrics, plainLayout.truncated) {
            onDisplayNotice(if (plainLayout.truncated) LYRIC_TRUNCATION_NOTICE else null)
        }
    }
    val effectivePlainOffset = if (lyrics.synced) 0 else plainOffset.coerceIn(0, (plainLayout.lines.size - 1).coerceAtLeast(0))
    val visibleLinesMap: Map<Int, LyricLine>
    val candidateIndices: List<Int>
    if (lyrics.synced) {
        val window = requireNotNull(syncedWindow)
        visibleLinesMap = window.visibleLines
        candidateIndices = window.indices
    } else {
        val indices = (effectivePlainOffset until minOf(effectivePlainOffset + 4, plainLayout.lines.size)).toList()
        visibleLinesMap = indices.associateWith { plainLayout.lines[it] }
        candidateIndices = indices
    }
    val activeIndex = if (lyrics.synced) index else effectivePlainOffset
    val candidates =
        remember(candidateIndices, visibleLinesMap, showTranslation, activeIndex) {
            candidateIndices.map { lineIndex ->
                val active = lineIndex == activeIndex
                LyricLineSlot(
                    lineIndex = lineIndex,
                    isCurrent = active,
                    weight =
                        if (active) {
                            1f
                        } else if (lineIndex == activeIndex + 1) {
                            0.72f
                        } else {
                            0.66f
                        },
                    hasTranslation = showTranslation && active && !visibleLinesMap[lineIndex]?.translation.isNullOrBlank(),
                )
            }
        }
    val plan =
        remember(
            fontSizeSp,
            fontFamily,
            availableHeight,
            availableWidth,
            density.fontScale,
            candidates,
            visibleLinesMap,
            lyrics.synced,
            activeIndex,
        ) {
            LyricLayoutMetrics.plan(
                requestedSp = fontSizeSp,
                availableHeightDp = availableHeight.value,
                fontScale = density.fontScale,
                candidates = candidates,
                measureLineDp = { lineIndex, lineSp, isCurrent, maxLines ->
                    val measured =
                        measurer.measure(
                            text = AnnotatedString(visibleLinesMap[lineIndex]?.text.orEmpty()),
                            style = lyricTextStyle(lineSp, fontFamily, if (isCurrent) FontWeight.Bold else FontWeight.Medium),
                            softWrap = true,
                            overflow = if (isCurrent) TextOverflow.Clip else TextOverflow.Ellipsis,
                            maxLines = maxLines,
                            constraints = Constraints(maxWidth = widthPx),
                        )
                    with(density) {
                        measured.size.height
                            .toDp()
                            .value
                    }
                },
                measureTranslationDp = { lineIndex, translationSp, maxLines ->
                    val translation = visibleLinesMap[lineIndex]?.translation.orEmpty()
                    if (translation.isEmpty() || maxLines <= 0) {
                        0f
                    } else {
                        val measured =
                            measurer.measure(
                                text = AnnotatedString(translation),
                                style = translationTextStyle(translationSp, fontFamily),
                                softWrap = true,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = maxLines,
                                constraints = Constraints(maxWidth = widthPx),
                            )
                        with(density) {
                            measured.size.height
                                .toDp()
                                .value
                        }
                    }
                },
                canCurrentFitCompletely = { trialSp, trialMaxLines ->
                    val currentText = visibleLinesMap[activeIndex]?.text.orEmpty()
                    lyrics.synced ||
                        currentText.isEmpty() ||
                        !measurer
                            .measure(
                                text = AnnotatedString(currentText),
                                style = lyricTextStyle(trialSp, fontFamily, FontWeight.Bold),
                                softWrap = true,
                                overflow = TextOverflow.Clip,
                                maxLines = trialMaxLines,
                                constraints = Constraints(maxWidth = widthPx),
                            ).hasVisualOverflow
                },
            )
        }
    val slotByIndex = remember(candidates) { candidates.associateBy { it.lineIndex } }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(plan.lineSpacingDp.dp)) {
        plan.visibleIndices.forEach { lineIndex ->
            val slot = slotByIndex.getValue(lineIndex)
            val line = visibleLinesMap.getValue(lineIndex)
            KaraokeLine(
                line = line,
                fontFamily = fontFamily,
                fontSizeSp = plan.activeFontSizeSp * slot.weight,
                maxLines = if (slot.isCurrent) plan.lyricMaxLines else plan.contextMaxLines,
                widthPx = widthPx,
                positionMs = positionMs,
                isCurrent = slot.isCurrent,
                synced = lyrics.synced,
                contextAlpha = if (lineIndex == activeIndex + 1) 0.48f else 0.34f,
                accentColor = accentColor,
            )
            if (slot.hasTranslation && plan.translationMaxLines > 0) {
                line.translation?.let { translation ->
                    Text(
                        text = translation,
                        color = Color.White.copy(alpha = 0.82f),
                        style = translationTextStyle(plan.translationFontSizeSp, fontFamily),
                        textAlign = TextAlign.Start,
                        softWrap = true,
                        maxLines = plan.translationMaxLines,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
