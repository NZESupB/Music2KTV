@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import java.io.IOException
import java.io.RandomAccessFile

internal class CacheRangeStore(
    private val cache: () -> Cache,
    private val preparedCache: () -> Cache?,
    private val keyGates: KeyGates,
) {
    private val commitSignal = Object()
    private var commitGeneration = 0L

    fun notifyCommitSignal() {
        synchronized(commitSignal) {
            commitGeneration++
            commitSignal.notifyAll()
        }
    }

    fun readCachedRange(
        key: String,
        offset: Long,
        length: Int,
    ): ByteArray? {
        if (offset < 0L || length <= 0) return null
        val available = preparedCache() ?: return null
        if (!available.isCached(key, offset, length.toLong())) return null
        if (!keyGates.enter(key, METADATA_KEY_ENTRY_TIMEOUT_MS)) return null
        try {
            if (!available.isCached(key, offset, length.toLong())) return null
            val output = ByteArray(length)
            var done = 0
            while (done < length) {
                val position = offset + done
                val covering = spanCovering(key, position) ?: return null
                val file = covering.file ?: return null
                val inSpan = position - covering.position
                val remaining = minOf((covering.length - inSpan).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), length - done)
                if (remaining <= 0) return null
                val read =
                    try {
                        RandomAccessFile(file, "r").use { source ->
                            source.seek(inSpan)
                            var localDone = 0
                            while (localDone < remaining) {
                                val count = source.read(output, done + localDone, remaining - localDone)
                                if (count <= 0) break
                                localDone += count
                            }
                            localDone
                        }
                    } catch (_: IOException) {
                        return null
                    }
                if (read <= 0) return null
                done += read
            }
            return output
        } finally {
            keyGates.exit(key)
        }
    }

    fun awaitCachedRange(
        key: String,
        offset: Long,
        length: Int,
        timeoutMs: Long,
        isActiveKey: (String) -> Boolean,
    ): ByteArray? {
        if (offset < 0L || length <= 0) return null
        readCachedRange(key, offset, length)?.let { return it }
        if (!isActiveKey(key) || timeoutMs <= 0L) return null
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val generation = synchronized(commitSignal) { commitGeneration }
            if (!isActiveKey(key)) return null
            readCachedRange(key, offset, length)?.let { return it }
            val leftMs = (deadline - System.nanoTime()) / 1_000_000L
            if (leftMs <= 0L) return null
            synchronized(commitSignal) {
                if (commitGeneration != generation) return@synchronized
                try {
                    commitSignal.wait(minOf(leftMs, METADATA_WAIT_POLL_MS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    fun spanCovering(
        key: String,
        position: Long,
    ): CacheSpan? =
        cache().getCachedSpans(key).firstOrNull {
            it.isCached && position >= it.position && position < it.position + it.length
        }

    fun firstMissing(
        key: String,
        from: Long,
        end: Long,
    ): Long? {
        if (end <= from) return null
        var cursor = from
        for (span in cache().getCachedSpans(key)) {
            if (!span.isCached) continue
            if (span.position > cursor) return cursor
            cursor = maxOf(cursor, span.position + span.length)
            if (cursor >= end) return null
        }
        return if (cursor >= end) null else cursor
    }

    fun nextCachedSpanStart(
        key: String,
        from: Long,
    ): Long? = cache().getCachedSpans(key).filter { it.isCached && it.position > from }.minOfOrNull { it.position }

    fun lockWriteRange(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? {
        if (length <= 0L) return null
        return cache().startReadWriteNonBlocking(key, position, length)?.takeIf { it.isHoleSpan }
    }

    fun touchCachedSpan(
        key: String,
        position: Long,
    ) {
        val available = cache()
        val span = available.startReadWriteNonBlocking(key, position, 1L) ?: return
        if (span.isHoleSpan) available.releaseHoleSpan(span)
    }

    private companion object {
        const val METADATA_KEY_ENTRY_TIMEOUT_MS = 500L
        const val METADATA_WAIT_POLL_MS = 100L
    }
}
