package com.music2ktv.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.ToastMessage
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.glass.glass
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** 按钮尺寸阶梯：列表行内/步进用 [Compact]，主操作/标题栏/对话框/控制条用 [Regular]。 */
enum class ButtonSize { Compact, Regular }

/** 按钮语义色阶：玻璃底始终保持白/黑，品牌与警示色仅体现在文字与极细强调描边上。 */
enum class ButtonTone { Default, Accent, Danger }

/** 返回一个 FocusRequester，并在非触屏模式且页面处于激活态时于 [key] 变化时请求焦点。 */
@Composable
fun rememberFocusOn(
    key: Any,
    requester: FocusRequester = remember { FocusRequester() },
): FocusRequester {
    val isTouch = LocalIsTouch.current
    val active = LocalPageActive.current && LocalModalInteractive.current
    val window = LocalWindowInfo.current
    LaunchedEffect(key, isTouch, active) {
        if (!isTouch && active) {
            // 等待 BoxWithConstraints 等完成子组合与放置，只交接一次，避免抢回用户刚移走的焦点。
            snapshotFlow { window.isWindowFocused }.first { it }
            withFrameNanos { }
            requester.requestFocus()
        }
    }
    return requester
}

/** 胶囊按钮：统一高度阶梯、单行防折行、语义强调与禁用态。 */
@Composable
fun CapsuleButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    size: ButtonSize = ButtonSize.Regular,
    tone: ButtonTone = ButtonTone.Default,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val height =
        when (size) {
            ButtonSize.Compact -> UiTokens.buttonCompactHeight(isTouch)
            ButtonSize.Regular -> UiTokens.buttonRegularHeight(isTouch)
        }
    val horizontalPad =
        when (size) {
            ButtonSize.Compact -> UiTokens.buttonCompactHorizontalPadding(isTouch)
            ButtonSize.Regular -> UiTokens.buttonRegularHorizontalPadding(isTouch)
        }
    val minWidth =
        when (size) {
            ButtonSize.Compact -> UiTokens.ButtonCompactMinWidth
            ButtonSize.Regular -> UiTokens.ButtonRegularMinWidth
        }

    val targetTextColor =
        when (tone) {
            ButtonTone.Danger -> Palette.Danger
            ButtonTone.Accent, ButtonTone.Default -> Palette.Ink
        }
    val targetOutlineColor =
        when (tone) {
            ButtonTone.Accent -> Palette.Cyan.copy(alpha = 0.55f)
            ButtonTone.Danger -> Palette.Danger.copy(alpha = 0.65f)
            ButtonTone.Default -> Color.Transparent
        }
    val textColor by animateColorAsState(
        targetValue = targetTextColor,
        animationSpec = MotionTokens.tweenSpec(140, MotionTokens.Decelerate, motionEnabled),
        label = "capsuleTextColor",
    )
    val outlineColor by animateColorAsState(
        targetValue = targetOutlineColor,
        animationSpec = MotionTokens.tweenSpec(140, MotionTokens.Decelerate, motionEnabled),
        label = "capsuleOutlineColor",
    )

    GlassSurface(
        onClick = onClick,
        modifier = modifier.height(height).defaultMinSize(minWidth = minWidth),
        style = GlassStyles.Capsule,
        selected = selected || tone == ButtonTone.Accent,
        enabled = enabled,
    ) {
        if (outlineColor.alpha > 0f) {
            Box(
                Modifier
                    .matchParentSize()
                    .border(1.dp, outlineColor, GlassStyles.Capsule.shape),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = textColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = horizontalPad),
        )
    }
}

/** 触屏模式标题栏返回按钮；TV（!LocalIsTouch）下不渲染，样式完全复用 [CapsuleButton]。 */
@Composable
fun TouchBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "← 返回",
) {
    if (!LocalIsTouch.current) return
    CapsuleButton(
        label = label,
        onClick = onClick,
        modifier = modifier,
        size = ButtonSize.Regular,
    )
}

/** 全站 6 个主工作页统一顶栏：固定双端最小高度，确保切页与进出子层级标题零跳动。 */
@Composable
fun GlassPageHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backLabel: String = "← 返回",
    actions: @Composable RowScope.() -> Unit = {},
) {
    val isTouch = LocalIsTouch.current
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = UiTokens.pageHeaderMinHeight(isTouch)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
    ) {
        if (onBack != null) {
            TouchBackButton(onBack, label = backLabel)
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        actions()
    }
}

/** 统一分组玻璃卡片：供设置页、麦克风页与更新区域复用。 */
@Composable
fun GlassSectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight)) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        GlassPanel(Modifier.fillMaxWidth(), style = GlassStyles.Panel) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(UiTokens.CardPadding),
                verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                content = content,
            )
        }
    }
}

/** 卡片内单行设置项：固定最小高度与垂直居中，左侧标签自动撑满、右侧放置对齐按钮组。 */
@Composable
fun GlassSettingRow(
    label: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val isTouch = LocalIsTouch.current
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = UiTokens.pageHeaderMinHeight(isTouch)),
        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.InkDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        content()
    }
}

