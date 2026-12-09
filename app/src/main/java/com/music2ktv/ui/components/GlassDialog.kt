package com.music2ktv.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.theme.UiTokens

/**
 * 全站标准模态玻璃弹窗：供 KTV 返回主页浮层与自动更新弹窗共用。
 * 统一轻压暗遮罩、Sheet 玻璃卡片、宽度约束、操作行垂直居中、退场禁用焦点与双层动效门控。
 */
@Composable
fun GlassDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    handleBack: Boolean = true,
    headerExtra: (@Composable ColumnScope.() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current

    if (handleBack) {
        BackHandler(enabled = visible) { onDismissRequest() }
    }

    val scrimEnter =
        if (motionEnabled) {
            fadeIn(MotionTokens.tweenSpec(160, MotionTokens.Decelerate, enabled = true))
        } else {
            EnterTransition.None
        }
    val scrimExit =
        if (motionEnabled) {
            fadeOut(MotionTokens.tweenSpec(130, MotionTokens.Accelerate, enabled = true))
        } else {
            ExitTransition.None
        }
    val cardEnter =
        if (motionEnabled) {
            fadeIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, enabled = true)) +
                scaleIn(
                    animationSpec = MotionTokens.tweenSpec(MotionTokens.MEDIUM_MS, MotionTokens.Decelerate, enabled = true),
                    initialScale = 0.94f,
                )
        } else {
            EnterTransition.None
        }
    val cardExit =
        if (motionEnabled) {
            fadeOut(MotionTokens.tweenSpec(130, MotionTokens.Accelerate, enabled = true)) +
                scaleOut(
                    animationSpec = MotionTokens.tweenSpec(130, MotionTokens.Accelerate, enabled = true),
                    targetScale = 0.96f,
                )
        } else {
            ExitTransition.None
        }

    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxSize(),
        enter = scrimEnter,
        exit = scrimExit,
    ) {
        val parentActive = LocalPageActive.current
        val dialogActive = parentActive && visible
        val containerModifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.44f))
                // 吞掉底层点击，防止误触穿透到背后页面；禁用 Modifier.clickable 遵守触屏约定
                .pointerInput(Unit) { detectTapGestures { } }
                .blockFocusWhen(!dialogActive)
                .let { if (isTouch) it.windowInsetsPadding(WindowInsets.safeDrawing) else it }
                .padding(horizontal = if (isTouch) 16.dp else 48.dp, vertical = if (isTouch) 12.dp else 24.dp)

        CompositionLocalProvider(LocalPageActive provides dialogActive) {
            Box(containerModifier, contentAlignment = Alignment.Center) {
                GlassPanel(
                    modifier =
                        Modifier
                            .animateEnterExit(enter = cardEnter, exit = cardExit)
                            .widthIn(min = 340.dp, max = 500.dp)
                            .fillMaxWidth(0.88f),
                    style = GlassStyles.Sheet,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(UiTokens.dialogPadding(isTouch)),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            headerExtra?.invoke(this)
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            content = body,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                            verticalAlignment = Alignment.CenterVertically,
                            content = actions,
                        )
                    }
                }
            }
        }
    }
}
