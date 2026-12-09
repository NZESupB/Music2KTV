package com.music2ktv.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.theme.Palette

/**
 * 全站共享圆头进度轨：供 MiniPlayer、KtvScreen 播放进度条与更新下载弹窗共用。
 * 显式使用 dp 高度与 [StrokeCap.Round]，支持静态进度、绘制期高频读取与轻量单层扫光不确定态。
 */
@Composable
fun ProgressTrack(
    fraction: Float,
    modifier: Modifier = Modifier,
    trackColor: Color = Palette.InkDim.copy(alpha = 0.28f),
    progressColor: Color = Palette.Cyan,
    trackHeight: Dp = 4.dp,
    thumbRadius: Dp? = null,
    indeterminate: Boolean = false,
) {
    ProgressTrack(
        fractionProvider = { fraction },
        modifier = modifier,
        trackColor = trackColor,
        progressColor = progressColor,
        trackHeight = trackHeight,
        thumbRadius = thumbRadius,
        indeterminate = indeterminate,
    )
}

/**
 * 支持在绘制阶段按需读取 [fractionProvider]，供 KtvScreen 60fps 播放进度绘制零重组复用。
 */
@Composable
fun ProgressTrack(
    fractionProvider: () -> Float,
    modifier: Modifier = Modifier,
    trackColor: Color = Palette.InkDim.copy(alpha = 0.28f),
    progressColor: Color = Palette.Cyan,
    trackHeight: Dp = 4.dp,
    thumbRadius: Dp? = null,
    indeterminate: Boolean = false,
) {
    val motionEnabled = LocalMotionEnabled.current
    val sweepState =
        if (indeterminate && motionEnabled) {
            val transition = rememberInfiniteTransition(label = "progressSweep")
            transition.animateFloat(
                initialValue = -0.32f,
                targetValue = 1.0f,
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(durationMillis = 1_100, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                label = "progressSweepPos",
            )
        } else {
            null
        }

    Canvas(modifier.defaultMinSize(minHeight = trackHeight)) {
        val strokePx = trackHeight.toPx().coerceAtLeast(1f)
        val capInset = strokePx / 2f
        val y = size.height / 2f
        val usableWidth = (size.width - strokePx).coerceAtLeast(0f)
        val endTrackX = capInset + usableWidth

        drawLine(
            color = trackColor,
            start = Offset(capInset, y),
            end = Offset(endTrackX, y),
            strokeWidth = strokePx,
            cap = StrokeCap.Round,
        )

        if (indeterminate) {
            if (sweepState != null) {
                val head = sweepState.value
                val startFrac = head.coerceIn(0f, 1f)
                val endFrac = (head + 0.32f).coerceIn(0f, 1f)
                if (endFrac > startFrac) {
                    drawLine(
                        color = progressColor,
                        start = Offset(capInset + usableWidth * startFrac, y),
                        end = Offset(capInset + usableWidth * endFrac, y),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round,
                    )
                }
            } else {
                drawLine(
                    color = progressColor.copy(alpha = 0.65f),
                    start = Offset(capInset, y),
                    end = Offset(endTrackX, y),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            }
            return@Canvas
        }

        val clamped = fractionProvider().coerceIn(0f, 1f)
        val fillEndX = capInset + usableWidth * clamped
        if (clamped > 0f) {
            drawLine(
                color = progressColor,
                start = Offset(capInset, y),
                end = Offset(fillEndX, y),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )
        }
        if (thumbRadius != null) {
            drawCircle(
                color = progressColor,
                radius = thumbRadius.toPx(),
                center = Offset(fillEndX, y),
            )
        }
    }
}
