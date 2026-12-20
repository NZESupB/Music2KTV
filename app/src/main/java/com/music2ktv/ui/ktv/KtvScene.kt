package com.music2ktv.ui.ktv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.engine.image.AmbientColors
import com.music2ktv.engine.ktv.BoundedSyncedWindow
import com.music2ktv.engine.ktv.LyricDisplayBudget
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.ktv.LyricLineSlot
import com.music2ktv.engine.ktv.LyricPage
import com.music2ktv.engine.ktv.LyricPagePlanner
import com.music2ktv.engine.ktv.PlainPageBudget
import com.music2ktv.engine.ktv.SpectrumLevels
import com.music2ktv.engine.lyrics.KaraokeProgress
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.GlassModalHost
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.GlassBackdrop
import com.music2ktv.ui.theme.Palette
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

private val DefaultAmbientColors = listOf(Palette.BgTop, Palette.BgBottom, Color(0xFF12324A))
private val VinylFallbackColors = listOf(Color(0xFF282442), Color(0xFF141126), Color(0xFF0A0814))
private val ParticleColor = Color.White.copy(alpha = 0.16f)

/**
 * 固定横屏演唱场景：左侧约 40% 大圆封面（无封面展示稳定黑胶占位），
 * 右侧上方歌名与歌手，下方左对齐当前行（卡拉 OK 染色）及渐淡上下文与翻译；
 * 全屏使用封面提取的氛围渐变，逐帧位置与旋转角仅在绘制阶段读取。
 */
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
            if (ambient != null) {
                listOf(Color(ambient.topArgb.toInt()), Color(ambient.bottomArgb.toInt()))
            } else {
                DefaultAmbientColors
            }
        }
    val accentColor =
        remember(ambient) {
            if (ambient != null) {
                Color(ambient.accentArgb.toInt())
            } else {
                Palette.Violet
            }
        }
    val secondaryAccent =
        remember(ambient) {
            if (ambient != null) Color(ambient.accentArgb.toInt()) else Palette.NeonCyan
        }
    val backdrop = remember(colors) { BackdropSource.Gradient(colors) }

    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate) {
        if (animate) {
            val start = withFrameNanos { it }
            while (true) withFrameNanos { phase = ((it - start) % 24_000_000_000L) / 24_000_000_000f }
        }
    }

    var rotationDeg by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate) {
        if (animate) {
            var lastNanos = withFrameNanos { it }
            while (true) {
                withFrameNanos { now ->
                    val dtSec = (now - lastNanos).coerceIn(0L, 100_000_000L) / 1_000_000_000f
                    lastNanos = now
                    rotationDeg = (rotationDeg + dtSec * 14f) % 360f
                }
            }
        }
    }

    val latestPosition by rememberUpdatedState(positionMs)
    val index by remember(lyrics) { derivedStateOf { LyricDisplayBudget.syncedIndexAt(lyrics, latestPosition()).coerceAtLeast(0) } }
    val driftColors = remember(colors) { colors.map { it.copy(alpha = 0.30f) } }
    val primaryGlowColors = remember(accentColor) { listOf(accentColor.copy(alpha = 0.28f), Color.Transparent) }
    val secondaryGlowColors = remember(accentColor) { listOf(accentColor.copy(alpha = 0.14f), Color.Transparent) }
    val activeLevels =
        if (animate) {
            remember(levels) { SpectrumLevels.effectiveLevels(levels, true) }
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
                    LyricLayoutMetrics.verticalInsets(
                        isTouch = isTouch,
                        viewportHeightDp = maxHeight.value,
                        safeTopDp = safeTopDp,
                        safeBottomDp = safeBottomDp,
                        measuredBottomHudDp = bottomHudReserveDp,
                    )
                }
            var canvasSize by remember { mutableStateOf(Size.Zero) }
            val primaryGlowBrush =
                remember(primaryGlowColors, canvasSize) {
                    if (canvasSize.height > 0f) {
                        Brush.radialGradient(
                            primaryGlowColors,
                            center = Offset(canvasSize.width * 0.24f, canvasSize.height * 0.48f),
                            radius = maxOf(canvasSize.height * 0.65f, 1f),
                        )
                    } else {
                        null
                    }
                }
            val secondaryGlowBrush =
                remember(secondaryGlowColors, canvasSize) {
                    if (canvasSize.width > 0f) {
                        Brush.radialGradient(
                            secondaryGlowColors,
                            center = Offset(canvasSize.width * 0.80f, canvasSize.height * 0.18f),
                            radius = maxOf(canvasSize.width * 0.45f, 1f),
                        )
                    } else {
                        null
                    }
                }

            val horizontalEdge = if (isTouch) 20f else 48f
            val startPad = (safeStartDp + horizontalEdge).dp
            val endPad = (safeEndDp + horizontalEdge).dp
            val topPad = verticalSpace.topPadDp.dp
            val bottomPad = verticalSpace.bottomPadDp.dp
            val contentWidth = (maxWidth - startPad - endPad).coerceAtLeast(0.dp)
            val contentHeight = (maxHeight - topPad - bottomPad).coerceAtLeast(0.dp)

            Canvas(
                Modifier.fillMaxSize().onSizeChanged {
                    val next = Size(it.width.toFloat(), it.height.toFloat())
                    if (next != canvasSize) canvasSize = next
                },
            ) {
                if (primaryGlowBrush != null) drawRect(primaryGlowBrush)
                if (secondaryGlowBrush != null) drawRect(secondaryGlowBrush)
                if (animate) {
                    val drift = sin(phase * PI * 2).toFloat() * size.width * 0.22f
                    drawRect(
                        Brush.linearGradient(driftColors, Offset(drift, 0f), Offset(size.width + drift, size.height)),
                    )
                    repeat(14) { n ->
                        val x = ((n * 0.618034f + phase * 0.16f) % 1f) * size.width
                        val y = ((n * 0.381966f - phase * 0.11f + 1f) % 1f) * size.height
                        drawCircle(ParticleColor, 1.4f + n % 3, Offset(x, y))
                    }
                }
                val bottomReservePx = verticalSpace.notesBaselineFromBottomDp.dp.toPx()
                drawBouncingNotes(
                    levels = activeLevels,
                    animate = animate,
                    primaryColor = if (ambient != null) accentColor else Palette.Magenta,
                    secondaryColor = secondaryAccent,
                    baselineY = size.height - bottomReservePx,
                    leftInsetPx = safeStartDp.dp.toPx(),
                    rightInsetPx = safeEndDp.dp.toPx(),
                    compact = verticalSpace.compactNotes,
                )
            }

            val paneGap = if (contentWidth < 520.dp) 18.dp else 28.dp
            val leftPaneWidth = ((contentWidth - paneGap) * 0.40f).coerceAtLeast(0.dp)
            val rightPaneWidth = (contentWidth - leftPaneWidth - paneGap).coerceAtLeast(0.dp)
            val rawDiscSize = minOf(leftPaneWidth * 0.90f, contentHeight * 0.88f)
            val discSize =
                if (contentHeight >= 72.dp && contentWidth >= 240.dp) {
                    maxOf(rawDiscSize, 72.dp)
                } else {
                    rawDiscSize
                }

            Row(
                Modifier
                    .fillMaxSize()
                    .padding(start = startPad, end = endPad, top = topPad, bottom = bottomPad),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(paneGap),
            ) {
                Box(
                    Modifier.width(leftPaneWidth).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (discSize > 0.dp) {
                        CoverDisc(
                            cover = cover,
                            accentColor = accentColor,
                            size = discSize,
                            rotationDeg = { rotationDeg },
                        )
                    }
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

@Composable
private fun CoverDisc(
    cover: ImageBitmap?,
    accentColor: Color,
    size: Dp,
    rotationDeg: () -> Float,
) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val outerR = this.size.minDimension / 2f
            drawCircle(
                Brush.radialGradient(
                    listOf(accentColor.copy(alpha = 0.28f), accentColor.copy(alpha = 0.06f), Color.Transparent),
                ),
                radius = outerR,
            )
        }
        Box(
            Modifier
                .fillMaxSize(0.92f)
                .graphicsLayer { rotationZ = rotationDeg() }
                .clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                Image(
                    bitmap = cover,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                Canvas(Modifier.fillMaxSize()) {
                    val r = this.size.minDimension / 2f
                    drawCircle(Color.White.copy(alpha = 0.24f), radius = r - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
            } else {
                Canvas(Modifier.fillMaxSize()) {
                    val r = this.size.minDimension / 2f
                    drawCircle(Brush.radialGradient(VinylFallbackColors))
                    drawCircle(Color.White.copy(alpha = 0.10f), radius = r * 0.80f, style = Stroke(1.5f))
                    drawCircle(Color.White.copy(alpha = 0.07f), radius = r * 0.62f, style = Stroke(1.2f))
                    drawCircle(Color.White.copy(alpha = 0.06f), radius = r * 0.44f, style = Stroke(1.2f))
                    drawCircle(accentColor.copy(alpha = 0.34f), radius = r * 0.28f)
                    drawCircle(Color.White.copy(alpha = 0.22f), radius = r - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
                Text(
                    "♪",
                    color = Color.White.copy(alpha = 0.90f),
                    fontSize = (size.value * 0.19f).coerceIn(18f, 46f).sp,
                )
            }
        }
    }
}

private fun DrawScope.drawBouncingNotes(
    levels: List<Float>,
    animate: Boolean,
    primaryColor: Color,
    secondaryColor: Color,
    baselineY: Float,
    leftInsetPx: Float,
    rightInsetPx: Float,
    compact: Boolean,
) {
    val noteCount = 9
    val leftEdge = maxOf(size.width * 0.12f, leftInsetPx + 12.dp.toPx())
    val rightEdge = minOf(size.width * 0.88f, size.width - rightInsetPx - 12.dp.toPx()).coerceAtLeast(leftEdge + 1f)
    val span = (rightEdge - leftEdge).coerceAtLeast(1f)
    val noteRadius = (if (compact) 2.8.dp else 4.0.dp).toPx()
    val maxBouncePx = (if (compact) 11.dp else 18.dp).toPx()

    for (n in 0 until noteCount) {
        val energy =
            if (!animate || levels.isEmpty()) {
                0f
            } else {
                val start = (n * levels.size) / noteCount
                val end = (((n + 1) * levels.size) / noteCount).coerceIn(start + 1, levels.size)
                var peak = 0f
                for (i in start until end) peak = maxOf(peak, levels[i])
                peak.coerceIn(0f, 1f)
            }
        val t = n.toFloat() / (noteCount - 1)
        val cx = leftEdge + span * t
        val bounce = energy.pow(0.75f) * maxBouncePx
        val cy = baselineY - noteRadius - bounce
        val tint = if (n % 2 == 0) primaryColor else secondaryColor
        val alpha = if (animate) 0.40f + 0.52f * energy else 0.28f
        val color = tint.copy(alpha = alpha)
        val scale = if (animate) 1f + 0.22f * energy else 1f
        val r = noteRadius * scale
        val tilt =
            if (!animate) {
                0f
            } else if (n % 2 == 0) {
                -6f * energy
            } else {
                6f * energy
            }

        if (animate && energy > 0.20f) {
            drawCircle(tint.copy(alpha = 0.18f * energy), radius = r * 2.2f, center = Offset(cx, cy))
        }
        rotate(tilt, pivot = Offset(cx, cy)) {
            if (n % 2 == 0) {
                drawOval(
                    color = color,
                    topLeft = Offset(cx - r * 1.1f, cy - r * 0.8f),
                    size = Size(r * 2.2f, r * 1.6f),
                )
                val stemX = cx + r * 0.85f
                val stemTopY = cy - r * 3.0f
                drawLine(color, Offset(stemX, cy), Offset(stemX, stemTopY), strokeWidth = r * 0.38f)
                drawLine(
                    color,
                    Offset(stemX, stemTopY),
                    Offset(stemX + r * 1.25f, stemTopY + r * 1.25f),
                    strokeWidth = r * 0.45f,
                )
            } else {
                val lx = cx - r * 0.9f
                val rx = cx + r * 0.9f
                val ly = cy + r * 0.15f
                val ry = cy - r * 0.15f
                drawOval(color, topLeft = Offset(lx - r * 0.95f, ly - r * 0.7f), size = Size(r * 1.9f, r * 1.4f))
                drawOval(color, topLeft = Offset(rx - r * 0.95f, ry - r * 0.7f), size = Size(r * 1.9f, r * 1.4f))
                val lStemX = lx + r * 0.7f
                val rStemX = rx + r * 0.7f
                val lTopY = ly - r * 2.6f
                val rTopY = ry - r * 2.8f
                drawLine(color, Offset(lStemX, ly), Offset(lStemX, lTopY), strokeWidth = r * 0.34f)
                drawLine(color, Offset(rStemX, ry), Offset(rStemX, rTopY), strokeWidth = r * 0.34f)
                drawLine(color, Offset(lStemX, lTopY), Offset(rStemX, rTopY), strokeWidth = r * 0.56f)
            }
        }
    }
}

private data class BoundedPlainLayout(
    val lines: List<LyricLine>,
    val truncated: Boolean,
)

internal fun resolvePlainChunkBudget(
    requestedFontSizeSp: Int,
    availableHeightDp: Float,
    fontScale: Float,
    hasTranslation: Boolean,
    measureLineDp: (fontSizeSp: Float, maxLines: Int) -> Float = { sp, lines ->
        lines * sp * fontScale.coerceAtLeast(0.5f) * LyricLayoutMetrics.LINE_HEIGHT_FACTOR
    },
    measureTranslationDp: (translationSp: Float, maxLines: Int) -> Float = { _, _ -> 0f },
): PlainPageBudget =
    LyricLayoutMetrics.resolvePlainPageBudget(
        requestedSp = requestedFontSizeSp,
        availableHeightDp = availableHeightDp,
        fontScale = fontScale,
        hasTranslation = hasTranslation,
        measureLineDp = measureLineDp,
        measureTranslationDp = measureTranslationDp,
    )

internal fun resolvePlainChunkMaxLines(
    requestedFontSizeSp: Int,
    availableHeightDp: Float,
    fontScale: Float,
    hasTranslation: Boolean,
    measureLineDp: (fontSizeSp: Float, maxLines: Int) -> Float = { sp, lines ->
        lines * sp * fontScale.coerceAtLeast(0.5f) * LyricLayoutMetrics.LINE_HEIGHT_FACTOR
    },
    measureTranslationDp: (translationSp: Float, maxLines: Int) -> Float = { _, _ -> 0f },
): Int =
    resolvePlainChunkBudget(
        requestedFontSizeSp = requestedFontSizeSp,
        availableHeightDp = availableHeightDp,
        fontScale = fontScale,
        hasTranslation = hasTranslation,
        measureLineDp = measureLineDp,
        measureTranslationDp = measureTranslationDp,
    ).maxLines

@Composable
private fun LyricColumn(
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
        LaunchedEffect(candidateKey, lyrics, true) {
            onPlainPageCount(0)
            onDisplayNotice(null)
        }
        val symbolSize = minOf(64f, (availableHeight.value * 0.34f) / density.fontScale.coerceAtLeast(1f)).coerceAtLeast(18f).sp
        Box(modifier, contentAlignment = Alignment.CenterStart) {
            Text("♪", color = Color.White.copy(alpha = 0.55f), fontSize = symbolSize)
        }
        return
    }
    val fontFamily =
        when (font) {
            LyricFont.SANS -> FontFamily.SansSerif
            LyricFont.SERIF -> FontFamily.Serif
            LyricFont.MONOSPACE -> FontFamily.Monospace
        }
    val measurer = rememberTextMeasurer(cacheSize = 24)
    val widthPx = with(density) { availableWidth.roundToPx().coerceAtLeast(1) }

    val boundedPlain =
        remember(lyrics) {
            if (lyrics.synced) null else LyricDisplayBudget.preparePlain(lyrics)
        }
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
            val plain = boundedPlain
            if (plain == null) {
                BoundedPlainLayout(emptyList(), truncated = false)
            } else {
                fun measurePlainSampleLineDp(
                    sp: Float,
                    lines: Int,
                ): Float {
                    val sample = if (lines <= 1) "月" else Array(lines) { "月" }.joinToString("\n")
                    val res =
                        measurer.measure(
                            text = AnnotatedString(sample),
                            style =
                                TextStyle(
                                    fontSize = sp.sp,
                                    lineHeight = (sp * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = fontFamily,
                                ),
                            softWrap = false,
                            maxLines = lines,
                        )
                    return with(density) {
                        res.size.height
                            .toDp()
                            .value
                    }
                }

                fun measurePlainTranslationDp(
                    trans: String,
                    transSp: Float,
                    maxLines: Int,
                ): Float {
                    if (trans.isEmpty() || maxLines <= 0) return 0f
                    val res =
                        measurer.measure(
                            text = AnnotatedString(trans),
                            style =
                                TextStyle(
                                    fontSize = transSp.sp,
                                    lineHeight = (transSp * 1.28f).sp,
                                    fontFamily = fontFamily,
                                ),
                            softWrap = true,
                            overflow = TextOverflow.Ellipsis,
                            maxLines = maxLines,
                            constraints = Constraints(maxWidth = widthPx),
                        )
                    return with(density) {
                        res.size.height
                            .toDp()
                            .value
                    }
                }

                fun boldStyle(sp: Float) =
                    TextStyle(
                        fontSize = sp.sp,
                        lineHeight = (sp * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = fontFamily,
                    )

                fun paginateMeasuredSlice(
                    sliceText: String,
                    sliceSp: Float,
                    firstCap: Int,
                    restCap: Int,
                    firstHeightPx: Float,
                    restHeightPx: Float,
                ): List<Pair<Int, Int>> {
                    val measured =
                        measurer.measure(
                            text = AnnotatedString(sliceText),
                            style = boldStyle(sliceSp),
                            softWrap = true,
                            overflow = TextOverflow.Clip,
                            maxLines = Int.MAX_VALUE,
                            constraints = Constraints(maxWidth = widthPx),
                        )
                    val count = measured.lineCount.coerceAtLeast(1)
                    val starts = List(count) { measured.getLineStart(it) }
                    val tops = List(count) { measured.getLineTop(it) }
                    val bottoms = List(count) { measured.getLineBottom(it) }
                    return LyricPagePlanner
                        .paginateWithHeights(
                            lineStarts = starts,
                            lineTops = tops,
                            lineBottoms = bottoms,
                            totalChars = sliceText.length,
                            firstPageMaxLines = firstCap,
                            restPageMaxLines = restCap,
                            firstPageMaxHeight = firstHeightPx,
                            restPageMaxHeight = restHeightPx,
                        ).map { it.charStart to it.charEndExclusive }
                }

                // 统一按最终渲染字号/行高/译文/真实高度上限完成纯文本外层手动分页，确保内层不产生不可达尾巴。
                val baseBudget =
                    resolvePlainChunkBudget(
                        requestedFontSizeSp = fontSizeSp,
                        availableHeightDp = availableHeight.value,
                        fontScale = density.fontScale,
                        hasTranslation = false,
                        measureLineDp = ::measurePlainSampleLineDp,
                    )
                val baseHeightPx = with(density) { baseBudget.maxLyricHeightDp.dp.toPx() }
                val out = ArrayList<LyricLine>(plain.lines.size)
                var wrapTruncated = false
                for (line in plain.lines) {
                    if (out.size >= LyricDisplayBudget.MAX_PLAIN_PAGES) {
                        wrapTruncated = true
                        break
                    }
                    if (line.text.isEmpty()) {
                        out += line
                        continue
                    }
                    val lineTrans = if (showTranslation) line.translation?.takeIf { it.isNotBlank() } else null
                    val firstBudget =
                        if (lineTrans == null) {
                            baseBudget
                        } else {
                            resolvePlainChunkBudget(
                                requestedFontSizeSp = fontSizeSp,
                                availableHeightDp = availableHeight.value,
                                fontScale = density.fontScale,
                                hasTranslation = true,
                                measureLineDp = ::measurePlainSampleLineDp,
                                measureTranslationDp = { transSp, maxTransLines ->
                                    measurePlainTranslationDp(lineTrans, transSp, maxTransLines)
                                },
                            )
                        }
                    val firstHeightPx = with(density) { firstBudget.maxLyricHeightDp.dp.toPx() }
                    val probe =
                        measurer.measure(
                            text = AnnotatedString(line.text),
                            style = boldStyle(firstBudget.fontSizeSp),
                            softWrap = true,
                            overflow = TextOverflow.Clip,
                            maxLines = firstBudget.maxLines,
                            constraints = Constraints(maxWidth = widthPx),
                        )
                    if (!probe.hasVisualOverflow && probe.size.height <= firstHeightPx + 0.5f) {
                        out += line
                    } else if (firstBudget.fontSizeSp == baseBudget.fontSizeSp) {
                        val ranges =
                            paginateMeasuredSlice(
                                sliceText = line.text,
                                sliceSp = firstBudget.fontSizeSp,
                                firstCap = firstBudget.maxLines,
                                restCap = baseBudget.maxLines,
                                firstHeightPx = firstHeightPx,
                                restHeightPx = baseHeightPx,
                            )
                        for ((pageIdx, range) in ranges.withIndex()) {
                            if (out.size >= LyricDisplayBudget.MAX_PLAIN_PAGES) {
                                wrapTruncated = true
                                break
                            }
                            out +=
                                LyricLine(
                                    startMs = 0L,
                                    endMs = 0L,
                                    text = line.text.substring(range.first, range.second),
                                    translation = if (pageIdx == 0) line.translation else null,
                                )
                        }
                        if (wrapTruncated) break
                    } else {
                        val firstRanges =
                            paginateMeasuredSlice(
                                sliceText = line.text,
                                sliceSp = firstBudget.fontSizeSp,
                                firstCap = firstBudget.maxLines,
                                restCap = baseBudget.maxLines,
                                firstHeightPx = firstHeightPx,
                                restHeightPx = baseHeightPx,
                            )
                        val firstRange = firstRanges.first()
                        out +=
                            LyricLine(
                                startMs = 0L,
                                endMs = 0L,
                                text = line.text.substring(firstRange.first, firstRange.second),
                                translation = line.translation,
                            )
                        val tailStart = firstRange.second
                        if (tailStart < line.text.length) {
                            val tailText = line.text.substring(tailStart)
                            val tailRanges =
                                paginateMeasuredSlice(
                                    sliceText = tailText,
                                    sliceSp = baseBudget.fontSizeSp,
                                    firstCap = baseBudget.maxLines,
                                    restCap = baseBudget.maxLines,
                                    firstHeightPx = baseHeightPx,
                                    restHeightPx = baseHeightPx,
                                )
                            for (range in tailRanges) {
                                if (out.size >= LyricDisplayBudget.MAX_PLAIN_PAGES) {
                                    wrapTruncated = true
                                    break
                                }
                                out +=
                                    LyricLine(
                                        startMs = 0L,
                                        endMs = 0L,
                                        text = tailText.substring(range.first, range.second),
                                        translation = null,
                                    )
                            }
                            if (wrapTruncated) break
                        }
                    }
                }
                BoundedPlainLayout(
                    lines = out,
                    truncated = plain.truncated || wrapTruncated,
                )
            }
        }

    val syncedWindow: BoundedSyncedWindow? =
        remember(lyrics, index) {
            if (lyrics.synced) LyricDisplayBudget.prepareSyncedWindow(lyrics, index) else null
        }

    if (lyrics.synced) {
        val truncated = syncedWindow?.truncated == true
        LaunchedEffect(candidateKey, lyrics, true) { onPlainPageCount(0) }
        LaunchedEffect(candidateKey, lyrics, truncated) {
            onDisplayNotice(if (truncated) LyricDisplayBudget.TRUNCATION_NOTICE else null)
        }
    } else {
        LaunchedEffect(candidateKey, lyrics, plainLayout.lines) { onPlainPageCount(plainLayout.lines.size) }
        LaunchedEffect(candidateKey, lyrics, plainLayout.truncated) {
            onDisplayNotice(if (plainLayout.truncated) LyricDisplayBudget.TRUNCATION_NOTICE else null)
        }
    }

    val effectivePlainOffset =
        if (lyrics.synced) {
            0
        } else {
            plainOffset.coerceIn(0, (plainLayout.lines.size - 1).coerceAtLeast(0))
        }
    val visibleLinesMap: Map<Int, LyricLine>
    val candidateIndices: List<Int>
    if (lyrics.synced) {
        val window = syncedWindow!!
        visibleLinesMap = window.visibleLines
        candidateIndices = window.indices
    } else {
        val indices = (effectivePlainOffset until minOf(effectivePlainOffset + 4, plainLayout.lines.size)).toList()
        visibleLinesMap = indices.associateWith { plainLayout.lines[it] }
        candidateIndices = indices
    }

    val candidates =
        remember(candidateIndices, visibleLinesMap, lyrics.synced, showTranslation, index, effectivePlainOffset) {
            val activeIdx = if (lyrics.synced) index else effectivePlainOffset
            candidateIndices.map { n ->
                val active = n == activeIdx
                val weight =
                    when {
                        active -> 1f
                        n == activeIdx + 1 -> 0.72f
                        else -> 0.66f
                    }
                val hasTranslation =
                    showTranslation &&
                        active &&
                        !visibleLinesMap[n]?.translation.isNullOrBlank()
                LyricLineSlot(
                    lineIndex = n,
                    isCurrent = active,
                    weight = weight,
                    hasTranslation = hasTranslation,
                )
            }
        }
    val activeIdx = if (lyrics.synced) index else effectivePlainOffset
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
            activeIdx,
        ) {
            LyricLayoutMetrics.plan(
                requestedSp = fontSizeSp,
                availableHeightDp = availableHeight.value,
                fontScale = density.fontScale,
                candidates = candidates,
                measureLineDp = { lineIndex, lineSp, isCurrent, maxLines ->
                    val text = visibleLinesMap[lineIndex]?.text.orEmpty()
                    val style =
                        TextStyle(
                            fontSize = lineSp.sp,
                            lineHeight = (lineSp * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            fontFamily = fontFamily,
                        )
                    val result =
                        measurer.measure(
                            text = AnnotatedString(text),
                            style = style,
                            softWrap = true,
                            overflow = if (isCurrent) TextOverflow.Clip else TextOverflow.Ellipsis,
                            maxLines = maxLines,
                            constraints = Constraints(maxWidth = widthPx),
                        )
                    with(density) {
                        result.size.height
                            .toDp()
                            .value
                    }
                },
                measureTranslationDp = { lineIndex, translationSp, maxLines ->
                    val trans = visibleLinesMap[lineIndex]?.translation.orEmpty()
                    if (trans.isEmpty() || maxLines <= 0) return@plan 0f
                    val style =
                        TextStyle(
                            fontSize = translationSp.sp,
                            lineHeight = (translationSp * 1.28f).sp,
                            fontFamily = fontFamily,
                        )
                    val result =
                        measurer.measure(
                            text = AnnotatedString(trans),
                            style = style,
                            softWrap = true,
                            overflow = TextOverflow.Ellipsis,
                            maxLines = maxLines,
                            constraints = Constraints(maxWidth = widthPx),
                        )
                    with(density) {
                        result.size.height
                            .toDp()
                            .value
                    }
                },
                canCurrentFitCompletely =
                    if (lyrics.synced) {
                        { _, _ -> true }
                    } else {
                        { trialSp, trialMaxLines ->
                            val currentText = visibleLinesMap[activeIdx]?.text.orEmpty()
                            currentText.isEmpty() ||
                                !measurer
                                    .measure(
                                        text = AnnotatedString(currentText),
                                        style =
                                            TextStyle(
                                                fontSize = trialSp.sp,
                                                lineHeight = (trialSp * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).sp,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = fontFamily,
                                            ),
                                        softWrap = true,
                                        overflow = TextOverflow.Clip,
                                        maxLines = trialMaxLines,
                                        constraints = Constraints(maxWidth = widthPx),
                                    ).hasVisualOverflow
                        }
                    },
            )
        }
    val slotByIndex = remember(candidates) { candidates.associateBy { it.lineIndex } }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(plan.lineSpacingDp.dp)) {
        plan.visibleIndices.forEach { n ->
            val slot = slotByIndex.getValue(n)
            val lineSp = plan.activeFontSizeSp * slot.weight
            val maxLines = if (slot.isCurrent) plan.lyricMaxLines else plan.contextMaxLines
            val contextAlpha = if (n == activeIdx + 1) 0.48f else 0.34f
            val boundedLine = visibleLinesMap.getValue(n)
            KaraokeLine(
                line = boundedLine,
                fontFamily = fontFamily,
                fontSizeSp = lineSp,
                maxLines = maxLines,
                widthPx = widthPx,
                positionMs = positionMs,
                isCurrent = slot.isCurrent,
                synced = lyrics.synced,
                contextAlpha = contextAlpha,
                accentColor = accentColor,
            )
            if (slot.hasTranslation && plan.translationMaxLines > 0) {
                boundedLine.translation?.let { trans ->
                    Text(
                        text = trans,
                        color = Color.White.copy(alpha = 0.82f),
                        style =
                            TextStyle(
                                fontSize = plan.translationFontSizeSp.sp,
                                lineHeight = (plan.translationFontSizeSp * 1.28f).sp,
                                fontFamily = fontFamily,
                            ),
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

private data class MeasuredKaraokeText(
    val layout: androidx.compose.ui.text.TextLayoutResult,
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

@Composable
private fun KaraokeLine(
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
                sp: Float,
                lineCap: Int,
                overflow: TextOverflow,
            ) = measurer.measure(
                text = AnnotatedString(text),
                style =
                    TextStyle(
                        fontSize = sp.sp,
                        lineHeight = (sp * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).sp,
                        fontWeight = weight,
                        fontFamily = fontFamily,
                    ),
                softWrap = true,
                overflow = overflow,
                maxLines = lineCap,
                constraints = Constraints(maxWidth = widthPx),
            )

            val first = measureClipped(fontSizeSp, maxLines, TextOverflow.Ellipsis)
            when (resolveKaraokeOverflowMode(first.hasVisualOverflow, isCurrent, synced)) {
                KaraokeOverflowMode.FIT_AS_IS -> {
                    MeasuredKaraokeText(
                        layout = first,
                        pages = listOf(LyricPage(0, first.lineCount.coerceAtLeast(1), 0, text.length)),
                        canvasHeightPx = first.size.height,
                    )
                }
                KaraokeOverflowMode.CONTEXT_ELLIPSIS_SHRINK -> {
                    val chosen =
                        if (fontSizeSp <= 14f) {
                            first
                        } else {
                            var lo = maxOf(14f, fontSizeSp * 0.65f)
                            var hi = fontSizeSp
                            repeat(6) {
                                val mid = (lo + hi) * 0.5f
                                if (measureClipped(mid, maxLines, TextOverflow.Ellipsis).hasVisualOverflow) hi = mid else lo = mid
                            }
                            measureClipped(lo, maxLines, TextOverflow.Ellipsis)
                        }
                    MeasuredKaraokeText(
                        layout = chosen,
                        pages = listOf(LyricPage(0, chosen.lineCount.coerceAtLeast(1), 0, text.length)),
                        canvasHeightPx = chosen.size.height,
                    )
                }
                KaraokeOverflowMode.PLAIN_SINGLE_PAGE_SHRINK -> {
                    // 纯文本全部分页由外层负责，当前页绝不切出不可达内部第 2 页：先尽量缩字适应 maxLines，极端情况放开 maxLines 完整单页绘制。
                    val minPlainSp = minOf(4f, fontSizeSp)
                    val shrunkFits =
                        fontSizeSp > minPlainSp && !measureClipped(minPlainSp, maxLines, TextOverflow.Clip).hasVisualOverflow
                    if (shrunkFits) {
                        var lo = minPlainSp
                        var hi = fontSizeSp
                        repeat(8) {
                            val mid = (lo + hi) * 0.5f
                            if (measureClipped(mid, maxLines, TextOverflow.Clip).hasVisualOverflow) hi = mid else lo = mid
                        }
                        val chosen = measureClipped(lo, maxLines, TextOverflow.Clip)
                        MeasuredKaraokeText(
                            layout = chosen,
                            pages = listOf(LyricPage(0, chosen.lineCount.coerceAtLeast(1), 0, text.length)),
                            canvasHeightPx = chosen.size.height,
                        )
                    } else {
                        val chosenSp = minOf(fontSizeSp, maxOf(8f, minOf(12f, fontSizeSp * 0.5f)))
                        val full = measureClipped(chosenSp, Int.MAX_VALUE, TextOverflow.Clip)
                        MeasuredKaraokeText(
                            layout = full,
                            pages = listOf(LyricPage(0, full.lineCount.coerceAtLeast(1), 0, text.length)),
                            canvasHeightPx = full.size.height.coerceAtLeast(1),
                        )
                    }
                }
                KaraokeOverflowMode.SYNCED_PAGINATED -> {
                    // 同步句优先微缩至 65% 以求单页完整，仍溢出时再整句分页由 sungChars 自动滚动
                    val minShrinkSp = maxOf(14f, fontSizeSp * 0.65f)
                    val shrunkFits =
                        fontSizeSp > minShrinkSp && !measureClipped(minShrinkSp, maxLines, TextOverflow.Ellipsis).hasVisualOverflow
                    if (shrunkFits) {
                        var lo = minShrinkSp
                        var hi = fontSizeSp
                        repeat(6) {
                            val mid = (lo + hi) * 0.5f
                            if (measureClipped(mid, maxLines, TextOverflow.Ellipsis).hasVisualOverflow) hi = mid else lo = mid
                        }
                        val chosen = measureClipped(lo, maxLines, TextOverflow.Clip)
                        MeasuredKaraokeText(
                            layout = chosen,
                            pages = listOf(LyricPage(0, chosen.lineCount.coerceAtLeast(1), 0, text.length)),
                            canvasHeightPx = chosen.size.height,
                        )
                    } else {
                        val full = measureClipped(fontSizeSp, Int.MAX_VALUE, TextOverflow.Clip)
                        val starts = List(full.lineCount) { full.getLineStart(it) }
                        val pages = LyricPagePlanner.paginate(starts, text.length, maxLines)
                        val pageHeight =
                            pages.maxOfOrNull { page ->
                                val top = full.getLineTop(page.lineStart)
                                val bottom = full.getLineBottom(page.lineEndExclusive - 1)
                                kotlin.math.ceil((bottom - top).toDouble()).toInt()
                            } ?: full.size.height
                        MeasuredKaraokeText(
                            layout = full,
                            pages = pages,
                            canvasHeightPx = pageHeight.coerceAtLeast(1),
                        )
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
    val baseShadow =
        remember(isCurrent) {
            if (isCurrent) Shadow(Color.Black.copy(alpha = 0.45f), Offset(0f, 1.5f), 4f) else null
        }
    val sungGlow = remember(accentColor) { Shadow(accentColor.copy(alpha = 0.85f), blurRadius = 10f) }
    val canvasHeightDp = with(density) { presentation.canvasHeightPx.toDp() }
    val layout = presentation.layout
    val pages = presentation.pages
    Canvas(Modifier.fillMaxWidth().height(canvasHeightDp)) {
        val chars =
            if (isCurrent && synced && text.isNotEmpty()) {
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
                    for (lineIdx in activePage.lineStart until activePage.lineEndExclusive) {
                        val lineStart = layout.getLineStart(lineIdx)
                        val lineEnd = layout.getLineEnd(lineIdx, visibleEnd = true)
                        if (chars <= lineStart) break
                        val top = layout.getLineTop(lineIdx)
                        val bottom = layout.getLineBottom(lineIdx)
                        val left = layout.getLineLeft(lineIdx)
                        val right = layout.getLineRight(lineIdx)
                        val sungRight =
                            if (chars >= lineEnd || lineEnd <= lineStart) {
                                right
                            } else {
                                val whole = chars.toInt().coerceIn(lineStart, (lineEnd - 1).coerceAtLeast(lineStart))
                                val frac = (chars - whole).coerceIn(0f, 1f)
                                val l = layout.getHorizontalPosition(whole, true)
                                val r =
                                    if (whole + 1 < lineEnd &&
                                        whole + 1 <= text.length
                                    ) {
                                        layout.getHorizontalPosition(whole + 1, true)
                                    } else {
                                        right
                                    }
                                (l + (r - l) * frac).coerceIn(left, right)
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
