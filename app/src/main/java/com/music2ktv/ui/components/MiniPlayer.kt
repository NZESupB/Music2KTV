package com.music2ktv.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.playback.PlaybackState
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.theme.Palette

/**
 * 主页常驻迷你播放器：显示当前歌曲、播放/暂停、进度与下载状态，并提供进入全屏演唱的入口。
 * 没有歌曲时显示占位与队列入口，不隐藏播放器（否则用户不知道队列里还有没有歌）。
 */
@Composable
fun MiniPlayer(
    playback: PlaybackState,
    queueSize: Int,
    onTogglePlay: () -> Unit,
    onOpenKtv: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenPicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTouch = LocalIsTouch.current
    val song = playback.song
    val download =
        DownloadProgress.describe(
            bytesPerSec = playback.downloadBytesPerSec,
            cachedBytes = playback.cachedBytes,
            contentBytes = song?.size ?: 0L,
        )
    GlassPanel(modifier.fillMaxWidth().height(if (isTouch) 76.dp else 64.dp), style = GlassStyles.Card) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    song?.title ?: "还没有正在播放的歌曲",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        song?.let { it.artist ?: "未知歌手" } ?: "已点 $queueSize 首",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(playbackTimeText(playback), style = MaterialTheme.typography.labelMedium, color = Palette.InkDim, maxLines = 1)
                    if (playback.downloadError != null) {
                        Text(
                            "缓存未完成：${playback.downloadError}",
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.Amber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(downloadText(download), style = MaterialTheme.typography.labelMedium, color = Palette.InkDim, maxLines = 1)
                    }
                }
                ProgressTrack(
                    fraction = if (playback.durationMs > 0) playback.positionMs.toFloat() / playback.durationMs else 0f,
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                )
            }
            if (song == null) {
                if (queueSize > 0) {
                    CapsuleButton("继续演唱", onClick = onOpenKtv)
                    CapsuleButton("已点 $queueSize 首", onClick = onOpenQueue)
                } else {
                    CapsuleButton("去点歌", onClick = onOpenPicker)
                }
            } else {
                Text("已点 $queueSize 首", style = MaterialTheme.typography.labelMedium, color = Palette.InkDim, maxLines = 1)
                CapsuleButton(playButtonLabel(playback), onClick = onTogglePlay)
                CapsuleButton("全屏演唱", onClick = onOpenKtv)
            }
        }
    }
}

private fun playButtonLabel(playback: PlaybackState): String =
    when {
        playback.playing -> "暂停"
        playback.error != null -> "重试"
        else -> "播放"
    }

private fun playbackTimeText(playback: PlaybackState): String =
    if (playback.song == null) {
        ""
    } else {
        "${formatDuration(playback.positionMs)} / ${formatDuration(playback.durationMs)}"
    }

private fun downloadText(download: DownloadProgress): String =
    when (download) {
        DownloadProgress.Cached -> "已缓存"
        is DownloadProgress.Transferring ->
            if (download.fraction > 0f) {
                "下载 ${BufferingSpeedTracker.formatSpeedOrIdle(download.bytesPerSec)} · ${(download.fraction * 100).toInt()}%"
            } else {
                "下载 ${BufferingSpeedTracker.formatSpeedOrIdle(download.bytesPerSec)}"
            }
        DownloadProgress.Idle -> ""
    }

@Composable
private fun ProgressTrack(
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    Canvas(modifier) {
        val y = size.height / 2f
        drawLine(Palette.InkDim.copy(alpha = 0.30f), Offset(0f, y), Offset(size.width, y), size.height)
        if (clamped > 0f) {
            drawLine(Palette.Cyan, Offset(0f, y), Offset(size.width * clamped, y), size.height)
        }
    }
}
