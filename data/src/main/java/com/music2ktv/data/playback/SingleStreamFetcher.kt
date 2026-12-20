@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

internal class SingleStreamFetcher(
    private val cache: PlaybackCache,
    private val reader: PrefetchStreamReader,
) {
    fun fetch(
        request: PrefetchRequest,
        cancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        target: Long,
        stopAt: Long,
        onOpen: () -> Unit,
    ): PrefetchRoundOutcome {
        val hole = cache.lockWriteRange(request.key, target, stopAt - target) ?: return PrefetchRoundOutcome.LOCK_MISS
        try {
            reader.read(
                request = request,
                cancellation = cancellation,
                start = target,
                responseEnd = stopAt,
                fastStartLimitBytes = FAST_START_WINDOW_BYTES,
                onOpen = onOpen,
                onProgress = { _, position -> request.demand.preemptionOutside(target, position, rangeIndex) == null },
            )
        } finally {
            cache.unlockWriteRange(hole)
        }
        return PrefetchRoundOutcome.COMPLETED
    }
}
