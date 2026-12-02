package com.music2ktv.ui.glass

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import com.music2ktv.ui.theme.Palette

/** 不可聚焦的玻璃容器：侧栏、二维码面板、快捷面板外框等。 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    style: GlassStyle = GlassStyles.Panel,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier.glass(style), content = content)
}

/**
 * 可聚焦、可点击的玻璃面（TV Surface）。焦点态：放大 1.06、乳白填充加深、2dp 白色描边、品红外发光；
 * 触屏设备通过指针点击与本地按压缩放响应交互，并关闭焦点视觉。
 */
@Composable
fun GlassSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: GlassStyle = GlassStyles.Card,
    /** 选中但未聚焦（如当前导航项、当前选项）时也使用加深填充。 */
    selected: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var pressed by remember { mutableStateOf(false) }
    val currentOnClick by rememberUpdatedState(onClick)
    val touchModifier =
        if (isTouch) {
            Modifier
                .graphicsLayer {
                    val s = if (pressed) 0.98f else 1f
                    scaleX = s
                    scaleY = s
                }.pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            pressed = true
                            try {
                                tryAwaitRelease()
                            } finally {
                                pressed = false
                            }
                        },
                        onTap = { currentOnClick() },
                    )
                }
        } else {
            Modifier
        }
    Surface(
        onClick = onClick,
        modifier = modifier.then(touchModifier),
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
        scale = ClickableSurfaceDefaults.scale(focusedScale = if (isTouch) 1f else 1.06f),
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
        Box(Modifier.matchParentSize().glass(style, (!isTouch && focused) || selected))
        content()
    }
}
