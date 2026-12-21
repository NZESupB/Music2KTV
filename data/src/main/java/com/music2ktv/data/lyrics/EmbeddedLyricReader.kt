package com.music2ktv.data.lyrics

import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.ports.AudioByteCache
import com.music2ktv.data.source.FsPaths
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceReadIntent
import com.music2ktv.engine.io.RandomAccessSource
import com.music2ktv.engine.io.SongCacheKey
import com.music2ktv.engine.tags.AudioTags
import com.music2ktv.engine.tags.TagReader

internal class EmbeddedLyricReader(
    private val openTagFs: suspend (SongEntity) -> SourceFs,
    private val playbackCache: AudioByteCache?,
) {
    suspend fun read(song: SongEntity): AudioTags {
        val fileName = song.path.substringAfterLast('/')
        val cache = playbackCache
        if (cache != null && song.size > 0L) {
            val cacheKey = SongCacheKey.keyFor(song.id, song.size, song.modifiedMs)
            val cacheOnly =
                object : RandomAccessSource {
                    override val length: Long get() = song.size

                    override fun read(
                        position: Long,
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        FsPaths.checkRead(position, buffer.size, offset, length)
                        if (length == 0) return 0
                        if (position >= song.size) return -1
                        val want = minOf(length.toLong(), song.size - position).toInt()
                        val bytes = cache.readCachedRange(cacheKey, position, want) ?: throw CacheMissException()
                        bytes.copyInto(buffer, offset)
                        return bytes.size
                    }
                }
            val cachedTags =
                try {
                    cacheOnly.use { TagReader.read(it, fileName) }
                } catch (_: CacheMissException) {
                    null
                }
            if (cachedTags != null) return cachedTags
        }
        return openTagFs(song).use { fs ->
            fs.openRandomAccess(song.path, song.size, SourceReadIntent.METADATA).use { TagReader.read(it, fileName) }
        }
    }

    private class CacheMissException : RuntimeException()
}
