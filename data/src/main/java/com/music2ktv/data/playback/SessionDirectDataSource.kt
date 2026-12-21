@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

internal class SessionDirectDataSource(
    private val session: PlaybackSession?,
    private val upstreamForLease: (SourceCancellation) -> DataSource.Factory,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var delegate: DataSource? = null
    private var lease: PlaybackSession.Lease? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        releaseLease()
        val acquired = session?.acquireLease()
        if (session != null && acquired == null) throw IOException("媒体会话已失效，拒绝重新打开：${dataSpec.uri}")
        lease = acquired
        val source =
            try {
                upstreamForLease(acquired?.cancellation ?: SourceCancellation()).createDataSource().also { created ->
                    listeners.forEach(created::addTransferListener)
                }
            } catch (error: Throwable) {
                releaseLease()
                throw error
            }
        delegate = source
        return try {
            source.open(dataSpec)
        } catch (error: Throwable) {
            runCatching { source.close() }.exceptionOrNull()?.let { if (it !== error) error.addSuppressed(it) }
            delegate = null
            releaseLease()
            throw error
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = requireNotNull(delegate) { "数据源未打开" }.read(buffer, offset, length)

    override fun getUri(): Uri? = delegate?.uri

    override fun close() {
        val source = delegate
        delegate = null
        val failure = runCatching { source?.close() }.exceptionOrNull()
        releaseLease()
        if (failure is IOException) throw failure
        if (failure != null) throw IOException(failure.message, failure)
    }

    private fun releaseLease() {
        lease?.let { session?.releaseLease(it) }
        lease = null
    }
}
