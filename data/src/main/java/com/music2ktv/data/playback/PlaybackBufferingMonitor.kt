package com.music2ktv.data.playback

import com.music2ktv.engine.io.BufferingSpeedTracker
import java.io.Closeable

/** 绑定单次打开的远程播放读取会话；由 [SourceDataSource] 在每次 read 调用期间记录字节。 */
internal interface RemoteReadSession : Closeable {
    fun beginReadCall(): Long

    fun recordBytes(
        callEpoch: Long,
        bytes: Int,
    )

    fun setBlockingReadInFlight(
        callEpoch: Long,
        inFlight: Boolean,
    ) {}

    fun recordTimedBytes(
        callEpoch: Long,
        bytes: Int,
        elapsedNs: Long,
    ) {
        recordBytes(callEpoch, bytes)
    }
}

/**
 * 协调播放缓冲状态与远程速率采样：仅在活跃媒体及其绑定读取请求有效时按固定发布间隔采样，
 * 并在 seek、换歌、暂停/就绪、失败时立即重置或清空，丢弃过期会话与跨曲迟到回调。
 */
internal class PlaybackBufferingMonitor(
    private val clockNs: () -> Long = System::nanoTime,
    private val publishIntervalNs: Long = DEFAULT_PUBLISH_INTERVAL_NS,
    private val tracker: BufferingSpeedTracker = BufferingSpeedTracker(clockNs = clockNs),
) {
    private val lock = Any()
    private var nextMediaToken = 0L
    private var nextOpenToken = 0L
    private var activeMediaToken = NO_TOKEN
    private var activeOpenToken = NO_TOKEN
    private var hasRemoteSession = false
    private var readEpoch = 0L
    private var meteringAllowed = false
    private var lastPublishedNs = NO_TIME
    private var currentSpeedBps: Long? = null

    /** 开始加载新歌曲时先关闭旧媒体窗口并分配待激活令牌，避免新媒体替换前旧流污染。 */
    fun prepareSongLoad(): Long =
        synchronized(lock) {
            nextMediaToken += 1L
            invalidateMediaLocked()
            nextMediaToken
        }

    /** 在播放器替换为 [mediaToken] 对应媒体时绑定有效媒体身份；窗口会在匹配远程源打开时开启。 */
    fun activateMedia(mediaToken: Long) {
        if (mediaToken <= NO_TOKEN) return
        synchronized(lock) {
            activeMediaToken = mediaToken
            activeOpenToken = NO_TOKEN
            hasRemoteSession = false
            readEpoch += 1L
            meteringAllowed = true
            tracker.reset()
            lastPublishedNs = NO_TIME
            currentSpeedBps = null
        }
    }

    /** 为匹配当前活跃媒体的 [SourceDataSource.open] 建立读取会话；过期或未绑定媒体返回 null。 */
    fun openRemoteSession(mediaToken: Long?): RemoteReadSession? =
        synchronized(lock) {
            if (mediaToken == null || mediaToken <= NO_TOKEN || mediaToken != activeMediaToken) {
                return@synchronized null
            }
            nextOpenToken += 1L
            val openToken = nextOpenToken
            activeOpenToken = openToken
            hasRemoteSession = true
            if (meteringAllowed) {
                tracker.setBuffering(true)
            }
            Session(mediaToken, openToken)
        }

    fun onSeek(activateIfPlaying: Boolean? = null) {
        synchronized(lock) {
            readEpoch += 1L
            meteringAllowed = (activateIfPlaying ?: meteringAllowed) && activeMediaToken != NO_TOKEN
            if (meteringAllowed) {
                tracker.resetForSeek()
                if (hasRemoteSession) {
                    tracker.setBuffering(true)
                }
            } else {
                tracker.reset()
            }
            lastPublishedNs = NO_TIME
            currentSpeedBps = null
        }
    }

    /** 暂停仅使在途读取过期并清空窗口，保留当前打开会话，以便同曲恢复播放无需重开流即可继续测速。 */
    fun onPauseOrStop() {
        synchronized(lock) {
            readEpoch += 1L
            meteringAllowed = false
            tracker.reset()
            lastPublishedNs = NO_TIME
            currentSpeedBps = null
        }
    }

    /** 切歌、停止队列或移除当前曲目时彻底解绑当前媒体与打开会话。 */
    fun clearMedia() {
        synchronized(lock) {
            invalidateMediaLocked()
        }
    }

    fun onError() {
        synchronized(lock) {
            invalidateMediaLocked()
        }
    }

    fun syncState(isBuffering: Boolean): Long? =
        synchronized(lock) {
            if (!isBuffering || activeMediaToken == NO_TOKEN) {
                if (meteringAllowed) {
                    readEpoch += 1L
                    meteringAllowed = false
                }
                tracker.setBuffering(false)
                lastPublishedNs = NO_TIME
                currentSpeedBps = null
                return@synchronized null
            }
            if (!meteringAllowed) {
                readEpoch += 1L
                meteringAllowed = true
            }
            if (!hasRemoteSession) {
                tracker.setBuffering(false)
                lastPublishedNs = NO_TIME
                currentSpeedBps = null
                return@synchronized null
            }
            tracker.setBuffering(true)
            val now = clockNs()
            if (lastPublishedNs == NO_TIME || now - lastPublishedNs >= publishIntervalNs) {
                lastPublishedNs = now
                currentSpeedBps = tracker.sampleBytesPerSecond()
            }
            currentSpeedBps
        }

    private fun invalidateMediaLocked() {
        activeMediaToken = NO_TOKEN
        activeOpenToken = NO_TOKEN
        hasRemoteSession = false
        readEpoch += 1L
        meteringAllowed = false
        tracker.reset()
        lastPublishedNs = NO_TIME
        currentSpeedBps = null
    }

    private inner class Session(
        private val mediaToken: Long,
        private val openToken: Long,
    ) : RemoteReadSession {
        @Volatile
        private var closed = false

        override fun beginReadCall(): Long =
            synchronized(lock) {
                if (closed || !meteringAllowed || mediaToken != activeMediaToken || openToken != activeOpenToken) {
                    INVALID_EPOCH
                } else {
                    readEpoch
                }
            }

        private fun isCallValidLocked(callEpoch: Long): Boolean =
            !closed &&
                meteringAllowed &&
                mediaToken == activeMediaToken &&
                openToken == activeOpenToken &&
                callEpoch != INVALID_EPOCH &&
                callEpoch == readEpoch

        override fun recordBytes(
            callEpoch: Long,
            bytes: Int,
        ) {
            if (bytes <= 0) return
            synchronized(lock) {
                if (!isCallValidLocked(callEpoch)) return@synchronized
                tracker.onBytesRead(bytes)
            }
        }

        override fun setBlockingReadInFlight(
            callEpoch: Long,
            inFlight: Boolean,
        ) {
            synchronized(lock) {
                if (!isCallValidLocked(callEpoch)) return@synchronized
                tracker.setBlockingReadInFlight(inFlight)
            }
        }

        override fun recordTimedBytes(
            callEpoch: Long,
            bytes: Int,
            elapsedNs: Long,
        ) {
            if (bytes <= 0) return
            synchronized(lock) {
                if (!isCallValidLocked(callEpoch)) return@synchronized
                tracker.onTimedBytesRead(bytes, elapsedNs)
            }
        }

        override fun close() {
            synchronized(lock) {
                if (closed) return@synchronized
                closed = true
                if (activeOpenToken == openToken) {
                    activeOpenToken = NO_TOKEN
                    hasRemoteSession = false
                }
            }
        }
    }

    companion object {
        private const val NO_TIME = Long.MIN_VALUE
        private const val NO_TOKEN = 0L
        const val INVALID_EPOCH = -1L
        const val DEFAULT_PUBLISH_INTERVAL_NS = 400_000_000L
    }
}
