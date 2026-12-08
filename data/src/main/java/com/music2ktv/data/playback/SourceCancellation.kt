package com.music2ktv.data.playback

import com.music2ktv.engine.io.RandomAccessSource

/**
 * 单次预取任务的底层 I/O 取消句柄。
 *
 * 取消方（主线程暂停/切歌/释放）只调用 [cancel]：它只做线程安全的底层中断（OkHttp `Call.cancel`
 * 或 SMB 断开），绝不关闭 Media3 数据源。open/read/close/commit 全部由预取任务的 IO owner 完成，
 * 因此晚到的 read 不会写入已被关闭的 sink。
 */
internal class SourceCancellation {
    private val lock = Any()
    private var current: RandomAccessSource? = null
    private var cancelled = false

    /** 由 [SourceDataSource.open] 在 IO owner 线程注册；若已取消则立即中断刚打开的源。 */
    fun register(source: RandomAccessSource) {
        val cancelNow =
            synchronized(lock) {
                if (cancelled) {
                    true
                } else {
                    current = source
                    false
                }
            }
        if (cancelNow) runCatching { source.cancel() }
    }

    fun unregister(source: RandomAccessSource) {
        synchronized(lock) { if (current === source) current = null }
    }

    /** 可从任意线程调用；重复调用幂等。 */
    fun cancel() {
        val source =
            synchronized(lock) {
                cancelled = true
                current.also { current = null }
            }
        runCatching { source?.cancel() }
    }
}
