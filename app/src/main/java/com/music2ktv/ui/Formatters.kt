package com.music2ktv.ui

import com.music2ktv.engine.io.ByteFormat
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.engine.ktv.LyricFont
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatDuration(ms: Long?): String {
    if (ms == null || ms < 0L) return "--:--"
    val seconds = ms / 1_000
    return "%02d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
}

fun formatOffsetMs(offsetMs: Long): String = if (offsetMs > 0L) "+${offsetMs}ms" else "${offsetMs}ms"

fun formatSongSubtitle(
    artist: String?,
    singer: String? = null,
): String = (artist ?: "未知歌手") + singer?.let { " · $it 点" }.orEmpty()

fun formatDateTime(
    timestampMs: Long,
    emptyText: String = "尚未检查",
): String = if (timestampMs <= 0L) emptyText else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(timestampMs))

fun LyricFont.displayName(): String =
    when (this) {
        LyricFont.SANS -> "黑体"
        LyricFont.SERIF -> "衬线"
        LyricFont.MONOSPACE -> "等宽"
    }

fun formatDownloadStatus(download: DownloadProgress): String =
    when (download) {
        DownloadProgress.Cached -> "已缓存"
        is DownloadProgress.Transferring ->
            if (download.fraction > 0f) {
                "下载 ${ByteFormat.formatSpeedOrIdle(download.bytesPerSec)} · ${(download.fraction * 100).toInt()}%"
            } else {
                "下载 ${ByteFormat.formatSpeedOrIdle(download.bytesPerSec)}"
            }
        DownloadProgress.Idle -> ""
    }
