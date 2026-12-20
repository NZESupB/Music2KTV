@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.datasource.DataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope

internal class SongPrefetcher(
    cache: PlaybackCache,
    auxStaggerDelayMs: Long = AUX_STAGGER_DELAY_MS,
    phase2ThresholdBytes: Long = PHASE2_STARTUP_THRESHOLD_BYTES,
    upstreamFor: (SourceCancellation) -> DataSource.Factory,
) {
    private val reader = PrefetchStreamReader(cache, upstreamFor)
    private val pump =
        PrefetchPump(
            cache,
            SingleStreamFetcher(cache, reader),
            ParallelRangeFetcher(cache, reader, auxStaggerDelayMs, phase2ThresholdBytes),
        )
    private val scheduler = PrefetchScheduler(pump::execute)

    val runningKey: String?
        get() = scheduler.runningKey

    fun isRunning(
        key: String,
        demand: PlaybackDemand? = null,
    ): Boolean = scheduler.isRunning(key, demand)

    fun start(
        scope: CoroutineScope,
        uri: String,
        key: String,
        contentBytes: Long,
        demand: PlaybackDemand,
        allowParallel: Boolean = false,
        onFinished: (String) -> Unit = {},
        onError: (String, String) -> Unit = { _, _ -> },
    ): CompletableDeferred<Unit> =
        scheduler.start(scope, PrefetchRequest(uri, key, contentBytes, demand, allowParallel, onFinished, onError, CompletableDeferred()))

    suspend fun cancelAllAndWait(keepPending: Boolean = false): Boolean = scheduler.cancelAllAndWait(keepPending)

    suspend fun cancelAndWait() {
        scheduler.cancelAllAndWait(keepPending = false)
    }

    suspend fun cancelKeysAndWait(keys: Collection<String>): Boolean = scheduler.cancelKeysAndWait(keys)

    fun requestCancel(key: String? = null) = scheduler.requestCancel(key)
}
