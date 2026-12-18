@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.net.Uri
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import com.music2ktv.data.ports.AudioByteCache
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.io.SongCacheKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.io.IOException

// 回填分片大小：首段前 1MiB 采用 64KiB 即时 commit 压低首播与 Seek 延迟；之后与辅助流用 256KiB 减少小文件碎片。
internal const val FAST_START_FRAGMENT_BYTES = 64L * 1024L
internal const val FAST_START_WINDOW_BYTES = 1024L * 1024L
internal const val PREFETCH_FRAGMENT_BYTES = 256L * 1024L

/** [PlaybackCache.applyLimit] 的结果：只有 [Applied] 表示偏好已经真正提交。 */
internal sealed interface LimitOutcome {
    data object Applied : LimitOutcome

    /** 维护期间媒体已换代：不提交偏好，调用方按最新媒体重新决策。 */
    data object MediaChanged : LimitOutcome

    /** 回收/复核不通过：偏好保持不变。 */
    data class Rejected(
        val reason: String,
    ) : LimitOutcome
}

/**
 * 播放磁盘缓存：复用 Media3 `SimpleCache`（跨度索引、活跃写入保护、重启后索引恢复、损坏索引重建），
 * 容量上限与 LRU 淘汰规则由 [DiskCachePolicy] 决定。
 *
 * 写入所有权是这里最重要的约束：
 * - 播放器使用**只读**缓存数据源：命中已提交跨度就读盘（并刷新 LRU 时间），缺数据时登记真实字节需求
 *   并等待唯一 writer，从不自己回源，因此不占 hole、也不会与回填双下载；
 * - [SongPrefetcher] 是唯一 writer，按需求/空洞选目标，一次响应读一个连续空洞（正常播放与暂停都运行）；
 *   交接（切歌/换源/淘汰）只由 IO owner 关闭数据源。
 *
 * 上限之外的行为：
 * - 单曲大于上限不进入缓存（[DiskCachePolicy.isCacheable]），活动曲超限时由 [PlaybackEngine] 转直读；
 * - 缩小上限走 [applyLimit]：关闭全局准入 → 排空既有 owner → 按媒体身份复核 → 回收 → 复核占用 → 提交偏好，
 *   全部在 IO 上、且在任何一步失败时都不修改偏好；
 * - `SimpleCache` 的淘汰回调（[PolicyEvictor]）不做决策也不等待：额度与 LRU 只在**不持回调锁**的
 *   writer 安全点按最新占用与访问次序重算（[enforceWriteBudget]），长响应也能在分片边界兑现额度；
 *   自动淘汰与手动 [clear] 都不删除当前活动曲。
 *
 * **两条线性化边界**（所有删除入口一致遵循，不得再单独加"查一次 active"）：
 * 1. **策略**（谁可以成为当前活动曲 / 谁可以被删）：[activeLock] 内的两阶段常数时间簿记。
 *    - 阶段 1（仅预留、尚未开始物理删除）：[publishActiveSuspended]/[setActive] 可在锁内原子中止本次删除
 *      并立即保留活动曲缓存，让 [KeyGates.awaitIdle] 提前退出；
 *    - 阶段 2（[commitDeletion] 已进入，正在执行 `removeResource`/`removeSpan`）：[publishActiveSuspended]
 *      清掉旧绑定后登记 [pendingActive] 并挂起，等物理删除与隔离解除完成后再于 [releaseDeletion] 原子生效，
 *      然后新媒体才打开/重建。反向顺序（先发布）由 [reserveDeletion] 在同一把锁内拒绝。
 * 2. **数据可见性**（文件何时真的不可读）：[KeyGates] 的隔离→等空闲→提交删除→解除。
 * 慢的 `removeResource`/`removeSpan` 一律在锁外执行。
 */

