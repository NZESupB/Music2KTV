package com.music2ktv.engine.io

import java.util.Locale

/**
 * 播放磁盘缓存的纯策略：容量上限归一化、单曲可缓存判定与 LRU 淘汰选择。
 *
 * 这里只做决策、不做文件 IO；data 层按返回结论执行删除，保证「上限不被突破」与
 * 「单曲大于上限不缓存」在所有入口（写入前腾空间、缩小上限、手动清理）使用同一套规则。
 */
object DiskCachePolicy {
    const val DEFAULT_MAX_BYTES = 500L * 1024 * 1024
    const val MIN_MAX_BYTES = 100L * 1024 * 1024
    const val MAX_MAX_BYTES = 8L * 1024 * 1024 * 1024

    /** 缓存条目；[lastAccessMs] 越小表示越久未被访问。 */
    data class Entry(
        val key: String,
        val bytes: Long,
        val lastAccessMs: Long,
    )

    /** 0 表示关闭磁盘缓存，其余取值收敛到 [MIN_MAX_BYTES]..[MAX_MAX_BYTES]。 */
    fun normalizeMaxBytes(value: Long): Long = if (value <= 0L) 0L else value.coerceIn(MIN_MAX_BYTES, MAX_MAX_BYTES)

    /** 单曲大于上限时整体不缓存：否则写入后立刻被淘汰或占满全部空间，表现为「越播越慢」。 */
    fun isCacheable(
        songBytes: Long,
        maxBytes: Long,
    ): Boolean = songBytes > 0L && maxBytes > 0L && songBytes <= maxBytes

    /** 为 [incomingBytes] 新写入腾出空间；返回需要删除的条目，空表示无需淘汰。 */
    fun planForIncoming(
        usedBytes: Long,
        maxBytes: Long,
        incomingBytes: Long,
        entries: List<Entry>,
    ): List<Entry> {
        if (!isCacheable(incomingBytes, maxBytes)) return emptyList()
        return leastRecentlyUsedUntil(entries, usedBytes + incomingBytes - maxBytes)
    }

    /** 占用量收缩到 [maxBytes] 以内（缩小上限、启动自检、手动清理使用）。 */
    fun planTrim(
        usedBytes: Long,
        maxBytes: Long,
        entries: List<Entry>,
    ): List<Entry> = leastRecentlyUsedUntil(entries, usedBytes - maxBytes)

    /**
     * 按**需要释放的字节数**挑选条目；回收执行点（含在途片段预算）只按最新占用调用它，
     * 不再复用过期的候选列表。
     */
    fun planOverflow(
        overflowBytes: Long,
        entries: List<Entry>,
    ): List<Entry> = leastRecentlyUsedUntil(entries, overflowBytes)

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / 1_048_576.0
        return when {
            bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
            mb >= 10.0 -> String.format(Locale.US, "%.0f MB", mb)
            else -> String.format(Locale.US, "%.1f MB", mb)
        }
    }

    private fun leastRecentlyUsedUntil(
        entries: List<Entry>,
        overflowBytes: Long,
    ): List<Entry> {
        if (overflowBytes <= 0L) return emptyList()
        val victims = mutableListOf<Entry>()
        var freed = 0L
        for (entry in entries.sortedWith(compareBy({ it.lastAccessMs }, { it.key }))) {
            if (freed >= overflowBytes) break
            victims += entry
            freed += entry.bytes
        }
        return victims
    }
}
