package com.music2ktv.engine.io

import java.util.Locale

/** 下载、缓存等跨界面共享的字节与速率展示格式。 */
object ByteFormat {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / 1_048_576.0
        return when {
            bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
            mb >= 10.0 -> String.format(Locale.US, "%.0f MB", mb)
            else -> String.format(Locale.US, "%.1f MB", mb)
        }
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0L) return ""
        return when {
            bytesPerSecond >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1_048_576.0)
            bytesPerSecond >= 10L * 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
            else -> String.format(Locale.US, "%.1f KB/s", maxOf(0.1, bytesPerSecond / 1024.0))
        }
    }

    /** 空值表示没有下载会话，零值表示当前传输速率为零。 */
    fun formatSpeedOrIdle(bytesPerSecond: Long?): String =
        when {
            bytesPerSecond == null -> ""
            bytesPerSecond <= 0L -> "0 KB/s"
            else -> formatSpeed(bytesPerSecond)
        }
}
