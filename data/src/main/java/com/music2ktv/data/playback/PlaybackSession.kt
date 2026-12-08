@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 单次**媒体**的播放会话：按实际 `open()` 生命周期发租约，作废后拒绝新租约。
 *
 * - 每次 `open` 通过 [acquireLease] 取得独立 **lease**（各带自己的 [SourceCancellation]），
 *   底层网络句柄绑定到该 lease，`close` 时 [releaseLease]。因此同一 DataSource 反复 open/close、
 *   多个重叠 reader 都被正确登记与撤销（不是“对象只创建一次”）。
 * - [retire] 原子禁止后续 open（[acquireLease] 返回 null，调用方必须拒绝 open、不创建 fd），并中断
 *   已存在 lease 的底层网络。Media3 close 仍由所属 IO 线程执行。
 * - [awaitAllClosed] 只等**真正 open 且尚未 close** 的 lease 归零；创建但从未 open 的数据源不计数，
 *   避免把无法保证收到 close 的闲置对象永久算作 fd。
 */
class PlaybackSession {
    /** 一次 open 的租约；底层网络取消句柄独立于其它 reader。 */
    class Lease internal constructor(
        internal val cancellation: SourceCancellation,
    )

    private val lock = Any()
    private var retired = false
    private val leases = mutableSetOf<Lease>()

    /**
     * 为一次 `open` 取得租约。已 retire 时返回 null——调用方必须拒绝 open（抛出可读错误），
     * 绝不能晚到打开已被删除的旧缓存。
     */
    fun acquireLease(): Lease? =
        synchronized(lock) {
            if (retired) {
                null
            } else {
                Lease(SourceCancellation()).also { leases += it }
            }
        }

    fun releaseLease(lease: Lease) {
        synchronized(lock) { leases -= lease }
    }

    /** 主线程调用：非阻塞禁止新 lease 并中断所有在途 lease 的底层网络。 */
    fun retire() {
        val cancels =
            synchronized(lock) {
                retired = true
                leases.map { it.cancellation }
            }
        cancels.forEach { it.cancel() }
    }

    fun isRetired(): Boolean = synchronized(lock) { retired }

    fun openCount(): Int = synchronized(lock) { leases.size }

    /** 等待所有已 open 且未 close 的 lease 归零；超时返回 false（调用方必须显式失败）。 */
    suspend fun awaitAllClosed(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (openCount() > 0) delay(10)
            true
        } ?: false
}