/** 徽标：格式、来源、歌词、版本标记等只读小标签，统一 20dp 最小高与居中基线。 */
@Composable
fun Badge(
    text: String,
    accent: Boolean = false,
) {
    Box(
        modifier =
            Modifier
                .heightIn(min = UiTokens.BadgeMinHeight)
                .clip(RoundedCornerShape(percent = 50))
                .background(Palette.Ink.copy(alpha = 0.08f))
                .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = if (accent) Palette.Cyan else Palette.InkDim,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 底部玻璃提示条，约 2.4 秒后自动消失；带缓存防退场空内容，不可聚焦且不拦截事件。 */
@Composable
fun ToastHost(
    message: ToastMessage?,
    modifier: Modifier = Modifier,
) {
    val motionEnabled = LocalMotionEnabled.current
    var visible by remember { mutableStateOf<ToastMessage?>(null) }
    var lastMessage by remember { mutableStateOf<ToastMessage?>(null) }
    LaunchedEffect(message?.id) {
        if (message == null) return@LaunchedEffect
        val remaining = 2_400L - (System.nanoTime() - message.id) / 1_000_000L
        if (remaining <= 0) return@LaunchedEffect
        lastMessage = message
        visible = message
        delay(remaining)
        visible = null
    }

    val enter =
        if (motionEnabled) {
            fadeIn(MotionTokens.tweenSpec(160, MotionTokens.Decelerate, enabled = true)) +
                slideInVertically(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, enabled = true)) { it / 2 } +
                scaleIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, enabled = true), initialScale = 0.96f)
        } else {
            EnterTransition.None
        }
    val exit =
        if (motionEnabled) {
            fadeOut(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, enabled = true)) +
                slideOutVertically(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, enabled = true)) { it / 3 }
        } else {
            ExitTransition.None
        }

    AnimatedVisibility(
        visible = visible != null,
        modifier = modifier,
        enter = enter,
        exit = exit,
    ) {
        val shown = visible ?: lastMessage ?: return@AnimatedVisibility
        GlassPanel(style = GlassStyles.Capsule) {
            Text(
                text = shown.text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (LocalIsTouch.current) 2 else 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * 玻璃输入框（TV 交互）：平时是可聚焦的玻璃按钮，方向键可正常穿过；按 OK 进入编辑并弹出系统输入法，
 * 按输入法「下一项/完成」或焦点离开即退出编辑，焦点回到本按钮。避免输入法随焦点自动弹出困住遥控器。
 */
@Composable
fun GlassTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val isTouch = LocalIsTouch.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val fieldHeight = UiTokens.textFieldHeight(isTouch)
    var editing by remember { mutableStateOf(false) }
    // 0 = 尚未编辑过；每次退出编辑递增，用于把焦点还给按钮
    var exitCount by remember { mutableIntStateOf(0) }
    val surfaceFocus = remember { FocusRequester() }
    val fieldFocus = remember { FocusRequester() }
    val stopEditing = {
        if (editing) {
            editing = false
            exitCount++
        }
    }
    LaunchedEffect(editing, exitCount) {
        if (editing) {
            runCatching { fieldFocus.requestFocus() }
            if (isTouch) keyboardController?.show()
        } else if (exitCount > 0) {
            if (isTouch) keyboardController?.hide() else runCatching { surfaceFocus.requestFocus() }
        }
    }

    @Composable
    fun Label() =
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 48.dp).padding(end = 8.dp),
        )
    val rowModifier = Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = 12.dp)

    if (!editing) {
        GlassSurface(
            onClick = { editing = true },
            modifier = modifier.height(fieldHeight).focusRequester(surfaceFocus),
            style = GlassStyles.Card,
        ) {
            Row(rowModifier, verticalAlignment = Alignment.CenterVertically) {
                Label()
                val shown = if (password) "•".repeat(value.length) else value
                Text(
                    text = shown.ifEmpty { placeholder },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (value.isEmpty()) Palette.InkDim.copy(alpha = 0.6f) else Palette.Ink,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        return
    }
    var hadFocus by remember { mutableStateOf(false) }
    Row(
        modifier
            .height(fieldHeight)
            .glass(GlassStyles.Card, focused = true)
            .clip(GlassStyles.Card.shape)
            .background(Brush.horizontalGradient(listOf(Palette.Magenta.copy(alpha = 0.22f), Palette.Cyan.copy(alpha = 0.08f))))
            .then(rowModifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label()
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = Palette.Ink),
            cursorBrush = SolidColor(Palette.Magenta),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = if (password) KeyboardType.Password else keyboardType,
                    imeAction = ImeAction.Done,
                    autoCorrectEnabled = false,
                ),
            keyboardActions = KeyboardActions(onDone = { stopEditing() }, onNext = { stopEditing() }),
            modifier =
                Modifier
                    .weight(1f)
                    .focusRequester(fieldFocus)
                    .onFocusChanged {
                        if (it.isFocused) {
                            hadFocus = true
                        } else if (hadFocus) {
                            stopEditing()
                        }
                    },
        )
    }
}

/** 列表区域的空状态提示。 */
@Composable
fun EmptyHint(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
) {
    GlassPanel(modifier) {
        Box(Modifier.fillMaxWidth().fillMaxHeight().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(detail, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
            }
        }
    }
}

fun formatDuration(ms: Long?): String {
    if (ms == null || ms < 0) return "--:--"
    val s = ms / 1000
    return "%02d:%02d".format(s / 60, s % 60)
}
