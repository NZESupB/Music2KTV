@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.music2ktv.data.library.Library
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.engine.io.CachedSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** Media3 加载线程使用，URI 只含数据库歌曲 id，凭据不会出现在播放地址里。 */
class SourceDataSource(
    private val library: Library,
    private val sources: SourceRepository,
    private val onRemoteBytesRead: ((Int) -> Unit)? = null,
) : BaseDataSource(true) {
    private var fs: SourceFs? = null
    private var source: CachedSource? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            val id = dataSpec.uri.lastPathSegment?.toLongOrNull() ?: throw IOException("无效歌曲地址")
            val song = runBlocking(Dispatchers.IO) { library.song(id) } ?: throw IOException("歌曲已被移除")
            val config = runBlocking(Dispatchers.IO) { sources.config(song.sourceId) }
            val fileSystem = sources.openFs(config, onRemoteBytesRead)
            fs = fileSystem
            source = CachedSource(fileSystem.openRandomAccess(song.path, song.size))
            if (dataSpec.position > song.size) throw IOException("播放位置超过文件长度")
            position = dataSpec.position
            remaining =
                if (dataSpec.length == C.LENGTH_UNSET.toLong()) song.size - position else minOf(dataSpec.length, song.size - position)
            uri = dataSpec.uri
            opened = true
            transferStarted(dataSpec)
            return remaining
        } catch (e: Exception) {
            close()
            if (e is IOException) throw e
            throw IOException("无法打开歌曲：${e.message}", e)
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val data = source?.readUpTo(position, minOf(length.toLong(), remaining).toInt()) ?: throw IOException("播放源未打开")
        if (data.isEmpty()) return C.RESULT_END_OF_INPUT
        data.copyInto(buffer, offset)
        position += data.size
        remaining -= data.size
        bytesTransferred(data.size)
        return data.size
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            fs?.close()
        } finally {
            fs = null
            source = null
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
