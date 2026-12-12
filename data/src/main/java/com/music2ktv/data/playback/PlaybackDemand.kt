package com.music2ktv.data.playback

import java.io.IOException

/**
 * 一次媒体加载内的**字节需求协调器**：连接"读缓存的消费者"与"唯一的网络 owner"。
 *
 * 职责边界：
 * - 消费者（播放器 DataSource / Media3 seek）在读到未提交字节时用 [request] 登记**实际字节位置**，
 *   然后 [awaitAvailable] 等待该位置出现已提交缓存；不做任何网络访问。
 * - 网络 owner（[SongPrefetcher]）每轮用 [nextTarget] 取下一个要取的字节位置：优先满足读者需求，
 *   没有需求时按 [firstMissing] 补全剩余空洞；每次缓存片段提交后用 [signalProgress] 唤醒等待者。
 * - 三种终态必须区分，不能互相冒充：
 *   - [finish]：整曲已完整提交，owner 正常退出；
 *   - [fail]：下载真实失败，唤醒等待者并给可读原因；
 *   - [cancel]：媒体被切换/释放，等待者立即结束。
 *   [close] 是 [cancel] 的等价别名，供历史调用点沿用。
 *
 * 因此：任一未缓存字节范围只有一个网络获取者；seek 由真实请求位置驱动；等待者不会无限悬挂。
 * 对象身份即**媒体身份**：同 key 重播会新建 [PlaybackDemand]，旧 owner 的回调不得影响新对象。
 */
