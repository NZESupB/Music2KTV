package com.music2ktv.ui.ktv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlin.math.pow

private val VinylFallbackColors = listOf(Color(0xFF282442), Color(0xFF141126), Color(0xFF0A0814))

@Composable
internal fun CoverDisc(
    cover: ImageBitmap?,
    accentColor: Color,
    size: Dp,
    rotationDeg: () -> Float,
) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val outerRadius = this.size.minDimension / 2f
            drawCircle(
                Brush.radialGradient(listOf(accentColor.copy(alpha = 0.28f), accentColor.copy(alpha = 0.06f), Color.Transparent)),
                radius = outerRadius,
            )
        }
        Box(
            Modifier.fillMaxSize(0.92f).graphicsLayer { rotationZ = rotationDeg() }.clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                Image(cover, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                Canvas(Modifier.fillMaxSize()) {
                    val radius = this.size.minDimension / 2f
                    drawCircle(Color.White.copy(alpha = 0.24f), radius = radius - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
            } else {
                Canvas(Modifier.fillMaxSize()) {
                    val radius = this.size.minDimension / 2f
                    drawCircle(Brush.radialGradient(VinylFallbackColors))
                    drawCircle(Color.White.copy(alpha = 0.10f), radius = radius * 0.80f, style = Stroke(1.5f))
                    drawCircle(Color.White.copy(alpha = 0.07f), radius = radius * 0.62f, style = Stroke(1.2f))
                    drawCircle(Color.White.copy(alpha = 0.06f), radius = radius * 0.44f, style = Stroke(1.2f))
                    drawCircle(accentColor.copy(alpha = 0.34f), radius = radius * 0.28f)
                    drawCircle(Color.White.copy(alpha = 0.22f), radius = radius - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                }
                Text("♪", color = Color.White.copy(alpha = 0.90f), fontSize = (size.value * 0.19f).coerceIn(18f, 46f).sp)
            }
        }
    }
}

internal fun DrawScope.drawBouncingNotes(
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
    for (note in 0 until noteCount) {
        val energy =
            if (!animate || levels.isEmpty()) {
                0f
            } else {
                val start = (note * levels.size) / noteCount
                val end = (((note + 1) * levels.size) / noteCount).coerceIn(start + 1, levels.size)
                var peak = 0f
                for (level in start until end) peak = maxOf(peak, levels[level])
                peak.coerceIn(0f, 1f)
            }
        val fraction = note.toFloat() / (noteCount - 1)
        val centerX = leftEdge + span * fraction
        val bounce = energy.pow(0.75f) * maxBouncePx
        val centerY = baselineY - noteRadius - bounce
        val tint = if (note % 2 == 0) primaryColor else secondaryColor
        val alpha = if (animate) 0.40f + 0.52f * energy else 0.28f
        val color = tint.copy(alpha = alpha)
        val scale = if (animate) 1f + 0.22f * energy else 1f
        val radius = noteRadius * scale
        val tilt =
            if (!animate) {
                0f
            } else if (note % 2 == 0) {
                -6f * energy
            } else {
                6f * energy
            }
        if (animate && energy > 0.20f) {
            drawCircle(tint.copy(alpha = 0.18f * energy), radius = radius * 2.2f, center = Offset(centerX, centerY))
        }
        rotate(tilt, pivot = Offset(centerX, centerY)) {
            if (note % 2 == 0) {
                drawOval(color, Offset(centerX - radius * 1.1f, centerY - radius * 0.8f), Size(radius * 2.2f, radius * 1.6f))
                val stemX = centerX + radius * 0.85f
                val stemTopY = centerY - radius * 3.0f
                drawLine(color, Offset(stemX, centerY), Offset(stemX, stemTopY), strokeWidth = radius * 0.38f)
                drawLine(
                    color,
                    Offset(stemX, stemTopY),
                    Offset(stemX + radius * 1.25f, stemTopY + radius * 1.25f),
                    strokeWidth =
                        radius * 0.45f,
                )
            } else {
                val leftX = centerX - radius * 0.9f
                val rightX = centerX + radius * 0.9f
                val leftY = centerY + radius * 0.15f
                val rightY = centerY - radius * 0.15f
                drawOval(color, Offset(leftX - radius * 0.95f, leftY - radius * 0.7f), Size(radius * 1.9f, radius * 1.4f))
                drawOval(color, Offset(rightX - radius * 0.95f, rightY - radius * 0.7f), Size(radius * 1.9f, radius * 1.4f))
                val leftStemX = leftX + radius * 0.7f
                val rightStemX = rightX + radius * 0.7f
                val leftTopY = leftY - radius * 2.6f
                val rightTopY = rightY - radius * 2.8f
                drawLine(color, Offset(leftStemX, leftY), Offset(leftStemX, leftTopY), strokeWidth = radius * 0.34f)
                drawLine(color, Offset(rightStemX, rightY), Offset(rightStemX, rightTopY), strokeWidth = radius * 0.34f)
                drawLine(color, Offset(leftStemX, leftTopY), Offset(rightStemX, rightTopY), strokeWidth = radius * 0.56f)
            }
        }
    }
}
