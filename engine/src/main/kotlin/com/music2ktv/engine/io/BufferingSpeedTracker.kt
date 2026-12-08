package com.music2ktv.engine.io

import java.util.Locale

/**
 * 远程字节流读取观测接口，供底层文件系统上报增量流字节或整块阻塞读取的耗时与在途状态。
 */
interface RemoteReadObserver {
    /** 流式读取每收到一批真实网络字节时调用。 */
    fun onBytesRead(bytes: Int)

    /** 标记整块同步阻塞读取是否正在等待对端返回（例如 SMB 单次整块 read）。 */
    fun setBlockingReadInFlight(inFlight: Boolean) {}

    /**
     * 整块同步读取完成时调用，[elapsedNs] 为本次实际阻塞读取耗时（纳秒）。
     * 用于把“大块阻塞后一次性返回”还原为真实传输速率，避免退化为极小时间窗尖峰。
     */
    fun onTimedBytesRead(
        bytes: Int,
        elapsedNs: Long,
    ) {
        onBytesRead(bytes)
    }
}

/** 将普通增量字节回调适配为 [RemoteReadObserver]。 */
fun ((Int) -> Unit).asRemoteReadObserver(): RemoteReadObserver =
    object : RemoteReadObserver {
        override fun onBytesRead(bytes: Int) {
            this@asRemoteReadObserver(bytes)
        }
    }

/**
 * 基于单调时钟的近期下载速率统计器（纯 JVM，线程安全）。
 *
 * 仅在活跃缓冲期间统计真实网络读取字节；未激活、无样本、停滞超时、seek 或重置后返回 null。
 * 通过时间桶合并避免逐包分配，由调用方按固定周期采样，防止 UI 随网络分片频率重组。
 * 对整块阻塞返回的数据源（如 SMB），按实际读取耗时均摊进滑窗并在后续整块在途期间保持停滞容限内的已确认速率。
 */
