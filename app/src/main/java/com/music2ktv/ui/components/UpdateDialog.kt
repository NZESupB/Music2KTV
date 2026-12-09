package com.music2ktv.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.update.UpdateFailureStage
import com.music2ktv.data.update.UpdateState
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.tabularNumbers
import kotlinx.coroutines.launch

private const val MAX_NOTES_LENGTH = 2_000

/** 判断当前 [UpdateState] 是否对应需要展示弹窗的状态。 */
fun UpdateState.isDialogState(): Boolean =
    this is UpdateState.Available ||
        this is UpdateState.Downloading ||
        this is UpdateState.Verifying ||
        this is UpdateState.NeedsInstallPermission ||
        this is UpdateState.ReadyToInstall ||
        this is UpdateState.Failed

/**
 * 应用更新玻璃弹窗（复用 [GlassDialog] 与共享圆头 [ProgressTrack]，TV D-pad 与手机横屏触屏双端适配）。
 * 覆盖发现新版本、镜像下载进度、完整性校验、Android 8+ 未知来源权限引导、就绪安装与失败重试全状态。
 */
@Composable
fun UpdateDialog(
    visible: Boolean,
    state: UpdateState,
    currentVersionName: String,
    onStartDownload: (forceDirect: Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onIgnoreRelease: () -> Unit,
    onRequestPermission: () -> Unit,
    onInstallReady: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isShown = visible && state.isDialogState()
    // 退场动画期间缓存最后一次可展示状态，防止文字在淡出瞬间骤空
    var cachedState by remember { mutableStateOf<UpdateState?>(null) }
    if (state.isDialogState()) {
        cachedState = state
    }
    val displayState = (if (state.isDialogState()) state else cachedState) ?: return
    val isTouch = LocalIsTouch.current
    val primaryFocus = remember { FocusRequester() }
    val notesFocus = remember { FocusRequester() }

    val phaseKey =
        when (displayState) {
            is UpdateState.Available -> "available:${displayState.release.tagName}"
            is UpdateState.Downloading -> "downloading:${displayState.release.tagName}"
            is UpdateState.Verifying -> "verifying:${displayState.release.tagName}"
            is UpdateState.NeedsInstallPermission -> "permission:${displayState.release.tagName}"
            is UpdateState.ReadyToInstall -> "ready:${displayState.release.tagName}"
            is UpdateState.Failed -> "failed:${displayState.stage}:${displayState.retryable}"
            else -> return
        }

    GlassDialog(
        visible = isShown,
        onDismissRequest = onDismiss,
        title = dialogTitle(displayState),
        headerExtra = {
            UpdateDialogBadges(displayState, currentVersionName)
        },
        actions = {
            val active = LocalPageActive.current
            LaunchedEffect(phaseKey, active, isTouch) {
                if (active && !isTouch) runCatching { primaryFocus.requestFocus() }
            }
            UpdateDialogActions(
                state = displayState,
                primaryFocus = primaryFocus,
                notesFocus = notesFocus,
                onStartDownload = onStartDownload,
                onCancelDownload = onCancelDownload,
                onIgnoreRelease = onIgnoreRelease,
                onRequestPermission = onRequestPermission,
                onInstallReady = onInstallReady,
                onDismiss = onDismiss,
            )
        },
    ) {
        UpdateDialogBody(displayState, notesFocus, primaryFocus)
    }
}

private fun dialogTitle(state: UpdateState): String =
    when (state) {
        is UpdateState.Available -> "发现新版本 ${state.release.tagName}"
        is UpdateState.Downloading -> "正在下载 ${state.release.tagName}"
        is UpdateState.Verifying -> "正在校验 ${state.release.tagName}"
        is UpdateState.NeedsInstallPermission -> "需要允许安装未知应用"
        is UpdateState.ReadyToInstall -> "安装包已就绪 ${state.release.tagName}"
        is UpdateState.Failed ->
            when (state.stage) {
                UpdateFailureStage.CHECK -> "检查更新失败"
                UpdateFailureStage.DOWNLOAD -> "安装包下载失败"
                UpdateFailureStage.VERIFY -> "安装包校验未通过"
                UpdateFailureStage.INSTALL -> "无法调起安装器"
            }
        else -> ""
    }

@Composable
private fun UpdateDialogBadges(
    state: UpdateState,
    currentVersionName: String,
) {
    val release =
        when (state) {
            is UpdateState.Available -> state.release
            is UpdateState.Downloading -> state.release
            is UpdateState.Verifying -> state.release
            is UpdateState.NeedsInstallPermission -> state.release
            is UpdateState.ReadyToInstall -> state.release
            is UpdateState.Failed -> state.release
            else -> null
        } ?: return
    val asset =
        when (state) {
            is UpdateState.Available -> state.asset
            is UpdateState.Downloading -> state.asset
            is UpdateState.Verifying -> state.asset
            is UpdateState.NeedsInstallPermission -> state.asset
            is UpdateState.ReadyToInstall -> state.asset
            is UpdateState.Failed -> state.asset
            else -> null
        }

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Badge("v$currentVersionName → ${release.tagName}", accent = true)
        asset?.abi?.let { Badge(it) }
        if (asset != null && asset.sizeBytes > 0L) {
            Badge(DiskCachePolicy.formatBytes(asset.sizeBytes))
        }
    }
}

