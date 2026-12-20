package com.music2ktv.data.playback

import com.music2ktv.data.db.SongEntity

data class PlaybackState(
    val queueId: Long? = null,
    val song: SongEntity? = null,
    val singer: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val downloadBytesPerSec: Long? = null,
    val cachedBytes: Long = 0L,
    val downloadError: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val sampledAtNs: Long = System.nanoTime(),
    val vocalCut: Boolean = false,
    val vocalStatus: String = "原唱",
    val vocalStrength: Float = 1f,
    val error: String? = null,
)

sealed interface CacheLimitOutcome {
    data class Applied(
        val droppedActive: Boolean,
    ) : CacheLimitOutcome

    data class Rejected(
        val reason: String,
    ) : CacheLimitOutcome
}
