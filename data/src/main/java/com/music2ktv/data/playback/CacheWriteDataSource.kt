@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import com.music2ktv.data.source.RangeSupportAware
import java.io.IOException

internal interface UncommittedCacheTracker {
    val uncommittedBytes: Long
}

internal class CacheWriteDataSource(
    private val upstream: DataSource,
    private val cache: Cache,
    private val fastStartLimitBytes: Long,
    private val onFragmentCommitted: (() -> Unit)?,
) : DataSource,
    UncommittedCacheTracker,
    RangeSupportAware {
    private var baseSpec: DataSpec? = null
    private var sink: CacheDataSink? = null
    private var currentFragmentLimit = PREFETCH_FRAGMENT_BYTES
    private var fragmentWritten = 0L
    private var currentPosition = 0L
    private var bytesRemaining = 0L
    private var totalWritten = 0L
    private var uri: Uri? = null
    private var opened = false

    override val uncommittedBytes: Long get() = if (opened && sink != null) fragmentWritten else 0L

    override val supportsRange: Boolean? get() = (upstream as? RangeSupportAware)?.supportsRange

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        baseSpec = dataSpec
        currentPosition = dataSpec.position
        totalWritten = 0L
        fragmentWritten = 0L
        sink = null
        bytesRemaining = upstream.open(dataSpec)
        opened = true
        return bytesRemaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length else minOf(bytesRemaining, length.toLong()).toInt()
        val count = upstream.read(buffer, offset, want)
        if (count == C.RESULT_END_OF_INPUT) {
            bytesRemaining = 0L
            return C.RESULT_END_OF_INPUT
        }
        if (count > 0) {
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= count
            writeToFragments(buffer, offset, count)
        }
        return count
    }

    private fun writeToFragments(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val spec = baseSpec ?: throw IOException("回填数据源未打开")
        var consumed = 0
        while (consumed < length) {
            if (sink == null) {
                val fragmentLimit = if (totalWritten < fastStartLimitBytes) FAST_START_FRAGMENT_BYTES else PREFETCH_FRAGMENT_BYTES
                val specLength =
                    if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                        fragmentLimit
                    } else {
                        minOf(fragmentLimit, bytesRemaining + (length - consumed).toLong())
                    }
                val created = CacheDataSink(cache, fragmentLimit)
                created.open(
                    spec
                        .buildUpon()
                        .setPosition(currentPosition)
                        .setLength(specLength)
                        .setFlags(spec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                        .build(),
                )
                sink = created
                currentFragmentLimit = fragmentLimit
                fragmentWritten = 0L
            }
            val space = (currentFragmentLimit - fragmentWritten).coerceAtLeast(1L)
            val chunk = minOf((length - consumed).toLong(), space).toInt()
            sink!!.write(buffer, offset + consumed, chunk)
            consumed += chunk
            fragmentWritten += chunk
            currentPosition += chunk
            totalWritten += chunk
            if (fragmentWritten >= currentFragmentLimit) {
                val toCommit = sink
                sink = null
                fragmentWritten = 0L
                toCommit?.close()
                onFragmentCommitted?.invoke()
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        var failure: Throwable? = null
        var committedTail = false
        try {
            if (opened) {
                val pending = sink
                sink = null
                if (pending != null) {
                    val hadBytes = fragmentWritten > 0L
                    fragmentWritten = 0L
                    pending.close()
                    committedTail = hadBytes
                }
            }
        } catch (error: Throwable) {
            failure = error
        }
        try {
            upstream.close()
        } catch (error: Throwable) {
            if (failure == null) {
                failure = error
            } else if (failure !== error) {
                failure.addSuppressed(error)
            }
        }
        baseSpec = null
        opened = false
        totalWritten = 0L
        fragmentWritten = 0L
        uri = null
        if (committedTail) onFragmentCommitted?.invoke()
        failure?.let { throw it }
    }
}
