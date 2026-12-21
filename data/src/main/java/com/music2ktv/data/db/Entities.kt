package com.music2ktv.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class SourceType { LOCAL, WEBDAV, SMB }

/**
 * 数据源。[location] 含义随类型：本地为根目录绝对路径，WebDAV 为目录 URL，SMB 为主机名。
 * 密码只以 [encryptedPassword]（Keystore AES-GCM）形式落库。
 */
@Entity(tableName = "source")
data class SourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: SourceType,
    val name: String,
    val location: String,
    val port: Int? = null,
    val share: String? = null,
    val subPath: String? = null,
    val username: String? = null,
    val encryptedPassword: String? = null,
    val domain: String? = null,
    val createdAt: Long,
    val lastScanAt: Long? = null,
    val lastScanError: String? = null,
)

@Entity(
    tableName = "song",
    foreignKeys = [ForeignKey(SourceEntity::class, ["id"], ["sourceId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["sourceId", "path"], unique = true), Index("titleInitials"), Index("artistInitials"), Index("addedAt")],
)
data class SongEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceId: Long,
    /** 源内相对路径。 */
    val path: String,
    val size: Long,
    val modifiedMs: Long,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMs: Long?,
    /** `MP3` / `FLAC`。 */
    val format: String,
    /** 标题、歌手拼音首字母（大写），用于遥控器首字母点歌。 */
    val titleInitials: String,
    val artistInitials: String,
    /** 内嵌歌词（USLT/SYLT/Vorbis LYRICS）是否存在；正文在播放时按需读取。 */
    val hasLyrics: Boolean,
    val coverOffset: Long?,
    val coverLength: Int?,
    val coverMime: String?,
    val addedAt: Long,
)

data class KnownSong(
    val id: Long,
    val path: String,
    val size: Long,
    val modifiedMs: Long,
    val addedAt: Long,
)

@Entity(
    tableName = "queue_item",
    foreignKeys = [ForeignKey(SongEntity::class, ["id"], ["songId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("songId"), Index("sortKey")],
)
data class QueueItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songId: Long,
    /** 点歌人昵称；遥控器点歌为空。 */
    val singer: String?,
    /** 升序即播放顺序；置顶取当前最小值减一。 */
    val sortKey: Long,
    val addedAt: Long,
)

/** 列表展示用：歌曲 + 所属数据源。 */
data class SongRow(
    val id: Long,
    val title: String,
    val artist: String?,
    val durationMs: Long?,
    val format: String,
    val hasLyrics: Boolean,
    @ColumnInfo(name = "sourceName") val sourceName: String,
    @ColumnInfo(name = "sourceType") val sourceType: SourceType,
)

data class QueueRow(
    val queueId: Long,
    val songId: Long,
    val title: String,
    val artist: String?,
    val durationMs: Long?,
    val singer: String?,
)

data class SourceSongCount(
    val sourceId: Long,
    val count: Int,
)

@Entity(
    tableName = "lyrics_cache",
    foreignKeys = [ForeignKey(SongEntity::class, ["id"], ["songId"], onDelete = ForeignKey.CASCADE)],
)
data class LyricsEntity(
    @PrimaryKey val songId: Long,
    val fingerprint: String,
    val documents: String,
    val selected: Int = 0,
    val offsetMs: Long = 0,
    val updatedAt: Long,
)

data class ArtistRow(
    val name: String,
    val count: Int,
)

data class SongPath(
    val sourceId: Long,
    val path: String,
)
