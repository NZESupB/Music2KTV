package com.music2ktv.ui.ktv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

internal class KtvStageMotion(
    val phase: State<Float>,
    val rotationDeg: State<Float>,
)

@Composable
internal fun rememberKtvStageMotion(animate: Boolean): KtvStageMotion {
    val phase = remember { mutableFloatStateOf(0f) }
    val rotationDeg = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate) {
        if (animate) {
            val start = withFrameNanos { it }
            var lastNanos = start
            while (true) {
                withFrameNanos { now ->
                    phase.floatValue = ((now - start) % 24_000_000_000L) / 24_000_000_000f
                    val dtSec = (now - lastNanos).coerceIn(0L, 100_000_000L) / 1_000_000_000f
                    lastNanos = now
                    rotationDeg.floatValue = (rotationDeg.floatValue + dtSec * 14f) % 360f
                }
            }
        }
    }
    return remember { KtvStageMotion(phase, rotationDeg) }
}

@Composable
internal fun KtvStageBackground(
    colors: List<Color>,
    accentColor: Color,
    primaryNoteColor: Color,
    secondaryNoteColor: Color,
    levels: List<Float>,
    animate: Boolean,
    phase: () -> Float,
    verticalSpace: KtvStageVerticalSpace,
    safeStartDp: Float,
    safeEndDp: Float,
) {
    val driftColors = remember(colors) { colors.map { it.copy(alpha = 0.30f) } }
    val primaryGlowColors = remember(accentColor) { listOf(accentColor.copy(alpha = 0.28f), Color.Transparent) }
    val secondaryGlowColors = remember(accentColor) { listOf(accentColor.copy(alpha = 0.14f), Color.Transparent) }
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
    Canvas(
        Modifier.fillMaxSize().onSizeChanged {
            val next = Size(it.width.toFloat(), it.height.toFloat())
            if (next != canvasSize) canvasSize = next
        },
    ) {
        if (primaryGlowBrush != null) drawRect(primaryGlowBrush)
        if (secondaryGlowBrush != null) drawRect(secondaryGlowBrush)
        if (animate) {
            val currentPhase = phase()
            val drift = sin(currentPhase * PI * 2).toFloat() * size.width * 0.22f
            drawRect(Brush.linearGradient(driftColors, Offset(drift, 0f), Offset(size.width + drift, size.height)))
            repeat(14) { particle ->
                val positionX = ((particle * 0.618034f + currentPhase * 0.16f) % 1f) * size.width
                val positionY = ((particle * 0.381966f - currentPhase * 0.11f + 1f) % 1f) * size.height
                drawCircle(Color.White.copy(alpha = 0.16f), 1.4f + particle % 3, Offset(positionX, positionY))
            }
        }
        drawBouncingNotes(
            levels = levels,
            animate = animate,
            primaryColor = primaryNoteColor,
            secondaryColor = secondaryNoteColor,
            baselineY = size.height - verticalSpace.notesBaselineFromBottomDp.dp.toPx(),
            leftInsetPx = safeStartDp.dp.toPx(),
            rightInsetPx = safeEndDp.dp.toPx(),
            compact = verticalSpace.compactNotes,
        )
    }
}
