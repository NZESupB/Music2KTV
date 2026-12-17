package com.music2ktv.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.playback.PlaybackState
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers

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
    upcoming: QueueRow? = null,
    playerFocus: FocusRequester? = null,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val song = playback.song
    val playerModifier = if (playerFocus != null) Modifier.focusRequester(playerFocus) else Modifier
    val preview = upcoming?.takeIf { song == null }
    val download =
        DownloadProgress.describe(
            bytesPerSec = playback.downloadBytesPerSec,
            cachedBytes = playback.cachedBytes,
            contentBytes = song?.size ?: 0L,
        )
    GlassPanel(
        modifier = modifier.fillMaxWidth().height(UiTokens.miniPlayerHeight(isTouch)),
        style = GlassStyles.Card,
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!isTouch) (song?.id ?: preview?.songId)?.let { SongArt(it) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val trackMeta =
                    song?.let {
                        val artist = it.artist ?: "未知歌手"
                        val detail = playback.singer?.let { name -> "$artist · $name 点" } ?: artist
                        MiniTrackMeta(it.id, it.title, if (isTouch) artist else detail)
                    } ?: preview?.let { MiniTrackMeta(it.songId, it.title, "待播放 · ${it.artist ?: "未知歌手"}") }
                AnimatedContent(
                    targetState = trackMeta,
                    contentKey = { it?.id },
                    transitionSpec = {
                        if (motionEnabled) {
                            fadeIn(MotionTokens.tweenSpec(160, MotionTokens.Decelerate, enabled = true)) togetherWith
                                fadeOut(MotionTokens.tweenSpec(100, MotionTokens.Accelerate, enabled = true))
                        } else {
                            EnterTransition.None togetherWith ExitTransition.None
                        }
                    },
                    label = "miniPlayerTrack",
                ) { meta ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = meta?.title ?: "还没有正在播放的歌曲",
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
                                text = meta?.artist ?: "已点 $queueSize 首",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            val timeText = if (meta != null) playbackTimeText(playback) else ""
                            if (timeText.isNotEmpty()) {
                                Text(
                                    text = timeText,
                                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                    color = Palette.InkDim,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            if (meta != null && playback.downloadError != null) {
                                Text(
                                    text = "缓存未完成：${playback.downloadError}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Palette.Amber,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            } else if (meta != null) {
                                val dlText = downloadText(download)
                                if (dlText.isNotEmpty()) {
                                    Text(
                                        text = dlText,
                                        style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                        color = Palette.InkDim,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                ProgressTrack(
                    fraction = if (playback.durationMs > 0) playback.positionMs.toFloat() / playback.durationMs else 0f,
                    modifier = Modifier.fillMaxWidth(),
                    trackHeight = 4.dp,
                )
            }
            if (song == null && preview == null) {
                if (queueSize > 0) {
                    CapsuleButton("已点 $queueSize 首", onClick = onOpenQueue, size = ButtonSize.Compact)
                    CapsuleButton("继续演唱", onClick = onOpenKtv, size = ButtonSize.Compact, tone = ButtonTone.Accent)
                } else {
                    CapsuleButton(
                        "去点歌",
                        onClick = onOpenPicker,
                        modifier = playerModifier,
                        size = ButtonSize.Compact,
                        tone = ButtonTone.Accent,
                    )
                }
            } else {
                if (isTouch) CapsuleButton("已点 $queueSize 首", onClick = onOpenQueue, size = ButtonSize.Compact)
                CapsuleButton(
                    label = playButtonLabel(playback),
                    onClick = onTogglePlay,
                    modifier = Modifier.widthIn(min = 68.dp),
                    size = ButtonSize.Compact,
                )
                CapsuleButton("全屏演唱", onClick = onOpenKtv, modifier = playerModifier, size = ButtonSize.Compact, tone = ButtonTone.Accent)
            }
        }
    }
}

private data class MiniTrackMeta(
    val id: Long,
    val title: String,
    val artist: String,
)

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
        val elapsed = if (playback.positionMs == 0L) "00:00" else formatDuration(playback.positionMs)
        "$elapsed / ${formatDuration(playback.durationMs)}"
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
