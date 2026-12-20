package com.music2ktv.ui.update

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.update.UpdateFailureStage
import com.music2ktv.data.update.UpdateState
import com.music2ktv.engine.io.ByteFormat
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassDialog
import com.music2ktv.ui.components.ProgressTrack
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.rememberLastNonNull
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.tabularNumbers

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
    val isShown = visible && state.isDialogState
    val displayState = rememberLastNonNull(state.takeIf { it.isDialogState }) ?: return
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
    val release = state.releaseOrNull ?: return
    val asset = state.assetOrNull

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Badge("v$currentVersionName → ${release.tagName}", accent = true)
        asset?.abi?.let { Badge(it) }
        if (asset != null && asset.sizeBytes > 0L) {
            Badge(ByteFormat.formatBytes(asset.sizeBytes))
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
            val rawFraction = state.downloadFraction
            val animatedFraction by animateFloatAsState(
                targetValue = rawFraction,
                animationSpec = MotionTokens.tweenSpec(120, LinearEasing, motionEnabled),
                label = "updateDownloadFraction",
            )
            val pct = state.downloadPercent
            val speedText = ByteFormat.formatSpeedOrIdle(state.bytesPerSec).ifEmpty { "连接中…" }
            val progressText =
                if (state.totalBytes > 0L) {
                    "${ByteFormat.formatBytes(state.downloadedBytes)} / ${ByteFormat.formatBytes(state.totalBytes)} ($pct%)"
                } else {
                    ByteFormat.formatBytes(state.downloadedBytes)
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
