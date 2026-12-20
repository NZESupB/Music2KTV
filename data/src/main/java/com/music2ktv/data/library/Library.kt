package com.music2ktv.data.library

import android.database.sqlite.SQLiteException
import com.music2ktv.data.db.ArtistRow
import com.music2ktv.data.db.KnownSong
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.db.SongRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

class LibraryStorageException(
    cause: Throwable,
) : Exception("曲库存储操作失败", cause)

/** Room 实现的扫描写库接口。 */
class RoomSongStore(
    private val db: MusicDatabase,
) : SongStore {
    override suspend fun known(sourceId: Long): List<KnownSong> = db.songDao().known(sourceId)

    override suspend fun apply(
        upserts: List<SongEntity>,
        deletes: List<Long>,
    ) = db.songDao().apply(upserts, deletes)
}

data class FolderRow(
    val sourceId: Long,
    val sourceName: String,
    val path: String,
    val count: Int,
)

/** 曲库查询与已点队列。 */
class Library(
    private val db: MusicDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** 同时匹配歌名、歌手文本及拼音首字母，支持分页。 */
    fun search(
        query: String,
        limit: Int = 200,
        offset: Int = 0,
        artist: String? = null,
        sourceId: Long? = null,
        folder: String? = null,
    ): Flow<List<SongRow>> =
        db.songDao().search(
            normalizeQuery(query),
            query.trim().take(100),
            limit.coerceIn(1, 200),
            offset.coerceAtLeast(0),
            artist,
            sourceId,
            folder,
        )

    fun artists(): Flow<List<ArtistRow>> = db.songDao().artists()

    /** 按源内父目录分组，不触发网络或磁盘扫描。 */
    fun folders(): Flow<List<FolderRow>> =
        combine(db.songDao().paths(), db.sourceDao().observeAll()) { paths, sources ->
            val names = sources.associate { it.id to it.name }
            paths
                .groupingBy { it.sourceId to it.path.substringBeforeLast('/', "") }
                .eachCount()
                .map { (key, count) -> FolderRow(key.first, names[key.first].orEmpty(), key.second, count) }
                .sortedWith(compareBy({ it.sourceName }, { it.path }))
        }.flowOn(Dispatchers.Default)

    fun songCount(): Flow<Int> = db.songDao().observeCount()

    suspend fun song(id: Long): SongEntity? = db.songDao().get(id)

    fun queue(): Flow<List<QueueRow>> = db.queueDao().observe()

    suspend fun enqueueIfAbsent(
        songId: Long,
        singer: String? = null,
    ): Int? = withStorageErrors { db.queueDao().enqueueIfAbsent(songId, clock(), singer) }

    /** 点歌，返回排队位置（1 起）。 */
    suspend fun enqueue(
        songId: Long,
        singer: String? = null,
    ): Int = withStorageErrors { db.queueDao().enqueue(songId, singer, clock()) }

    suspend fun moveToTop(queueId: Long) = withStorageErrors { db.queueDao().moveToTop(queueId) }

    suspend fun removeFromQueue(queueId: Long) = withStorageErrors { db.queueDao().delete(queueId) }

    private suspend fun <T> withStorageErrors(action: suspend () -> T): T =
        try {
            action()
        } catch (error: SQLiteException) {
            throw LibraryStorageException(error)
        }

    companion object {
        fun normalizeQuery(query: String): String = query.filter { it.isLetterOrDigit() && it.code < 128 }.uppercase()
    }
}
