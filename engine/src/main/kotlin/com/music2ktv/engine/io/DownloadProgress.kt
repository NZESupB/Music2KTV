package com.music2ktv.engine.io

/**
 * 当前歌曲下载状态的纯模型：把「网络速率」与「磁盘缓存进度」合成 UI 与手机接口共用的状态，
 * 避免各处自行判断 null/0/已缓存而出现「历史峰值冒充实时速率」或状态不一致。
 */
sealed interface DownloadProgress {
    /** 没有下载会话（本地曲目、尚未打开、播放器已关闭数据源）。 */
    data object Idle : DownloadProgress

    /** 已完整缓存，不再产生网络流量。 */
    data object Cached : DownloadProgress

    /**
     * 正在使用网络：[bytesPerSec] 为 0 表示此刻没有传输，UI 必须显示明确的 0 而不是旧值；
     * [fraction] 为已落盘比例，内容长度未知时为 0。
     */
    data class Transferring(
        val bytesPerSec: Long,
        val fraction: Float,
    ) : DownloadProgress

    companion object {
        fun describe(
            bytesPerSec: Long?,
            cachedBytes: Long,
            contentBytes: Long,
        ): DownloadProgress {
            if (contentBytes > 0L && cachedBytes >= contentBytes) return Cached
            val rate = bytesPerSec ?: return Idle
            val fraction = if (contentBytes > 0L) (cachedBytes.toDouble() / contentBytes).toFloat().coerceIn(0f, 1f) else 0f
            return Transferring(rate.coerceAtLeast(0L), fraction)
        }
    }
}
