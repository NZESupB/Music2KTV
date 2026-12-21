@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import com.music2ktv.engine.io.ParallelRangePlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

internal class PrefetchPump(
    private val cache: PlaybackCache,
    private val singleStream: SingleStreamFetcher,
    private val parallelRanges: ParallelRangeFetcher,
) {
    suspend fun execute(
        request: PrefetchRequest,
        cancellation: SourceCancellation,
        isStopped: () -> Boolean,
    ) {
        if (request.cancelled || isStopped()) {
            request.ready.completeExceptionally(CancellationException("prefetch cancelled"))
            return
        }
        val cancelledNow = { request.cancelled || isStopped() }
        if (!cache.keyGates.enter(request.key, KEY_ENTRY_TIMEOUT_MS, cancelledNow)) {
            if (cancelledNow()) {
                request.ready.completeExceptionally(CancellationException("prefetch cancelled"))
                return
            }
            fail(request, "该曲缓存正在维护，暂时无法下载，请稍后重试")
            return
        }
        try {
            pump(request, cancellation, isStopped)
        } catch (error: CancellationException) {
            if (!request.ready.isCompleted) request.ready.completeExceptionally(error)
            throw error
        } catch (error: InterruptedException) {
            if (!request.ready.isCompleted) request.ready.completeExceptionally(CancellationException("prefetch interrupted"))
        } catch (error: Exception) {
            if (!request.ready.isCompleted) request.ready.completeExceptionally(error)
            if (!request.cancelled) {
                val message = PrefetchStreamReader.describeFailure(error)
                request.demand.fail(message)
                request.onError(request.key, message)
            }
        } finally {
            cache.keyGates.exit(request.key)
        }
    }

    private suspend fun pump(
        request: PrefetchRequest,
        cancellation: SourceCancellation,
        isStopped: () -> Boolean,
    ) {
        val rangeIndex = cache.rangeIndexOf(request.key)
        var opened = false
        var failure: String? = null
        var lockMisses = 0
        val parallelDegraded = AtomicBoolean(false)
        val onOpen = {
            opened = true
            request.ready.complete(Unit)
            Unit
        }
        try {
            while (!request.cancelled) {
                cache.drainPendingEvictions(excludeKey = request.key)
                val target = request.demand.nextTarget(rangeIndex) ?: break
                if (target >= request.contentBytes) break
                val stopAt = minOf(cache.nextCachedSpanStart(request.key, target) ?: request.contentBytes, request.contentBytes)
                if (stopAt <= target) break
                val plan = ParallelRangePlanner.plan(target, stopAt, request.allowParallel && !parallelDegraded.get())
                val outcome =
                    if (plan.isParallel) {
                        parallelRanges.fetch(request, cancellation, rangeIndex, plan, parallelDegraded, onOpen)
                    } else {
                        singleStream.fetch(request, cancellation, rangeIndex, target, stopAt, onOpen)
                    }
                if (outcome == PrefetchRoundOutcome.LOCK_MISS) {
                    if (cache.firstMissing(request.key, target, request.contentBytes) != target) continue
                    if (++lockMisses >= MAX_LOCK_ATTEMPTS) {
                        failure = "缓存写入窗口被占用（位置 $target）"
                        break
                    }
                    delay(LOCK_RETRY_MS)
                    continue
                }
                lockMisses = 0
                if (request.cancelled) break
                request.demand.signalProgress()
                if (!cache.drainPendingEvictions(excludeKey = request.key)) {
                    failure = "缓存空间不足：已占用超过上限，无法继续写入"
                    break
                }
                if (outcome == PrefetchRoundOutcome.PREEMPTED) continue
                if (cache.firstMissing(request.key, target, request.contentBytes) == target) {
                    failure = "下载未返回数据（位置 $target）"
                    break
                }
            }
        } catch (error: InterruptedException) {
            failure = if (request.cancelled) null else "下载被中断"
        } catch (error: CancellationException) {
            if (!request.cancelled) throw error
        } catch (error: Exception) {
            failure = PrefetchStreamReader.describeFailure(error)
        }
        if (!opened) {
            if (failure != null) request.ready.completeExceptionally(IOException(failure)) else request.ready.complete(Unit)
        }
        if (request.cancelled || isStopped()) {
            if (!cache.keyGates.isMaintenanceWindow()) cache.drainPendingEvictions(excludeKey = null)
            return
        }
        if (failure != null) {
            if (!cache.keyGates.isMaintenanceWindow()) cache.drainPendingEvictions(excludeKey = request.key)
            request.demand.fail(failure)
            request.onError(request.key, failure)
            return
        }
        if (!cache.drainPendingEvictions(excludeKey = request.key)) {
            fail(request, "缓存空间不足：已占用超过上限，无法继续写入")
        } else if (cache.isFullyCached(request.key, request.contentBytes)) {
            request.demand.signalProgress()
            request.onFinished(request.key)
            request.demand.finish()
        } else {
            fail(request, "缓存未完整提交")
        }
    }

    private fun fail(
        request: PrefetchRequest,
        message: String,
    ) {
        if (request.cancelled) {
            request.ready.completeExceptionally(CancellationException("prefetch cancelled"))
        } else {
            request.ready.completeExceptionally(IOException(message))
            request.demand.fail(message)
            request.onError(request.key, message)
        }
    }

    private companion object {
        const val MAX_LOCK_ATTEMPTS = 20
        const val LOCK_RETRY_MS = 25L
    }
}
