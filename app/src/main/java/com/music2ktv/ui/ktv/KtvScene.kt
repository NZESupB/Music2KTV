package com.music2ktv.ui.ktv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.engine.dsp.SpectrumLevels
import com.music2ktv.engine.image.AmbientColors
import com.music2ktv.engine.ktv.LyricDisplayBudget
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.GlassModalHost
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.GlassBackdrop
import com.music2ktv.ui.theme.Palette

private val DefaultAmbientColors = listOf(Palette.BgTop, Palette.BgBottom, Color(0xFF12324A))

@Composable
fun KtvScene(
    songTitle: String,
    songArtist: String,
    lyrics: Lyrics,
    positionMs: () -> Long,
    levels: List<Float>,
    lyricFontSizeSp: Int,
    lyricFont: LyricFont,
    showTranslation: Boolean,
    modifier: Modifier = Modifier,
    cover: ImageBitmap? = null,
    ambient: AmbientColors? = null,
    animate: Boolean = true,
    plainOffset: Int = 0,
    lyricCandidateKey: Any? = null,
    onPlainPageCount: (Int) -> Unit = {},
    onDisplayNotice: (String?) -> Unit = {},
    bottomHudReserveDp: Float = 0f,
    topEndQrWidthDp: Float = 0f,
    topEndQrHeightDp: Float = 0f,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val isTouch = LocalIsTouch.current
    val density = LocalDensity.current
    val colors =
        remember(ambient) {
            if (ambient != null) listOf(Color(ambient.topArgb.toInt()), Color(ambient.bottomArgb.toInt())) else DefaultAmbientColors
        }
    val accentColor = remember(ambient) { if (ambient != null) Color(ambient.accentArgb.toInt()) else Palette.Violet }
    val secondaryAccent = remember(ambient) { if (ambient != null) Color(ambient.accentArgb.toInt()) else Palette.NeonCyan }
    val backdrop = remember(colors) { BackdropSource.Gradient(colors) }
    val motion = rememberKtvStageMotion(animate)
    val latestPosition by rememberUpdatedState(positionMs)
    val index by remember(lyrics) { derivedStateOf { LyricDisplayBudget.syncedIndexAt(lyrics, latestPosition()).coerceAtLeast(0) } }
    val activeLevels =
        if (animate) {
            remember(levels) {
                SpectrumLevels.effectiveLevels(levels, true)
            }
        } else {
            remember(levels.size) { SpectrumLevels.effectiveLevels(levels, false) }
        }
    val safePadding = if (isTouch) WindowInsets.safeDrawing.asPaddingValues() else PaddingValues(0.dp)
    val layoutDirection = LocalLayoutDirection.current
    val safeStartDp = safePadding.calculateStartPadding(layoutDirection).value
    val safeEndDp = safePadding.calculateEndPadding(layoutDirection).value
    val safeTopDp = safePadding.calculateTopPadding().value
    val safeBottomDp = safePadding.calculateBottomPadding().value
    GlassBackdrop(backdrop, modifier) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val verticalSpace =
                remember(isTouch, maxHeight, safeTopDp, safeBottomDp, bottomHudReserveDp) {
                    ktvStageVerticalSpace(isTouch, maxHeight.value, safeTopDp, safeBottomDp, bottomHudReserveDp)
                }
            val horizontalEdge = if (isTouch) 20f else 48f
            val startPad = (safeStartDp + horizontalEdge).dp
            val endPad = (safeEndDp + horizontalEdge).dp
            val topPad = verticalSpace.topPadDp.dp
            val bottomPad = verticalSpace.bottomPadDp.dp
            val contentWidth = (maxWidth - startPad - endPad).coerceAtLeast(0.dp)
            val contentHeight = (maxHeight - topPad - bottomPad).coerceAtLeast(0.dp)
            KtvStageBackground(
                colors = colors,
                accentColor = accentColor,
                primaryNoteColor = if (ambient != null) accentColor else Palette.Magenta,
                secondaryNoteColor = secondaryAccent,
                levels = activeLevels,
                animate = animate,
                phase = { motion.phase.value },
                verticalSpace = verticalSpace,
                safeStartDp = safeStartDp,
                safeEndDp = safeEndDp,
            )
            val paneGap = if (contentWidth < 520.dp) 18.dp else 28.dp
            val leftPaneWidth = ((contentWidth - paneGap) * 0.40f).coerceAtLeast(0.dp)
            val rightPaneWidth = (contentWidth - leftPaneWidth - paneGap).coerceAtLeast(0.dp)
            val rawDiscSize = minOf(leftPaneWidth * 0.90f, contentHeight * 0.88f)
            val discSize = if (contentHeight >= 72.dp && contentWidth >= 240.dp) maxOf(rawDiscSize, 72.dp) else rawDiscSize
            Row(
                Modifier.fillMaxSize().padding(start = startPad, end = endPad, top = topPad, bottom = bottomPad),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(paneGap),
            ) {
                Box(Modifier.width(leftPaneWidth).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    if (discSize > 0.dp) CoverDisc(cover, accentColor, discSize) { motion.rotationDeg.value }
                }
                var headerHeightDp by remember { mutableFloatStateOf(0f) }
                val qrEndPadding = if (topEndQrWidthDp > 0f) (topEndQrWidthDp + 12f).dp else 0.dp
                val qrMinHeight = if (topEndQrHeightDp > 0f) topEndQrHeightDp.dp else 0.dp
                val headerGap = 10.dp
                val lyricsAvailableHeight = (contentHeight - headerHeightDp.dp - headerGap).coerceAtLeast(0.dp)
                Column(Modifier.width(rightPaneWidth).fillMaxHeight()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = qrMinHeight)
                            .padding(end = qrEndPadding)
                            .onSizeChanged { headerHeightDp = with(density) { it.height.toDp().value } },
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = songTitle,
                            style = MaterialTheme.typography.titleLarge,
                            color = Palette.Ink,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = songArtist,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Ink.copy(alpha = 0.72f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(headerGap))
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        LyricColumn(
                            lyrics = lyrics,
                            fontSizeSp = lyricFontSizeSp,
                            font = lyricFont,
                            showTranslation = showTranslation,
                            index = index,
                            plainOffset = plainOffset,
                            candidateKey = lyricCandidateKey ?: lyrics,
                            onPlainPageCount = onPlainPageCount,
                            onDisplayNotice = onDisplayNotice,
                            positionMs = positionMs,
                            availableWidth = rightPaneWidth,
                            availableHeight = lyricsAvailableHeight,
                            accentColor = accentColor,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        GlassModalHost { overlay() }
    }
}