open class PlaybackCache(
    context: Context,
    private val preferences: Preferences,
) : AudioByteCache {
    private val appContext = context.applicationContext
    private val lock = Any()

    /**
     * 同一个 key 的准入协议：reader（播放数据源 open）与 writer（回填）都必须先 [KeyGates.enter]，
     * 维护方先 [KeyGates.quarantine] 再等 [KeyGates.awaitIdle]，只有"该 key 上当前没有任何使用者"
     * 时才允许删除它的缓存文件。这样同版本重播带来的**新会话 reader** 不会在删除时刻仍持有文件，
     * 也不必靠"某处检查一次 epoch"（那是 check/use 竞态）。
     */
    internal val keyGates = KeyGates()
    private val databaseProvider by lazy { StandaloneDatabaseProvider(appContext) }
    private var instance: SimpleCache? = null

    /** 允许淘汰前的构造期回调不生效，避免在 SimpleCache 初始化时递归。 */
    @Volatile
    private var ready = false

    /**
     * 活动身份发布与删除许可共用的短临界区。里面只做常数时间簿记，绝不做文件 IO / 等待。
     * 读取 [activeKey] 做决策时必须持锁（[isActiveKey]），不能用"先读一次再删"的 check/use。
     */
    private val activeLock = Any()

    /** 分片提交/活动曲切换通知锁，供封面/歌词缓存复用等待唤醒，绝不嵌套持其他锁。 */
    private val commitSignal = Object()

    /** 只在 [commitSignal] 内读写，用于跨锁外检查避免漏掉提交/切歌通知。 */
    private var commitGeneration = 0L

    @Volatile
    private var activeKey: String? = null

    /** 已获得删除许可、正在（或即将）删除的 key 槽位：两阶段协议（预留 → 提交物理删除）与同一 key 单删除者。 */
    private val reservedKeys = HashMap<String, DeletionSlot>()

    private class DeletionSlot {
        var aborted = false
        var committing = false
        var done: CompletableDeferred<Unit>? = null
    }

    /**
     * 物理删除进行中（阶段 2）收到的 active 发布意图：物理删除和隔离解除完成前不生效，
     * 结束时在 [releaseDeletion] 中原子转正。
     */
    private var pendingActive: ActiveBinding? = null

    private var activeToken: Any? = null

    private class ActiveBinding(
        val key: String,
        val contentBytes: Long,
        val token: Any,
    )

    @Volatile
    private var activeContentBytes = 0L

    open val maxBytes: Long get() = DiskCachePolicy.normalizeMaxBytes(preferences.state.value.playbackCacheMaxBytes)

    /**
     * 同步标记当前播放曲目的缓存 key 与内容长度；null 表示没有活动曲目（不再受保护）。
     *
     * 若目标 key 正处于阶段 1 删除预留（尚未进入物理删除），在 [activeLock] 内直接中止删除并保留缓存；
     * 若已在阶段 2 执行物理删除，清掉旧活动绑定并登记 [pendingActive] 待其结束转正。
     */
    fun setActive(
        key: String?,
        contentBytes: Long,
    ) {
        synchronized(activeLock) {
            if (key == null) {
                pendingActive = null
                activeKey = null
                activeContentBytes = 0L
                activeToken = null
                return@synchronized
            }
            val token = Any()
            val slot = reservedKeys[key]
            if (slot != null) {
                if (!slot.committing) {
                    slot.aborted = true
                    pendingActive = null
                    activeKey = key
                    activeContentBytes = contentBytes
                    activeToken = token
                } else {
                    activeKey = null
                    activeContentBytes = 0L
                    activeToken = null
                    pendingActive = ActiveBinding(key, contentBytes, token)
                }
                return@synchronized
            }
            pendingActive = null
            activeKey = key
            activeContentBytes = contentBytes
            activeToken = token
        }
        notifyCommitSignal()
    }

    /**
     * 协同删除窗口发布当前活动曲（异步挂起、不阻塞调用线程）：
     * - 未被预留删除：在 [activeLock] 内立即成为活动曲；
     * - 阶段 1 删除预留（尚未进入物理删除）：原子中止删除并保留缓存，同时等待隔离解除后返回；
     * - 阶段 2 物理删除进行中：清掉旧绑定并登记 [pendingActive]，挂起直到删除和隔离完全解除并原子转正。
     *
     * 若等待期间当前加载协程被取消，仅清理本次 [token] 自身残留，绝不误清后来新媒体的发布。
     */
    internal suspend fun publishActiveSuspended(
        key: String?,
        contentBytes: Long,
    ): Boolean {
        if (key == null) {
            setActive(null, 0L)
            return true
        }
        val token = Any()
        while (true) {
            var waitFor: CompletableDeferred<Unit>? = null
            var waitWasPending = false
            synchronized(activeLock) {
                val slot = reservedKeys[key]
                if (slot == null) {
                    pendingActive = null
                    activeKey = key
                    activeContentBytes = contentBytes
                    activeToken = token
                    return true
                }
                if (!slot.committing) {
                    slot.aborted = true
                    pendingActive = null
                    activeKey = key
                    activeContentBytes = contentBytes
                    activeToken = token
                    waitFor = slot.done ?: CompletableDeferred<Unit>().also { slot.done = it }
                    waitWasPending = false
                } else {
                    if (activeKey != key) {
                        activeKey = null
                        activeContentBytes = 0L
                        activeToken = null
                    }
                    pendingActive = ActiveBinding(key, contentBytes, token)
                    waitFor = slot.done ?: CompletableDeferred<Unit>().also { slot.done = it }
                    waitWasPending = true
                }
            }
            try {
                waitFor!!.await()
            } catch (e: CancellationException) {
                synchronized(activeLock) {
                    if (pendingActive?.token === token) pendingActive = null
                    if (activeToken === token) {
                        activeKey = null
                        activeContentBytes = 0L
                        activeToken = null
                    }
                }
                throw e
            }
            synchronized(activeLock) {
                if (activeToken === token && activeKey == key && !reservedKeys.containsKey(key)) {
                    return true
                }
                if (waitWasPending && pendingActive?.token !== token && activeToken !== token) {
                    return false
                }
            }
        }
    }

    /** 当前活动 key 是否仍可缓存：内容大于上限时不能再写入。 */
    fun isActiveCacheable(): Boolean =
        synchronized(activeLock) {
            activeKey != null && DiskCachePolicy.isCacheable(activeContentBytes, maxBytes)
        }

    /** 是否正是当前活动曲（删除许可判定与诊断用）。 */
    override fun isActiveKey(key: String?): Boolean = synchronized(activeLock) { key != null && activeKey == key }

    /**
     * 原子地取得某 key 的阶段 1 删除许可：它**此刻不是**活动曲，且没有其它删除者已持有。
     * 返回 false 时调用方必须放弃删除（不得自行重试或越过检查）。
     */
    private fun reserveDeletion(key: String): Boolean =
        synchronized(activeLock) {
            if (activeKey == key || reservedKeys.containsKey(key)) {
                false
            } else {
                reservedKeys[key] = DeletionSlot()
                true
            }
        }

    /**
     * 原子地解除当前活动身份并取得阶段 1 删除许可（用于超限曲目下线清理）：
     * 消除"先清 active、再拿删除许可"之间的发布竞态。
     */
    private fun reserveActiveDrop(key: String): Boolean =
        synchronized(activeLock) {
            if (pendingActive?.key == key) pendingActive = null
            if (activeKey == key) {
                activeKey = null
                activeContentBytes = 0L
                activeToken = null
            }
            if (reservedKeys.containsKey(key)) {
                false
            } else {
                reservedKeys[key] = DeletionSlot()
                true
            }
        }

    /** 进入阶段 2（即将执行慢的物理删除）：未被阶段 1 中止且仍非活动曲才允许提交。 */
    private fun commitDeletion(key: String): Boolean =
        synchronized(activeLock) {
            val slot = reservedKeys[key] ?: return false
            if (slot.aborted || activeKey == key) return false
            slot.committing = true
            true
        }

    private fun isDeletionAborted(key: String): Boolean =
        synchronized(activeLock) {
            val slot = reservedKeys[key] ?: return true
            slot.aborted || activeKey == key
        }

    /** 释放删除许可；阶段 2 期间登记的 [pendingActive] 在此处原子转正，并在释放隔离后唤醒等待者。 */
    private fun releaseDeletion(key: String) {
        val done: CompletableDeferred<Unit>?
        synchronized(activeLock) {
            val slot = reservedKeys.remove(key)
            val pending = pendingActive
            if (pending != null && pending.key == key) {
                pendingActive = null
                activeKey = pending.key
                activeContentBytes = pending.contentBytes
                activeToken = pending.token
            }
            done = slot?.done
        }
        done?.complete(Unit)
    }

    fun usedBytes(): Long = simpleCache().getCacheSpace()

    fun cachedBytes(
        key: String,
        contentBytes: Long,
    ): Long = if (contentBytes <= 0L) 0L else simpleCache().getCachedBytes(key, 0L, contentBytes)

    open fun isFullyCached(
        key: String,
        contentBytes: Long,
    ): Boolean = contentBytes > 0L && simpleCache().isCached(key, 0L, contentBytes)

    /** [startPosition, contentBytes) 是否已全部提交（回填从任意起点写入时的成功校验）。 */
    fun isCachedFrom(
        key: String,
        startPosition: Long,
        contentBytes: Long,
    ): Boolean = contentBytes > startPosition && simpleCache().isCached(key, startPosition, contentBytes - startPosition)

    /** 通知等待已提交片段的轻量只读调用方（如封面复用）。 */
    internal fun notifyCommitSignal() {
        synchronized(commitSignal) {
            commitGeneration++
            commitSignal.notifyAll()
        }
    }

    /**
     * 若 `[offset, offset + length)` 已全部提交在磁盘缓存中，直接读取并返回字节；
     * 否则返回 null（绝不阻塞等待网络，也不触发下载）。
     */
    override fun readCachedRange(
        key: String,
        offset: Long,
        length: Int,
    ): ByteArray? {
        if (offset < 0L || length <= 0) return null
        val cache = synchronized(lock) { instance } ?: return null
        if (!cache.isCached(key, offset, length.toLong())) return null
        if (!keyGates.enter(key, METADATA_KEY_ENTRY_TIMEOUT_MS)) return null
        try {
            if (!cache.isCached(key, offset, length.toLong())) return null
            val out = ByteArray(length)
            var done = 0
            while (done < length) {
                val pos = offset + done
                val covering = spanCovering(key, pos) ?: return null
                val file = covering.file ?: return null
                val inSpan = pos - covering.position
                val avail = minOf((covering.length - inSpan).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), length - done)
                if (avail <= 0) return null
                val read =
                    try {
                        java.io.RandomAccessFile(file, "r").use { raf ->
                            raf.seek(inSpan)
                            var localDone = 0
                            while (localDone < avail) {
                                val n = raf.read(out, done + localDone, avail - localDone)
                                if (n <= 0) break
                                localDone += n
                            }
                            localDone
                        }
                    } catch (_: IOException) {
                        return null
                    }
                if (read <= 0) return null
                done += read
            }
            return out
        } finally {
            keyGates.exit(key)
        }
    }

    /**
     * 仅在 [key] 正是当前活动缓存曲时，短时等待主回填提交 `[offset, offset + length)` 后直接读盘复用，
     * 消除切歌瞬间封面与首播流对同一段前导字节的重复下载；非活动曲或超时立即返回 null 由调用方兜底。
     */
    override fun awaitCachedRange(
        key: String,
        offset: Long,
        length: Int,
        timeoutMs: Long,
    ): ByteArray? {
        if (offset < 0L || length <= 0) return null
        readCachedRange(key, offset, length)?.let { return it }
        if (!isActiveKey(key) || timeoutMs <= 0L) return null
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val observedGeneration = synchronized(commitSignal) { commitGeneration }
            if (!isActiveKey(key)) return null
            readCachedRange(key, offset, length)?.let { return it }
            val leftMs = (deadline - System.nanoTime()) / 1_000_000L
            if (leftMs <= 0L) return null
            synchronized(commitSignal) {
                // 活动身份和缓存检查都在锁外；期间发生通知时直接重查，不能在这里反取 activeLock。
                if (commitGeneration != observedGeneration) return@synchronized
                try {
                    commitSignal.wait(minOf(leftMs, METADATA_WAIT_POLL_MS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    /**
     * 该位置是否已有**已提交**（非 hole）缓存数据。播放器只用它判断能否读盘，
     * 判断依据是 SimpleCache 的跨度索引，与实际文件一致。
     */
    fun availableAt(
        key: String,
        position: Long,
    ): Boolean = spanCovering(key, position) != null

    /** 覆盖 [position] 的**已提交**跨度；没有（含写入中的 hole）则 null。 */
    fun spanCovering(
        key: String,
        position: Long,
    ): CacheSpan? =
        simpleCache().getCachedSpans(key).firstOrNull {
            it.isCached && position >= it.position && position < it.position + it.length
        }

    /**
     * [from, end) 内第一个未**提交**字节；全部已提交返回 null。
     *
     * 只看 `isCached` 的跨度：SimpleCache 索引里可能出现非缓存跨度，把它们算作已缓存会让
     * "整曲完整"在数据真正落地前就成立。
     */
    fun firstMissing(
        key: String,
        from: Long,
        end: Long,
    ): Long? {
        if (end <= from) return null
        var cursor = from
        for (span in simpleCache().getCachedSpans(key)) {
            if (!span.isCached) continue
            if (span.position > cursor) return cursor
            cursor = maxOf(cursor, span.position + span.length)
            if (cursor >= end) return null
        }
        return if (cursor >= end) null else cursor
    }

    /**
     * 从 [from] 起最近的**已提交**跨度起点（> from）；没有返回 null。
     * 生产者在空洞里读到该位置就该让出，避免重复读已缓存区并造成无谓的长响应。
     */
    fun nextCachedSpanStart(
        key: String,
        from: Long,
    ): Long? =
        simpleCache()
            .getCachedSpans(key)
            .filter { it.isCached && it.position > from }
            .minOfOrNull { it.position }

    /** 生产者侧的字节索引：绑定某个 key 的 [ByteRangeIndex]。 */
    internal fun rangeIndexOf(key: String): ByteRangeIndex = ByteRangeIndex { from, end -> firstMissing(key, from, end) }

    /**
     * 取得 [position, position + length) 的写入窗口（SimpleCache hole 锁）。
     *
     * Media3 的 `SimpleCache.startFile` 只在"目标范围已被完整锁定"时才允许创建分片文件，
     * 因此 writer 必须先锁住本轮要写的那段未缓存范围；这也是"同一未缓存范围只有一个写入者"的
     * 底层保证（重叠的第二个 writer 拿不到锁）。
     *
     * @return hole 跨度；已被别的 writer 锁定或该位置其实已缓存时返回 null（调用方必须让出/重算）。
     */
    internal fun lockWriteRange(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? {
        if (length <= 0L) return null
        val span = simpleCache().startReadWriteNonBlocking(key, position, length) ?: return null
        if (!span.isHoleSpan) {
            // 已经缓存：这次调用**没有取得写锁**（Media3 的缓存命中分支只 touch 后返回），
            // 因此绝不能 releaseHoleSpan —— unlockRange 按 position 找锁，会抛非法解锁
            // 并被 pump 当成真实下载失败，剩余空洞不再回填。由调用方重新选目标即可。
            return null
        }
        return span
    }

    /** 释放写入窗口；必须在 CacheDataSink 关闭（提交最后一个分片）之后调用。 */
    internal fun unlockWriteRange(span: CacheSpan) {
        simpleCache().releaseHoleSpan(span)
    }

    /**
     * 手动清理全部缓存（保留当前活动曲），返回真实释放字节数。
     *
     * 走与限额维护同一条协议：**先关全局准入**（此后没有新 reader/writer 进入），再在窗口内排空所有既有
     * writer（[drainOwner]），逐个 key 取删除许可后删除。活动曲在**每个删除点**原子判定——清理期间用户
     * 可能已经切到开始时被列为清理目标的歌曲，开始时快照下来的 keep 不能作为永久删除依据。
     */
    internal suspend fun clear(drainOwner: suspend () -> Unit): Long {
        val cache = simpleCache()
        val before = cache.getCacheSpace()
        keyGates.beginMaintenance()
        try {
            drainOwner()
            var passes = 0
            while (passes++ < MAX_CLEAR_PASSES) {
                val activeBefore = synchronized(activeLock) { activeKey }
                for (victim in cache.getKeys().toList()) {
                    deleteKeyIfPermitted(victim)
                }
                val activeAfter = synchronized(activeLock) { activeKey }
                if (activeAfter == activeBefore) break
            }
        } finally {
            keyGates.endMaintenance()
        }
        return (before - cache.getCacheSpace()).coerceAtLeast(0L)
    }

    /**
     * 丢弃这些歌曲的缓存（数据源连接信息变化后旧内容不再可信）。
     *
     * 删除与准入共用 [keyGates]：先隔离这些 key（拒绝新 reader/writer 进入），等现有使用者真正退出，
     * 最后才删除文件；等待本身不持锁，也不在主线程进行。删除许可与 active 发布共用 [activeLock]，
     * 因此不会出现"判定不是活动曲之后它才被发布"的窗口。
     *
     * @return true 表示已删除（或本就没有使用者）；false 表示等待退出超时或已被新活动曲中止，未删除文件。
     */
    fun evictExclusive(keys: Collection<String>): Boolean {
        if (keys.isEmpty()) return true
        var all = true
        for (key in keys) {
            if (!deleteKeyIfPermitted(key)) all = false
        }
        return all
    }

    /**
     * 全部删除入口共用的**两阶段删除许可 + 准入**：预留/中止/提交在 [activeLock] 内线性化，
     * 文件可见性由隔离→等空闲→提交删除→解除保证。慢的 `removeResource` 在锁外执行。
     *
     * @return true 表示已删除；false 表示被拒绝/中止或等待使用退出的时限内未完成。
     */
    private fun deleteKeyIfPermitted(
        key: String,
        awaitTimeoutMs: Long = READER_EXIT_TIMEOUT_MS,
    ): Boolean {
        if (!reserveDeletion(key)) return false
        var committed = false
        try {
            withExclusiveKeys(
                keys = listOf(key),
                awaitTimeoutMs = awaitTimeoutMs,
                shouldAbort = { isDeletionAborted(key) },
            ) { cache ->
                if (commitDeletion(key)) {
                    committed = true
                    cache.removeResource(key)
                }
            }
            return committed
        } finally {
            releaseDeletion(key)
        }
    }

    /**
     * 在"这些 key 已被隔离且现有使用者全部退出"的窗口内执行 [block]。
     *
     * @return true 表示隔离成功且使用者已退出；false 表示等待超时或被中止（不删除任何内容）。
     */
    internal fun withExclusiveKeys(
        keys: Collection<String>,
        awaitTimeoutMs: Long,
        shouldAbort: () -> Boolean = { false },
        block: (Cache) -> Unit,
    ): Boolean {
        if (keys.isEmpty()) return true
        val cache = simpleCache()
        keyGates.quarantine(keys)
        try {
            if (!keyGates.awaitIdle(keys, awaitTimeoutMs, shouldAbort)) return false
            if (shouldAbort()) return false
            block(cache)
            return true
        } finally {
            // 无论成功与否都要解除隔离，否则该 key 的播放会被永久挡住
            keyGates.releaseQuarantine(keys)
        }
    }

    /**
     * 丢弃因超过 [limit] 而不应继续保留的活动曲缓存（不改偏好、不动其它 active 绑定）。
     * 调用前必须已确认该曲 reader 真正关闭。
     *
     * @return true 表示该 key 因超限被丢弃。
     */
    fun dropOverLimitActive(
        key: String,
        contentBytes: Long,
        limit: Long,
    ): Boolean {
        if (DiskCachePolicy.isCacheable(contentBytes, limit)) return false
        // 单次原子临界区解除活动绑定并取得阶段 1 删除许可，避免中间插入同 key 发布
        if (!reserveActiveDrop(key)) {
            throw IOException("该曲缓存仍在清理中，未删除")
        }
        var committed = false
        try {
            withExclusiveKeys(
                keys = listOf(key),
                awaitTimeoutMs = READER_EXIT_TIMEOUT_MS,
                shouldAbort = { isDeletionAborted(key) },
            ) { cache ->
                if (commitDeletion(key)) {
                    committed = true
                    cache.removeResource(key)
                }
            }
        } finally {
            releaseDeletion(key)
        }
        if (!committed) throw IOException("该曲缓存仍在使用中，未删除")
        return true
    }

    /**
     * 刷新已提交跨度的访问时间（LRU 的真实依据）。只应针对**已提交**位置调用。
     *
     * `getCachedSpans` 不更新访问时间，只有 `startReadWriteNonBlocking` 的缓存命中分支会 touch。
     * 命中已提交跨度时它只更新时间、不占写锁；若在检查之后该跨度被并发删除，它会返回一个**真实锁住的
     * hole**——那种情形本调用确实持有该锁，必须立即释放（与 F1 的“未持锁不得释放”正好相反）。
     */
    internal fun touchCachedSpan(
        key: String,
        position: Long,
    ) {
        val cache = simpleCache()
        val span = cache.startReadWriteNonBlocking(key, position, 1L) ?: return
        if (span.isHoleSpan) cache.releaseHoleSpan(span)
    }

    /**
     * 自动淘汰的安全点执行：只在 **不持任何 SimpleCache 回调锁** 的安全点（writer 每轮响应/分片提交后）
     * 被调用，按**最新**占用与访问次序重算应删的跨度，不复用回调时刻的候选。
     *
     * @return true 表示占用已回到上限以内（或本来就不超）。
     */
    internal fun drainPendingEvictions(excludeKey: String? = null): Boolean {
        if (!ready) return true
        // 全局维护窗口内由维护方统一回收：此时再走准入协议删别的 key 会与那次 trim 互相干扰。
        if (keyGates.isMaintenanceWindow()) return true
        return enforceWriteBudget(inFlightBytes = 0L, excludeKey = excludeKey)
    }

    /**
     * 写入安全点的空间预算：在**不持 SimpleCache 回调锁**的分片提交点由唯一 writer 调用。
     *
     * [inFlightBytes] 是本次响应尚未提交的在途字节（含当前分片的剩余部分），因此
     * "已占用 + 在途 − 上限" 必然是其他键占住的可回收字节：按当前 touch 顺序只删除超出部分所需的
     * 跨度，不按过期候选整曲盲删，也不为了提前腾空间而多删。
     *
     * @return false 表示可回收空间已被全部保护（活动曲/自身键/仍有读者），调用方必须停止继续写并
     *         给可读失败，不能无界继续写。
     */
    internal fun enforceWriteBudget(
        inFlightBytes: Long,
        excludeKey: String?,
    ): Boolean {
        if (!ready) return true
        if (keyGates.isMaintenanceWindow()) return true
        return trimWithinLatestBudget(simpleCache(), inFlightBytes.coerceAtLeast(0L), excludeKey)
    }

    /**
     * 回收主体（所有删除入口共用的同一套机制）：反复 "按最新占用算出需释放字节 → 按最新 touch 顺序选
     * 跨度 → 隔离并等使用者退出 → 只删这些跨度"，直到满足或确认无法再推进。
     *
     * @return true 表示 `已占用 + 在途 ≤ 上限`。
     */
    private fun trimWithinLatestBudget(
        cache: Cache,
        inFlightBytes: Long,
        excludeKey: String?,
    ): Boolean {
        val skippedKeys = HashSet<String>()
        var rounds = 0
        while (rounds++ < MAX_BUDGET_ROUNDS) {
            val limit = maxBytes.coerceAtLeast(0L)
            val overflow = cache.getCacheSpace() + inFlightBytes - limit
            if (overflow <= 0L) return true
            if (!removeSpansForOverflow(cache, overflow, excludeKey, skippedKeys)) return false
        }
        val limit = maxBytes.coerceAtLeast(0L)
        return cache.getCacheSpace() + inFlightBytes <= limit
    }

    /**
     * 按 [overflowBytes] 选并删除跨度，返回本次是否真的释放了字节（false 表示无候选可删/全部受保护）。
     *
     * 每个 key 都先取得两阶段删除许可（[reserveDeletion]/[commitDeletion]），再隔离、等使用者退出、
     * 删除跨度；慢删除全在锁外。同一 key 的其他跨度不在本次删除范围，不会被"整曲盲删"。
     * 遇到有读者占用或刚转为活动曲的候选将其加入 [skippedKeys]，继续考察次老的空闲冷跨度。
     */
    private fun removeSpansForOverflow(
        cache: Cache,
        overflowBytes: Long,
        excludeKey: String?,
        skippedKeys: MutableSet<String> = HashSet(),
    ): Boolean {
        while (true) {
            val spansById = LinkedHashMap<String, CacheSpan>()
            for (key in cache.getKeys().toList()) {
                if (isActiveKey(key) || key == excludeKey || key in skippedKeys) continue
                for (span in cache.getCachedSpans(key)) {
                    if (span.isCached) spansById[spanId(span)] = span
                }
            }
            if (spansById.isEmpty()) return false
            val entries = spansById.map { (id, span) -> DiskCachePolicy.Entry(id, span.length, span.lastTouchTimestamp) }
            val victims = DiskCachePolicy.planOverflow(overflowBytes, entries)
            if (victims.isEmpty()) return false
            val byKey =
                victims
                    .mapNotNull { victim -> spansById[victim.key]?.let { it.key to it } }
                    .groupBy({ it.first }, { it.second })
            var freedAny = false
            var addedSkipped = false
            for ((key, spans) in byKey) {
                if (!reserveDeletion(key)) {
                    if (skippedKeys.add(key)) addedSkipped = true
                    continue
                }
                val spaceBefore = cache.getCacheSpace()
                var committed = false
                try {
                    withExclusiveKeys(
                        keys = listOf(key),
                        awaitTimeoutMs = EVICT_IDLE_TIMEOUT_MS,
                        shouldAbort = { isDeletionAborted(key) },
                    ) { removable ->
                        if (commitDeletion(key)) {
                            committed = true
                            spans.forEach { span ->
                                runCatching { removable.removeSpan(span) }
                            }
                        }
                    }
                } finally {
                    releaseDeletion(key)
                }
                if (committed && cache.getCacheSpace() < spaceBefore) {
                    freedAny = true
                } else if (skippedKeys.add(key)) {
                    addedSkipped = true
                }
            }
            if (freedAny) return true
            if (!addedSkipped) return false
        }
    }

    /**
     * 打开/关闭全局维护窗口。窗口内任何 key 的新 reader/writer 都必须等待，因此
     * "排空 → 回收 → 切换数据源 → 提交偏好"是一个不可插入的整体。
     *
     * 只能由维护方成对调用（异常路径也要关），窗口内不得在主线程做阻塞等待。
     */
    internal fun beginMaintenanceWindow() = keyGates.beginMaintenance()

    internal fun endMaintenanceWindow() = keyGates.endMaintenance()

    /**
     * 在**已经打开的**维护窗口内排空 owner、按新上限回收并复核占用。
     *
     * 只有 [LimitOutcome.Applied] 表示占用已经回到上限以内；[LimitOutcome.MediaChanged] 表示等待期间
     * 媒体换了一代，调用方必须按新快照重做；[LimitOutcome.Rejected] 表示回收/复核不通过。
     *
     * 含文件删除与 SQLite 索引写入，必须在 IO 上调用。
     */
    internal suspend fun reclaimWithinWindow(
        limit: Long,
        drainOwner: suspend () -> Unit,
        stillValid: () -> Boolean,
    ): LimitOutcome {
        val normalized = DiskCachePolicy.normalizeMaxBytes(limit)
        val cache = simpleCache()
        // 顺序固定：排空（取消并等 writer 真正 close/commit）→ 回收 → 复核 → 调用方提交偏好。
        // 回收必须在排空之后：否则取消中的旧 writer 仍能把尾片提交进缓存，上限就是假的 Applied。
        drainOwner()
        if (!stillValid()) return LimitOutcome.MediaChanged
        if (!trimToLimit(cache, normalized)) {
            return LimitOutcome.Rejected("缓存占用未能回收到新上限以内（${cache.getCacheSpace()} > $normalized），上限未更改")
        }
        return LimitOutcome.Applied
    }

    /** 把空间腾到 [limit] 以内（不动活动曲），并确认真的到了；false 表示可回收空间已尽。 */
    private fun trimToLimit(
        cache: Cache,
        limit: Long,
    ): Boolean {
        val skippedKeys = HashSet<String>()
        var rounds = 0
        while (rounds++ < MAX_BUDGET_ROUNDS) {
            if (cache.getCacheSpace() <= limit) return true
            if (!removeSpansForOverflow(cache, cache.getCacheSpace() - limit, excludeKey = null, skippedKeys = skippedKeys)) return false
        }
        return cache.getCacheSpace() <= limit
    }

    /**
     * 提交上限偏好。**只允许在回收/复核/媒体复核都已通过之后调用**（由维护方在窗口内完成顺序控制），
     * 这样"报了 Applied 就真的落实了"，而拒绝路径的偏好保持旧值。
     */
    internal fun commitMaxBytes(limit: Long) {
        preferences.playbackCacheMaxBytes(DiskCachePolicy.normalizeMaxBytes(limit))
    }

    /**
     * 播放用工厂：**只从已提交缓存读**，缺数据时向 [PlaybackDemand] 登记实际字节需求并等待唯一的
     * 网络 owner（[SongPrefetcher]）提交，**结构上没有网络路径**。
     *
     * 这解决了"只读 CacheDataSource 在没有 writer hole 时会自行回源"与"按时间比例估算 seek 位置"
     * 两个根本问题：需求来自 Media3 真实的 `DataSpec.position` / 读取偏移，未缓存范围只有一个获取者。
     * [direct] 只给超大不可缓存曲使用（直接读远端，不进缓存）。
     */
    internal fun playbackDataSourceFactory(
        session: PlaybackSession?,
        demand: PlaybackDemand,
        contentBytes: Long,
        directOnly: Boolean = false,
        readerWaitTimeoutMs: Long = READER_WAIT_TIMEOUT_MS,
        background: Boolean = false,
        upstreamForLease: (SourceCancellation) -> DataSource.Factory,
    ): DataSource.Factory =
        DataSource.Factory {
            if (directOnly) {
                SessionDirectDataSource(session, upstreamForLease)
            } else {
                CacheReadDataSource(session, demand, contentBytes, readerWaitTimeoutMs, background)
            }
        }

    /** 超大不可缓存曲：直读远端（保留会话 lease 与取消句柄，不进缓存、不登记需求）。 */
    private inner class SessionDirectDataSource(
        private val session: PlaybackSession?,
        private val upstreamForLease: (SourceCancellation) -> DataSource.Factory,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var delegate: DataSource? = null
        private var lease: PlaybackSession.Lease? = null

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            releaseLease()
            val acquired = session?.acquireLease()
            if (session != null && acquired == null) {
                throw IOException("媒体会话已失效，拒绝重新打开：${dataSpec.uri}")
            }
            lease = acquired
            val ds =
                try {
                    upstreamForLease(acquired?.cancellation ?: SourceCancellation()).createDataSource().also {
                        listeners.forEach(it::addTransferListener)
                    }
                } catch (e: Throwable) {
                    releaseLease()
                    throw e
                }
            delegate = ds
            return try {
                ds.open(dataSpec)
            } catch (e: Throwable) {
                runCatching { ds.close() }.exceptionOrNull()?.let { if (it !== e) e.addSuppressed(it) }
                delegate = null
                releaseLease()
                throw e
            }
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int = requireNotNull(delegate) { "数据源未打开" }.read(buffer, offset, length)

        override fun getUri(): Uri? = delegate?.uri

        override fun close() {
            val ds = delegate
            delegate = null
            val failure = runCatching { ds?.close() }.exceptionOrNull()
            releaseLease()
            if (failure is IOException) throw failure
            if (failure != null) throw IOException(failure.message, failure)
        }

        private fun releaseLease() {
            lease?.let { session?.releaseLease(it) }
            lease = null
        }
    }

    /**
     * 播放只读数据源：读 [SimpleCache] 的**已提交**跨度；当前位置没有数据时登记需求并等待 owner 提交。
     *
     * - `open(dataSpec.position)` 就是需求（真实字节偏移，不经过任何时间→字节换算）；
     * - `read` 遇到空洞同样登记需求并等待，因此 seek 后继续读完剩余 hole 也由实际读取驱动；
     * - 失败、取消、超时都抛可读 [IOException]，绝不自建第二条网络；
     * - 每次 open 取独立 session lease 与 key 准入，close 由 IO owner 执行并释放两者。
     */
    private inner class CacheReadDataSource(
        private val session: PlaybackSession?,
        private val demand: PlaybackDemand,
        private val contentBytes: Long,
        private val readerWaitTimeoutMs: Long = READER_WAIT_TIMEOUT_MS,
        private val background: Boolean = false,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var lease: PlaybackSession.Lease? = null
        private var heldKey: String? = null
        private var key: String? = null
        private var uri: Uri? = null
        private var position = 0L
        private var endPosition = 0L
        private var span: CacheSpan? = null
        private var spanFile: java.io.RandomAccessFile? = null
        private var spanOffset = 0L
        private var lastTouchNs = 0L
        private var lastTouchPosition = -1L

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            releaseAll()
            val acquired = session?.acquireLease()
            if (session != null && acquired == null) {
                throw IOException("媒体会话已失效，拒绝重新打开：${dataSpec.uri}")
            }
            lease = acquired
            try {
                val entryKey = cacheKeyOf(dataSpec)
                key = entryKey
                if (!keyGates.enter(entryKey, KEY_ENTRY_TIMEOUT_MS)) {
                    throw IOException("该曲缓存正在维护，暂时无法打开：${dataSpec.uri}")
                }
                heldKey = entryKey
                uri = dataSpec.uri
                position = dataSpec.position
                val remaining =
                    if (dataSpec.length ==
                        androidx.media3.common.C.LENGTH_UNSET
                            .toLong()
                    ) {
                        Long.MAX_VALUE
                    } else {
                        dataSpec.length
                    }
                // 注意：`dataSpec.length` 未指定时 `remaining` 为 Long.MAX_VALUE，直接相加会溢出成负数，
                // 使 endPosition 落在 position 之前、read() 立刻返回“流结束”，提取器据此抛 EOFException
                // （FLAC 的二分查找 seek 就是这样按未知长度在中间位置重新 open 的）。这里必须饱和相加。
                val limit = saturatingAdd(position, remaining)
                endPosition = if (contentBytes > 0L) minOf(contentBytes, limit) else limit
                // 准入（keyGates 排队）可能跨越一次 retire：缓存命中没有网络句柄可撤销，
                // 晚到打开已作废媒体的缓存文件只会让缩限删除在无补救的情况下发生。取得准入后必须重验。
                if (session != null && session.isRetired()) {
                    throw IOException("媒体会话已失效，拒绝晚到打开缓存：${dataSpec.uri}")
                }
                return (endPosition - position).coerceAtLeast(0L)
            } catch (e: Throwable) {
                releaseAll()
                throw e
            }
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (length == 0) return 0
            if (position >= endPosition) return androidx.media3.common.C.RESULT_END_OF_INPUT
            val entryKey = key ?: throw IOException("播放源未打开")
            val want = minOf(length.toLong(), endPosition - position).toInt()
            // 需求登记归本 reader 所有：任何退出路径（读到/超时/异常/中断/close）都必须撤销，
            // 否则 owner 会把已无读者的旧位置一直当"优先需求"，新需求被压在后面。
            var registeredAt: Long? = null
            var spanFailures = 0
            try {
                while (true) {
                    if (session?.isRetired() == true || lease?.cancellation?.isCancelled == true) {
                        throw java.io.InterruptedIOException("媒体读取已取消")
                    }
                    val cachedSpan = span
                    val covering =
                        if (cachedSpan != null &&
                            spanFile != null &&
                            position >= cachedSpan.position &&
                            position < cachedSpan.position + cachedSpan.length
                        ) {
                            cachedSpan
                        } else {
                            spanCovering(entryKey, position)
                        }
                    if (covering == null) {
                        // 该位置未提交：登记真实字节需求并等待唯一 owner（有界）
                        if (registeredAt != position) {
                            registeredAt?.let { demand.complete(it, background) }
                            demand.request(position, background)
                            registeredAt = position
                        }
                        val available =
                            demand.awaitAvailable(position, readerWaitTimeoutMs) {
                                if (session?.isRetired() == true || lease?.cancellation?.isCancelled == true) {
                                    throw java.io.InterruptedIOException("媒体读取已取消")
                                }
                                spanCovering(entryKey, position) != null
                            }
                        if (!available) {
                            throw IOException("等待缓存下载超时（位置 $position），请重试")
                        }
                        continue
                    }
                    val targetInSpan = position - covering.position
                    // 按"位置 + 长度"而不是对象身份判断是否需要重开：刷新访问时间会替换跨度对象，
                    // 甚至重命名文件（同一段已提交内容的 file 名变化），已打开的句柄仍然有效。
                    if (spanFile == null || span?.position != covering.position || span?.length != covering.length) {
                        spanFile?.let { runCatching { it.close() } }
                        span = covering
                        spanFile = java.io.RandomAccessFile(covering.file, "r")
                        spanOffset = -1L
                    }
                    touchAccess(entryKey, covering)
                    val maxInSpan = (covering.length - targetInSpan).coerceAtMost(want.toLong()).toInt()
                    val n =
                        try {
                            if (spanOffset != targetInSpan) {
                                spanFile!!.seek(targetInSpan)
                                spanOffset = targetInSpan
                            }
                            spanFile!!.read(buffer, offset, maxInSpan)
                        } catch (e: java.io.IOException) {
                            // 跨度文件被并发清理：回到“未命中”重新判断，而不是自建网络。
                            // 但只允许有限次重试：同一位置持续读失败（损坏/被反复删除的跨度）必须
                            // 以可读错误退出，不能变成无限 continue 把播放线程吞进去。
                            closeSpanFile()
                            span = null
                            if (++spanFailures >= MAX_SPAN_READ_FAILURES) {
                                throw IOException("缓存文件读取失败（位置 $position），请重试", e)
                            }
                            continue
                        }
                    if (n <= 0) {
                        closeSpanFile()
                        span = null
                        if (++spanFailures >= MAX_SPAN_READ_FAILURES) {
                            throw IOException("缓存片段不可读（位置 $position），请重试")
                        }
                        continue
                    }
                    position += n
                    spanOffset += n
                    return n
                }
            } finally {
                registeredAt?.let { demand.complete(it, background) }
            }
        }

        /**
         * 真实读取已提交跨度时刷新 LRU 访问时间：`getCachedSpans` 不会 touch，只靠写入时间排序会让
         * “刚完整重播过的旧曲”仍被优先淘汰。按位置升序的跳变（跨度切换）与 [TOUCH_INTERVAL_NS] 限频。
         */
        private fun touchAccess(
            entryKey: String,
            covering: CacheSpan,
        ) {
            val now = System.nanoTime()
            val spanned = covering.position != lastTouchPosition
            if (!spanned && now - lastTouchNs < TOUCH_INTERVAL_NS) return
            lastTouchNs = now
            lastTouchPosition = covering.position
            runCatching { touchCachedSpan(entryKey, position) }
        }

        override fun getUri(): Uri? = uri

        override fun close() {
            releaseAll()
        }

        private fun releaseAll() {
            closeSpanFile()
            span = null
            heldKey?.let { keyGates.exit(it) }
            heldKey = null
            lease?.let { session?.releaseLease(it) }
            lease = null
            key = null
            uri = null
        }

        private fun closeSpanFile() {
            spanFile?.let { runCatching { it.close() } }
            spanFile = null
        }
    }

    /**
     * 回填用工厂：**只写不读**（只有一条 writer 会用它）。
     *
     * 字节必须直接来自网络：回填是唯一的网络读取者，它不能走 `CacheDataSource`
     * （会先按缓存命中分流，并在 `open()` 里等 `Cache` 的 span 锁，同一 key 上一条被取消的写
     * 留下的 hole 会让它阻塞，表现为“读到一半让出后不再发起新请求、读者等到超时”）。
     *
     * 也不能用 `TeeDataSource`：它传给 sink 的是 `DataSpec.subrange(...)` 后的副本，
     * 实测 cache key 会丢失，`SimpleCache.startFile` 直接抛 NullPointerException。
     * 因此这里用一条显式转发：读原样交给上游，写同时交给 [CacheDataSink]（带原 DataSpec）。
     *
     * 启用 256KiB 有界分片以便尽早 commit，让首播能在几百 KB 后就出声。
     */
    fun writeDataSourceFactory(
        upstream: DataSource.Factory,
        fastStartLimitBytes: Long = FAST_START_WINDOW_BYTES,
        onFragmentCommitted: (() -> Unit)? = null,
    ): DataSource.Factory =
        DataSource.Factory {
            CacheWriteOnlyDataSource(
                upstream = upstream.createDataSource(),
                cache = simpleCache(),
                normalFragmentBytes = PREFETCH_FRAGMENT_BYTES,
                fastStartFragmentBytes = FAST_START_FRAGMENT_BYTES,
                fastStartLimitBytes = fastStartLimitBytes,
                onFragmentCommitted = {
                    notifyCommitSignal()
                    onFragmentCommitted?.invoke()
                },
            )
        }

    /** 回填数据源：调用方（IO owner）负责 open/read/close 与提交。 */
    open fun createPrefetchDataSource(upstream: DataSource.Factory): DataSource =
        createPrefetchDataSource(upstream, fastStartLimitBytes = FAST_START_WINDOW_BYTES, onFragmentCommitted = null)

    internal open fun createPrefetchDataSource(
        upstream: DataSource.Factory,
        fastStartLimitBytes: Long,
        onFragmentCommitted: (() -> Unit)?,
    ): DataSource = writeDataSourceFactory(upstream, fastStartLimitBytes, onFragmentCommitted).createDataSource()

    fun simpleCache(): SimpleCache =
        synchronized(lock) {
            instance ?: createLocked()
        }

    fun prepare() {
        simpleCache()
    }

    private fun createLocked(): SimpleCache {
        val cache = SimpleCache(cacheDir(), PolicyEvictor(), databaseProvider)
        instance = cache
        ready = true
        // 启动自检：历史占用可能超过本次上限（用户缩小过上限），或留下半写文件。
        // 此刻没有任何使用者，删除可以同步完成。
        trimToLimit(cache, maxBytes)
        return cache
    }

    private fun cacheDir(): File = File(appContext.cacheDir, DIR_NAME)

    private fun spanId(span: CacheSpan): String = "${span.key}@${span.position}"

    /**
     * `SimpleCache` 回调（在它自己的监视器内运行）：这里**不能等待**（会与它的监视器互等），
     * 所以既不算额度、也不建候选列表；真正的回收由唯一 writer 在安全点调用
     * [enforceWriteBudget] 按最新占用重算（见 [trimWithinLatestBudget]）。
     */
    private inner class PolicyEvictor : CacheEvictor {
        /** 读取活跃的跨度必须刷新时间戳，LRU 才反映真实使用顺序。 */
        override fun requiresCacheSpanTouches(): Boolean = true

        override fun onCacheInitialized() = Unit

        override fun onStartFile(
            cache: Cache,
            key: String,
            length: Long,
            bytesToDownload: Long,
        ) = Unit

        override fun onSpanAdded(
            cache: Cache,
            span: CacheSpan,
        ) = Unit

        override fun onSpanRemoved(
            cache: Cache,
            span: CacheSpan,
        ) = Unit

        override fun onSpanTouched(
            cache: Cache,
            oldSpan: CacheSpan,
            newSpan: CacheSpan,
        ) = Unit
    }

    private companion object {
        const val DIR_NAME = "playback"

        /** 维护窗口内新 reader 的最长等待；超时按打开失败处理（由播放器重试），不静默读旧文件。 */
        const val KEY_ENTRY_TIMEOUT_MS = 5_000L

        /** 删除前等待该 key 现有使用者退出的上限。 */
        const val READER_EXIT_TIMEOUT_MS = 5_000L

        /**
         * 延后淘汰在安全点等待使用者的上限。必须明显短于播放缓冲的容忍时间：这段等待发生在
         * 网络 owner 线程上，等太久会让读者等不到数据而断音。
         */
        const val EVICT_IDLE_TIMEOUT_MS = 500L

        /** 缓存读取刷新 LRU 时间的间隔：足够反映真实使用顺序，又不让每次读都写索引。 */
        const val TOUCH_INTERVAL_NS = 1_000_000_000L

        /** 同一位置连续读缓存失败（损坏/被反复删除的跨度）的上限；超过就给可读错误。 */
        private const val MAX_SPAN_READ_FAILURES = 3

        /** 单次预算回收的"重算→删→复核"轮次上限；用尽仍未达上限则按失败上报。 */
        private const val MAX_BUDGET_ROUNDS = 8

        /** 手动清理过程中活动曲切歌后的最大补扫轮次。 */
        private const val MAX_CLEAR_PASSES = 3

        /** 限额生效时的"回收 → 复核占用"收敛次数。 */
        const val TRIM_VERIFY_ATTEMPTS = 3

        /** 读者等待 owner 提交的最长时间；超时抛可读错误（不自建网络、不无限等）。 */
        const val READER_WAIT_TIMEOUT_MS = 20_000L

        /** 封面/歌词复用缓存读取的准入超时。 */
        const val METADATA_KEY_ENTRY_TIMEOUT_MS = 500L

        /** 封面复用等待主回填提交的轮询步长。 */
        const val METADATA_WAIT_POLL_MS = 100L

        fun cacheKeyOf(dataSpec: DataSpec): String =
            dataSpec.key ?: SongCacheKey.describe(dataSpec.uri.toString())?.key ?: dataSpec.uri.toString()

        /** 饱和相加：永不溢出为负，避免未知长度（Long.MAX_VALUE）把读区间算成空。 */
        fun saturatingAdd(
            a: Long,
            b: Long,
        ): Long = if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }
}

/** 报告当前打开分片内尚未提交到 SimpleCache 空间统计中的字节数。 */
internal interface UncommittedCacheTracker {
    val uncommittedBytes: Long
}

/**
 * 只写回填数据源：字节原样来自上游网络，同时按动态分片立即提交写入 [cache]。
 *
 * - 前 [fastStartLimitBytes] 内使用 [fastStartFragmentBytes]（64KiB），写满即刻 `sink.close()` 提交，
 *   消除 Media3 `CacheDataSink` 需等到下一块进入 `write()` 开头才提交上一片的额外延迟；
 * - 超过 [fastStartLimitBytes] 后切换为 [normalFragmentBytes]（256KiB），减少磁盘小文件数量；
 * - 仅在真实提交分片或关闭提交尾片时回调 [onFragmentCommitted]，消除未提交前的无效空唤醒。
 */
private class CacheWriteOnlyDataSource(
    private val upstream: DataSource,
    private val cache: Cache,
    private val normalFragmentBytes: Long,
    private val fastStartFragmentBytes: Long,
    private val fastStartLimitBytes: Long,
    private val onFragmentCommitted: (() -> Unit)? = null,
) : DataSource,
    UncommittedCacheTracker,
    RangeSupportAware {
    private var baseSpec: DataSpec? = null
    private var sink: CacheDataSink? = null
    private var currentFragmentLimit = normalFragmentBytes
    private var fragmentWritten = 0L
    private var currentPosition = 0L
    private var bytesRemaining = 0L
    private var totalWritten = 0L
    private var uri: Uri? = null
    private var opened = false

    override val uncommittedBytes: Long
        get() = if (opened && sink != null) fragmentWritten else 0L

    override val supportsRange: Boolean?
        get() = (upstream as? RangeSupportAware)?.supportsRange

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        baseSpec = dataSpec
        currentPosition = dataSpec.position
        totalWritten = 0L
        fragmentWritten = 0L
        sink = null
        bytesRemaining = upstream.open(dataSpec)
        opened = true
        return bytesRemaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return androidx.media3.common.C.RESULT_END_OF_INPUT
        val want =
            if (bytesRemaining ==
                androidx.media3.common.C.LENGTH_UNSET
                    .toLong()
            ) {
                length
            } else {
                minOf(bytesRemaining, length.toLong()).toInt()
            }
        val read = upstream.read(buffer, offset, want)
        if (read == androidx.media3.common.C.RESULT_END_OF_INPUT) {
            bytesRemaining = 0L
            return androidx.media3.common.C.RESULT_END_OF_INPUT
        }
        if (read > 0) {
            if (bytesRemaining !=
                androidx.media3.common.C.LENGTH_UNSET
                    .toLong()
            ) {
                bytesRemaining -= read
            }
            writeToFragments(buffer, offset, read)
        }
        return read
    }

    private fun writeToFragments(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val spec = baseSpec ?: throw IOException("回填数据源未打开")
        var pos = 0
        while (pos < length) {
            if (sink == null) {
                val fragLimit =
                    if (totalWritten < fastStartLimitBytes) fastStartFragmentBytes else normalFragmentBytes
                val specLen =
                    if (bytesRemaining ==
                        androidx.media3.common.C.LENGTH_UNSET
                            .toLong()
                    ) {
                        fragLimit
                    } else {
                        minOf(fragLimit, bytesRemaining + (length - pos).toLong())
                    }
                val created = CacheDataSink(cache, fragLimit)
                created.open(
                    spec
                        .buildUpon()
                        .setPosition(currentPosition)
                        .setLength(specLen)
                        .setFlags(spec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                        .build(),
                )
                sink = created
                currentFragmentLimit = fragLimit
                fragmentWritten = 0L
            }
            val spaceInFrag = (currentFragmentLimit - fragmentWritten).coerceAtLeast(1L)
            val chunk = minOf((length - pos).toLong(), spaceInFrag).toInt()
            // 写入失败（含最终 commit）必须向上抛：缓存没落地就等于没下载。
            sink!!.write(buffer, offset + pos, chunk)
            pos += chunk
            fragmentWritten += chunk
            currentPosition += chunk
            totalWritten += chunk
            if (fragmentWritten >= currentFragmentLimit) {
                val toCommit = sink
                sink = null
                fragmentWritten = 0L
                toCommit?.close()
                onFragmentCommitted?.invoke()
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        var failure: Throwable? = null
        var committedTail = false
        try {
            if (opened) {
                val pending = sink
                sink = null
                if (pending != null) {
                    val hadBytes = fragmentWritten > 0L
                    fragmentWritten = 0L
                    pending.close()
                    committedTail = hadBytes
                }
            }
        } catch (t: Throwable) {
            failure = t
        }
        try {
            upstream.close()
        } catch (t: Throwable) {
            if (failure == null) failure = t
        }
        baseSpec = null
        opened = false
        totalWritten = 0L
        fragmentWritten = 0L
        uri = null
        if (committedTail) onFragmentCommitted?.invoke()
        failure?.let { throw it }
    }
}