class BufferingSpeedTracker(
    private val clockNs: () -> Long = System::nanoTime,
    private val windowNs: Long = DEFAULT_WINDOW_NS,
    private val stallTimeoutNs: Long = DEFAULT_STALL_TIMEOUT_NS,
    private val minWindowNs: Long = DEFAULT_MIN_WINDOW_NS,
    private val bucketSpanNs: Long = DEFAULT_BUCKET_SPAN_NS,
    private val ttfbThresholdNs: Long = DEFAULT_TTFB_THRESHOLD_NS,
    private val maxInFlightHoldNs: Long = DEFAULT_MAX_IN_FLIGHT_HOLD_NS,
) {
    private class Bucket(
        val timestampNs: Long,
        var bytes: Long,
    )

    private val lock = Any()
    private val buckets = ArrayDeque<Bucket>()
    private var totalBytes = 0L
    private var active = false
    private var bufferingStartedNs = NO_TIME
    private var windowStartNs = NO_TIME
    private var lastSampleNs = NO_TIME
    private var blockingReadInFlight = false
    private var blockingStartedNs = NO_TIME
    private var confirmedBlockDurationNs = 0L

    fun setBuffering(buffering: Boolean) {
        synchronized(lock) {
            if (!buffering) {
                active = false
                blockingReadInFlight = false
                blockingStartedNs = NO_TIME
                clearWindowLocked()
            } else if (!active) {
                active = true
                blockingReadInFlight = false
                blockingStartedNs = NO_TIME
                clearWindowLocked()
                bufferingStartedNs = clockNs()
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            active = false
            blockingReadInFlight = false
            blockingStartedNs = NO_TIME
            clearWindowLocked()
        }
    }

    fun resetForSeek() {
        synchronized(lock) {
            val now = clockNs()
            blockingReadInFlight = false
            blockingStartedNs = NO_TIME
            clearWindowLocked()
            if (active) bufferingStartedNs = now
        }
    }

    fun setBlockingReadInFlight(inFlight: Boolean) {
        synchronized(lock) {
            if (!active) {
                blockingReadInFlight = false
                blockingStartedNs = NO_TIME
                return
            }
            blockingReadInFlight = inFlight
            blockingStartedNs = if (inFlight) clockNs() else NO_TIME
        }
    }

    fun onBytesRead(bytes: Int) {
        if (bytes <= 0) return
        synchronized(lock) {
            if (!active) return
            val now = clockNs()
            if (lastSampleNs != NO_TIME && now - lastSampleNs >= stallTimeoutNs) {
                clearWindowLocked()
                bufferingStartedNs = now
            }
            if (windowStartNs == NO_TIME) {
                // 若首包等待超过 TTFB 阈值（如建连/TLS），不把握手等待计入吞吐分母
                windowStartNs =
                    if (bufferingStartedNs != NO_TIME && now - bufferingStartedNs <= ttfbThresholdNs) {
                        bufferingStartedNs
                    } else {
                        now
                    }
            }
            confirmedBlockDurationNs = 0L
            addBucketLocked(now, bytes.toLong())
            totalBytes += bytes
            lastSampleNs = now
            evictExpiredLocked(now)
        }
    }

    fun onTimedBytesRead(
        bytes: Int,
        elapsedNs: Long,
    ) {
        if (bytes <= 0) return
        val durationNs = elapsedNs.coerceAtLeast(0L)
        if (durationNs <= bucketSpanNs) {
            // 极快整块读取直接走普通滑窗统计；若尚无窗口起点则从本块开始前计时（受 TTFB/最小窗约束）
            synchronized(lock) {
                if (!active) return
                val now = clockNs()
                val transferStart = now - durationNs
                if (lastSampleNs != NO_TIME && transferStart - lastSampleNs >= stallTimeoutNs) {
                    clearWindowLocked()
                    bufferingStartedNs = transferStart
                }
                if (windowStartNs == NO_TIME) {
                    windowStartNs =
                        if (bufferingStartedNs != NO_TIME && transferStart - bufferingStartedNs <= ttfbThresholdNs) {
                            minOf(bufferingStartedNs, transferStart)
                        } else {
                            transferStart
                        }
                }
                confirmedBlockDurationNs = 0L
                addBucketLocked(now, bytes.toLong())
                totalBytes += bytes
                lastSampleNs = now
                evictExpiredLocked(now)
            }
            return
        }

        synchronized(lock) {
            if (!active) return
            val now = clockNs()
            val transferStart = now - durationNs
            // 仅当上一次样本结束至本次整块开始之间存在停滞空窗时才清空历史窗口，避免把慢块自身耗时误判为空等停滞
            if (lastSampleNs != NO_TIME && transferStart - lastSampleNs >= stallTimeoutNs) {
                clearWindowLocked()
                bufferingStartedNs = transferStart
            }
            val sliceDurationNs = minOf(durationNs, windowNs)
            val sliceStartNs = now - sliceDurationNs
            val sliceBytes = ((bytes.toDouble() * sliceDurationNs) / durationNs).toLong().coerceAtLeast(1L)
            if (windowStartNs == NO_TIME) {
                windowStartNs = sliceStartNs
            } else {
                windowStartNs = minOf(windowStartNs, sliceStartNs)
            }
            distributeTimedSliceLocked(sliceStartNs, now, sliceDurationNs, sliceBytes)
            confirmedBlockDurationNs = durationNs
            lastSampleNs = now
            evictExpiredLocked(now)
        }
    }

    fun sampleBytesPerSecond(): Long? {
        synchronized(lock) {
            if (!active || lastSampleNs == NO_TIME) return null
            val now = clockNs()
            val inFlightHold = blockingReadInFlight && confirmedBlockDurationNs > bucketSpanNs
            val sampleNow =
                if (inFlightHold) {
                    val holdLimit =
                        maxOf(
                            stallTimeoutNs,
                            minOf(confirmedBlockDurationNs.saturatingDouble(), maxInFlightHoldNs),
                        )
                    val waitElapsed =
                        if (blockingStartedNs != NO_TIME) {
                            now - blockingStartedNs
                        } else {
                            now - lastSampleNs
                        }
                    if (waitElapsed >= holdLimit || now - lastSampleNs >= holdLimit + bucketSpanNs) {
                        clearWindowLocked()
                        return null
                    }
                    // 下一慢块仍在同步阻塞读取且未超过容限时，按最后已确认样本时刻计算，防止滑窗被空等期老化衰减
                    lastSampleNs
                } else {
                    if (now - lastSampleNs >= stallTimeoutNs) {
                        clearWindowLocked()
                        return null
                    }
                    now
                }
            evictExpiredLocked(sampleNow)
            if (totalBytes <= 0L || buckets.isEmpty()) return null
            val effectiveStart = maxOf(windowStartNs, sampleNow - windowNs)
            val spanNs = (sampleNow - effectiveStart).coerceIn(minWindowNs, windowNs)
            return ((totalBytes * 1_000_000_000.0) / spanNs).toLong().coerceAtLeast(1L)
        }
    }

    private fun addBucketLocked(
        timestampNs: Long,
        bytes: Long,
    ) {
        val last = buckets.lastOrNull()
        if (last != null && timestampNs - last.timestampNs < bucketSpanNs) {
            last.bytes += bytes
        } else {
            buckets.addLast(Bucket(timestampNs, bytes))
        }
    }

    private fun distributeTimedSliceLocked(
        sliceStartNs: Long,
        endNs: Long,
        sliceDurationNs: Long,
        sliceBytes: Long,
    ) {
        val bucketCount = (sliceDurationNs / bucketSpanNs).toInt().coerceAtLeast(1)
        val basePerBucket = sliceBytes / bucketCount
        val remainder = sliceBytes % bucketCount
        for (i in 0 until bucketCount) {
            val partBytes = basePerBucket + if (i >= bucketCount - remainder) 1L else 0L
            if (partBytes <= 0L) continue
            val ts =
                if (i == bucketCount - 1) {
                    endNs
                } else {
                    sliceStartNs + ((i + 1).toLong() * sliceDurationNs) / bucketCount
                }
            addBucketLocked(ts, partBytes)
            totalBytes += partBytes
        }
    }

    private fun Long.saturatingDouble(): Long = if (this > Long.MAX_VALUE / 2) Long.MAX_VALUE else this * 2L

    private fun clearWindowLocked() {
        buckets.clear()
        totalBytes = 0L
        bufferingStartedNs = NO_TIME
        windowStartNs = NO_TIME
        lastSampleNs = NO_TIME
        confirmedBlockDurationNs = 0L
    }

    private fun evictExpiredLocked(now: Long) {
        while (buckets.isNotEmpty() && now - buckets.first().timestampNs > windowNs) {
            totalBytes -= buckets.removeFirst().bytes
        }
        if (totalBytes < 0L) totalBytes = 0L
    }

    companion object {
        private const val NO_TIME = Long.MIN_VALUE
        const val DEFAULT_WINDOW_NS = 2_000_000_000L
        const val DEFAULT_STALL_TIMEOUT_NS = 2_000_000_000L
        const val DEFAULT_MIN_WINDOW_NS = 250_000_000L
        const val DEFAULT_BUCKET_SPAN_NS = 50_000_000L
        const val DEFAULT_TTFB_THRESHOLD_NS = 500_000_000L
        const val DEFAULT_MAX_IN_FLIGHT_HOLD_NS = 30_000_000_000L

        fun formatSpeed(bytesPerSecond: Long): String {
            if (bytesPerSecond <= 0L) return ""
            return when {
                bytesPerSecond >= 1024L * 1024L ->
                    String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1_048_576.0)
                bytesPerSecond >= 10L * 1024L ->
                    String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
                else ->
                    String.format(Locale.US, "%.1f KB/s", maxOf(0.1, bytesPerSecond / 1024.0))
            }
        }

        /**
         * 持续显示场景用：[bytesPerSecond] 为 null 表示当前没有下载会话（不显示），
         * 0 表示会话仍在但没有传输，显式显示 `0 KB/s` 而不是沿用历史峰值。
         */
        fun formatSpeedOrIdle(bytesPerSecond: Long?): String =
            when {
                bytesPerSecond == null -> ""
                bytesPerSecond <= 0L -> "0 KB/s"
                else -> formatSpeed(bytesPerSecond)
            }
    }
}
