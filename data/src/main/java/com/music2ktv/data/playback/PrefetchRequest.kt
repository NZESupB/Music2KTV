package com.music2ktv.data.playback

import kotlinx.coroutines.CompletableDeferred

internal class PrefetchRequest(
    val uri: String,
    val key: String,
    val contentBytes: Long,
    val demand: PlaybackDemand,
    val allowParallel: Boolean,
    val onFinished: (String) -> Unit,
    val onError: (String, String) -> Unit,
    val ready: CompletableDeferred<Unit>,
) {
    @Volatile
    var cancelled = false
}

internal enum class PrefetchRoundOutcome {
    COMPLETED,
    LOCK_MISS,
    PREEMPTED,
}
