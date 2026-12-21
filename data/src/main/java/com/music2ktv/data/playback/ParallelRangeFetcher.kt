@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.datasource.cache.CacheSpan
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.data.source.SourceHttpException
import com.music2ktv.engine.io.ByteRange
import com.music2ktv.engine.io.ParallelRangePlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

internal class ParallelRangeFetcher(
    private val cache: PlaybackCache,
    private val reader: PrefetchStreamReader,
    private val auxStaggerDelayMs: Long,
    private val phase2ThresholdBytes: Long,
) {
    private class Round(
        val request: PrefetchRequest,
        val cancellation: SourceCancellation,
        val rangeIndex: ByteRangeIndex,
        val plan: ParallelRangePlan,
        val degraded: AtomicBoolean,
    ) {
        val preempted = AtomicBoolean(false)
        val phase2Gate = CompletableDeferred<Boolean>()
        val inFlight = AtomicLongArray(plan.allRanges.size)
        val positions =
            AtomicLongArray(plan.allRanges.size).apply {
                for (index in 0 until length()) set(index, -1L)
            }
    }

    suspend fun fetch(
        request: PrefetchRequest,
        cancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        plan: ParallelRangePlan,
        parallelDegraded: AtomicBoolean,
        onOpen: () -> Unit,
    ): PrefetchRoundOutcome {
        val primary = plan.primary
        val primaryHole = cache.lockWriteRange(request.key, primary.start, primary.length) ?: return PrefetchRoundOutcome.LOCK_MISS
        val roundCancellation = cancellation.createChild()
        val round = Round(request, roundCancellation, rangeIndex, plan, parallelDegraded)
        val primaryFailure = AtomicReference<Throwable?>(null)
        try {
            coroutineScope {
                launch(Dispatchers.IO) {
                    if (!round.phase2Gate.await() || !canRead(round)) return@launch
                    for ((index, range) in plan.auxiliaries.withIndex()) {
                        if (index > 0 && auxStaggerDelayMs > 0L) delay(auxStaggerDelayMs)
                        if (!canRead(round)) break
                        launch(Dispatchers.IO) { readAuxiliary(round, range, index + 1) }
                    }
                }
                try {
                    round.positions.set(0, primary.start)
                    readPrimary(round, onOpen)
                } catch (failure: Throwable) {
                    primaryFailure.set(failure)
                    round.phase2Gate.complete(false)
                    roundCancellation.cancel()
                } finally {
                    clearStream(round, 0)
                    round.phase2Gate.complete(false)
                    cache.unlockWriteRange(primaryHole)
                }
            }
        } finally {
            cancellation.detachChild(roundCancellation)
        }
        primaryFailure.get()?.let { throw it }
        return if (round.preempted.get()) PrefetchRoundOutcome.PREEMPTED else PrefetchRoundOutcome.COMPLETED
    }

    private fun readPrimary(
        round: Round,
        onOpen: () -> Unit,
    ) {
        val primary = round.plan.primary
        val holeEnd =
            round.plan.allRanges
                .last()
                .endExclusive
        var writeEnd = primary.endExclusive
        var continuationHole: CacheSpan? = null
        try {
            reader.read(
                request = round.request,
                cancellation = round.cancellation,
                start = primary.start,
                responseEnd = holeEnd,
                requestedRange = primary,
                fastStartLimitBytes = FAST_START_WINDOW_BYTES,
                markUpstreamFailure = true,
                shouldContinue = { !round.request.cancelled && !round.preempted.get() },
                writeEnd = { writeEnd },
                onOpen = onOpen,
                reserveBudget = { dataSource, written, want ->
                    round.inFlight.set(0, PrefetchStreamReader.uncommittedFor(dataSource, written))
                    if (!cache.enforceWriteBudget(totalInFlightBytes(round, want), round.request.key)) {
                        throw IOException("缓存空间不足：已占用 ${cache.usedBytes()} 字节超过上限，无法继续写入")
                    }
                    true
                },
                onProgress = { dataSource, position ->
                    round.positions.set(0, position)
                    val supportsRange = (dataSource as? RangeSupportAware)?.supportsRange
                    if (supportsRange == false) {
                        round.degraded.set(true)
                        if (round.phase2Gate.complete(false)) {
                            continuationHole = cache.lockWriteRange(round.request.key, primary.endExclusive, holeEnd - primary.endExclusive)
                            continuationHole?.let { writeEnd = it.position + it.length }
                        }
                    } else if (supportsRange == true && !round.phase2Gate.isCompleted && position - primary.start >= phase2ThresholdBytes) {
                        round.phase2Gate.complete(true)
                    }
                    if (round.request.demand.preemptionOutside(primary.start, position, round.rangeIndex) != null) {
                        round.preempted.set(true)
                        round.phase2Gate.complete(false)
                        round.cancellation.cancel()
                    }
                    !round.preempted.get()
                },
            )
        } catch (failure: PrefetchUpstreamException) {
            if (!failure.cancelled || !round.preempted.get()) throw failure.upstreamFailure
        } finally {
            continuationHole?.let(cache::unlockWriteRange)
        }
    }

    private suspend fun readAuxiliary(
        round: Round,
        range: ByteRange,
        streamIndex: Int,
    ) {
        var attempt = 0
        var cursor = range.start
        while (attempt <= AUX_MAX_RETRIES && cursor < range.endExclusive) {
            if (!canRead(round)) return
            val hole = cache.lockWriteRange(round.request.key, cursor, range.endExclusive - cursor) ?: return
            var retryableError: IOException? = null
            try {
                round.positions.set(streamIndex, cursor)
                try {
                    cursor =
                        reader.read(
                            request = round.request,
                            cancellation = round.cancellation,
                            start = cursor,
                            responseEnd = range.endExclusive,
                            fastStartLimitBytes = 0L,
                            markUpstreamFailure = true,
                            shouldContinue = { !round.request.cancelled && !round.preempted.get() },
                            reserveBudget = { dataSource, written, want ->
                                round.inFlight.set(streamIndex, PrefetchStreamReader.uncommittedFor(dataSource, written))
                                if (!cache.enforceWriteBudget(totalInFlightBytes(round, want), round.request.key)) {
                                    round.degraded.set(true)
                                    false
                                } else {
                                    true
                                }
                            },
                            onProgress = { dataSource, position ->
                                round.positions.set(streamIndex, position)
                                if ((dataSource as? RangeSupportAware)?.supportsRange == false) {
                                    round.degraded.set(true)
                                    false
                                } else if (isNeedOutsideAllActiveFrontiers(round)) {
                                    round.preempted.set(true)
                                    round.cancellation.cancel()
                                    false
                                } else {
                                    true
                                }
                            },
                        )
                } catch (failure: PrefetchUpstreamException) {
                    if (!failure.cancelled && round.preempted.get()) throw failure.upstreamFailure
                    if (!failure.cancelled || !round.preempted.get()) retryableError = failure.upstreamFailure
                }
            } catch (failure: Throwable) {
                round.cancellation.cancel()
                throw failure
            } finally {
                clearStream(round, streamIndex)
                cache.unlockWriteRange(hole)
            }
            val error = retryableError ?: return
            if (round.request.cancelled) return
            if (round.preempted.get()) throw error
            if (isRateLimitError(error) || attempt >= AUX_MAX_RETRIES) {
                round.degraded.set(true)
                return
            }
            attempt++
            cursor = cache.firstMissing(round.request.key, cursor, range.endExclusive) ?: return
            delay(AUX_RETRY_BACKOFF_MS)
        }
    }

    private fun canRead(round: Round): Boolean = !round.request.cancelled && !round.preempted.get() && !round.degraded.get()

    private fun clearStream(
        round: Round,
        streamIndex: Int,
    ) {
        round.inFlight.set(streamIndex, 0L)
        round.positions.set(streamIndex, -1L)
    }

    private fun totalInFlightBytes(
        round: Round,
        want: Long,
    ): Long {
        var total = want
        for (index in 0 until round.inFlight.length()) total += round.inFlight.get(index)
        return total
    }

    private fun isNeedOutsideAllActiveFrontiers(round: Round): Boolean {
        val unmet = round.request.demand.nextUnmetNeed(round.rangeIndex) ?: return false
        for (index in round.plan.allRanges.indices) {
            val position = round.positions.get(index)
            if (position >= 0L && unmet in round.plan.allRanges[index].start..(position + YIELD_LOOKAHEAD_BYTES)) return false
        }
        return true
    }

    private fun isRateLimitError(error: IOException): Boolean = (error as? SourceHttpException)?.statusCode.let { it == 429 || it == 503 }

    private companion object {
        const val AUX_MAX_RETRIES = 1
        const val AUX_RETRY_BACKOFF_MS = 400L
    }
}
