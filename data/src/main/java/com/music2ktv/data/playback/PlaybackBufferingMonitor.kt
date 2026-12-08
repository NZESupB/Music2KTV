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
 * 协调当前媒体的远程载荷速率采样。
 *
 * 计量在整首歌曲绑定期间保持开启（不再只在缓冲时开启）：正在播放、暂停后继续缓存当前歌曲、
 * 以及缓存回填都由同一套观测器上报真实网络字节。暂停与 seek 只做窗口失效（readEpoch 推进）
 * 与清零，避免旧请求污染新窗口。
 *
 * 发布语义：没有打开会话（本地曲目、尚未打开、播放器已关闭数据源）返回 null；
 * 有会话但当前无传输返回 0，由 UI 显示明确的「0 KB/s」而不是历史峰值。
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
    private val openTokens = mutableSetOf<Long>()
    private var readEpoch = 0L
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
            openTokens.clear()
            readEpoch += 1L
            tracker.reset()
            lastPublishedNs = NO_TIME
            currentSpeedBps = null
        }
    }

    /** 为匹配当前活跃媒体的 [SourceDataSource.open] 建立读取会话；过期或未绑定媒体返回 null。 */
    fun openRemoteSession(mediaToken: Long?): RemoteReadSession? =
        synchronized(lock) {
            if (activeMediaToken == NO_TOKEN || mediaToken != activeMediaToken) return@synchronized null
            nextOpenToken += 1L
            val openToken = nextOpenToken
            openTokens += openToken
            tracker.setBuffering(true)
            Session(mediaToken, openToken)
        }

    fun onSeek() {
        synchronized(lock) {
            readEpoch += 1L
            tracker.resetForSeek()
            if (openTokens.isNotEmpty()) tracker.setBuffering(true)
            lastPublishedNs = NO_TIME
            currentSpeedBps = null
        }
    }

    /** 暂停只使在途读取过期并清空窗口；计量保持可用，便于暂停期间继续缓存当前歌曲。 */
    fun onPauseOrStop() {
        synchronized(lock) {
            readEpoch += 1L
            // 保留 tracker 的激活态：暂停回填的新字节仍要计入，否则只能显示 0
            tracker.resetForSeek()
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

    /** 采样当前下载速率（按发布间隔节流）；null = 无会话，0 = 有会话但当前无传输。 */
    fun sample(): Long? =
        synchronized(lock) {
            if (activeMediaToken == NO_TOKEN || openTokens.isEmpty()) {
                lastPublishedNs = NO_TIME
                currentSpeedBps = null
                return@synchronized null
            }
            val now = clockNs()
            if (lastPublishedNs == NO_TIME || now - lastPublishedNs >= publishIntervalNs) {
                lastPublishedNs = now
                currentSpeedBps = tracker.sampleBytesPerSecond() ?: 0L
            }
            currentSpeedBps
        }

    private fun invalidateMediaLocked() {
        activeMediaToken = NO_TOKEN
        openTokens.clear()
        readEpoch += 1L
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
                if (isCallValidLocked(readEpoch)) readEpoch else INVALID_EPOCH
            }

        private fun isCallValidLocked(callEpoch: Long): Boolean =
            !closed &&
                mediaToken == activeMediaToken &&
                openToken in openTokens &&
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
                openTokens -= openToken
                if (openTokens.isEmpty() && mediaToken == activeMediaToken) {
                    tracker.setBuffering(false)
                    lastPublishedNs = NO_TIME
                    currentSpeedBps = null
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
