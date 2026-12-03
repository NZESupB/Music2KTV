package com.music2ktv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
import com.music2ktv.ui.theme.Palette
import kotlinx.coroutines.delay

/** 返回一个 FocusRequester，并在非触屏模式下于 [key] 变化时（含首次组合）请求焦点；目标元素须始终在组合中。 */
@Composable
fun rememberFocusOn(key: Any): FocusRequester {
    val requester = remember { FocusRequester() }
    val isTouch = LocalIsTouch.current
    LaunchedEffect(key, isTouch) { if (!isTouch) requester.requestFocus() }
    return requester
}

/** 胶囊按钮：控制条、表单操作、页面内操作。 */
@Composable
fun CapsuleButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
) {
    val isTouch = LocalIsTouch.current
    GlassSurface(
        onClick = onClick,
        modifier = modifier.height(if (isTouch) 44.dp else 32.dp),
        style = GlassStyles.Capsule,
        selected = selected,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = if (isTouch) 18.dp else 14.dp),
        )
    }
}

/** 触屏模式标题栏返回按钮；TV（!LocalIsTouch）下不渲染。 */
@Composable
fun TouchBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "← 返回",
) {
    if (!LocalIsTouch.current) return
    GlassSurface(onClick = onClick, modifier = modifier.height(44.dp), style = GlassStyles.Capsule) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 16.dp),
        )
    }
}

/** 徽标：格式、来源、歌词标记等只读小标签。 */
@Composable
fun Badge(
    text: String,
    accent: Boolean = false,
) {
    Text(
        text,
        fontSize = 10.sp,
        color = if (accent) Palette.Cyan else Palette.InkDim,
        modifier =
            Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(Palette.Ink.copy(alpha = 0.08f))
                .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** 底部玻璃提示条，约 2.4 秒后自动消失；新消息（id 不同）会重置计时。 */
@Composable
fun ToastHost(
    message: ToastMessage?,
    modifier: Modifier = Modifier,
) {
    var visible by remember { mutableStateOf<ToastMessage?>(null) }
    LaunchedEffect(message?.id) {
        if (message == null) return@LaunchedEffect
        visible = message
        delay(2_400)
        visible = null
    }
    val current = visible ?: return
    GlassPanel(modifier, style = GlassStyles.Capsule) {
        Text(current.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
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
    val fieldHeight = if (isTouch) 44.dp else 40.dp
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
            fieldFocus.requestFocus()
            if (isTouch) keyboardController?.show()
        } else if (exitCount > 0) {
            if (isTouch) keyboardController?.hide() else surfaceFocus.requestFocus()
        }
    }

    @Composable
    fun Label() = Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(56.dp))
    val rowModifier = Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = 12.dp)

    if (!editing) {
        GlassSurface(onClick = { editing = true }, modifier = modifier.height(fieldHeight).focusRequester(surfaceFocus)) {
            Row(rowModifier, verticalAlignment = Alignment.CenterVertically) {
                Label()
                val shown = if (password) "•".repeat(value.length) else value
                Text(
                    shown.ifEmpty { placeholder },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (value.isEmpty()) Palette.InkDim.copy(alpha = 0.6f) else Palette.Ink,
                    maxLines = 1,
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
                    .fillMaxWidth()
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
            androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(detail, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

fun formatDuration(ms: Long?): String {
    if (ms == null || ms <= 0) return "--:--"
    val s = ms / 1000
    return "%02d:%02d".format(s / 60, s % 60)
}
