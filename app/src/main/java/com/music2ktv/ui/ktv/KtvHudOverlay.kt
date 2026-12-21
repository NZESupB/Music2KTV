package com.music2ktv.ui.ktv

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.engine.io.ByteFormat
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.engine.ktv.PlainLyricPagingState
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.ProgressTrack
import com.music2ktv.ui.formatDuration
import com.music2ktv.ui.motion.MotionAnimatedVisibility
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.rememberLastNonNull
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.tabularNumbers

@Composable
internal fun KtvHudOverlay(
    state: KtvUiState,
    actions: KtvActions,
    artwork: ArtworkState,
    paging: PlainLyricPagingState,
    displayNotice: String?,
    position: () -> Long,
    qrUrl: String?,
    overlay: PlaybackOverlay,
    active: Boolean,
    bottomHudReserveDp: Float,
    onQrSize: (Float, Float) -> Unit,
    onBottomSize: (Float) -> Unit,
    onOverlay: (PlaybackOverlay) -> Unit,
    onSkip: () -> Unit,
    onPhone: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val density = LocalDensity.current
    val playback = state.playback
    val lyric = state.lyric
    val download = playback.downloadProgress
    val hudInsets = if (isTouch) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier
    val horizontalEdgePad = if (isTouch) 20.dp else 48.dp
    val verticalEdgePad = if (isTouch) 12.dp else 27.dp
    val lastQrUrl = rememberLastNonNull(qrUrl)
    Box(Modifier.fillMaxSize().then(hudInsets)) {
        MotionAnimatedVisibility(
            visible = qrUrl != null,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = verticalEdgePad, end = horizontalEdgePad),
            enter = fadeIn(MotionTokens.tweenSpec(MotionTokens.FAST_MS, MotionTokens.Decelerate, true)),
            exit = fadeOut(MotionTokens.tweenSpec(120, MotionTokens.Accelerate, true)),
        ) {
            val shownUrl = qrUrl ?: lastQrUrl
            if (shownUrl != null) {
                Column(
                    Modifier.onSizeChanged { onQrSize(with(density) { it.width.toDp().value }, with(density) { it.height.toDp().value }) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    PairingQr(shownUrl, Modifier.size(if (isTouch) 56.dp else 68.dp))
                    Text("扫码点歌", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { onBottomSize(with(density) { it.height.toDp().value }) }
                .padding(start = horizontalEdgePad, end = horizontalEdgePad, bottom = verticalEdgePad),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val banner =
                resolveKtvStatusBanner(
                    playback.error,
                    playback.buffering,
                    download,
                    playback.downloadError,
                    lyric.loading,
                    lyric.message,
                    displayNotice,
                    artwork.error,
                    state.lan.error,
                )
            val downloadLabel =
                when (download) {
                    DownloadProgress.Cached -> "已缓存"
                    is DownloadProgress.Transferring -> "下载 " + ByteFormat.formatSpeedOrIdle(download.bytesPerSec)
                    DownloadProgress.Idle -> ""
                }
            if (banner != null) {
                Text(
                    banner.text,
                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                    color =
                        when (banner.tone) {
                            KtvStatusTone.DANGER -> Palette.Danger
                            KtvStatusTone.WARNING -> Palette.Amber
                            KtvStatusTone.MUTED -> Palette.InkDim
                        },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (downloadLabel.isNotEmpty() && !playback.buffering && playback.error == null) {
                Text(downloadLabel, style = MaterialTheme.typography.labelMedium.tabularNumbers(), color = Palette.InkDim, maxLines = 1)
            }
            KtvProgress(state, actions, paging, position, enabled = active)
        }
        KtvControlsBar(
            overlay == PlaybackOverlay.CONTROLS,
            active,
            state,
            actions,
            onOverlay,
            onSkip,
            Modifier.align(Alignment.BottomCenter).padding(bottom = maxOf(94f, bottomHudReserveDp + 8f).dp),
        )
        KtvQuickSettingsPanel(
            overlay == PlaybackOverlay.QUICK,
            active,
            state,
            actions,
            onClose = { onOverlay(PlaybackOverlay.NONE) },
            onPhone = onPhone,
            modifier =
                Modifier
                    .align(
                        Alignment.CenterEnd,
                    ).padding(top = verticalEdgePad, bottom = verticalEdgePad, end = horizontalEdgePad),
        )
    }
}

@Composable
private fun KtvProgress(
    state: KtvUiState,
    actions: KtvActions,
    paging: PlainLyricPagingState,
    position: () -> Long,
    enabled: Boolean,
) {
    val playback = state.playback
    val isTouch = LocalIsTouch.current
    val next = state.nextSong
    var dragFraction by remember(playback.queueId) { mutableStateOf<Float?>(null) }
    val latestDurationMs by rememberUpdatedState(playback.durationMs)
    val latestActions by rememberUpdatedState(actions)
    val shownPositionMs = dragFraction?.let { (it * playback.durationMs).toLong() } ?: playback.positionMs
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val nextLabel = if (!isTouch) " · " + (next?.let { "下一首：${it.title}" } ?: "没有待唱歌曲") else ""
        Text(
            "${formatDuration(shownPositionMs)} / ${formatDuration(playback.durationMs)} · ${playback.vocalStatus}$nextLabel",
            style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val hint =
            if (paging.active) {
                val action = if (isTouch) "上下滑动翻页" else "↑↓翻页"
                "纯文本歌词 ${paging.shownPageNumber}/${paging.pageCount} · $action"
            } else if (isTouch) {
                "轻触控制 · 长按快捷设置 · 拖动进度条"
            } else {
                "OK 控制 · ←→ 5 秒 · 菜单 快捷设置"
            }
        Text(hint, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
    }
    if (isTouch) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(24.dp)
                .pointerInput(playback.queueId, enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val duration = latestDurationMs
                        if (duration > 0 &&
                            size.width > 0
                        ) {
                            latestActions.seekTo(((offset.x / size.width).coerceIn(0f, 1f) * duration).toLong())
                        }
                    }
                }.pointerInput(playback.queueId, enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            if (latestDurationMs > 0 &&
                                size.width > 0
                            ) {
                                dragFraction = (offset.x / size.width).coerceIn(0f, 1f)
                            }
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            if (latestDurationMs > 0 && size.width > 0) dragFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            val duration = latestDurationMs
                            dragFraction?.let { if (duration > 0) latestActions.seekTo((it * duration).toLong()) }
                            dragFraction = null
                        },
                        onDragCancel = { dragFraction = null },
                    )
                },
        ) {
            ProgressTrack(
                { (dragFraction ?: (position().toFloat() / playback.durationMs.coerceAtLeast(1))).coerceIn(0f, 1f) },
                Modifier.fillMaxSize(),
                trackHeight = 4.dp,
                thumbRadius = if (dragFraction != null) 7.dp else 5.dp,
            )
        }
    } else {
        ProgressTrack({
            position().toFloat() / playback.durationMs.coerceAtLeast(1)
        }, Modifier.fillMaxWidth().padding(vertical = 4.dp), trackHeight = 4.dp)
    }
}

internal enum class KtvStatusTone { MUTED, WARNING, DANGER }

internal data class KtvStatusBanner(
    val text: String,
    val tone: KtvStatusTone,
)

internal fun resolveKtvStatusBanner(
    playbackError: String?,
    buffering: Boolean,
    download: DownloadProgress,
    downloadError: String? = null,
    lyricLoading: Boolean,
    lyricMessage: String?,
    displayNotice: String?,
    artworkError: String?,
    lanError: String?,
): KtvStatusBanner? {
    if (playbackError != null) return KtvStatusBanner(playbackError, KtvStatusTone.DANGER)
    if (buffering) {
        val speed =
            when (download) {
                is DownloadProgress.Transferring -> ByteFormat.formatSpeedOrIdle(download.bytesPerSec)
                DownloadProgress.Cached -> "已缓存"
                DownloadProgress.Idle -> ""
            }
        return KtvStatusBanner(if (speed.isNotEmpty()) "正在缓冲 · $speed" else "正在缓冲…", KtvStatusTone.MUTED)
    }
    if (lyricLoading) return KtvStatusBanner("正在查找歌词…", KtvStatusTone.MUTED)
    val combined = listOfNotNull(displayNotice, lyricMessage).joinToString(" · ").ifEmpty { null }
    if (combined != null) return KtvStatusBanner(combined, if (displayNotice != null) KtvStatusTone.WARNING else KtvStatusTone.MUTED)
    if (downloadError != null) return KtvStatusBanner("缓存未完成：$downloadError", KtvStatusTone.WARNING)
    if (artworkError != null) return KtvStatusBanner(artworkError, KtvStatusTone.MUTED)
    return lanError?.let { KtvStatusBanner("手机点歌启动失败：$it", KtvStatusTone.DANGER) }
}
