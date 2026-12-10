@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheSpan
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.data.source.WebDavHttpException
import com.music2ktv.engine.io.ByteRange
import com.music2ktv.engine.io.ParallelRangePlan
import com.music2ktv.engine.io.ParallelRangePlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/**
 * 缓存回填：单一**网络读取 owner**，按 [PlaybackDemand] 的字节需求把歌曲写入 Media3 磁盘缓存。
 *
 * **所有权**：任一未缓存字节范围只由本任务取一次。播放器侧没有网络路径（见 `PlaybackCache`
 * 的只读 `CacheReadDataSource`），它读到未提交字节时只登记需求并等待。
 *
 * **两阶段并发长流（WebDAV）**：
 * - 阶段 1（起播冲刺）：Stream 0 从需求位置独占启动，前 1MiB 采用 64KiB 即时 commit 压低首播延迟；
 * - 阶段 2（并发加速）：Stream 0 确认服务端支持 206 且达到起播门限（768KiB）后，错峰 120ms 启动
 *   其余互不重叠的辅助长流，各自通过 `SimpleCache` 独立 hole 锁直接落盘；
 * - 全部子流归属同一 owner、同一 `keyGates` 与结构化 `coroutineScope`，遇 429/503/网络波动自动
 *   静默降级为单流，绝不破坏单一所有权与安全取消契约。
 */
