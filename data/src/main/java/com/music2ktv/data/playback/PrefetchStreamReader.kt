@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.data.source.SourceHttpException
import com.music2ktv.engine.io.ByteRange
import java.io.IOException
import java.io.InterruptedIOException

internal const val PHASE2_STARTUP_THRESHOLD_BYTES = 768L * 1024L
internal const val AUX_STAGGER_DELAY_MS = 120L

internal class PrefetchStreamReader(
    private val cache: PlaybackCache,
    private val upstreamFor: (SourceCancellation) -> DataSource.Factory,
) {
    fun read(
        request: PrefetchRequest,
        cancellation: SourceCancellation,
        start: Long,
        responseEnd: Long,
        fastStartLimitBytes: Long,
        requestedRange: ByteRange? = null,
        markUpstreamFailure: Boolean = false,
        shouldContinue: () -> Boolean = { !request.cancelled },
        writeEnd: () -> Long = { responseEnd },
        onOpen: () -> Unit = {},
        reserveBudget: (DataSource, Long, Long) -> Boolean = { dataSource, written, want ->
            if (!cache.enforceWriteBudget(uncommittedFor(dataSource, written) + want, request.key)) {
                throw IOException("缓存空间不足：已占用 ${cache.usedBytes()} 字节超过上限，无法继续写入")
            }
            true
        },
        onProgress: (DataSource, Long) -> Boolean = { _, _ -> true },
    ): Long {
        var commitNotified = false
        val dataSource =
            cache.createPrefetchDataSource(
                upstream = if (markUpstreamFailure) roundUpstream(cancellation) else upstreamFor(cancellation),
                fastStartLimitBytes = fastStartLimitBytes,
                onFragmentCommitted = {
                    commitNotified = true
                    request.demand.signalProgress()
                },
            )
        var position = start
        try {
            dataSource.open(buildPrefetchSpec(request, start, responseEnd, requestedRange))
            onOpen()
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (shouldContinue() && position < writeEnd()) {
                val want = minOf(buffer.size.toLong(), writeEnd() - position).toInt()
                if (!reserveBudget(dataSource, position - start, want.toLong())) break
                val read = dataSource.read(buffer, 0, want)
                if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                position += read
                if (!commitNotified && dataSource !is UncommittedCacheTracker) request.demand.signalProgress()
                if (!onProgress(dataSource, position)) break
            }
            return position
        } finally {
            dataSource.close()
        }
    }

    private fun buildPrefetchSpec(
        request: PrefetchRequest,
        start: Long,
        end: Long,
        range: ByteRange?,
    ): DataSpec =
        DataSpec
            .Builder()
            .setUri(android.net.Uri.parse(request.uri))
            .setKey(request.key)
            .setPosition(start)
            .setLength(end - start)
            .setCustomData(range)
            .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
            .build()

    private fun roundUpstream(cancellation: SourceCancellation): DataSource.Factory =
        DataSource.Factory {
            val upstream = upstreamFor(cancellation).createDataSource()
            object : DataSource by upstream, RangeSupportAware {
                override val supportsRange: Boolean?
                    get() = (upstream as? RangeSupportAware)?.supportsRange

                override fun open(dataSpec: DataSpec): Long = readUpstream { upstream.open(dataSpec) }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = readUpstream { upstream.read(buffer, offset, length) }

                private fun <T> readUpstream(block: () -> T): T =
                    try {
                        block()
                    } catch (error: IOException) {
                        throw PrefetchUpstreamException(error, cancellation.isCancelled && error !is SourceHttpException)
                    }
            }
        }

    companion object {
        private const val READ_CHUNK_BYTES = 64 * 1024

        fun uncommittedFor(
            dataSource: DataSource,
            written: Long,
        ): Long =
            (dataSource as? UncommittedCacheTracker)?.uncommittedBytes ?: if (written <= 0L) {
                0L
            } else {
                val remainder = written % PREFETCH_FRAGMENT_BYTES
                if (remainder == 0L) PREFETCH_FRAGMENT_BYTES else remainder
            }

        fun describeFailure(error: Exception): String =
            if (error is InterruptedIOException) {
                "下载被中断"
            } else {
                error.message?.takeIf { it.isNotBlank() }
                    ?: "下载失败（${error.javaClass.simpleName}）"
            }
    }
}

internal class PrefetchUpstreamException(
    val upstreamFailure: IOException,
    val cancelled: Boolean,
) : IOException(upstreamFailure.message, upstreamFailure)
