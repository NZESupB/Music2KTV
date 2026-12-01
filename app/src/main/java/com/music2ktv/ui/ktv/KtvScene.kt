package com.music2ktv.ui.ktv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.music2ktv.engine.lyrics.KaraokeProgress
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.engine.template.BackgroundType
import com.music2ktv.engine.template.GlowLevel
import com.music2ktv.engine.template.KtvTemplate
import com.music2ktv.engine.template.LyricFont
import com.music2ktv.engine.template.LyricLayout
import com.music2ktv.engine.template.LyricStyle
import com.music2ktv.engine.template.SpectrumStyle
import com.music2ktv.engine.template.TemplateCodec
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.GlassBackdrop
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 只读场景，播放页与编辑器共用；逐帧位置只在 Canvas 绘制阶段读取。 */
@Composable
fun KtvScene(
    template: KtvTemplate,
    lyrics: Lyrics,
    positionMs: () -> Long,
    levels: List<Float>,
    modifier: Modifier = Modifier,
    bitmap: ImageBitmap? = null,
    animate: Boolean = true,
    plainOffset: Int = 0,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val colors =
        remember(template.background.colors, template.background.type) {
            template.background.colors
                .let { if (template.background.type == BackgroundType.SOLID) it.take(1) else it }
                .map(::templateColor)
                .let { if (it.size == 1) it + it else it }
        }
    val backdrop = remember(bitmap, colors) { bitmap?.let(BackdropSource::Image) ?: BackdropSource.Gradient(colors) }
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate, template.background.animated, template.background.particles) {
        if (animate && (template.background.animated || template.background.particles)) {
            val start = withFrameNanos { it }
            while (true) withFrameNanos { phase = ((it - start) % 24_000_000_000L) / 24_000_000_000f }
        }
    }
    val latestPosition by rememberUpdatedState(positionMs)
    val index by remember(lyrics) { derivedStateOf { lyrics.indexAt(latestPosition()).coerceAtLeast(0) } }
    GlassBackdrop(backdrop, modifier) {
        Canvas(Modifier.fillMaxSize()) {
            if (bitmap != null) drawRect(Color.Black.copy(alpha = 0.42f))
            if (animate && template.background.animated) {
                val drift = sin(phase * PI * 2).toFloat() * size.width * 0.25f
                drawRect(
                    Brush.linearGradient(colors.map { it.copy(alpha = 0.35f) }, Offset(drift, 0f), Offset(size.width + drift, size.height)),
                )
            }
            if (animate && template.background.particles) {
                repeat(18) { n ->
                    val x = ((n * 0.618034f + phase * 0.18f) % 1f) * size.width
                    val y = ((n * 0.381966f - phase * 0.12f + 1f) % 1f) * size.height
                    drawCircle(Color.White.copy(alpha = 0.18f), 1.5f + n % 3, Offset(x, y))
                }
            }
            val accent = templateColor(template.lyric.sungColors.first())
            when (template.spectrum) {
                SpectrumStyle.NONE -> Unit
                SpectrumStyle.BARS -> {
                    val step = size.width / (levels.size + 8)
                    levels.forEachIndexed { n, energy ->
                        val x = step * (n + 4)
                        drawLine(
                            accent.copy(alpha = 0.35f),
                            Offset(x, size.height * 0.87f),
                            Offset(
                                x,
                                size.height * 0.87f - (8f + energy * size.height * 0.18f),
                            ),
                            step * 0.55f,
                        )
                    }
                }
                SpectrumStyle.RING ->
                    levels.forEachIndexed { n, energy ->
                        val angle = 2 * PI * n / levels.size
                        val radius = size.height * 0.30f
                        val end = radius + size.height * 0.10f * energy
                        drawLine(
                            accent.copy(alpha = 0.55f),
                            center + Offset(cos(angle).toFloat() * radius, sin(angle).toFloat() * radius),
                            center + Offset(cos(angle).toFloat() * end, sin(angle).toFloat() * end),
                            5f,
                        )
                    }
            }
        }
        Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 78.dp), contentAlignment = Alignment.Center) {
            if (lyrics.lines.isEmpty()) {
                Text("♪", color = colors.last().copy(red = 0.7f, green = 0.6f, blue = 0.85f), fontSize = 88.sp)
            } else {
                val shown =
                    when {
                        !lyrics.synced -> (plainOffset until minOf(plainOffset + 3, lyrics.lines.size)).toList()
                        template.lyric.layout == LyricLayout.CLASSIC_TWO_LINE -> listOf(index / 2 * 2, index / 2 * 2 + 1)
                        else -> listOf(index - 1, index, index + 1).filter { it >= 0 }
                    }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    shown.filter { it in lyrics.lines.indices }.forEach { n ->
                        val active = !lyrics.synced || n == index
                        val style =
                            if (active ||
                                template.lyric.layout == LyricLayout.CLASSIC_TWO_LINE
                            ) {
                                template.lyric
                            } else {
                                template.lyric.copy(
                                    fontSizeSp =
                                        (
                                            template.lyric.fontSizeSp *
                                                0.58f
                                        ).toInt(),
                                )
                            }
                        KaraokeLine(
                            lyrics.lines[n],
                            style,
                            positionMs,
                            lyrics.synced,
                            alignRight =
                                template.lyric.layout == LyricLayout.CLASSIC_TWO_LINE && n % 2 == 1,
                        )
                        if (template.lyric.showTranslation &&
                            active
                        ) {
                            lyrics.lines[n].translation?.let { Text(it, color = Color.White.copy(alpha = 0.8f), fontSize = 18.sp) }
                        }
                    }
                }
            }
        }
        overlay()
    }
}

