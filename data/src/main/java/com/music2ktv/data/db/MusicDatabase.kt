package com.music2ktv.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [SourceEntity::class, SongEntity::class, QueueItemEntity::class, LyricsEntity::class],
    version = 3,
    exportSchema = true,
)
abstract class MusicDatabase : RoomDatabase() {
    abstract fun sourceDao(): SourceDao

    abstract fun songDao(): SongDao

    abstract fun queueDao(): QueueDao

    abstract fun lyricsDao(): LyricsDao

    companion object {
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS lyrics_cache (songId INTEGER NOT NULL PRIMARY KEY, fingerprint TEXT NOT NULL, documents TEXT NOT NULL, selected INTEGER NOT NULL, offsetMs INTEGER NOT NULL, updatedAt INTEGER NOT NULL, FOREIGN KEY(songId) REFERENCES song(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
                    )
                    db.execSQL("CREATE TABLE IF NOT EXISTS template (id TEXT NOT NULL PRIMARY KEY, json TEXT NOT NULL)")
                }
            }

        /** 移除已废弃的用户模板表，保留曲库、数据源、队列与歌词缓存，不做破坏性迁移。 */
        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("DROP TABLE IF EXISTS template")
                }
            }

        fun create(context: Context): MusicDatabase =
            Room
                .databaseBuilder(context, MusicDatabase::class.java, "music2ktv.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
    }
}
