package com.music2ktv.data.lyrics

import com.music2ktv.data.db.LyricsDao
import com.music2ktv.data.db.LyricsEntity
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricDocumentCodec
import com.music2ktv.engine.lyrics.LyricsCacheFormatException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class LyricCacheStore(
    private val dao: LyricsDao,
    private val isBlobTooBig: (Throwable) -> Boolean,
    private val warnLog: (String, String) -> Unit,
) {
    suspend fun readSafely(songId: Long): Pair<LyricsEntity?, Long> =
        try {
            val cached = dao.get(songId)
            cached to (cached?.offsetMs ?: 0L)
        } catch (exception: RuntimeException) {
            if (!isBlobTooBig(exception)) throw exception
            warnLog("Lyrics", "cache row exceeds CursorWindow for song=$songId; clearing documents")
            dao.clearDocuments(songId)
            null to (dao.getOffset(songId) ?: 0L)
        }

    suspend fun decodeSafely(
        songId: Long,
        cached: LyricsEntity,
        withSongLock: suspend (suspend () -> Unit) -> Unit,
    ): List<LyricDocument>? {
        if (cached.documents.isBlank()) return emptyList()
        return try {
            LyricDocumentCodec.decode(cached.documents)
        } catch (exception: LyricsCacheFormatException) {
            warnLog("Lyrics", "corrupt cache json for song=$songId: ${exception.javaClass.simpleName}")
            withSongLock {
                withContext(NonCancellable) { dao.clearDocuments(songId) }
            }
            null
        }
    }

    suspend fun decodeReusableSafely(
        songId: Long,
        cached: LyricsEntity?,
        fingerprint: String,
        withSongLock: suspend (suspend () -> Unit) -> Unit,
    ): List<LyricDocument>? {
        if (cached == null || cached.fingerprint != fingerprint || cached.documents.isBlank() || cached.documents == "[]") return null
        return decodeSafely(songId, cached, withSongLock)?.takeIf { it.isNotEmpty() }
    }

    fun isUsable(
        cached: LyricsEntity,
        fingerprint: String,
    ): Boolean =
        cached.documents.isNotBlank() && cached.fingerprint == fingerprint && System.currentTimeMillis() - cached.updatedAt < CACHE_TTL_MS

    suspend fun saveIfBounded(
        songId: Long,
        fingerprint: String,
        documents: List<LyricDocument>,
        selected: Int,
        offset: Long,
    ) {
        val encoded = LyricDocumentCodec.encode(documents)
        val entity =
            if (utf8ExceedsLimit(encoded, MAX_CACHE_JSON_BYTES)) {
                warnLog("Lyrics", "cache skipped for song=$songId: json exceeds $MAX_CACHE_JSON_BYTES bytes")
                omittedEntity(songId, selected, offset)
            } else {
                LyricsEntity(songId, fingerprint, encoded, selected, offset, System.currentTimeMillis())
            }
        dao.save(entity)
    }

    fun omittedEntity(
        songId: Long,
        selected: Int,
        offset: Long,
    ) = LyricsEntity(songId, "", "", selected, offset, 0L)

    companion object {
        const val MAX_CACHE_JSON_BYTES = 512 * 1024
        private const val CACHE_TTL_MS = 86_400_000L
    }
}

internal fun utf8ExceedsLimit(
    text: String,
    maxBytes: Int,
): Boolean {
    if (text.length > maxBytes) return true
    if (text.length * 3L <= maxBytes.toLong()) return false
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val character = text[index]
        when {
            character.code < 0x80 -> bytes += 1
            character.code < 0x800 -> bytes += 2
            Character.isHighSurrogate(character) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1]) -> {
                bytes += 4
                index++
            }
            else -> bytes += 3
        }
        if (bytes > maxBytes) return true
        index++
    }
    return false
}
