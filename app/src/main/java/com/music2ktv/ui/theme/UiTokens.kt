package com.music2ktv.ui.theme

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 全站双端（TV 960×540dp / 手机横屏触屏）统一尺寸与间距令牌。
 * 页面与公共组件统一引用此处，消除魔法数字导致的按钮忽高忽低与列错位。
 */
object UiTokens {
    /** 紧凑按钮高度：列表行内操作、步进微调、迷你播放器操作。 */
    fun buttonCompactHeight(isTouch: Boolean): Dp = if (isTouch) 40.dp else 32.dp

    /** 常规按钮高度：标题栏、模式切换、表单提交、设置开关、KTV 浮层、对话框。 */
    fun buttonRegularHeight(isTouch: Boolean): Dp = if (isTouch) 44.dp else 36.dp

    /** 侧栏导航项高度：与常规按钮保持同一高度阶梯。 */
    fun navItemHeight(isTouch: Boolean): Dp = if (isTouch) 44.dp else 36.dp

    /** 单行输入框高度（GlassTextField、触屏搜索框、TV 搜索展示框）。 */
    fun textFieldHeight(isTouch: Boolean): Dp = if (isTouch) 44.dp else 40.dp

    /** 全站 6 个业务页顶部标题栏最小高度，保证切页与子浏览进退零垂直跳动。 */
    fun pageHeaderMinHeight(isTouch: Boolean): Dp = if (isTouch) 44.dp else 36.dp

    /** 按钮水平内边距。 */
    fun buttonCompactHorizontalPadding(isTouch: Boolean): Dp = if (isTouch) 14.dp else 12.dp

    fun buttonRegularHorizontalPadding(isTouch: Boolean): Dp = if (isTouch) 18.dp else 16.dp

    /** 步进按钮（− / +）固定宽度，避免字形差异导致左右不对称。 */
    fun stepperButtonWidth(isTouch: Boolean): Dp = if (isTouch) 48.dp else 44.dp

    /** 列表行高度阶梯：单行（歌手/目录）、双行（歌曲/队列）、三行（数据源）。 */
    fun listRowSingleHeight(isTouch: Boolean): Dp = if (isTouch) 52.dp else 48.dp

    fun listRowDoubleHeight(isTouch: Boolean): Dp = if (isTouch) 60.dp else 56.dp

    fun listRowTripleHeight(isTouch: Boolean): Dp = if (isTouch) 80.dp else 72.dp

    /** 主页底部常驻迷你播放器高度。 */
    fun miniPlayerHeight(isTouch: Boolean): Dp = if (isTouch) 76.dp else 64.dp

    /** 侧栏宽度。 */
    fun navRailWidth(isTouch: Boolean): Dp = if (isTouch) 124.dp else 132.dp

    /** 区块垂直间距。 */
    fun sectionSpacing(isTouch: Boolean): Dp = if (isTouch) 10.dp else 12.dp

    /** 弹窗内边距。 */
    fun dialogPadding(isTouch: Boolean): Dp = if (isTouch) 16.dp else 20.dp

    val ButtonCompactMinWidth: Dp = 40.dp
    val ButtonRegularMinWidth: Dp = 64.dp
    val BadgeMinHeight: Dp = 20.dp

    /** TV 首字母键盘精确尺寸：6×34 + 5×6 = 234dp，消除 2dp 右边缘锯齿。 */
    val KeyCapWidth: Dp = 34.dp
    val KeyCapHeight: Dp = 32.dp
    val KeyCapGap: Dp = 6.dp
    val KeyboardWidth: Dp = 234.dp

    /** 间距阶梯。 */
    val SpacingTight: Dp = 8.dp
    val SpacingStandard: Dp = 10.dp
    val CardPadding: Dp = 14.dp
    val SheetPadding: Dp = 16.dp

    /** 全站列表外边距：统一左右基准并为 TV 1.06× 焦点放大与 12dp 辉光留出防裁切缓冲。 */
    val ListContentPadding: PaddingValues = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
}
