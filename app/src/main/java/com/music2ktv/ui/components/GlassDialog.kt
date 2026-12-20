package com.music2ktv.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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

internal val LocalModalInteractive = staticCompositionLocalOf { true }
private val LocalModalHost = staticCompositionLocalOf<ModalHost?> { null }

private class ModalHost {
    val entries = mutableStateListOf<ModalEntry>()
}

private class ModalEntry(
    val content: @Composable () -> Unit,
) {
    val transition = MutableTransitionState(false)
    var retired by mutableStateOf(false)
}

@Composable
fun GlassModalHost(content: @Composable () -> Unit) {
    val host = remember { ModalHost() }
    val top = host.entries.lastOrNull { it.transition.currentState || it.transition.targetState }
    CompositionLocalProvider(LocalModalHost provides host) {
        Box(Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalModalInteractive provides (top == null)) {
                Box(Modifier.fillMaxSize().blockFocusWhen(top != null)) { content() }
            }
            host.entries.toList().forEach { entry ->
                key(entry) {
                    CompositionLocalProvider(LocalModalInteractive provides (entry === top && entry.transition.targetState)) {
                        entry.content()
                    }
                    LaunchedEffect(entry.retired, entry.transition.isIdle, entry.transition.currentState) {
                        if (entry.retired && entry.transition.isIdle && !entry.transition.currentState) host.entries.remove(entry)
                    }
                }
            }
        }
    }
}

/** 页内模态叠层；复用页面背景快照并统一动效、焦点和安全区门控。 */
@Composable
fun GlassModalOverlay(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    handleBack: Boolean = true,
    maxWidth: androidx.compose.ui.unit.Dp = 500.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val host = checkNotNull(LocalModalHost.current) { "玻璃弹窗必须位于 GlassModalHost 中" }
    val pageActive = LocalPageActive.current
    val currentContent by rememberUpdatedState(content)
    val currentDismiss by rememberUpdatedState(onDismissRequest)
    val currentModifier by rememberUpdatedState(modifier)
    val currentWidth by rememberUpdatedState(maxWidth)
    val currentHandleBack by rememberUpdatedState(handleBack)
    val currentPageActive by rememberUpdatedState(pageActive)
    val entry =
        remember(host) {
            lateinit var modal: ModalEntry
            modal =
                ModalEntry {
                    GlassModalLayer(
                        transition = modal.transition,
                        onDismissRequest = currentDismiss,
                        modifier = currentModifier,
                        maxWidth = currentWidth,
                        handleBack = currentHandleBack,
                        pageActive = currentPageActive,
                        content = currentContent,
                    )
                }
            modal
        }
    DisposableEffect(host, entry) {
        host.entries.add(entry)
        onDispose {
            entry.retired = true
            entry.transition.targetState = false
        }
    }
    SideEffect { entry.transition.targetState = visible && pageActive }
}

@Composable
private fun GlassModalLayer(
    transition: MutableTransitionState<Boolean>,
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    maxWidth: Dp,
    handleBack: Boolean,
    pageActive: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val interactive = LocalModalInteractive.current && pageActive

    if (handleBack) {
        BackHandler(enabled = interactive) { onDismissRequest() }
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
        visibleState = transition,
        modifier = modifier.fillMaxSize(),
        enter = scrimEnter,
        exit = scrimExit,
    ) {
        val dialogActive = interactive && transition.targetState
        val containerModifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.44f))
                .pointerInput(Unit) { detectTapGestures { } }
                .blockFocusWhen(!dialogActive)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = if (isTouch) 16.dp else 48.dp, vertical = if (isTouch) 12.dp else 24.dp)

        CompositionLocalProvider(LocalPageActive provides (pageActive && transition.targetState)) {
            Box(containerModifier, contentAlignment = Alignment.Center) {
                GlassPanel(
                    modifier =
                        Modifier
                            .animateEnterExit(enter = cardEnter, exit = cardExit)
                            .widthIn(max = maxWidth)
                            .fillMaxWidth(0.88f),
                    style = GlassStyles.Sheet,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(UiTokens.dialogPadding(isTouch)),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

/** 全站标准模态玻璃弹窗：标题、正文与操作区的统一布局。 */
@Composable
fun GlassDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    handleBack: Boolean = true,
    maxWidth: androidx.compose.ui.unit.Dp = 500.dp,
    headerExtra: (@Composable ColumnScope.() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    GlassModalOverlay(
        visible = visible,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        handleBack = handleBack,
        maxWidth = maxWidth,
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

@Composable
fun ConfirmDialog(
    visible: Boolean,
    title: String,
    message: String,
    action: String,
    onDismissRequest: () -> Unit,
    destructive: Boolean = true,
    onConfirm: () -> Unit,
) {
    GlassDialog(
        visible = visible,
        onDismissRequest = onDismissRequest,
        title = title,
        actions = {
            val first = rememberFocusOn(visible)
            CapsuleButton("取消", onDismissRequest, Modifier.weight(1f).focusRequester(first))
            CapsuleButton(action, onConfirm, Modifier.weight(1f), tone = if (destructive) ButtonTone.Danger else ButtonTone.Accent)
        },
    ) {
        Text(message, style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}
