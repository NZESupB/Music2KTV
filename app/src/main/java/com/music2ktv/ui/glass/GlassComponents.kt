package com.music2ktv.ui.glass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.Surface
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.theme.Palette

/** 不可聚焦的玻璃容器：侧栏、二维码面板、快捷面板外框等。 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    style: GlassStyle = GlassStyles.Panel,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier.glass(style), contentAlignment = contentAlignment, content = content)
}

/**
 * 可聚焦、可点击的玻璃面（TV Surface）。焦点态：放大 1.06、乳白填充平滑加深、2dp 白色描边、品红外发光；
 * 触屏设备通过指针点击与平滑按压缩放响应交互，并关闭焦点视觉。
 *
 * [enabled] 为 false 时在视觉上降权并拦截点击，TV 端保持可聚焦以避免边界状态（如第一页的「上一页」）
 * 把遥控器焦点踢回侧栏。
 */
@Composable
fun GlassSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: GlassStyle = GlassStyles.Card,
    /** 选中但未聚焦（如当前导航项、当前选项）时也使用加深填充。 */
    selected: Boolean = false,
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    var pressed by remember { mutableStateOf(false) }
    val currentOnClick by rememberUpdatedState(onClick)
    val currentEnabled by rememberUpdatedState(enabled)

    val targetScale =
        when {
            isTouch && enabled && pressed -> 0.975f
            !isTouch && focused -> 1.06f
            else -> 1f
        }
    val scaleState =
        animateFloatAsState(
            targetValue = targetScale,
            animationSpec =
                MotionTokens.tweenSpec(
                    if (isTouch) MotionTokens.MICRO_MS else MotionTokens.FAST_MS,
                    MotionTokens.Decelerate,
                    motionEnabled,
                ),
            label = "glassScale",
        )
    val targetFocusFill = if ((!isTouch && focused) || selected || (enabled && hovered)) 1f else 0f
    val focusFillState =
        animateFloatAsState(
            targetValue = targetFocusFill,
            animationSpec = MotionTokens.tweenSpec(MotionTokens.FAST_MS, MotionTokens.Decelerate, motionEnabled),
            label = "glassFocusFill",
        )
    val currentMotionEnabled by rememberUpdatedState(motionEnabled)
    val currentTargetFocusFill by rememberUpdatedState(targetFocusFill)
    val focusFillProvider =
        remember(focusFillState) {
            { if (currentMotionEnabled) focusFillState.value else currentTargetFocusFill }
        }

    val visualModifier =
        Modifier.graphicsLayer {
            alpha = if (enabled) 1f else 0.42f
            val scale = if (motionEnabled) scaleState.value else targetScale
            scaleX = scale
            scaleY = scale
        }
    val touchModifier =
        if (isTouch) {
            Modifier.pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        if (!currentEnabled) return@detectTapGestures
                        pressed = true
                        try {
                            tryAwaitRelease()
                        } finally {
                            pressed = false
                        }
                    },
                    onTap = {
                        if (currentEnabled) currentOnClick()
                    },
                )
            }
        } else {
            Modifier
        }

    Surface(
        onClick = { if (currentEnabled) currentOnClick() },
        modifier = modifier.then(visualModifier).then(touchModifier).hoverable(interaction, enabled),
        shape = ClickableSurfaceDefaults.shape(style.shape),
        colors =
            ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                contentColor = Palette.Ink,
                focusedContainerColor = Color.Transparent,
                focusedContentColor = Palette.Ink,
                pressedContainerColor = Color.Transparent,
                pressedContentColor = Palette.Ink,
            ),
        // Material 内置缩放使用固定时长；保持所有状态为 1，由上方受双层门控的 graphicsLayer 接管。
        scale =
            ClickableSurfaceDefaults.scale(
                scale = 1f,
                focusedScale = 1f,
                pressedScale = 1f,
                disabledScale = 1f,
                focusedDisabledScale = 1f,
            ),
        border =
            if (isTouch) {
                ClickableSurfaceDefaults.border()
            } else {
                ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, Palette.Ink), shape = style.shape))
            },
        glow =
            if (isTouch) {
                ClickableSurfaceDefaults.glow()
            } else {
                ClickableSurfaceDefaults.glow(focusedGlow = Glow(elevationColor = Palette.Magenta.copy(alpha = 0.55f), elevation = 12.dp))
            },
        interactionSource = interaction,
    ) {
        Box(Modifier.matchParentSize().glass(style, focusFillProvider))
        content()
    }
}
