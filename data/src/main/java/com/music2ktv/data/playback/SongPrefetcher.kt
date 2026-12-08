@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InterruptedIOException

/**
 * 缓存回填：单一**网络读取 owner**，按 [PlaybackDemand] 的字节需求把歌曲写入 Media3 磁盘缓存。
 *
 * **所有权**：任一未缓存字节范围只由本任务取一次。播放器侧没有网络路径（见 `PlaybackCache`
 * 的只读 `CacheReadDataSource`），它读到未提交字节时只登记需求并等待。
 *
 * **取数策略**（[PlaybackDemand.nextTarget]）：
 * 1. 有读者在等待的位置 → 先取该位置（seek 到未缓存尾部时立刻从真实字节位置开始）；
 * 2. 没有读者需求 → 从游标起补第一个空洞，直到整曲完整；
 * 3. 读的过程中若别的读者在窗口外等待，让出当前响应（关闭并重新选目标），
 *    因此 seek 回来不会排在整段顺序下载之后。
 *
 * **响应复用**：每个目标位置只 open 一次并连续读到 EOF/让出点，不按块新建请求；
 * 每 256KiB 的 sink 分片提交后调用 [PlaybackDemand.signalProgress] 唤醒读者。
 *
 * **终态**：成功（整曲无缺失）、失败（[PlaybackDemand.fail] 唤醒所有等待者并给可读原因）、
 * 取消（[PlaybackDemand.close] 让等待者立即结束）。所有路径都完成 ready 与回调，不悬挂。
 */
