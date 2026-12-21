package com.music2ktv.data.lyrics

import com.music2ktv.data.db.LyricsDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class LyricOffsetPersister(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val lock: Any,
    private val dao: LyricsDao,
    private val cache: LyricCacheStore,
    private val warnLog: (String, String) -> Unit,
    private val onCommitted: (Long, Long) -> Unit,
    private val onFailure: (Long) -> Unit,
) {
    private val songMutexes = HashMap<Long, SongMutexEntry>()
    private val songWriteJobs = HashMap<Long, Job>()
    private val pendingOffsets = HashMap<Long, MutableList<Long>>()

    private class SongMutexEntry {
        val mutex = Mutex()
        var users = 0
    }

    suspend fun <T> withSongMutex(
        songId: Long,
        block: suspend () -> T,
    ): T {
        val entry = synchronized(lock) { songMutexes.getOrPut(songId) { SongMutexEntry() }.also { it.users++ } }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(lock) {
                entry.users--
                if (entry.users == 0 && songMutexes[songId] === entry) songMutexes.remove(songId)
            }
        }
    }

    fun addDelta(
        songId: Long,
        deltaMs: Long,
    ) {
        synchronized(lock) { pendingOffsets.getOrPut(songId) { ArrayList() }.add(deltaMs) }
    }

    fun previewOffset(
        songId: Long,
        baseOffset: Long,
    ): Long = synchronized(lock) { applyDeltas(baseOffset, pendingOffsets[songId].orEmpty()) }

    fun pendingWrite(songId: Long): Job? = synchronized(lock) { songWriteJobs[songId] }

    fun enqueueOffsets(songId: Long) {
        enqueueSongWrite(songId) {
            withSongMutex(songId) {
                withContext(NonCancellable) { flushPendingOffsetsLocked(songId) }
            }
        }
    }

    fun enqueueSongWrite(
        songId: Long,
        onFailure: ((Exception) -> Unit)? = null,
        block: suspend () -> Unit,
    ) {
        val created =
            synchronized(lock) {
                val previous = songWriteJobs[songId]
                scope
                    .launch(ioDispatcher, start = CoroutineStart.LAZY) {
                        previous?.join()
                        try {
                            block()
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            warnLog("Lyrics", "db write failed for song=$songId: ${exception.javaClass.simpleName}")
                            onFailure?.invoke(exception)
                        } finally {
                            val self = currentCoroutineContext()[Job]
                            synchronized(lock) { if (songWriteJobs[songId] === self) songWriteJobs.remove(songId) }
                        }
                    }.also { songWriteJobs[songId] = it }
            }
        created.start()
    }

    suspend fun flushPendingOffsetsLocked(songId: Long): Long? {
        val deltas = synchronized(lock) { pendingOffsets.remove(songId)?.toList().orEmpty() }
        if (deltas.isEmpty()) return dao.getOffset(songId)
        try {
            val existing = dao.getOffset(songId)
            val committed = applyDeltas(existing ?: 0L, deltas)
            if (existing == null) dao.save(cache.omittedEntity(songId, 0, committed)) else dao.offset(songId, committed)
            synchronized(lock) { onCommitted(songId, previewOffset(songId, committed)) }
            return committed
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            synchronized(lock) {
                pendingOffsets.getOrPut(songId) { ArrayList() }.addAll(0, deltas)
                onFailure(songId)
            }
            throw exception
        }
    }

    companion object {
        fun applyDeltas(
            baseOffset: Long,
            deltas: List<Long>,
        ): Long {
            var offset = baseOffset.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
            for (delta in deltas) {
                val boundedDelta = delta.coerceIn(MIN_OFFSET_MS - MAX_OFFSET_MS, MAX_OFFSET_MS - MIN_OFFSET_MS)
                offset = (offset + boundedDelta).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
            }
            return offset
        }

        private const val MIN_OFFSET_MS = -30_000L
        private const val MAX_OFFSET_MS = 30_000L
    }
}