@Composable
private fun KaraokeLine(
    line: LyricLine,
    style: LyricStyle,
    positionMs: () -> Long,
    active: Boolean,
    alignRight: Boolean,
) {
    val measurer = rememberTextMeasurer(cacheSize = 8)
    var width by remember { mutableFloatStateOf(1f) }
    val text = line.text.take(500)
    val layout =
        remember(text, style, width) {
            val family =
                when (style.font) {
                    LyricFont.SANS -> FontFamily.SansSerif
                    LyricFont.SERIF -> FontFamily.Serif
                    LyricFont.MONOSPACE -> FontFamily.Monospace
                }
            val base = TextStyle(fontSize = style.fontSizeSp.sp, fontWeight = FontWeight.Bold, fontFamily = family)
            val first = measurer.measure(AnnotatedString(text), base, softWrap = false)
            val scale = minOf(1f, width / first.size.width.coerceAtLeast(1))
            measurer.measure(AnnotatedString(text), base.copy(fontSize = (style.fontSizeSp * scale).sp), softWrap = false)
        }
    val sung = remember(style.sungColors) { style.sungColors.map(::templateColor).let { if (it.size == 1) it + it else it } }
    Canvas(Modifier.fillMaxWidth().height((style.fontSizeSp * 1.35f).dp).onSizeChanged { width = it.width.toFloat() }) {
        val x =
            if (alignRight) {
                (size.width - layout.size.width).coerceAtLeast(0f)
            } else {
                (size.width - layout.size.width).coerceAtLeast(0f) /
                    2
            }
        val origin = Offset(x, (size.height - layout.size.height) / 2)
        val glow =
            when (style.glow) {
                GlowLevel.NONE -> null
                GlowLevel.MEDIUM -> Shadow(sung.first(), blurRadius = 8f)
                GlowLevel.STRONG -> Shadow(sung.first(), blurRadius = 16f)
            }
        if (style.stroke) drawText(layout, templateColor(style.strokeColor), topLeft = origin, drawStyle = Stroke(4f))
        // 描边与填充共用 Paragraph 的画笔，填充层必须显式恢复 Fill。
        drawText(layout, templateColor(style.unsungColor), topLeft = origin, shadow = glow, drawStyle = Fill)
        if (active) {
            val chars = KaraokeProgress.sungChars(line, positionMs()).coerceIn(0f, text.length.toFloat())
            val whole = chars.toInt()
            val left = if (whole == text.length) layout.size.width.toFloat() else layout.getHorizontalPosition(whole, true)
            val right = if (whole >= text.lastIndex) layout.size.width.toFloat() else layout.getHorizontalPosition(whole + 1, true)
            val sungWidth = left + (right - left) * (chars - whole)
            clipRect(left = x, right = x + sungWidth) {
                drawText(layout, Brush.horizontalGradient(sung), topLeft = origin, shadow = glow, drawStyle = Fill)
            }
        }
    }
}

fun templateColor(hex: String): Color = Color(TemplateCodec.parseColor(hex))
