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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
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
import androidx.tv.material3.Text
import com.music2ktv.engine.image.AmbientColors
import com.music2ktv.engine.lyrics.KaraokeProgress
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.engine.template.BackgroundType
import com.music2ktv.engine.template.GlowLevel
import com.music2ktv.engine.template.KtvTemplate
import com.music2ktv.engine.template.LyricFont
import com.music2ktv.engine.template.LyricLayout
import com.music2ktv.engine.template.LyricLayoutMetrics
import com.music2ktv.engine.template.LyricLineSlot
import com.music2ktv.engine.template.LyricStyle
import com.music2ktv.engine.template.SpectrumLevels
import com.music2ktv.engine.template.SpectrumStyle
import com.music2ktv.engine.template.TemplateCodec
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.GlassBackdrop
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

private enum class LineAlignment { LEFT, CENTER, RIGHT, CLASSIC_DUET }

private val BitmapScrimColor = Color.Black.copy(alpha = 0.42f)
private val ParticleColor = Color.White.copy(alpha = 0.18f)
private val VinylFallbackColors = listOf(Color(0xFF282442), Color(0xFF141126), Color(0xFF0A0814))

/** 只读场景，播放页与编辑器共用；逐帧位置与旋转角只在 Canvas/GraphicsLayer 阶段读取。 */
@Composable
fun KtvScene(
    template: KtvTemplate,
    lyrics: Lyrics,
    positionMs: () -> Long,
    levels: List<Float>,
    modifier: Modifier = Modifier,
    bitmap: ImageBitmap? = null,
    cover: ImageBitmap? = null,
    ambient: AmbientColors? = null,
    animate: Boolean = true,
    plainOffset: Int = 0,
    isPreview: Boolean = false,
    topHudReserveDp: Float = 0f,
    bottomHudReserveDp: Float = 0f,
    topEndReserveDp: Float = 0f,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val isTouch = LocalIsTouch.current
    val isSideCover = template.lyric.layout == LyricLayout.SIDE_COVER
    val templateColors =
        remember(template.background.colors, template.background.type) {
            template.background.colors
                .let { if (template.background.type == BackgroundType.SOLID) it.take(1) else it }
                .map(::templateColor)
                .let { if (it.size == 1) it + it else it }
        }
    val colors =
        remember(isSideCover, ambient, template.background.type, templateColors) {
            if (isSideCover && ambient != null && template.background.type != BackgroundType.SOLID) {
                listOf(Color(ambient.topArgb.toInt()), Color(ambient.bottomArgb.toInt()))
            } else {
                templateColors
            }
        }
    val accentColor =
        remember(isSideCover, ambient, template.lyric.sungColors) {
            if (isSideCover && ambient != null) {
                Color(ambient.accentArgb.toInt())
            } else {
                templateColor(template.lyric.sungColors.first())
            }
        }
    val backdrop = remember(bitmap, colors) { bitmap?.let(BackdropSource::Image) ?: BackdropSource.Gradient(colors) }

    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate, template.background.animated, template.background.particles) {
        if (animate && (template.background.animated || template.background.particles)) {
            val start = withFrameNanos { it }
            while (true) withFrameNanos { phase = ((it - start) % 24_000_000_000L) / 24_000_000_000f }
        }
    }

    var rotationDeg by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate, isSideCover) {
        if (animate && isSideCover) {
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
    val index by remember(lyrics) { derivedStateOf { lyrics.indexAt(latestPosition()).coerceAtLeast(0) } }
    val lyricAccent = remember(template.lyric.sungColors) { templateColor(template.lyric.sungColors.first()) }
    val secondaryAccent = remember(template.lyric.sungColors) { templateColor(template.lyric.sungColors.last()) }
    val driftColors = remember(colors) { colors.map { it.copy(alpha = 0.35f) } }
    val ambientGlowColors = remember(accentColor) { listOf(accentColor.copy(alpha = 0.24f), Color.Transparent) }
    val barTint = remember(lyricAccent, isSideCover) { lyricAccent.copy(alpha = if (isSideCover) 0.18f else 0.35f) }
    val ringTint = remember(lyricAccent) { lyricAccent.copy(alpha = 0.55f) }
    val activeLevels =
        if (animate) {
            remember(levels) { SpectrumLevels.effectiveLevels(levels, true) }
        } else {
            remember(levels.size) { SpectrumLevels.effectiveLevels(levels, false) }
        }

    val safePadding = if (isTouch && !isPreview) WindowInsets.safeDrawing.asPaddingValues() else PaddingValues(0.dp)
    val layoutDirection = LocalLayoutDirection.current
    val safeStartDp = safePadding.calculateStartPadding(layoutDirection).value
    val safeEndDp = safePadding.calculateEndPadding(layoutDirection).value
    val safeTopDp = safePadding.calculateTopPadding().value
    val safeBottomDp = safePadding.calculateBottomPadding().value

    GlassBackdrop(backdrop, modifier) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val verticalSpace =
                remember(
                    isPreview,
                    isTouch,
                    isSideCover,
                    template.songInfoPosition,
                    maxHeight,
                    safeTopDp,
                    safeBottomDp,
                    topHudReserveDp,
                    bottomHudReserveDp,
                    topEndReserveDp,
                ) {
                    LyricLayoutMetrics.verticalInsets(
                        isPreview = isPreview,
                        isTouch = isTouch,
                        isSideCover = isSideCover,
                        songInfoPosition = template.songInfoPosition,
                        viewportHeightDp = maxHeight.value,
                        safeTopDp = safeTopDp,
                        safeBottomDp = safeBottomDp,
                        measuredTopHudDp = topHudReserveDp,
                        measuredBottomHudDp = bottomHudReserveDp,
                        measuredTopEndHudDp = topEndReserveDp,
                    )
                }
            var canvasSize by remember { mutableStateOf(Size.Zero) }
            val ambientGlowBrush =
                remember(isSideCover, ambient != null, bitmap == null, ambientGlowColors, canvasSize) {
                    if (isSideCover && ambient != null && bitmap == null && canvasSize.height > 0f) {
                        Brush.radialGradient(
                            ambientGlowColors,
                            center = Offset(canvasSize.width * 0.24f, canvasSize.height * 0.48f),
                            radius = canvasSize.height * 0.58f,
                        )
                    } else {
                        null
                    }
                }
            val horizontalEdge =
                when {
                    verticalSpace.compactNotes -> 18f
                    isTouch -> 20f
                    else -> 48f
                }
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
                if (bitmap != null) drawRect(BitmapScrimColor)
                if (ambientGlowBrush != null) drawRect(ambientGlowBrush)
                if (animate && template.background.animated) {
                    val drift = sin(phase * PI * 2).toFloat() * size.width * 0.25f
                    drawRect(
                        Brush.linearGradient(driftColors, Offset(drift, 0f), Offset(size.width + drift, size.height)),
                    )
                }
                if (animate && template.background.particles) {
                    repeat(18) { n ->
                        val x = ((n * 0.618034f + phase * 0.18f) % 1f) * size.width
                        val y = ((n * 0.381966f - phase * 0.12f + 1f) % 1f) * size.height
                        drawCircle(ParticleColor, 1.5f + n % 3, Offset(x, y))
                    }
                }
                val bottomReservePx = verticalSpace.notesBaselineFromBottomDp.dp.toPx()
                if (isSideCover) {
                    if (template.spectrum == SpectrumStyle.BARS && activeLevels.isNotEmpty()) {
                        val step = size.width / (activeLevels.size + 8)
                        val barRiseCap = minOf(40.dp.toPx(), size.height * 0.06f)
                        activeLevels.forEachIndexed { n, energy ->
                            val x = step * (n + 4)
                            drawLine(
                                barTint,
                                Offset(x, size.height - bottomReservePx),
                                Offset(x, size.height - bottomReservePx - (4.dp.toPx() + energy * barRiseCap)),
                                step * 0.48f,
                            )
                        }
                    }
                    drawBouncingNotes(
                        levels = activeLevels,
                        animate = animate,
                        primaryColor = accentColor,
                        secondaryColor = secondaryAccent,
                        baselineY = size.height - bottomReservePx,
                        leftInsetPx = safeStartDp.dp.toPx(),
                        rightInsetPx = safeEndDp.dp.toPx(),
                        compact = verticalSpace.compactNotes,
                    )
                } else {
                    when (template.spectrum) {
                        SpectrumStyle.NONE -> Unit
                        SpectrumStyle.BARS -> {
                            val step = size.width / (activeLevels.size + 8)
                            val barBaseY = minOf(size.height * 0.87f, size.height - bottomReservePx)
                            activeLevels.forEachIndexed { n, energy ->
                                val x = step * (n + 4)
                                drawLine(
                                    barTint,
                                    Offset(x, barBaseY),
                                    Offset(
                                        x,
                                        barBaseY - (8f + energy * size.height * 0.18f),
                                    ),
                                    step * 0.55f,
                                )
                            }
                        }
                        SpectrumStyle.RING ->
                            activeLevels.forEachIndexed { n, energy ->
                                val angle = 2 * PI * n / activeLevels.size
                                val radius = size.height * 0.30f
                                val end = radius + size.height * 0.10f * energy
                                drawLine(
                                    ringTint,
                                    center + Offset(cos(angle).toFloat() * radius, sin(angle).toFloat() * radius),
                                    center + Offset(cos(angle).toFloat() * end, sin(angle).toFloat() * end),
                                    5f,
                                )
                            }
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(start = startPad, end = endPad, top = topPad, bottom = bottomPad),
                contentAlignment = Alignment.Center,
            ) {
                if (isSideCover) {
                    val paneGap = if (contentWidth < 520.dp) 18.dp else 32.dp
                    val rawDiscSize = minOf(contentHeight * 0.84f, contentWidth * 0.30f).coerceIn(0.dp, 248.dp)
                    val discSize =
                        if (contentHeight >= 72.dp && contentWidth >= 240.dp) {
                            maxOf(rawDiscSize, 72.dp)
                        } else {
                            rawDiscSize
                        }
                    val lyricWidth = (contentWidth - discSize - paneGap).coerceAtLeast(0.dp)
                    Row(
                        Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(paneGap),
                    ) {
                        if (discSize > 0.dp) {
                            RotatingCoverDisc(
                                cover = cover,
                                accentColor = accentColor,
                                size = discSize,
                                rotationDeg = { rotationDeg },
                                ringEnergy =
                                    if (template.spectrum == SpectrumStyle.RING && activeLevels.isNotEmpty()) {
                                        activeLevels.average().toFloat()
                                    } else {
                                        0f
                                    },
                                showRing = template.spectrum == SpectrumStyle.RING,
                            )
                        }
                        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                            LyricColumn(
                                lyrics = lyrics,
                                template = template,
                                index = index,
                                plainOffset = plainOffset,
                                positionMs = positionMs,
                                availableWidth = lyricWidth,
                                availableHeight = contentHeight,
                                accentColor = colors.last(),
                                align = LineAlignment.LEFT,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    LyricColumn(
                        lyrics = lyrics,
                        template = template,
                        index = index,
                        plainOffset = plainOffset,
                        positionMs = positionMs,
                        availableWidth = contentWidth,
                        availableHeight = contentHeight,
                        accentColor = colors.last(),
                        align =
                            if (template.lyric.layout == LyricLayout.CLASSIC_TWO_LINE) {
                                LineAlignment.CLASSIC_DUET
                            } else {
                                LineAlignment.CENTER
                            },
                    )
                }
            }
        }
        overlay()
    }
}

@Composable
private fun RotatingCoverDisc(
    cover: ImageBitmap?,
    accentColor: Color,
    size: Dp,
    rotationDeg: () -> Float,
    ringEnergy: Float,
    showRing: Boolean,
) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val outerR = this.size.minDimension / 2f
            drawCircle(accentColor.copy(alpha = 0.14f), radius = outerR * 0.99f)
            if (showRing) {
                val energy = ringEnergy.coerceIn(0f, 1f)
                val pulseR = outerR * (0.93f + 0.06f * energy)
                drawCircle(
                    accentColor.copy(alpha = 0.35f + 0.45f * energy),
                    radius = pulseR,
                    style = Stroke(width = 3.dp.toPx()),
                )
            }
        }
        Box(
            Modifier
                .fillMaxSize(0.88f)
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
            } else {
                Canvas(Modifier.fillMaxSize()) {
                    val r = this.size.minDimension / 2f
                    drawCircle(
                        Brush.radialGradient(VinylFallbackColors),
                    )
                    drawCircle(Color.White.copy(alpha = 0.08f), radius = r * 0.80f, style = Stroke(1.5f))
                    drawCircle(Color.White.copy(alpha = 0.06f), radius = r * 0.62f, style = Stroke(1.2f))
                    drawCircle(Color.White.copy(alpha = 0.05f), radius = r * 0.44f, style = Stroke(1.2f))
                    drawCircle(accentColor.copy(alpha = 0.32f), radius = r * 0.28f)
                }
                Text(
                    "♪",
                    color = Color.White.copy(alpha = 0.90f),
                    fontSize = (size.value * 0.19f).coerceIn(16f, 44f).sp,
                )
            }
            // 统一玻璃边框与黑胶中心轴孔细节
            Canvas(Modifier.fillMaxSize()) {
                val r = this.size.minDimension / 2f
                drawCircle(Color.White.copy(alpha = 0.22f), radius = r - 1.dp.toPx(), style = Stroke(2.dp.toPx()))
                if (cover != null) {
                    drawCircle(Color.Black.copy(alpha = 0.55f), radius = r * 0.12f)
                    drawCircle(Color.White.copy(alpha = 0.35f), radius = r * 0.12f, style = Stroke(1.5.dp.toPx()))
                    drawCircle(Color(0xFF0A0814), radius = r * 0.045f)
                }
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
    val noteRadius = (if (compact) 2.8.dp else 4.2.dp).toPx()
    val maxBouncePx = (if (compact) 11.dp else 20.dp).toPx()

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
        val alpha = if (animate) 0.42f + 0.54f * energy else 0.32f
        val color = tint.copy(alpha = alpha)
        val scale = if (animate) 1f + 0.24f * energy else 1f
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
            drawCircle(tint.copy(alpha = 0.20f * energy), radius = r * 2.3f, center = Offset(cx, cy))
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

@Composable
private fun LyricColumn(
    lyrics: Lyrics,
    template: KtvTemplate,
    index: Int,
    plainOffset: Int,
    positionMs: () -> Long,
    availableWidth: Dp,
    availableHeight: Dp,
    accentColor: Color,
    align: LineAlignment,
    modifier: Modifier = Modifier,
) {
    if (availableHeight <= 0.dp || availableWidth <= 0.dp) return
    val density = LocalDensity.current
    if (lyrics.lines.isEmpty()) {
        val symbolSize = minOf(88f, (availableHeight.value * 0.42f) / density.fontScale.coerceAtLeast(1f)).coerceAtLeast(16f).sp
        Box(
            modifier,
            contentAlignment = if (align == LineAlignment.LEFT) Alignment.CenterStart else Alignment.Center,
        ) {
            Text(
                "♪",
                color = accentColor.copy(red = 0.7f, green = 0.6f, blue = 0.85f),
                fontSize = symbolSize,
            )
        }
        return
    }
    val candidateIndices =
        remember(lyrics.synced, lyrics.lines.size, template.lyric.layout, index, plainOffset) {
            when {
                !lyrics.synced -> (plainOffset until minOf(plainOffset + 3, lyrics.lines.size)).toList()
                template.lyric.layout == LyricLayout.CLASSIC_TWO_LINE -> listOf(index / 2 * 2, index / 2 * 2 + 1)
                else -> listOf(index - 1, index, index + 1).filter { it >= 0 }
            }.filter { it in lyrics.lines.indices }
        }
    val candidates =
        remember(candidateIndices, lyrics, template.lyric.showTranslation, template.lyric.layout, index, plainOffset) {
            candidateIndices.map { n ->
                val active = if (!lyrics.synced) n == plainOffset else n == index
                val weight =
                    if (!lyrics.synced || n == index || template.lyric.layout == LyricLayout.CLASSIC_TWO_LINE) {
                        1f
                    } else {
                        0.58f
                    }
                val hasTranslation =
                    template.lyric.showTranslation &&
                        (!lyrics.synced || n == index) &&
                        !lyrics.lines[n].translation.isNullOrBlank()
                LyricLineSlot(
                    lineIndex = n,
                    isCurrent = active,
                    weight = weight,
                    hasTranslation = hasTranslation,
                )
            }
        }
    val translationMeasurer = rememberTextMeasurer(cacheSize = 16)
    val widthPx = with(density) { availableWidth.roundToPx().coerceAtLeast(1) }
    val plan =
        remember(
            template.lyric.fontSizeSp,
            availableHeight,
            availableWidth,
            density.fontScale,
            candidates,
            lyrics,
        ) {
            LyricLayoutMetrics.plan(
                requestedSp = template.lyric.fontSizeSp,
                availableHeightDp = availableHeight.value,
                fontScale = density.fontScale,
                candidates = candidates,
                measureTranslationDp = { lineIndex, translationSp, maxLines ->
                    val trans = lyrics.lines[lineIndex].translation.orEmpty()
                    if (trans.isEmpty() || maxLines <= 0) return@plan 0f
                    val style =
                        TextStyle(
                            fontSize = translationSp.sp,
                            lineHeight = (translationSp * 1.28f).sp,
                        )
                    val result =
                        translationMeasurer.measure(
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
            )
        }
    val slotByIndex = remember(candidates) { candidates.associateBy { it.lineIndex } }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(plan.lineSpacingDp.dp)) {
        plan.visibleIndices.forEach { n ->
            val slot = slotByIndex.getValue(n)
            val lineSp = plan.activeFontSizeSp * slot.weight
            val effectiveAlign =
                when (align) {
                    LineAlignment.CLASSIC_DUET -> if (n % 2 == 1) LineAlignment.RIGHT else LineAlignment.CENTER
                    else -> align
                }
            KaraokeLine(
                line = lyrics.lines[n],
                style = template.lyric,
                fontSizeSp = lineSp,
                positionMs = positionMs,
                active = lyrics.synced,
                align = effectiveAlign,
            )
            if (slot.hasTranslation && plan.translationMaxLines > 0) {
                lyrics.lines[n].translation?.let { trans ->
                    Text(
                        text = trans,
                        color = Color.White.copy(alpha = 0.8f),
                        style =
                            TextStyle(
                                fontSize = plan.translationFontSizeSp.sp,
                                lineHeight = (plan.translationFontSizeSp * 1.28f).sp,
                            ),
                        textAlign =
                            when (effectiveAlign) {
                                LineAlignment.LEFT -> TextAlign.Start
                                LineAlignment.RIGHT -> TextAlign.End
                                LineAlignment.CENTER, LineAlignment.CLASSIC_DUET -> TextAlign.Center
                            },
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

@Composable
private fun KaraokeLine(
    line: LyricLine,
    style: LyricStyle,
    fontSizeSp: Float,
    positionMs: () -> Long,
    active: Boolean,
    align: LineAlignment,
) {
    val measurer = rememberTextMeasurer(cacheSize = 8)
    val density = LocalDensity.current
    var width by remember { mutableFloatStateOf(1f) }
    val text = line.text.take(500)
    val layout =
        remember(text, style, fontSizeSp, width, density.fontScale, density.density) {
            val family =
                when (style.font) {
                    LyricFont.SANS -> FontFamily.SansSerif
                    LyricFont.SERIF -> FontFamily.Serif
                    LyricFont.MONOSPACE -> FontFamily.Monospace
                }
            val base = TextStyle(fontSize = fontSizeSp.sp, fontWeight = FontWeight.Bold, fontFamily = family)
            val first = measurer.measure(AnnotatedString(text), base, softWrap = false)
            val scale = minOf(1f, width / first.size.width.coerceAtLeast(1))
            measurer.measure(AnnotatedString(text), base.copy(fontSize = (fontSizeSp * scale).sp), softWrap = false)
        }
    val sung = remember(style.sungColors) { style.sungColors.map(::templateColor).let { if (it.size == 1) it + it else it } }
    val sungBrush = remember(sung) { Brush.horizontalGradient(sung) }
    val strokeColor = remember(style.strokeColor) { templateColor(style.strokeColor) }
    val unsungColor = remember(style.unsungColor) { templateColor(style.unsungColor) }
    val glow =
        remember(style.glow, sung) {
            when (style.glow) {
                GlowLevel.NONE -> null
                GlowLevel.MEDIUM -> Shadow(sung.first(), blurRadius = 8f)
                GlowLevel.STRONG -> Shadow(sung.first(), blurRadius = 16f)
            }
        }
    val lineHeightDp = (fontSizeSp * density.fontScale.coerceAtLeast(0.5f) * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).dp
    Canvas(Modifier.fillMaxWidth().height(lineHeightDp).onSizeChanged { width = it.width.toFloat() }) {
        val x =
            when (align) {
                LineAlignment.LEFT -> 0f
                LineAlignment.RIGHT -> (size.width - layout.size.width).coerceAtLeast(0f)
                LineAlignment.CENTER, LineAlignment.CLASSIC_DUET -> (size.width - layout.size.width).coerceAtLeast(0f) / 2f
            }
        val origin = Offset(x, ((size.height - layout.size.height) / 2f).coerceAtLeast(0f))
        if (style.stroke) drawText(layout, strokeColor, topLeft = origin, drawStyle = Stroke(4f))
        // 描边与填充共用 Paragraph 的画笔，填充层必须显式恢复 Fill。
        drawText(layout, unsungColor, topLeft = origin, shadow = glow, drawStyle = Fill)
        if (active) {
            val chars = KaraokeProgress.sungChars(line, positionMs()).coerceIn(0f, text.length.toFloat())
            val whole = chars.toInt()
            val left = if (whole == text.length) layout.size.width.toFloat() else layout.getHorizontalPosition(whole, true)
            val right = if (whole >= text.lastIndex) layout.size.width.toFloat() else layout.getHorizontalPosition(whole + 1, true)
            val sungWidth = left + (right - left) * (chars - whole)
            clipRect(left = x, right = x + sungWidth) {
                drawText(layout, sungBrush, topLeft = origin, shadow = glow, drawStyle = Fill)
            }
        }
    }
}

fun templateColor(hex: String): Color = Color(TemplateCodec.parseColor(hex))
