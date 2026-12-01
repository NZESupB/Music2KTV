package com.music2ktv.ui.glass

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 玻璃质感样式参数。绘制顺序（由下到上）：
 * 背景模糊快照 → 黑色压暗 [scrimAlpha] → 乳白填充 [fillAlpha] → 顶部光泽 [glossAlpha] → 颗粒 [grainAlpha] → 渐变描边。
 *
 * 模糊半径由 [GlassBackdrop] 统一（[BLUR_RADIUS_DP]），各组件的「雾度」差异靠 scrim/fill 表达，
 * 这样整屏只需要一张模糊快照。
 */
@Immutable
data class GlassStyle(
    val shape: Shape,
    /** 先压暗背景，保证 3 米外文字对比度；亮封面上尤其重要。 */
    val scrimAlpha: Float,
    val fillAlpha: Float,
    val focusedFillAlpha: Float,
    val tint: Color = Color.White,
    val borderWidth: Dp = 1.dp,
    /** 描边自上而下由亮到暗，模拟顶光照在玻璃边缘。 */
    val borderTopAlpha: Float = 0.42f,
    val borderBottomAlpha: Float = 0.06f,
    /** 顶部光泽高光：从顶边 [glossAlpha] 线性淡出到 [glossFraction] 高度处。 */
    val glossAlpha: Float = 0.16f,
    val glossFraction: Float = 0.45f,
    /** 颗粒噪点，掩盖大面积半透明渐变在 8bit 电视面板上的色带。 */
    val grainAlpha: Float = 0.04f,
)

/** 各组件的预设；修改玻璃观感只改这里。 */
object GlassStyles {
    /** 侧栏、二维码面板、搜索框等大面板。 */
    val Panel = GlassStyle(RoundedCornerShape(16.dp), scrimAlpha = 0.30f, fillAlpha = 0.08f, focusedFillAlpha = 0.14f)

    /** 继续演唱、歌曲卡片、列表行、模板属性行。 */
    val Card = GlassStyle(RoundedCornerShape(12.dp), scrimAlpha = 0.25f, fillAlpha = 0.10f, focusedFillAlpha = 0.22f)

    /** 标签、状态胶囊、控制条按钮、Toast、徽标。 */
    val Capsule =
        GlassStyle(RoundedCornerShape(percent = 50), scrimAlpha = 0.35f, fillAlpha = 0.10f, focusedFillAlpha = 0.24f, glossFraction = 0.55f)

    /** 首字母键盘按键：面积小、数量多，光泽更弱避免整片发亮。 */
    val Key = GlassStyle(RoundedCornerShape(8.dp), scrimAlpha = 0.25f, fillAlpha = 0.08f, focusedFillAlpha = 0.26f, glossAlpha = 0.10f)

    /** 快捷面板、对话框：覆盖在歌词上方，压暗最强以保证可读。 */
    val Sheet = GlassStyle(RoundedCornerShape(20.dp), scrimAlpha = 0.50f, fillAlpha = 0.12f, focusedFillAlpha = 0.12f, glossAlpha = 0.10f)
}
