package com.music2ktv.engine.io

import java.util.Locale

/**
 * 基于单调时钟的近期下载速率统计器（纯 JVM，线程安全）。
 *
 * 仅在活跃缓冲期间统计真实网络读取字节；未激活、无样本、停滞超时、seek 或重置后返回 null。
 * 通过时间桶合并避免逐包分配，由调用方按固定周期采样，防止 UI 随网络分片频率重组。
 */
class BufferingSpeedTracker(
    private val clockNs: () -> Long = System::nanoTime,
    private val windowNs: Long = DEFAULT_WINDOW_NS,
    private val stallTimeoutNs: Long = DEFAULT_STALL_TIMEOUT_NS,
    private val minWindowNs: Long = DEFAULT_MIN_WINDOW_NS,
    private val bucketSpanNs: Long = DEFAULT_BUCKET_SPAN_NS,
    private val ttfbThresholdNs: Long = DEFAULT_TTFB_THRESHOLD_NS,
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

    fun setBuffering(buffering: Boolean) {
        synchronized(lock) {
            if (!buffering) {
                active = false
                clearWindowLocked()
            } else if (!active) {
                active = true
                clearWindowLocked()
                bufferingStartedNs = clockNs()
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            active = false
            clearWindowLocked()
        }
    }

    fun resetForSeek() {
        synchronized(lock) {
            val now = clockNs()
            clearWindowLocked()
            if (active) bufferingStartedNs = now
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
            val last = buckets.lastOrNull()
            if (last != null && now - last.timestampNs < bucketSpanNs) {
                last.bytes += bytes
            } else {
                buckets.addLast(Bucket(now, bytes.toLong()))
            }
            totalBytes += bytes
            lastSampleNs = now
            evictExpiredLocked(now)
        }
    }

    fun sampleBytesPerSecond(): Long? {
        synchronized(lock) {
            if (!active || lastSampleNs == NO_TIME) return null
            val now = clockNs()
            if (now - lastSampleNs >= stallTimeoutNs) {
                clearWindowLocked()
                return null
            }
            evictExpiredLocked(now)
            if (totalBytes <= 0L || buckets.isEmpty()) return null
            val effectiveStart = maxOf(windowStartNs, now - windowNs)
            val spanNs = (now - effectiveStart).coerceIn(minWindowNs, windowNs)
            return ((totalBytes * 1_000_000_000.0) / spanNs).toLong().coerceAtLeast(1L)
        }
    }

    private fun clearWindowLocked() {
        buckets.clear()
        totalBytes = 0L
        bufferingStartedNs = NO_TIME
        windowStartNs = NO_TIME
        lastSampleNs = NO_TIME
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
    }
}
