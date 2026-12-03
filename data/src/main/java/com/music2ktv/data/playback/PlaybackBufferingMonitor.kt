package com.music2ktv.data.playback

import com.music2ktv.engine.io.BufferingSpeedTracker

/**
 * 协调播放缓冲状态与远程速率采样：仅在活跃缓冲时按固定发布间隔采样，
 * 并在 seek、换歌、暂停/就绪、失败时立即重置或清空。
 */
internal class PlaybackBufferingMonitor(
    private val clockNs: () -> Long = System::nanoTime,
    private val publishIntervalNs: Long = DEFAULT_PUBLISH_INTERVAL_NS,
    private val tracker: BufferingSpeedTracker = BufferingSpeedTracker(clockNs = clockNs),
) {
    private var lastPublishedNs = NO_TIME
    private var currentSpeedBps: Long? = null

    fun onRemoteBytesRead(bytes: Int) {
        tracker.onBytesRead(bytes)
    }

    fun onSongLoad() {
        tracker.reset()
        tracker.setBuffering(true)
        lastPublishedNs = NO_TIME
        currentSpeedBps = null
    }

    fun onSeek() {
        tracker.resetForSeek()
        lastPublishedNs = NO_TIME
        currentSpeedBps = null
    }

    fun onPauseOrStop() {
        tracker.reset()
        lastPublishedNs = NO_TIME
        currentSpeedBps = null
    }

    fun onError() {
        tracker.reset()
        lastPublishedNs = NO_TIME
        currentSpeedBps = null
    }

    fun syncState(isBuffering: Boolean): Long? {
        if (!isBuffering) {
            tracker.setBuffering(false)
            lastPublishedNs = NO_TIME
            currentSpeedBps = null
            return null
        }
        tracker.setBuffering(true)
        val now = clockNs()
        if (lastPublishedNs == NO_TIME || now - lastPublishedNs >= publishIntervalNs) {
            lastPublishedNs = now
            currentSpeedBps = tracker.sampleBytesPerSecond()
        }
        return currentSpeedBps
    }

    companion object {
        private const val NO_TIME = Long.MIN_VALUE
        const val DEFAULT_PUBLISH_INTERVAL_NS = 400_000_000L
    }
}