internal class SongPrefetcher(
    private val cache: PlaybackCache,
    private val auxStaggerDelayMs: Long = AUX_STAGGER_DELAY_MS,
    private val phase2ThresholdBytes: Long = PHASE2_STARTUP_THRESHOLD_BYTES,
    private val upstreamFor: (SourceCancellation) -> DataSource.Factory,
) {
    private class Request(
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

    private enum class RoundOutcome {
        COMPLETED,
        LOCK_MISS,
        PREEMPTED,
    }

    private val lock = Any()

    private var scope: CoroutineScope? = null
    private var active: Request? = null
    private var activeJob: Job? = null
    private var activeCancellation: SourceCancellation? = null
    private var pending: Request? = null
    private var stopAll = false

    /**
     * 全局排空进行中（[cancelAllAndWait] 内）：此期间登记的请求只排队、不启动，也不被 completion 偷启，
     * 由排空结束统一交接。这是“关闭准入后原子捕获并取消/等待**现存全部** owner”的前提。
     */
    private var draining = false

    /** 正在回填的 key；null 表示没有回填。 */
    val runningKey: String?
        get() = synchronized(lock) { if (activeJob?.isActive == true) active?.key else null }

    /** 当前 writer 正在取的起始字节（最早未满足需求）；null 表示没有写入。 */
    val runningStart: Long?
        get() = synchronized(lock) { if (activeJob?.isActive == true) active?.let { runningTarget } else null }

    @Volatile
    private var runningTarget: Long? = null

    /**
     * 是否已有能服务**这同一个需求协调器**的 owner 在跑。
     *
     * 只看 key 不够：同一 key 重播/重建媒体会新建 [PlaybackDemand]，旧的 owner（已注定终态或在取消中）
     * 仍会占住 key，使新 demand 永远没人登记。因此必须同时匹配 demand 身份且非终态。
     */
    fun isRunning(
        key: String,
        demand: PlaybackDemand? = null,
    ): Boolean =
        synchronized(lock) {
            val running = activeJob
            val current = active
            running != null &&
                running.isActive &&
                current?.key == key &&
                (demand == null || current.demand === demand) &&
                !current.cancelled &&
                !current.demand.isFinished() &&
                !stopAll
        }

    /**
     * 启动/维持回填，返回准备好接收需求的首个 open 信号。
     * 旧 owner 仍在（含"正在取消"）时，最新请求登记为 pending 交接给它——恢复请求不会被吞掉。
     */
    fun start(
        scope: CoroutineScope,
        uri: String,
        key: String,
        contentBytes: Long,
        demand: PlaybackDemand,
        allowParallel: Boolean = false,
        onFinished: (key: String) -> Unit = {},
        onError: (key: String, message: String) -> Unit = { _, _ -> },
    ): CompletableDeferred<Unit> {
        val request = Request(uri, key, contentBytes, demand, allowParallel, onFinished, onError, CompletableDeferred())
        var cancelToTrigger: SourceCancellation? = null
        var supersededPending: Request? = null
        synchronized(lock) {
            this.scope = scope
            val current = active
            val running = activeJob
            val reusable =
                running != null &&
                    running.isActive &&
                    current != null &&
                    current.key == key &&
                    current.demand === demand &&
                    !current.cancelled &&
                    !current.demand.isFinished() &&
                    !draining
            stopAll = false
            if (reusable && pending == null) {
                return current.ready
            }
            if (running != null && running.isActive) {
                // 旧请求即将被替换：先记录被替换的 pending，锁外终结，绝不留下悬挂等待者
                supersededPending = pending
                pending = request
                // 只有同一个需求协调器、同一份媒体身份且非终态的 owner 可被复用。同 key 的新 demand（重播/重建）
                // 必须换掉旧 owner：否则旧 owner 已注定终态，新 demand 永远没人登记。
                if (!reusable) {
                    current?.let { it.cancelled = true }
                    cancelToTrigger = activeCancellation
                }
            } else {
                supersededPending = pending
                pending = null
                if (draining) {
                    // 全局排空进行中：只排队，不启动（绝不让 completion 在排空期间偷启动未等待的 writer）
                    pending = request
                } else {
                    launch(scope, request)
                }
            }
        }
        supersededPending?.ready?.completeExceptionally(CancellationException("回填请求已被新请求取代"))
        cancelToTrigger?.cancel()
        return request.ready
    }

    /** 必须在持有 [lock] 时调用。 */
    private fun launch(
        scope: CoroutineScope,
        request: Request,
    ) {
        val cancellation = SourceCancellation()
        active = request
        activeCancellation = cancellation
        val job = scope.launch(Dispatchers.IO) { execute(request, cancellation) }
        activeJob = job
        job.invokeOnCompletion { onCompleted(request, job) }
    }

    /**
     * 单次回填的完整边界。
     *
     * 只在本 job 上等待 key 准入（不再持一把全局 mutex）：否则"等某个旧 owner 退出"会连带等它之后
     * 启动的新曲 owner 整个下载。准入失败/异常/取消都必须在同一处收敛成终态，不留悬挂 ready。
     */
    private suspend fun execute(
        request: Request,
        cancellation: SourceCancellation,
    ) {
        if (synchronized(lock) { request.cancelled || stopAll }) {
            request.ready.completeExceptionally(CancellationException("prefetch cancelled"))
            return
        }
        val cancelledNow = { request.cancelled || synchronized(lock) { stopAll } }
        if (!cache.keyGates.enter(request.key, KEY_ENTRY_TIMEOUT_MS, cancelledNow)) {
            if (cancelledNow()) {
                request.ready.completeExceptionally(CancellationException("prefetch cancelled"))
                return
            }
            val message = "该曲缓存正在维护，暂时无法下载，请稍后重试"
            if (synchronized(lock) { request.cancelled }) {
                request.ready.completeExceptionally(CancellationException("prefetch cancelled"))
                return
            }
            request.demand.fail(message)
            request.ready.completeExceptionally(IOException(message))
            request.onError(request.key, message)
            return
        }
        try {
            pump(request, cancellation)
        } catch (e: InterruptedException) {
            if (!request.ready.isCompleted) request.ready.completeExceptionally(CancellationException("prefetch interrupted"))
        } catch (e: Exception) {
            if (!request.ready.isCompleted) request.ready.completeExceptionally(e)
            if (!request.cancelled) {
                val message = describeFailure(e)
                request.demand.fail(message)
                request.onError(request.key, message)
            }
        } finally {
            cache.keyGates.exit(request.key)
        }
    }

    /**
     * 主循环：反复"选目标 → 规划单流或两阶段并发长流 → 各自锁住互不重叠的空洞并落盘 → 关闭提交并解锁"，
     * 直到整曲完整或被取消。
     */
    private suspend fun pump(
        request: Request,
        cancellation: SourceCancellation,
    ) {
        val rangeIndex = cache.rangeIndexOf(request.key)
        var opened = false
        var failure: String? = null
        var lockMisses = 0
        val parallelDegraded = AtomicBoolean(false)
        try {
            while (!request.cancelled) {
                // 安全点回收（不持 SimpleCache 回调锁）：按最新占用与访问次序重算，而不是回调时刻的快照。
                cache.drainPendingEvictions(excludeKey = request.key)
                val target = request.demand.nextTarget(rangeIndex) ?: break
                if (target >= request.contentBytes) break
                val nextCached = cache.nextCachedSpanStart(request.key, target)
                val stopAt = minOf(nextCached ?: request.contentBytes, request.contentBytes)
                if (stopAt <= target) break
                val plan =
                    ParallelRangePlanner.plan(
                        start = target,
                        endExclusive = stopAt,
                        allowParallel = request.allowParallel && !parallelDegraded.get(),
                    )
                val outcome =
                    if (plan.isParallel) {
                        runParallelRound(
                            request = request,
                            cancellation = cancellation,
                            rangeIndex = rangeIndex,
                            plan = plan,
                            parallelDegraded = parallelDegraded,
                            onOpen = {
                                opened = true
                                request.ready.complete(Unit)
                            },
                        )
                    } else {
                        runSingleRound(
                            request = request,
                            cancellation = cancellation,
                            rangeIndex = rangeIndex,
                            target = target,
                            stopAt = stopAt,
                            onOpen = {
                                opened = true
                                request.ready.complete(Unit)
                            },
                        )
                    }
                if (outcome == RoundOutcome.LOCK_MISS) {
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
                // 每轮响应关闭（含最后一个分片 commit）后唤醒等待者：reader 可能正等在这片数据上。
                request.demand.signalProgress()
                // 收尾回收：本次响应已提交的尾片也要计入预算，不能留给下一个可能不会再来的安全点。
                if (!cache.drainPendingEvictions(excludeKey = request.key)) {
                    failure = "缓存空间不足：已占用超过上限，无法继续写入"
                    break
                }
                // Seek 可在主流尚未提交新字节时中断本轮；所有子流已排空并释放 hole，直接重新选需求。
                if (outcome == RoundOutcome.PREEMPTED) continue
                // 防死循环：本次响应既没让目标位置变成可读、也没推进任何空洞，说明上游没有数据
                val progressed = cache.firstMissing(request.key, target, request.contentBytes) != target
                if (!progressed) {
                    failure = "下载未返回数据（位置 $target）"
                    break
                }
            }
        } catch (e: InterruptedException) {
            failure = if (request.cancelled) null else "下载被中断"
        } catch (e: CancellationException) {
            if (!request.cancelled) throw e
            failure = null
        } catch (e: Exception) {
            failure = describeFailure(e)
        }
        if (!opened) {
            if (failure != null) {
                request.ready.completeExceptionally(IOException(failure))
            } else {
                request.ready.complete(Unit)
            }
        }
        if (request.cancelled || synchronized(lock) { stopAll }) {
            if (!cache.keyGates.isMaintenanceWindow()) {
                cache.drainPendingEvictions(excludeKey = null)
            }
            return
        }
        val error = failure
        if (error != null) {
            if (!cache.keyGates.isMaintenanceWindow()) {
                cache.drainPendingEvictions(excludeKey = request.key)
            }
            request.demand.fail(error)
            request.onError(request.key, error)
            return
        }
        if (!cache.drainPendingEvictions(excludeKey = request.key)) {
            val budgetMessage = "缓存空间不足：已占用超过上限，无法继续写入"
            request.demand.fail(budgetMessage)
            request.onError(request.key, budgetMessage)
            return
        }
        if (cache.isFullyCached(request.key, request.contentBytes)) {
            request.demand.signalProgress()
            request.onFinished(request.key)
            request.demand.finish()
        } else {
            val message = "缓存未完整提交"
            request.demand.fail(message)
            request.onError(request.key, message)
        }
    }

    private fun runSingleRound(
        request: Request,
        cancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        target: Long,
        stopAt: Long,
        onOpen: () -> Unit,
    ): RoundOutcome {
        val hole = cache.lockWriteRange(request.key, target, stopAt - target) ?: return RoundOutcome.LOCK_MISS
        runningTarget = target
        try {
            readRange(
                request = request,
                cancellation = cancellation,
                rangeIndex = rangeIndex,
                target = target,
                end = stopAt,
                fastStartLimitBytes = FAST_START_WINDOW_BYTES,
                onOpen = onOpen,
            )
        } finally {
            cache.unlockWriteRange(hole)
        }
        return RoundOutcome.COMPLETED
    }

    /**
     * 两阶段互不重叠多流并发：
     * 1. 主流 [ParallelRangePlan.primary] 立即独占起播（前 1MiB 用 64KiB 即时 commit），
     *    确认 206 且提交满 [phase2ThresholdBytes] 后打开 `phase2Gate`；
     * 2. 辅助流按 [auxStaggerDelayMs] 错峰建连，各自锁住互不重叠空洞直接落盘；
     * 3. 所有子流在结构化 `coroutineScope` 内全部关闭并释放 hole 锁后才返回，确保排空/让出零泄漏。
     */
    private suspend fun runParallelRound(
        request: Request,
        cancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        plan: ParallelRangePlan,
        parallelDegraded: AtomicBoolean,
        onOpen: () -> Unit,
    ): RoundOutcome {
        val primary = plan.primary
        val primaryHole = cache.lockWriteRange(request.key, primary.start, primary.length) ?: return RoundOutcome.LOCK_MISS
        runningTarget = primary.start
        val roundCancellation = cancellation.createChild()
        val roundPreempted = AtomicBoolean(false)
        val phase2Gate = CompletableDeferred<Boolean>()
        val allRanges = plan.allRanges
        val streamInFlight = AtomicLongArray(allRanges.size)
        val streamPositions = AtomicLongArray(allRanges.size)
        for (i in 0 until allRanges.size) {
            streamPositions.set(i, -1L)
        }
        val primaryFailure = AtomicReference<Throwable?>(null)
        try {
            coroutineScope {
                // 阶段 2 协调协程：等待主流过起播门限后错峰拉起辅助长流
                launch(Dispatchers.IO) {
                    val startAux = phase2Gate.await()
                    if (!startAux || request.cancelled || roundPreempted.get() || parallelDegraded.get()) {
                        return@launch
                    }
                    for ((auxIndex, range) in plan.auxiliaries.withIndex()) {
                        if (auxIndex > 0 && auxStaggerDelayMs > 0L) {
                            delay(auxStaggerDelayMs)
                        }
                        if (request.cancelled || roundPreempted.get() || parallelDegraded.get()) break
                        val streamIdx = auxIndex + 1
                        launch(Dispatchers.IO) {
                            runAuxiliaryStream(
                                request = request,
                                roundCancellation = roundCancellation,
                                rangeIndex = rangeIndex,
                                range = range,
                                streamIdx = streamIdx,
                                allRanges = allRanges,
                                streamInFlight = streamInFlight,
                                streamPositions = streamPositions,
                                roundPreempted = roundPreempted,
                                parallelDegraded = parallelDegraded,
                            )
                        }
                    }
                }

                // 阶段 1 主流（起播冲刺 + 前沿写入）
                try {
                    streamPositions.set(0, primary.start)
                    readPrimarySegment(
                        request = request,
                        roundCancellation = roundCancellation,
                        rangeIndex = rangeIndex,
                        range = primary,
                        holeEndExclusive = allRanges.last().endExclusive,
                        streamInFlight = streamInFlight,
                        streamPositions = streamPositions,
                        phase2Gate = phase2Gate,
                        roundPreempted = roundPreempted,
                        parallelDegraded = parallelDegraded,
                        onOpen = onOpen,
                    )
                } catch (t: Throwable) {
                    primaryFailure.set(t)
                    phase2Gate.complete(false)
                    roundCancellation.cancel()
                } finally {
                    streamInFlight.set(0, 0L)
                    streamPositions.set(0, -1L)
                    phase2Gate.complete(false)
                    cache.unlockWriteRange(primaryHole)
                }
            }
        } finally {
            cancellation.detachChild(roundCancellation)
        }
        primaryFailure.get()?.let { throw it }
        return if (roundPreempted.get()) RoundOutcome.PREEMPTED else RoundOutcome.COMPLETED
    }

    private fun readPrimarySegment(
        request: Request,
        roundCancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        range: ByteRange,
        holeEndExclusive: Long,
        streamInFlight: AtomicLongArray,
        streamPositions: AtomicLongArray,
        phase2Gate: CompletableDeferred<Boolean>,
        roundPreempted: AtomicBoolean,
        parallelDegraded: AtomicBoolean,
        onOpen: () -> Unit,
    ) {
        var commitNotified = false
        val dataSource: DataSource =
            cache.createPrefetchDataSource(
                upstream = roundUpstream(roundCancellation),
                fastStartLimitBytes = FAST_START_WINDOW_BYTES,
                onFragmentCommitted = {
                    commitNotified = true
                    request.demand.signalProgress()
                },
            )
        var position = range.start
        var writeEnd = range.endExclusive
        var continuationHole: CacheSpan? = null
        try {
            val spec =
                DataSpec
                    .Builder()
                    .setUri(android.net.Uri.parse(request.uri))
                    .setKey(request.key)
                    .setPosition(range.start)
                    // 可读长度保留到空洞末尾以便复用 200；发给服务器的 Range 只覆盖主段。
                    .setLength(holeEndExclusive - range.start)
                    .setCustomData(range)
                    .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                    .build()
            dataSource.open(spec)
            onOpen()
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!request.cancelled && !roundPreempted.get() && position < writeEnd) {
                val want = minOf(buffer.size.toLong(), writeEnd - position).toInt()
                val localUncommitted = uncommittedFor(dataSource, position - range.start)
                streamInFlight.set(0, localUncommitted)
                val totalInFlight = totalInFlightBytes(streamInFlight, want.toLong())
                if (!cache.enforceWriteBudget(inFlightBytes = totalInFlight, excludeKey = request.key)) {
                    throw IOException("缓存空间不足：已占用 ${cache.usedBytes()} 字节超过上限，无法继续写入")
                }
                val read = dataSource.read(buffer, 0, want)
                if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                position += read
                streamPositions.set(0, position)
                if (!commitNotified && dataSource !is UncommittedCacheTracker) {
                    request.demand.signalProgress()
                }
                val rangeSupport = (dataSource as? RangeSupportAware)?.supportsRange
                if (rangeSupport == false) {
                    parallelDegraded.set(true)
                    if (phase2Gate.complete(false)) {
                        // 尚未放行辅助流。拿到余下空洞的锁后，主流可沿同一 200 响应越过首段。
                        continuationHole = cache.lockWriteRange(request.key, range.endExclusive, holeEndExclusive - range.endExclusive)
                        continuationHole?.let { writeEnd = it.position + it.length }
                    }
                } else if (rangeSupport == true && !phase2Gate.isCompleted && (position - range.start) >= phase2ThresholdBytes) {
                    phase2Gate.complete(true)
                }
                if (request.demand.preemptionOutside(range.start, position, rangeIndex) != null) {
                    roundPreempted.set(true)
                    phase2Gate.complete(false)
                    roundCancellation.cancel()
                    break
                }
            }
        } catch (e: RoundUpstreamException) {
            if (!e.cancelled || !roundPreempted.get()) throw e.upstreamFailure
        } finally {
            // 只吸收上游 open/read 的预期取消；close 中的缓存尾片提交异常仍是致命错误。
            try {
                dataSource.close()
            } finally {
                continuationHole?.let(cache::unlockWriteRange)
            }
        }
    }

    private suspend fun runAuxiliaryStream(
        request: Request,
        roundCancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        range: ByteRange,
        streamIdx: Int,
        allRanges: List<ByteRange>,
        streamInFlight: AtomicLongArray,
        streamPositions: AtomicLongArray,
        roundPreempted: AtomicBoolean,
        parallelDegraded: AtomicBoolean,
    ) {
        var attempt = 0
        var cursor = range.start
        while (attempt <= AUX_MAX_RETRIES && cursor < range.endExclusive) {
            if (request.cancelled || roundPreempted.get() || parallelDegraded.get()) return
            val hole = cache.lockWriteRange(request.key, cursor, range.endExclusive - cursor) ?: return
            var retryableError: IOException? = null
            try {
                streamPositions.set(streamIdx, cursor)
                val dataSource: DataSource =
                    cache.createPrefetchDataSource(
                        upstream = roundUpstream(roundCancellation),
                        fastStartLimitBytes = 0L,
                        onFragmentCommitted = { request.demand.signalProgress() },
                    )
                try {
                    val spec =
                        DataSpec
                            .Builder()
                            .setUri(android.net.Uri.parse(request.uri))
                            .setKey(request.key)
                            .setPosition(cursor)
                            .setLength(range.endExclusive - cursor)
                            .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                            .build()
                    dataSource.open(spec)
                    val buffer = ByteArray(READ_CHUNK_BYTES)
                    var position = cursor
                    while (!request.cancelled && !roundPreempted.get() && position < range.endExclusive) {
                        val want = minOf(buffer.size.toLong(), range.endExclusive - position).toInt()
                        val localUncommitted = uncommittedFor(dataSource, position - cursor)
                        streamInFlight.set(streamIdx, localUncommitted)
                        val totalInFlight = totalInFlightBytes(streamInFlight, want.toLong())
                        if (!cache.enforceWriteBudget(inFlightBytes = totalInFlight, excludeKey = request.key)) {
                            // 缓存预算紧张时辅助流立即让位，由单流路径精确决策
                            parallelDegraded.set(true)
                            return
                        }
                        val read = dataSource.read(buffer, 0, want)
                        if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                        position += read
                        streamPositions.set(streamIdx, position)
                        if ((dataSource as? RangeSupportAware)?.supportsRange == false) {
                            parallelDegraded.set(true)
                            return
                        }
                        if (isNeedOutsideAllActiveFrontiers(request.demand, rangeIndex, allRanges, streamPositions)) {
                            roundPreempted.set(true)
                            roundCancellation.cancel()
                            return
                        }
                    }
                    cursor = position
                } catch (e: RoundUpstreamException) {
                    if (!e.cancelled && roundPreempted.get()) throw e.upstreamFailure
                    if (!e.cancelled || !roundPreempted.get()) retryableError = e.upstreamFailure
                } finally {
                    // 缓存写入/提交/关闭失败不能按辅助流网络波动降级，也不能被 Seek 掩盖。
                    dataSource.close()
                }
            } catch (t: Throwable) {
                // 真实写入/提交错误终止整轮，先中断可能阻塞的兄弟流，再由结构化作用域排空。
                roundCancellation.cancel()
                throw t
            } finally {
                streamInFlight.set(streamIdx, 0L)
                streamPositions.set(streamIdx, -1L)
                cache.unlockWriteRange(hole)
            }
            val err = retryableError
            if (err == null) return
            if (request.cancelled) return
            if (roundPreempted.get()) throw err
            // 429/503 或达到重试上限：静默降级为单流，由主循环 firstMissing 无缝接管，绝不报播放错误
            if (isRateLimitError(err) || attempt >= AUX_MAX_RETRIES) {
                parallelDegraded.set(true)
                return
            }
            attempt++
            cursor = cache.firstMissing(request.key, cursor, range.endExclusive) ?: return
            delay(AUX_RETRY_BACKOFF_MS)
        }
    }

    /** 在上游边界标记失败，避免把 CacheDataSink 的 IO/commit 错误误认成网络取消或可重试错误。 */
    private class RoundUpstreamException(
        val upstreamFailure: IOException,
        val cancelled: Boolean,
    ) : IOException(upstreamFailure.message, upstreamFailure)

    private fun roundUpstream(cancellation: SourceCancellation): DataSource.Factory =
        DataSource.Factory {
            val upstream = upstreamFor(cancellation).createDataSource()
            object : DataSource by upstream, RangeSupportAware {
                override val supportsRange: Boolean?
                    get() = (upstream as? RangeSupportAware)?.supportsRange

                override fun open(dataSpec: DataSpec): Long = readUpstream { upstream.open(dataSpec) }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = readUpstream { upstream.read(buffer, offset, length) }

                private fun <T> readUpstream(block: () -> T): T =
                    try {
                        block()
                    } catch (e: IOException) {
                        throw RoundUpstreamException(
                            upstreamFailure = e,
                            cancelled = cancellation.isCancelled && e !is WebDavHttpException,
                        )
                    }
            }
        }

    /**
     * 检查是否存在未被任何活跃流前沿覆盖的读者需求（例如主流已读完首段，用户此时 Seek 到远端）：
     * 若存在，触发本轮让出，主循环立刻跳至 Seek 位置。
     */
    private fun isNeedOutsideAllActiveFrontiers(
        demand: PlaybackDemand,
        rangeIndex: ByteRangeIndex,
        allRanges: List<ByteRange>,
        streamPositions: AtomicLongArray,
    ): Boolean {
        val unmet = demand.nextUnmetNeed(rangeIndex) ?: return false
        for (i in allRanges.indices) {
            val pos = streamPositions.get(i)
            if (pos < 0L) continue
            val seg = allRanges[i]
            if (unmet in seg.start..(pos + AUX_YIELD_LOOKAHEAD_BYTES)) {
                return false
            }
        }
        return true
    }

    private fun isRateLimitError(e: IOException): Boolean {
        val http = e as? WebDavHttpException ?: return false
        return http.statusCode == 429 || http.statusCode == 503
    }

    private fun totalInFlightBytes(
        streamInFlight: AtomicLongArray,
        want: Long,
    ): Long {
        var total = want
        for (i in 0 until streamInFlight.length()) {
            total += streamInFlight.get(i)
        }
        return total
    }

    private fun uncommittedFor(
        dataSource: DataSource,
        written: Long,
    ): Long =
        (dataSource as? UncommittedCacheTracker)?.uncommittedBytes
            ?: if (written <= 0L) {
                0L
            } else {
                val rem = written % PREFETCH_FRAGMENT_BYTES
                if (rem == 0L) PREFETCH_FRAGMENT_BYTES else rem
            }

    /**
     * 单流读取：从 [target] 读到 [end]（不含），仅在真实分片提交（或关闭提交尾片）时唤醒等待者。
     */
    private fun readRange(
        request: Request,
        cancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        target: Long,
        end: Long,
        fastStartLimitBytes: Long,
        onOpen: () -> Unit,
    ) {
        var commitNotified = false
        val dataSource: DataSource =
            cache.createPrefetchDataSource(
                upstream = upstreamFor(cancellation),
                fastStartLimitBytes = fastStartLimitBytes,
                onFragmentCommitted = {
                    commitNotified = true
                    request.demand.signalProgress()
                },
            )
        var position = target
        try {
            val spec =
                DataSpec
                    .Builder()
                    .setUri(android.net.Uri.parse(request.uri))
                    .setKey(request.key)
                    .setPosition(target)
                    .setLength(end - target)
                    .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                    .build()
            dataSource.open(spec)
            onOpen()
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!request.cancelled && position < end) {
                val want = minOf(buffer.size.toLong(), end - position).toInt()
                val uncommitted = uncommittedFor(dataSource, position - target)
                val inFlight = uncommitted + want.toLong()
                if (!cache.enforceWriteBudget(inFlightBytes = inFlight, excludeKey = request.key)) {
                    throw IOException("缓存空间不足：已占用 ${cache.usedBytes()} 字节超过上限，无法继续写入")
                }
                val read = dataSource.read(buffer, 0, want)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read <= 0) break
                position += read
                // 真实 CacheWriteOnlyDataSource 仅在分片提交时经回调唤醒；兼容测试自定义 fake DataSource
                if (!commitNotified && dataSource !is UncommittedCacheTracker) {
                    request.demand.signalProgress()
                }
                // 别的读者在本次窗口外等待（例如 seek 到更早/更晚位置）：让出当前响应
                if (request.demand.preemptionOutside(target, position, rangeIndex) != null) break
            }
        } finally {
            dataSource.close()
        }
    }

    private fun onCompleted(
        request: Request,
        job: Job,
    ) {
        synchronized(lock) {
            if (activeJob !== job) return
            activeJob = null
            active = null
            activeCancellation = null
            if (draining) {
                if (!request.ready.isCompleted) {
                    request.ready.completeExceptionally(CancellationException("回填已结束"))
                }
                return
            }
            val next = pending
            pending = null
            val stopped = stopAll
            if (next != null && stopped) {
                next.ready.completeExceptionally(CancellationException("prefetch cancelled"))
            } else if (next != null) {
                val s = scope
                if (s != null) launch(s, next)
            } else if (!request.ready.isCompleted) {
                request.ready.completeExceptionally(CancellationException("回填已结束"))
            }
        }
    }

    /**
     * **全局**排空：关闭新 owner 的启动，原子捕获并取消/等待**现存全部** writer（含旧 key 上正在
     * 取消中的 owner 及其全部并发子流），完成后才返回。
     */
    suspend fun cancelAllAndWait(keepPending: Boolean = false): Boolean {
        var cancelledAnything = false
        synchronized(lock) { draining = true }
        try {
            var rounds = 0
            while (rounds++ < MAX_DRAIN_ROUNDS) {
                val token = synchronized(lock) { activeTokenLocked() } ?: break
                cancelledAnything = true
                val toCancel =
                    synchronized(lock) {
                        active?.let { it.cancelled = true }
                        activeCancellation
                    }
                toCancel?.cancel()
                token.job.join()
                synchronized(lock) {
                    if (activeJob === token.job) {
                        activeJob = null
                        active = null
                        activeCancellation = null
                    }
                }
            }
        } finally {
            var toFailPending: Request? = null
            synchronized(lock) {
                draining = false
                if (!keepPending) {
                    toFailPending = pending
                    pending = null
                    stopAll = false
                } else {
                    stopAll = false
                    val q = pending
                    val s = scope
                    if (q != null && activeJob == null && s != null) {
                        pending = null
                        launch(s, q)
                    }
                }
            }
            toFailPending?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
        }
        return cancelledAnything
    }

    /** 取消并等待**当前** writer 彻底退出（不阻塞主线程：调用方应在 IO 协程里 await）。 */
    suspend fun cancelAndWait() {
        cancelAllAndWait(keepPending = false)
    }

    /**
     * 取消这些 key 的回填并等其真正退出（维护用）；其它 key 的 owner/pending 不受影响。
     */
    suspend fun cancelKeysAndWait(keys: Collection<String>): Boolean {
        if (keys.isEmpty()) return false
        var droppedPending: Request? = null
        val token =
            synchronized(lock) {
                pending?.takeIf { it.key in keys }?.let {
                    droppedPending = it
                    pending = null
                }
                activeTokenLocked()?.takeIf { it.key in keys }
            }
        droppedPending?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
        if (token == null) return droppedPending != null
        cancelAndWaitOwner(token)
        return true
    }

    private suspend fun cancelAndWaitOwner(token: OwnerToken) {
        val sameKeyPending: Request?
        synchronized(lock) {
            if (activeJob !== token.job) return
            active?.let { it.cancelled = true }
            sameKeyPending = pending?.takeIf { it.key == token.key }
            if (sameKeyPending != null) pending = null
            if (pending == null) stopAll = true
        }
        sameKeyPending?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
        token.cancellation.cancel()
        token.job.join()
        synchronized(lock) {
            if (activeJob === token.job) {
                activeJob = null
                active = null
                activeCancellation = null
            }
            val next = if (activeJob == null && !stopAll && !draining) pending else null
            if (next != null) {
                pending = null
                val s = scope
                if (s != null) launch(s, next)
            } else if (activeJob == null) {
                stopAll = false
            }
        }
    }

    private class OwnerToken(
        val job: Job,
        val cancellation: SourceCancellation,
        val key: String,
    )

    private fun activeTokenLocked(): OwnerToken? {
        val job = activeJob ?: return null
        val cancellation = activeCancellation ?: return null
        val key = active?.key ?: return null
        return OwnerToken(job, cancellation, key)
    }

    /** 仅置取消并中断底层读取，不等待（用于不可挂起的收尾路径）。 */
    fun requestCancel(key: String? = null) {
        var cancellation: SourceCancellation? = null
        var sameKeyPending: Request? = null
        synchronized(lock) {
            val ownerMatches = key == null || active?.key == key
            if (key == null) {
                stopAll = true
                pending?.let { sameKeyPending = it }
                pending = null
            } else {
                pending?.takeIf { it.key == key }?.let {
                    sameKeyPending = it
                    pending = null
                }
            }
            if (ownerMatches) {
                active?.let { it.cancelled = true }
                cancellation = activeCancellation
            }
        }
        sameKeyPending?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
        cancellation?.cancel()
    }

    private fun describeFailure(e: Exception): String {
        if (e is InterruptedIOException) return "下载被中断"
        return e.message?.takeIf { it.isNotBlank() } ?: "下载失败（${e.javaClass.simpleName}）"
    }

    private companion object {
        const val READ_CHUNK_BYTES = 64 * 1024

        /** 阶段 1 起播冲刺门限（768KiB）：超过后再启动辅助并发流，避免首秒抢占起播带宽。 */
        const val PHASE2_STARTUP_THRESHOLD_BYTES = 768L * 1024L

        /** 辅助并发流错峰建连间隔（120ms），规避同微秒冷 TLS 握手被远端中断。 */
        const val AUX_STAGGER_DELAY_MS = 120L

        /** 辅助流瞬态错误退避重试次数与间隔；失败后静默降级单流。 */
        const val AUX_MAX_RETRIES = 1
        const val AUX_RETRY_BACKOFF_MS = 400L

        /** 辅助流让出判定窗口（与 PlaybackDemand.YIELD_LOOKAHEAD_BYTES 对齐）。 */
        const val AUX_YIELD_LOOKAHEAD_BYTES = 256L * 1024L

        /** writer 等待该 key 准入的上限；维护窗口内不抢入，避免写进正被删除的缓存。 */
        const val KEY_ENTRY_TIMEOUT_MS = 5_000L

        /** 写入窗口被占用时的让权重试；超过即按真实失败上报，不无限重试。 */
        const val MAX_LOCK_ATTEMPTS = 20
        const val LOCK_RETRY_MS = 25L

        /** 全局排空的“捕获 owner” 轮次上限；正常情况下第一轮就排空完毕。 */
        const val MAX_DRAIN_ROUNDS = 4
    }
}
