package com.music2ktv.data.playback

/**
 * 按缓存 key 的准入与隔离协议。
 *
 * 不变量（两种维护窗口）：
 * - **按 key 隔离**（[quarantine]/[releaseQuarantine]）：只拒绝该 key 的新 reader/writer 进入，
 *   用于删除单个 key 的缓存文件；删除只允许发生在隔离之后、且该 key 现有使用者全部退出（[awaitIdle]）的窗口内。
 * - **全局限额窗口**（[beginMaintenance]/[endMaintenance]）：容量上限的回收与偏好提交必须基于同一写入边界，
 *   窗口内任何 key 的 reader/writer 都不得进入，否则 writer 会在 trim 之后按旧额度继续提交（限额假 Applied）。
 * 隔离是可重入计数的：两个维护交叠时第一个 exit 不会让新 reader 提前进入。
 *
 * `SimpleCache` 自身的 LRU 淘汰（[PlaybackCache] 的 `PolicyEvictor`）在 writer 提交回调内运行：那里
 * **不能等待**（会与 SimpleCache 的监视器互等），所以回调只登记候选，真正的删除由
 * `PlaybackCache.drainPendingEvictions` 在安全点走同样的隔离、等空闲、删除协议。因此“每条删除路径都经过门禁”
 * 仍然成立：门禁覆盖 evict/dropOverLimit/限额生效/clear 与延后淘汰。
 *
 * 全程不持全局锁等待：等待以轮询实现，[enter]/[exit] 只做常数时间簿记。
 */
internal class KeyGates {
    private class State {
        var active = 0
        var quarantines = 0
    }

    private val lock = Any()
    private val states = HashMap<String, State>()

    @Volatile
    private var maintenanceWindows = 0

    /**
     * 取得该 key 的使用凭据；key 被隔离或处于全局限额窗口时等待至 [timeoutMs]，
     * 超时/被中断/被 [isCancelled] 判为已取消时返回 false（调用方必须放弃打开并给可读原因）。
     */
    fun enter(
        key: String,
        timeoutMs: Long,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            synchronized(lock) {
                val state = states.getOrPut(key) { State() }
                if (state.quarantines == 0 && maintenanceWindows == 0) {
                    state.active += 1
                    return true
                }
            }
            // 维护窗口内等待准入的 writer 必须能立刻响应自身取消：否则维护方"等 writer 退出"要
            // 一直等到准入超时（协程取消不会中断这里的阻塞睡眠），把一次维护拖成数秒。
            if (isCancelled()) return false
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                // seek/切歌会中断加载线程：按"未取得凭据"返回，由调用方转成可读 IOException
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /** 释放凭据；调用方必须与成功的 [enter] 一一配对（异常路径也要释放）。 */
    fun exit(key: String) {
        synchronized(lock) {
            val state = states[key] ?: return
            if (state.active > 0) state.active -= 1
            if (state.active == 0 && state.quarantines == 0) states.remove(key)
        }
    }

    /** 禁止这些 key 的新进入者（已有使用者不受影响）；可重入，必须与 [releaseQuarantine] 配对。 */
    fun quarantine(keys: Collection<String>) {
        synchronized(lock) {
            keys.forEach { states.getOrPut(it) { State() }.quarantines += 1 }
        }
    }

    /** 等这些 key 的现有使用者全部退出；超时、被中断或触发 [shouldAbort] 时返回 false（隔离仍保持，由调用方决定）。 */
    fun awaitIdle(
        keys: Collection<String>,
        timeoutMs: Long,
        shouldAbort: () -> Boolean = { false },
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            if (shouldAbort()) return false
            val busy =
                synchronized(lock) {
                    keys.any { states[it]?.active?.let { active -> active > 0 } == true }
                }
            if (!busy) return true
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /** 解除一层隔离（维护结束，无论成败）。 */
    fun releaseQuarantine(keys: Collection<String>) {
        synchronized(lock) {
            keys.forEach { key ->
                val state = states[key] ?: return@forEach
                if (state.quarantines > 0) state.quarantines -= 1
                if (state.active == 0 && state.quarantines == 0) states.remove(key)
            }
        }
    }

    /** 开始全局限额维护窗口：期间拒绝任何新 reader/writer 进入。 */
    fun beginMaintenance() {
        synchronized(lock) { maintenanceWindows += 1 }
    }

    fun endMaintenance() {
        synchronized(lock) { if (maintenanceWindows > 0) maintenanceWindows -= 1 }
    }

    /** 该 key 当前使用者数量（测试与诊断用）。 */
    fun activeCount(key: String): Int = synchronized(lock) { states[key]?.active ?: 0 }

    fun isQuarantined(key: String): Boolean = synchronized(lock) { (states[key]?.quarantines ?: 0) > 0 }

    fun isMaintenanceWindow(): Boolean = maintenanceWindows > 0

    private companion object {
        const val POLL_MS = 5L
    }
}