@Composable
private fun UpdateDialogBody(
    state: UpdateState,
    notesFocus: FocusRequester,
    primaryFocus: FocusRequester,
) {
    val motionEnabled = LocalMotionEnabled.current
    when (state) {
        is UpdateState.Available -> {
            UpdateReleaseNotes(state.release.body, notesFocus, primaryFocus)
        }

        is UpdateState.Downloading -> {
            val rawFraction =
                if (state.totalBytes > 0L) {
                    (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
            val animatedFraction by animateFloatAsState(
                targetValue = rawFraction,
                animationSpec = MotionTokens.tweenSpec(120, LinearEasing, motionEnabled),
                label = "updateDownloadFraction",
            )
            val pct = (rawFraction * 100f).toInt()
            val speedText = BufferingSpeedTracker.formatSpeedOrIdle(state.bytesPerSec).ifEmpty { "连接中…" }
            val progressText =
                if (state.totalBytes > 0L) {
                    "${DiskCachePolicy.formatBytes(state.downloadedBytes)} / ${DiskCachePolicy.formatBytes(state.totalBytes)} ($pct%)"
                } else {
                    DiskCachePolicy.formatBytes(state.downloadedBytes)
                }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ProgressTrack(
                    fraction = animatedFraction,
                    modifier = Modifier.fillMaxWidth(),
                    trackColor = Palette.Ink.copy(alpha = 0.16f),
                    progressColor = Palette.Magenta,
                    trackHeight = 4.dp,
                    indeterminate = state.totalBytes <= 0L,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(progressText, style = MaterialTheme.typography.labelMedium.tabularNumbers(), color = Palette.Ink, maxLines = 1)
                    Text(speedText, style = MaterialTheme.typography.labelMedium.tabularNumbers(), color = Palette.Cyan, maxLines = 1)
                }
                Text(
                    text = "当前通道：${state.activeMirrorLabel}",
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.InkDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        is UpdateState.Verifying -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ProgressTrack(
                    fraction = 1f,
                    modifier = Modifier.fillMaxWidth(),
                    trackColor = Palette.Ink.copy(alpha = 0.16f),
                    progressColor = Palette.Cyan,
                    trackHeight = 4.dp,
                    indeterminate = true,
                )
                Text(
                    text = "正在校验安装包大小、SHA-256 摘要与应用签名指纹…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Cyan,
                )
            }
        }

        is UpdateState.NeedsInstallPermission -> {
            Text(
                text = "安装包已校验通过。请在系统设置中开启「允许安装未知应用」权限，以继续本次安装。",
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.InkDim,
            )
        }

        is UpdateState.ReadyToInstall -> {
            val verifyNote = if (state.verifiedByDigest) "已完成 SHA-256 与应用签名校验" else "已完成安装包与应用签名校验"
            Text(
                text = "$verifyNote（versionCode ${state.archiveVersionCode}）。选择「立即安装」后打开系统安装器，完成覆盖升级。",
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.InkDim,
            )
        }

        is UpdateState.Failed -> {
            Text(
                text = state.message,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Danger,
            )
        }

        else -> Unit
    }
}

@Composable
private fun UpdateReleaseNotes(
    body: String,
    notesFocus: FocusRequester,
    primaryFocus: FocusRequester,
) {
    val isTouch = LocalIsTouch.current
    val active = LocalPageActive.current
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GlassPanel(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .focusRequester(notesFocus)
                    .focusProperties {
                        up = FocusRequester.Cancel
                        down = primaryFocus
                        left = primaryFocus
                        right = primaryFocus
                    }.onFocusChanged { focused = it.hasFocus }
                    .onPreviewKeyEvent { event ->
                        if (isTouch || !active || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val step = (scroll.viewportSize * 0.8f).coerceAtLeast(1f)
                        when (event.key) {
                            Key.DirectionUp -> {
                                if (scroll.canScrollBackward) scope.launch { scroll.scrollBy(-step) }
                                // 顶部继续按上保持焦点，避免跳出弹窗。
                                true
                            }
                            Key.DirectionDown -> {
                                if (scroll.canScrollForward) {
                                    scope.launch { scroll.scrollBy(step) }
                                    true
                                } else {
                                    // 底部下键沿 focusProperties 回到主操作；短说明同样可退出。
                                    false
                                }
                            }
                            else -> false
                        }
                    }.focusable(enabled = !isTouch && active)
                    .then(if (focused && !isTouch) Modifier.border(2.dp, Palette.Ink, GlassStyles.Card.shape) else Modifier),
            style = GlassStyles.Card,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp, max = 160.dp)
                    .verticalScroll(scroll)
                    .padding(8.dp),
            ) {
                Text(
                    text = formatReleaseNotes(body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkDim,
                )
            }
        }
        if (!isTouch) {
            Text(
                text = if (focused) "↑↓ 滚动说明 · 底部按 ↓ 或按 ←/→ 返回按钮" else "按 ↑ 阅读更新说明",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
        }
    }
}

@Composable
private fun RowScope.UpdateDialogActions(
    state: UpdateState,
    primaryFocus: FocusRequester,
    notesFocus: FocusRequester,
    onStartDownload: (forceDirect: Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onIgnoreRelease: () -> Unit,
    onRequestPermission: () -> Unit,
    onInstallReady: () -> Unit,
    onDismiss: () -> Unit,
) {
    val trapFocus =
        Modifier.focusProperties {
            up = if (state is UpdateState.Available) notesFocus else FocusRequester.Cancel
            down = FocusRequester.Cancel
        }

    when (state) {
        is UpdateState.Available -> {
            CapsuleButton(
                label = "下载更新",
                onClick = { onStartDownload(false) },
                modifier = trapFocus.focusRequester(primaryFocus),
                tone = ButtonTone.Accent,
            )
            CapsuleButton(
                label = "稍后提醒",
                onClick = onDismiss,
                modifier = trapFocus,
            )
            CapsuleButton(
                label = "忽略此版本",
                onClick = onIgnoreRelease,
                modifier = trapFocus,
            )
        }

        is UpdateState.Downloading -> {
            CapsuleButton(
                label = "后台下载",
                onClick = onDismiss,
                modifier = trapFocus.focusRequester(primaryFocus),
                tone = ButtonTone.Accent,
            )
            CapsuleButton(
                label = "取消下载",
                onClick = onCancelDownload,
                modifier = trapFocus,
                tone = ButtonTone.Danger,
            )
        }

        is UpdateState.Verifying -> {
            CapsuleButton(
                label = "后台等待",
                onClick = onDismiss,
                modifier = trapFocus.focusRequester(primaryFocus),
            )
        }

        is UpdateState.NeedsInstallPermission -> {
            CapsuleButton(
                label = "开启安装权限",
                onClick = onRequestPermission,
                modifier = trapFocus.focusRequester(primaryFocus),
                tone = ButtonTone.Accent,
            )
            CapsuleButton(
                label = "取消",
                onClick = onDismiss,
                modifier = trapFocus,
            )
        }

        is UpdateState.ReadyToInstall -> {
            CapsuleButton(
                label = "立即安装",
                onClick = onInstallReady,
                modifier = trapFocus.focusRequester(primaryFocus),
                tone = ButtonTone.Accent,
            )
            CapsuleButton(
                label = "稍后",
                onClick = onDismiss,
                modifier = trapFocus,
            )
        }

        is UpdateState.Failed -> {
            if (state.retryable && state.release != null && state.asset != null) {
                CapsuleButton(
                    label = "重试",
                    onClick = { onStartDownload(false) },
                    modifier = trapFocus.focusRequester(primaryFocus),
                    tone = ButtonTone.Accent,
                )
                CapsuleButton(
                    label = "仅直连重试",
                    onClick = { onStartDownload(true) },
                    modifier = trapFocus,
                )
                CapsuleButton(
                    label = "关闭",
                    onClick = onDismiss,
                    modifier = trapFocus,
                )
            } else {
                CapsuleButton(
                    label = "关闭",
                    onClick = onDismiss,
                    modifier = trapFocus.focusRequester(primaryFocus),
                    tone = ButtonTone.Accent,
                )
            }
        }

        else -> Unit
    }
}

private fun formatReleaseNotes(raw: String): String {
    val cleaned =
        raw
            .replace(Regex("""\[([^]]+)]\([^)]+\)"""), "$1")
            .replace(Regex("""#{1,6}\s*"""), "")
            .trim()
    if (cleaned.isEmpty()) return "本次发布包含体验与稳定性优化，建议升级体验。"
    return if (cleaned.length > MAX_NOTES_LENGTH) {
        cleaned.take(MAX_NOTES_LENGTH).trimEnd() + "…"
    } else {
        cleaned
    }
}
