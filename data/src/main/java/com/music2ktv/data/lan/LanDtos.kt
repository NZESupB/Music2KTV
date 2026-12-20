package com.music2ktv.data.lan

import com.music2ktv.engine.io.PlaybackControlDefaults
import kotlinx.serialization.Serializable

@Serializable
data class LanErrorDto(
    val error: String,
    val code: String,
)

@Serializable
data class LanControlsDto(
    val seekStepMs: Long = PlaybackControlDefaults.SEEK_STEP_MS,
    val lyricOffsetStepMs: Long = PlaybackControlDefaults.LYRIC_OFFSET_STEP_MS,
    val vocalStrengths: List<Float> =
        listOf(PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH, PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH),
    val maxNicknameLength: Int = PlaybackControlDefaults.MAX_NICKNAME_LENGTH,
    val maxSourceNameLength: Int = PlaybackControlDefaults.MAX_SOURCE_NAME_LENGTH,
    val smbDefaultPort: Int = PlaybackControlDefaults.SMB_DEFAULT_PORT,
)

@Serializable
data class LanStateDto(
    val queueId: Long?,
    val title: String?,
    val artist: String?,
    val playing: Boolean,
    val buffering: Boolean,
    val downloadBytesPerSec: Long?,
    val downloadError: String?,
    val songBytes: Long,
    val cachedBytes: Long,
    val positionMs: Long,
    val durationMs: Long,
    val vocalCut: Boolean,
    val vocalStatus: String,
    val vocalStrength: Float,
    val error: String?,
    val lyricOffsetMs: Long,
    val downloadState: String,
    val downloadText: String,
    val controls: LanControlsDto,
)
