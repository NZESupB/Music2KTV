package com.music2ktv.engine.io

/** TV 与手机遥控器共用的播放控制参数。 */
object PlaybackControlDefaults {
    const val SEEK_STEP_MS = 5_000L
    const val LYRIC_OFFSET_STEP_MS = 100L
    const val VOCAL_CUT_ATTENUATED_STRENGTH = 0.75f
    const val VOCAL_CUT_FULL_STRENGTH = 1f
    const val SMB_DEFAULT_PORT = 445
    const val MAX_NICKNAME_LENGTH = 24
    const val MAX_SOURCE_NAME_LENGTH = 80
}