internal class PlaybackDemand(
    /** 该媒体的内容总字节数；<= 0 表示未知（此时不做空洞补全）。 */
    private val contentBytes: Long,
) {
    private val lock = Object()

    /** 等待中的位置 → 等待者数量。 */
    private val needs = java.util.TreeMap<Long, Int>()
    private val backgroundNeeds = java.util.TreeMap<Long, Int>()

    @Volatile
    private var failure: String? = null

    @Volatile
    private var cancelled = false

    @Volatile
    private var finished = false

    fun isCancelled(): Boolean = cancelled

    fun isFinished(): Boolean = finished || failure != null || cancelled

    /** 消费者登记需求（同一位置多读者共享一次登记）；已终止的协调器不再接受登记。 */
    fun request(
        position: Long,
        background: Boolean = false,
    ) {
        synchronized(lock) {
            if (cancelled || finished || failure != null) return
            (if (background) backgroundNeeds else needs).merge(position, 1) { a, b -> a + b }
        }
    }

    /** 消费者已读到该位置的数据，撤销登记。 */
    fun complete(
        position: Long,
        background: Boolean = false,
    ) {
        synchronized(lock) {
            val target = if (background) backgroundNeeds else needs
            val count = target[position] ?: return
            if (count <= 1) target.remove(position) else target[position] = count - 1
        }
    }

    /**
     * owner 选择下一个要取的位置：
     * 1. 有读者需求时取最早的**未满足**需求（seek 目标的真实字节）；
     * 2. 否则从**整曲起点**找第一个未缓存字节（补洞）；
     * 3. 都满足或协调器已终止则 null。
     *
     * 需求必须按已提交索引过滤：读者只有在真正读到数据、离开 `read` 的 `finally` 才 [complete]，
     * writer 提交并唤醒后并不等读者，因此“刚提交、读者尚未撤销”的位置仍在 [needs] 里。若把这种位置
     * 再当网络需求，writer 会为它重新取写窗口——那时拿到的是 cached span、没有 hole。过滤后这类位置
     * 自然让位给下一个未满足需求或补洞，不会忙循环也不会饿死后来的 seek（新 seek 位置更靠前，
     * 在升序里先被选中）。
     *
     * 补洞必须从 0 开始重新查，不能从“上次读到的位置”继续——否则 seek 到尾部读完 EOF 后，
     * 中间空洞会被永久跳过，“整曲完整”永远不成立。
     */
    fun nextTarget(cached: ByteRangeIndex): Long? {
        val pending = pendingNeeds() ?: return null
        for (position in pending) {
            // 超出已知内容的登记不再有意义（例如媒体长度比登记位置还短）
            if (contentBytes > 0L && position >= contentBytes) continue
            if (isCommittedAt(position, cached)) continue
            return position
        }
        if (contentBytes <= 0L) return null
        return cached.firstMissing(0L, contentBytes)
    }

    /**
     * 当前正在顺序写 [target, written) 时，是否有读者的需求**明显**在本次窗口之外（应让出）。
     *
     * 只看向后（seek 回早处）与向前超过 [YIELD_LOOKAHEAD_BYTES] 的需求：紧邻前方的需求由当前顺序写入
     * 自然覆盖，若也当成“让出”，顺序播放就会退化成每 [LOOKAHEAD] 一次新请求（首播时 reader 总是
     * 略在 writer 前方等待）。窗口外的需求则必须立刻让出，否则 seek 要排在整段顺序下载之后。
     *
     * 与 [nextTarget] 同一条过滤规则：已提交但读者尚未撤销的需求不造成让出，否则已经到位的读者
     * 会让当前响应反复关闭重开。
     */
    fun preemptionOutside(
        target: Long,
        writtenEnd: Long,
        cached: ByteRangeIndex,
    ): Long? {
        for (position in pendingNeeds() ?: return null) {
            // 已提交但读者尚未撤销的需求不需要让出，也不影响后面的判断
            if (isCommittedAt(position, cached)) continue
            // 需求分组有序：前台需求总在后台之前；同一组内升序，窗口内的第一个需求即说明顺序写入会覆盖它
            if (position in target..(writtenEnd + YIELD_LOOKAHEAD_BYTES)) return null
            return position
        }
        return null
    }

    /** 返回最早的未满足读者需求位置；无等待读者或已终止时返回 null（不触发补洞扫描）。 */
    fun nextUnmetNeed(cached: ByteRangeIndex): Long? {
        val pending = pendingNeeds() ?: return null
        for (position in pending) {
            if (contentBytes > 0L && position >= contentBytes) continue
            if (isCommittedAt(position, cached)) continue
            return position
        }
        return null
    }

    /** 需要满足的登记位置（前台组在前、组内升序）；已终止时 null。没有登记时为空列表（owner 转去补洞）。 */
    private fun pendingNeeds(): List<Long>? =
        synchronized(lock) {
            if (cancelled || finished || failure != null) null else needs.keys.toList() + backgroundNeeds.keys.toList()
        }

    /** 该位置是否已有已提交缓存：是则它是读者尚未撤销的“已满足需求”，不再作为网络目标。 */
    private fun isCommittedAt(
        position: Long,
        cached: ByteRangeIndex,
    ): Boolean = cached.firstMissing(position, saturatingPlusOne(position)) != position

    private fun saturatingPlusOne(position: Long): Long = if (position == Long.MAX_VALUE) Long.MAX_VALUE else position + 1

    /** 缓存片段提交后唤醒等待者。 */
    fun signalProgress() {
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    /** 下载失败：唤醒所有等待者并给可读原因。 */
    fun fail(message: String) {
        synchronized(lock) {
            if (failure == null) failure = message
            lock.notifyAll()
        }
    }

    /** 整曲已完整提交：owner 正常结束，等待者按缓存可用性继续读盘。 */
    fun finish() {
        synchronized(lock) {
            finished = true
            lock.notifyAll()
        }
    }

    /** 媒体切换/释放：等待者立即结束。 */
    fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    /** [cancel] 的历史别名。 */
    fun close() = cancel()

    /**
     * 等待该位置出现已提交数据（由 [isAvailable] 判定）。每 [POLL_MS] 复查一次，避免依赖每个片段的
     * 精确通知时序；`wait` 负责在无变化时释放 CPU。
     *
     * 判定顺序必须是"先看数据、再看终止态"：owner 提交最后一片后立刻 [finish]，等待中的读者
     * 可能正好在此时醒来，若先看终止态就会把**成功**误报成取消/失败。
     *
     * @return true 数据已可用；false 超时（调用方必须给可读错误，不得静默回源）。
     * @throws IOException 媒体已取消或下载失败且该位置仍无数据。
     */
    fun awaitAvailable(
        position: Long,
        timeoutMs: Long,
        isAvailable: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        synchronized(lock) {
            while (true) {
                if (isAvailable()) return true
                failure?.let { throw IOException("缓存下载失败：$it") }
                if (cancelled) throw IOException("播放已取消")
                val leftMs = (deadline - System.nanoTime()) / 1_000_000
                if (leftMs <= 0) return false
                try {
                    lock.wait(minOf(leftMs, POLL_MS))
                } catch (e: InterruptedException) {
                    // seek/切歌会中断加载线程。必须转成 IOException（中断语义），否则 Media3 Loader
                    // 会把 InterruptedException 当成 "Unexpected exception loading stream" 致命错误上报。
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException("缓存等待被中断（位置 $position）")
                }
            }
        }
    }

    /** 当前等待者总数（诊断/测试用）。 */
    fun waiterCount(): Int = synchronized(lock) { needs.size }

    private companion object {
        const val POLL_MS = 50L

        /**
         * 让出窗口：顺序播放时读者需求总在写入前沿附近（只差一个分片），小于该距离不算"别处等待"；
         * 更远（或向后）的需求视为 seek，立刻让出当前响应，使 seek 不等整段顺序下载。
         */
        const val YIELD_LOOKAHEAD_BYTES = 256L * 1024L
    }
}

/** 已提交缓存范围的查询抽象，便于 owner 在不接触 Media3 细节的情况下决定补洞位置。 */
internal fun interface ByteRangeIndex {
    /** 返回 [from, end) 内第一个未缓存字节；全部已缓存返回 null。 */
    fun firstMissing(
        from: Long,
        end: Long,
    ): Long?
}
