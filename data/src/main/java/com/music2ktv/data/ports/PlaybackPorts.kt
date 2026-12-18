package com.music2ktv.data.ports

import com.music2ktv.data.db.SongEntity
import kotlinx.coroutines.flow.Flow

interface AudioByteCache {
    fun readCachedRange(
        key: String,
        offset: Long,
        length: Int,
    ): ByteArray?

    fun isActiveKey(key: String?): Boolean

    fun awaitCachedRange(
        key: String,
        offset: Long,
        length: Int,
        timeoutMs: Long,
    ): ByteArray?
}

interface PlaybackTrackSource {
    val tracks: Flow<SongEntity?>

    fun currentTrack(): SongEntity?
}
