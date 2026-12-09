package com.music2ktv.data.playback

import com.music2ktv.engine.io.RandomAccessSource
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 单次预取任务的底层 I/O 取消句柄（支持多条并发流与子取消域）。
 *
 * 取消方（主线程暂停/切歌/释放）只调用 [cancel]：它只做线程安全的底层中断（OkHttp `Call.cancel`
 * 或 SMB 断开），绝不关闭 Media3 数据源。open/read/close/commit 全部由预取任务的 IO owner 完成，
 * 因此晚到的 read 不会写入已被关闭的 sink。
 */
internal class SourceCancellation {
    private val lock = Any()
    private val sources = Collections.newSetFromMap(IdentityHashMap<RandomAccessSource, Boolean>())
    private val children = Collections.newSetFromMap(IdentityHashMap<SourceCancellation, Boolean>())
    private var cancelled = false

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    /** 由 [SourceDataSource.open] 在 IO owner 线程注册；若已取消则立即中断刚打开的源。 */
    fun register(source: RandomAccessSource) {
        val cancelNow =
            synchronized(lock) {
                if (cancelled) {
                    true
                } else {
                    sources.add(source)
                    false
                }
            }
        if (cancelNow) runCatching { source.cancel() }
    }

    fun unregister(source: RandomAccessSource) {
        synchronized(lock) { sources.remove(source) }
    }

    /** 创建与本句柄联动的子取消域（用于单轮并发让出，不污染整首歌曲的取消状态）。 */
    fun createChild(): SourceCancellation {
        val child = SourceCancellation()
        val cancelNow =
            synchronized(lock) {
                if (cancelled) {
                    true
                } else {
                    children.add(child)
                    false
                }
            }
        if (cancelNow) child.cancel()
        return child
    }

    fun detachChild(child: SourceCancellation) {
        synchronized(lock) { children.remove(child) }
    }

    /** 可从任意线程调用；重复调用幂等，中断所有已注册源与子域。 */
    fun cancel() {
        val toCancelSources: List<RandomAccessSource>
        val toCancelChildren: List<SourceCancellation>
        synchronized(lock) {
            cancelled = true
            toCancelSources = sources.toList()
            sources.clear()
            toCancelChildren = children.toList()
            children.clear()
        }
        for (source in toCancelSources) {
            runCatching { source.cancel() }
        }
        for (child in toCancelChildren) {
            runCatching { child.cancel() }
        }
    }
}
