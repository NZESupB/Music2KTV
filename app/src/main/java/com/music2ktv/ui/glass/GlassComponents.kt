package com.music2ktv.ui.glass

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.Surface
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
 * 可聚焦、可点击的玻璃面（TV Surface）。焦点态：放大 1.06、乳白填充加深、2dp 白色描边、品红外发光。
 * 焦点不只靠颜色区分（放大 + 描边），满足远距离与色弱用户的辨识。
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
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        modifier = modifier,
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
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, Palette.Ink), shape = style.shape)),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(elevationColor = Palette.Magenta.copy(alpha = 0.55f), elevation = 12.dp)),
        interactionSource = interaction,
    ) {
        Box(Modifier.matchParentSize().glass(style, focused || selected))
        content()
    }
}