internal class SongPrefetcher(
    private val cache: PlaybackCache,
    private val upstreamFor: (SourceCancellation) -> DataSource.Factory,
) {
    private class Request(
        val uri: String,
        val key: String,
        val contentBytes: Long,
        val demand: PlaybackDemand,
        val onFinished: (String) -> Unit,
        val onError: (String, String) -> Unit,
        val ready: CompletableDeferred<Unit>,
    ) {
        @Volatile
        var cancelled = false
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
        onFinished: (key: String) -> Unit = {},
        onError: (key: String, message: String) -> Unit = { _, _ -> },
    ): CompletableDeferred<Unit> {
        val request = Request(uri, key, contentBytes, demand, onFinished, onError, CompletableDeferred())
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
            // 等待准入期间被取消（例如维护方正在排空 writer）：这不是失败，也不是成功，
            // 唤醒 ready 后静默结束，不把"正在维护"报成用户的下载错误。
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
            request.ready.completeExceptionally(java.io.IOException(message))
            request.onError(request.key, message)
            return
        }
        try {
            pump(request, cancellation)
        } catch (e: InterruptedException) {
            // 中断来自本任务自身的取消；异常不能逃出根 launch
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
     * 主循环：反复"选目标 → 锁住该段未缓存范围 → 一次有界响应读到 EOF/让出点 → 关闭提交并解锁"，
     * 直到整曲完整或被取消。
     *
     * 为什么要显式锁范围：Media3 的 `CacheDataSink` 只允许写"已被完整锁定"的范围，
     * 锁本身也是"同一未缓存范围只有一个写入者"的底层保证。锁的终点取**下一个已提交跨度的起点**，
     * 所以一段响应只覆盖一个连续空洞，不会跨过已缓存区重复下载。
     */
    private fun pump(
        request: Request,
        cancellation: SourceCancellation,
    ) {
        val rangeIndex = cache.rangeIndexOf(request.key)
        var opened = false
        var failure: String? = null
        var lockMisses = 0
        try {
            while (!request.cancelled) {
                // 安全点回收（不持 SimpleCache 回调锁）：按最新占用与访问次序重算，而不是回调时刻的快照。
                cache.drainPendingEvictions(excludeKey = request.key)
                val target = request.demand.nextTarget(rangeIndex) ?: break
                if (target >= request.contentBytes) break
                val nextCached = cache.nextCachedSpanStart(request.key, target)
                val stopAt = minOf(nextCached ?: request.contentBytes, request.contentBytes)
                if (stopAt <= target) break
                val hole = cache.lockWriteRange(request.key, target, stopAt - target)
                if (hole == null) {
                    // 两种“拿不到写锁”：① 该范围已经被提交（cached span，未取得写锁）；
                    // ② 同一个 hole 已被别的写入者锁定。
                    // ①是前进信号：`nextTarget` 会把它过滤掉，不计数、不睡，也不当失败；
                    // ②才需要计数 + 短等，避免与另一个写入者忙等。
                    if (cache.firstMissing(request.key, target, request.contentBytes) != target) continue
                    if (++lockMisses >= MAX_LOCK_ATTEMPTS) {
                        failure = "缓存写入窗口被占用（位置 $target）"
                        break
                    }
                    Thread.sleep(LOCK_RETRY_MS)
                    continue
                }
                lockMisses = 0
                runningTarget = target
                try {
                    readRange(request, cancellation, rangeIndex, target, stopAt) {
                        opened = true
                        request.ready.complete(Unit)
                    }
                } finally {
                    // 必须先 close（CacheDataSink 提交最后一个分片）再解锁
                    cache.unlockWriteRange(hole)
                }
                if (request.cancelled) break
                // 每轮响应关闭（含最后一个分片 commit）后唤醒等待者：reader 可能正等在这片数据上。
                request.demand.signalProgress()
                // 收尾回收：本次响应已提交的尾片也要计入预算，不能留给下一个可能不会再来的安全点。
                if (!cache.drainPendingEvictions(excludeKey = request.key)) {
                    failure = "缓存空间不足：已占用超过上限，无法继续写入"
                    break
                }
                // 防死循环：本次响应既没让目标位置变成可读、也没推进任何空洞，说明上游没有数据
                val progressed = cache.firstMissing(request.key, target, request.contentBytes) != target
                if (!progressed) {
                    failure = "下载未返回数据（位置 $target）"
                    break
                }
            }
        } catch (e: InterruptedException) {
            failure = if (request.cancelled) null else "下载被中断"
        } catch (e: Exception) {
            failure = describeFailure(e)
        }
        if (!opened) {
            // 一次 open 都没发生：要么整曲已在缓存，要么在选择目标/开流前就失败了
            if (failure != null) {
                request.ready.completeExceptionally(java.io.IOException(failure))
            } else {
                request.ready.complete(Unit)
            }
        }
        if (request.cancelled || synchronized(lock) { stopAll }) {
            // 即使取消结束，若不在全局维护窗口内也要确保 close() 提交的尾片不超预算
            if (!cache.keyGates.isMaintenanceWindow()) {
                cache.drainPendingEvictions(excludeKey = null)
            }
            // 不是失败，也不是成功。**不关闭 demand**：取消 writer 不等于取消媒体
            // （维护/重启后同一媒体还会继续用同一个协调器服务在等待的读者）。
            // 媒体切换/释放由 PlaybackEngine.retireSession() 显式取消 demand 结束等待者。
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
            // 成功终态：先让等待者按"数据已可用"通过，再标记完成（顺序在 awaitAvailable 内保证）
            request.demand.signalProgress()
            request.onFinished(request.key)
            request.demand.finish()
        } else {
            val message = "缓存未完整提交"
            request.demand.fail(message)
            request.onError(request.key, message)
        }
    }

    /**
     * 从 [target] 读到 [end]（不含）：一次网络响应覆盖一个连续空洞，读满或别的读者在窗口外等待时
     * 提前关闭让出。关闭由本 IO owner 执行，`CacheDataSink` 在此提交最后一个分片。
     */
    private fun readRange(
        request: Request,
        cancellation: SourceCancellation,
        rangeIndex: ByteRangeIndex,
        target: Long,
        end: Long,
        onOpen: () -> Unit,
    ) {
        // 构造失败也必须收敛成真实失败（不能逃出根 launch 而留下未完成的 ready）
        val dataSource: DataSource = cache.createPrefetchDataSource(upstreamFor(cancellation))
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
                // **写入安全点**（不持 SimpleCache 回调锁）：把"本分片内尚未提交的缓冲 + 即将读入的块"
                // 计入在途预算。超出上限时先按当前占用/touch 次序真正回收；无空间时在写前失败，
                // 不允许连同在途尾片把总占用推过上限。
                val want = minOf(buffer.size.toLong(), end - position).toInt()
                val written = position - target
                val uncommitted =
                    (dataSource as? UncommittedCacheTracker)?.uncommittedBytes
                        ?: if (written <= 0L) {
                            0L
                        } else {
                            val rem = written % PREFETCH_FRAGMENT_BYTES
                            if (rem == 0L) PREFETCH_FRAGMENT_BYTES else rem
                        }
                val inFlight = uncommitted + want.toLong()
                if (!cache.enforceWriteBudget(inFlightBytes = inFlight, excludeKey = request.key)) {
                    throw IOException("缓存空间不足：已占用 ${cache.usedBytes()} 字节超过上限，无法继续写入")
                }
                val read = dataSource.read(buffer, 0, want)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read <= 0) break
                position += read
                request.demand.signalProgress()
                // 别的读者在本次窗口外等待（例如 seek 到更早/更晚位置）：让出当前响应
                if (request.demand.preemptionOutside(target, position, rangeIndex) != null) break
            }
        } finally {
            // CacheDataSink 的最终 commit 发生在 close 里：close 失败必须作为真实失败向上抛，
            // 不能吞掉并让上层误认为"缓存未完整提交"之外一切都好。
            dataSource.close()
        }
    }

    private fun onCompleted(
        request: Request,
        job: Job,
    ) {
        synchronized(lock) {
            // 仅当本 job 仍是当前 owner 才清理引用、取走 pending、启动下一代；过期回调直接返回。
            if (activeJob !== job) return
            activeJob = null
            active = null
            activeCancellation = null
            // 排空期间不启动 pending：由 [cancelAllAndWait] 结束排空后统一交接（或按它的决定终结）。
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
                // 全局停止期间登记过的请求：终结其 ready，绝不留悬挂等待者
                next.ready.completeExceptionally(CancellationException("prefetch cancelled"))
            } else if (next != null) {
                val s = scope
                if (s != null) launch(s, next)
            } else if (!request.ready.isCompleted) {
                // 兜底：任何路径都不得留下悬挂的 ready
                request.ready.completeExceptionally(CancellationException("回填已结束"))
            }
        }
    }

    /**
     * **全局**排空：关闭新 owner 的启动，原子捕获并取消/等待**现存全部** writer（含旧 key 上正在
     * 取消中的 owner），完成后才返回。
     *
     * 为什么不能只按“当前 owner 的 key”排空：从 A 载入到 B 后，A 的 owner 可能已进入取消但尚未退出、
     * B 已登记为 pending；若只删除 B 的 pending 就复核额度，A 仍能把尾片提交进缓存，额度就是假 Applied。
     *
     * 与 [cancelKeysAndWait] 的区别：那个只影响目标 key（源级淘汰不得取消无关曲）；本方法用于额度/全局
     * 清理这类“必须确定全库不再有写入者”的窗口。
     *
     * @param keepPending 为 true 时排空结束后重新交接 pending（按当前 media 恢复需要的请求），
     *   false 时终结它们（调用方随后自行登记新请求）。
     */
    suspend fun cancelAllAndWait(keepPending: Boolean = false): Boolean {
        var cancelledAnything = false
        synchronized(lock) { draining = true }
        try {
            // 逐轮捕获：每轮只针对“此刻的 owner”，它退出后可能又有 pending 被交接（正常情况下
            // 排空标记已阻止启动，但 completion 与登记的交错若已发生，把残留也一并处理）。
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
     *
     * 必须同时处理两种情况：正在写该 key 的 owner，以及**排队等它的该 key 请求**。
     * 只取消在跑的 owner 会漏掉排队请求——它会在维护窗口关闭后按旧额度把超限内容写进缓存。
     *
     * @return true 表示确实取消了什么（在跑的 owner 或排队请求）。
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

    /**
     * 按身份取消并等待某个 owner。等待只针对该 job（join），不进入 mutex 等待"之后的新 owner"，
     * 且只清除属于同一 key 的 pending —— 换曲后新登记的请求不会被旧维护吞掉。
     */
    private suspend fun cancelAndWaitOwner(token: OwnerToken) {
        val sameKeyPending: Request?
        synchronized(lock) {
            if (activeJob !== token.job) return
            active?.let { it.cancelled = true }
            // 只清属于该 key 的排队请求；别的 key（例如刚切到的新曲）的 pending 必须继续排队
            sameKeyPending = pending?.takeIf { it.key == token.key }
            if (sameKeyPending != null) pending = null
            // 只有在"没有任何别的 key 在排队"时才全局停止，否则会把新曲请求也吞掉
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
            // 若 owner 已清空而仍有别的 key 的 pending（例如切歌请求），由这里交接启动：
            // 旧 owner 的 completion 可能因身份判断提前返回，不能让它成为孤立的排队请求。
            val next = if (activeJob == null && !stopAll && !draining) pending else null
            if (next != null) {
                pending = null
                val s = scope
                if (s != null) launch(s, next)
            } else if (activeJob == null) {
                // 全局停止只作用于被取消的那一代：清掉标记，后续新曲请求才能正常启动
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

    /**
     * 仅置取消并中断底层读取，不等待（用于不可挂起的收尾路径）。
     *
     * [key] 非空时只取消该 key 的 owner；别的 key（已切到的新曲）的 owner 与排队请求不受影响。
     */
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

        /** writer 等待该 key 准入的上限；维护窗口内不抢入，避免写进正被删除的缓存。 */
        const val KEY_ENTRY_TIMEOUT_MS = 5_000L

        /** 写入窗口被占用时的让权重试；超过即按真实失败上报，不无限重试。 */
        const val MAX_LOCK_ATTEMPTS = 20
        const val LOCK_RETRY_MS = 25L

        /** 全局排空的“捕获 owner” 轮次上限；正常情况下第一轮就排空完毕。 */
        const val MAX_DRAIN_ROUNDS = 4
    }
}
