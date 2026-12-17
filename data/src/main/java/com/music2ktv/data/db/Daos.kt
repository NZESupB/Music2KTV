package com.music2ktv.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import com.music2ktv.data.library.KnownSong
import kotlinx.coroutines.flow.Flow

@Dao
interface SourceDao {
    @Query("SELECT * FROM source ORDER BY createdAt")
    fun observeAll(): Flow<List<SourceEntity>>

    @Query("SELECT * FROM source WHERE id = :id")
    suspend fun get(id: Long): SourceEntity?

    @Insert
    suspend fun insert(source: SourceEntity): Long

    @Update
    suspend fun update(source: SourceEntity)

    @Query("DELETE FROM source WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE source SET lastScanAt = :at, lastScanError = :error WHERE id = :id")
    suspend fun updateScanResult(
        id: Long,
        at: Long,
        error: String?,
    )

    @Query("SELECT sourceId, COUNT(*) AS count FROM song GROUP BY sourceId")
    fun observeSongCounts(): Flow<List<SourceSongCount>>
}

@Dao
interface SongDao {
    @Query("SELECT * FROM song WHERE id = :id")
    suspend fun get(id: Long): SongEntity?

    @Query("SELECT id, path, size, modifiedMs, addedAt FROM song WHERE sourceId = :sourceId")
    suspend fun known(sourceId: Long): List<KnownSong>

    @Upsert
    suspend fun upsert(songs: List<SongEntity>)

    @Query("DELETE FROM song WHERE id IN (:ids)")
    suspend fun delete(ids: List<Long>)

    /** 连接信息变化时旧路径全部失效，清空该源歌曲；队列项按外键级联删除。 */
    @Query("DELETE FROM song WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: Long)

    @Transaction
    suspend fun apply(
        upserts: List<SongEntity>,
        deletes: List<Long>,
    ) {
        if (upserts.isNotEmpty()) upsert(upserts)
        // SQLite 变量上限 999，分批删除
        deletes.chunked(500).forEach { delete(it) }
    }

    /**
     * 首字母搜索：标题或歌手首字母以 [prefix] 开头的优先，其次标题首字母包含 [prefix]。
     * [prefix] 为空时按标题排序返回全部。
     */
    @Query(
        """
        SELECT s.id, s.title, s.artist, s.durationMs, s.format, s.hasLyrics, src.name AS sourceName, src.type AS sourceType
        FROM song s JOIN source src ON src.id = s.sourceId
        WHERE (:artist IS NULL OR COALESCE(s.artist, '') = :artist)
          AND (:sourceId IS NULL OR s.sourceId = :sourceId)
          AND (:folder IS NULL OR (substr(s.path, 1, length(:folder)) = :folder
               AND instr(substr(s.path, length(:folder) + 1), '/') = 0))
          AND (:text = '' OR (:prefix != '' AND (s.titleInitials LIKE :prefix || '%' OR s.artistInitials LIKE :prefix || '%'
              OR s.titleInitials LIKE '%' || :prefix || '%'))
              OR instr(lower(s.title), lower(:text)) > 0 OR instr(lower(COALESCE(s.artist, '')), lower(:text)) > 0)
        ORDER BY (s.titleInitials LIKE :prefix || '%') DESC, (s.artistInitials LIKE :prefix || '%') DESC, s.titleInitials, s.title
        LIMIT :limit OFFSET :offset
        """,
    )
    fun search(
        prefix: String,
        text: String,
        limit: Int,
        offset: Int,
        artist: String?,
        sourceId: Long?,
        folder: String?,
    ): Flow<List<SongRow>>

    @Query("SELECT COALESCE(artist, '') AS name, COUNT(*) AS count FROM song GROUP BY COALESCE(artist, '') ORDER BY artistInitials, name")
    fun artists(): Flow<List<ArtistRow>>

    @Query("SELECT sourceId, path FROM song ORDER BY sourceId, path")
    fun paths(): Flow<List<SongPath>>

    @Query("SELECT COUNT(*) FROM song")
    fun observeCount(): Flow<Int>
}

@Dao
interface QueueDao {
    @Query(
        """
        SELECT q.id AS queueId, s.id AS songId, s.title, s.artist, s.durationMs, q.singer
        FROM queue_item q JOIN song s ON s.id = q.songId
        ORDER BY q.sortKey, q.id
        """,
    )
    fun observe(): Flow<List<QueueRow>>

    @Insert
    suspend fun insert(item: QueueItemEntity): Long

    @Query("SELECT MAX(sortKey) FROM queue_item")
    suspend fun maxSortKey(): Long?

    @Query("SELECT MIN(sortKey) FROM queue_item")
    suspend fun minSortKey(): Long?

    @Query("SELECT COUNT(*) FROM queue_item")
    suspend fun count(): Int

    @Query("UPDATE queue_item SET sortKey = :sortKey WHERE id = :id")
    suspend fun updateSortKey(
        id: Long,
        sortKey: Long,
    )

    @Query("DELETE FROM queue_item WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT EXISTS(SELECT 1 FROM queue_item WHERE songId = :songId)")
    suspend fun containsSong(songId: Long): Boolean

    @Transaction
    suspend fun enqueueIfAbsent(
        songId: Long,
        now: Long,
    ): Int? = if (containsSong(songId)) null else enqueue(songId, null, now)

    /** 追加到队尾，返回 1 起的排队位置。 */
    @Transaction
    suspend fun enqueue(
        songId: Long,
        singer: String?,
        now: Long,
    ): Int {
        insert(QueueItemEntity(songId = songId, singer = singer, sortKey = (maxSortKey() ?: 0) + 1, addedAt = now))
        return count()
    }

    @Transaction
    suspend fun moveToTop(id: Long) {
        updateSortKey(id, (minSortKey() ?: 0) - 1)
    }
}

@Dao
interface LyricsDao {
    @Query("SELECT * FROM lyrics_cache WHERE songId = :id")
    suspend fun get(id: Long): LyricsEntity?

    @Query("SELECT offsetMs FROM lyrics_cache WHERE songId = :id")
    suspend fun getOffset(id: Long): Long?

    @Upsert
    suspend fun save(entity: LyricsEntity)

    @Query("UPDATE lyrics_cache SET fingerprint = '', documents = '', selected = 0, updatedAt = 0 WHERE songId = :id")
    suspend fun clearDocuments(id: Long)

    @Query("UPDATE lyrics_cache SET offsetMs = :offset WHERE songId = :id")
    suspend fun offset(
        id: Long,
        offset: Long,
    )

    @Query("UPDATE lyrics_cache SET selected = :selected WHERE songId = :id")
    suspend fun select(
        id: Long,
        selected: Int,
    )
}
