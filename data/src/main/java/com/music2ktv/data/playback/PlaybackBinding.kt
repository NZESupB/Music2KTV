@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.MediaItem

internal const val READER_CLOSE_TIMEOUT_MS = 5_000L
internal const val MAX_MAINTENANCE_ATTEMPTS = 4

internal sealed interface ModeSwitchOutcome {
    data object Switched : ModeSwitchOutcome

    data object MediaChanged : ModeSwitchOutcome

    data class Failed(
        val reason: String,
    ) : ModeSwitchOutcome
}

internal data class MediaBinding(
    val media: MediaItem,
    val uri: String,
    val cacheKey: String?,
    val contentBytes: Long,
    val mode: DataSourceMode,
    val parallelEligible: Boolean,
    val epoch: Long,
)

internal enum class DataSourceMode {
    Cached,
    Direct,
}
