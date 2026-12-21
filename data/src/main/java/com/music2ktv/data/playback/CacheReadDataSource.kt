@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheSpan
import com.music2ktv.engine.io.SongCacheKey
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

internal const val CACHE_READER_WAIT_TIMEOUT_MS = 20_000L

internal class CacheReadDataSource(
    private val cache: AudioCacheStore,
    private val session: PlaybackSession?,
    private val demand: PlaybackDemand,
    private val contentBytes: Long,
    private val readerWaitTimeoutMs: Long,
    private val background: Boolean,
) : BaseDataSource(false) {
    private var lease: PlaybackSession.Lease? = null
    private var heldKey: String? = null
    private var key: String? = null
    private var uri: Uri? = null
    private var position = 0L
    private var endPosition = 0L
    private var span: CacheSpan? = null
    private var spanFile: RandomAccessFile? = null
    private var spanOffset = 0L
    private var lastTouchNs = 0L
    private var lastTouchPosition = -1L
    private var transferring = false

    override fun open(dataSpec: DataSpec): Long {
        releaseAll()
        transferInitializing(dataSpec)
        val acquired = session?.acquireLease()
        if (session != null && acquired == null) throw IOException("媒体会话已失效，拒绝重新打开：${dataSpec.uri}")
        lease = acquired
        try {
            val entryKey = dataSpec.key ?: SongCacheKey.describe(dataSpec.uri.toString())?.key ?: dataSpec.uri.toString()
            key = entryKey
            if (!cache.keyGates.enter(entryKey, KEY_ENTRY_TIMEOUT_MS)) {
                throw IOException("该曲缓存正在维护，暂时无法打开：${dataSpec.uri}")
            }
            heldKey = entryKey
            uri = dataSpec.uri
            position = dataSpec.position
            val remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else dataSpec.length
            val limit = saturatingAdd(position, remaining)
            endPosition = if (contentBytes > 0L) minOf(contentBytes, limit) else limit
            if (session?.isRetired() == true) throw IOException("媒体会话已失效，拒绝晚到打开缓存：${dataSpec.uri}")
            transferring = true
            transferStarted(dataSpec)
            return (endPosition - position).coerceAtLeast(0L)
        } catch (error: Throwable) {
            releaseAll()
            throw error
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (position >= endPosition) return C.RESULT_END_OF_INPUT
        val entryKey = key ?: throw IOException("播放源未打开")
        val want = minOf(length.toLong(), endPosition - position).toInt()
        var registeredAt: Long? = null
        var spanFailures = 0
        try {
            while (true) {
                checkCancellation()
                val cachedSpan = span
                val covering =
                    if (cachedSpan != null &&
                        spanFile != null &&
                        position >= cachedSpan.position &&
                        position < cachedSpan.position + cachedSpan.length
                    ) {
                        cachedSpan
                    } else {
                        cache.spanCovering(entryKey, position)
                    }
                if (covering == null) {
                    if (registeredAt != position) {
                        registeredAt?.let { demand.complete(it, background) }
                        demand.request(position, background)
                        registeredAt = position
                    }
                    val available =
                        demand.awaitAvailable(position, readerWaitTimeoutMs) {
                            checkCancellation()
                            cache.spanCovering(entryKey, position) != null
                        }
                    if (!available) throw IOException("等待缓存下载超时（位置 $position），请重试")
                    continue
                }
                val targetInSpan = position - covering.position
                if (spanFile == null || span?.position != covering.position || span?.length != covering.length) {
                    closeSpanFile()
                    span = covering
                    spanFile = RandomAccessFile(covering.file, "r")
                    spanOffset = -1L
                }
                touchAccess(entryKey, covering)
                val maxInSpan = (covering.length - targetInSpan).coerceAtMost(want.toLong()).toInt()
                val count =
                    try {
                        if (spanOffset != targetInSpan) {
                            spanFile!!.seek(targetInSpan)
                            spanOffset = targetInSpan
                        }
                        spanFile!!.read(buffer, offset, maxInSpan)
                    } catch (error: IOException) {
                        closeSpanFile()
                        span = null
                        if (++spanFailures >= MAX_SPAN_READ_FAILURES) throw IOException("缓存文件读取失败（位置 $position），请重试", error)
                        continue
                    }
                if (count <= 0) {
                    closeSpanFile()
                    span = null
                    if (++spanFailures >= MAX_SPAN_READ_FAILURES) throw IOException("缓存片段不可读（位置 $position），请重试")
                    continue
                }
                position += count
                spanOffset += count
                bytesTransferred(count)
                return count
            }
        } finally {
            registeredAt?.let { demand.complete(it, background) }
        }
    }

    private fun checkCancellation() {
        if (session?.isRetired() == true || lease?.cancellation?.isCancelled == true) {
            throw InterruptedIOException("媒体读取已取消")
        }
    }

    private fun touchAccess(
        entryKey: String,
        covering: CacheSpan,
    ) {
        val now = System.nanoTime()
        if (covering.position == lastTouchPosition && now - lastTouchNs < TOUCH_INTERVAL_NS) return
        lastTouchNs = now
        lastTouchPosition = covering.position
        runCatching { cache.touchCachedSpan(entryKey, position) }
    }

    override fun getUri(): Uri? = uri

    override fun close() = releaseAll()

    private fun releaseAll() {
        closeSpanFile()
        span = null
        heldKey?.let { cache.keyGates.exit(it) }
        heldKey = null
        lease?.let { session?.releaseLease(it) }
        lease = null
        key = null
        uri = null
        if (transferring) {
            transferring = false
            transferEnded()
        }
    }

    private fun closeSpanFile() {
        spanFile?.let { runCatching { it.close() } }
        spanFile = null
    }

    private companion object {
        const val TOUCH_INTERVAL_NS = 1_000_000_000L
        const val MAX_SPAN_READ_FAILURES = 3

        fun saturatingAdd(
            left: Long,
            right: Long,
        ): Long = if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
    }
}
