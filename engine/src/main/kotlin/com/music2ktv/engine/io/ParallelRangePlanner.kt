package com.music2ktv.engine.io

/** 左闭右开字节区间 `[start, endExclusive)`。 */
data class ByteRange(
    val start: Long,
    val endExclusive: Long,
) {
    init {
        require(start >= 0L && endExclusive > start) { "非法字节区间：[$start, $endExclusive)" }
    }

    val length: Long get() = endExclusive - start
}

/**
 * 连续空洞的并发长流切分计划：
 * - [primary] 负责起播冲刺与首段读取；
 * - [auxiliaries] 在起播达门限且确认支持 206 后错峰启动，各自锁定互不重叠的缓存空洞并发写入。
 */
data class ParallelRangePlan(
    val primary: ByteRange,
    val auxiliaries: List<ByteRange> = emptyList(),
) {
    val allRanges: List<ByteRange> get() = listOf(primary) + auxiliaries
    val isParallel: Boolean get() = auxiliaries.isNotEmpty()
}

/**
 * WebDAV 播放回填的并发区间规划器（纯逻辑，零平台依赖）。
 *
 * 仅对 WebDAV 远程源且连续空洞足够大时规划互不重叠的多条长流，SMB/本地/小空洞自动保持单流。
 * 将 [MAX_CONCURRENCY] 设为 1 即可秒级回退单流模式。
 */
object ParallelRangePlanner {
    /** 全局最大并发流数；回滚开关：改为 1 即禁用多流并发。 */
    const val MAX_CONCURRENCY = 4

    /** 默认并发流数（普通空洞）。 */
    const val DEFAULT_CONCURRENCY = 3

    /** 达到该空洞大小时升至 [MAX_CONCURRENCY] 路并发（16 MiB）。 */
    const val LARGE_HOLE_THRESHOLD_BYTES = 16L * 1024L * 1024L

    /** 单条并发流最小区间长度（2 MiB），避免为短区间额外支付远端 TTFB。 */
    const val MIN_SEGMENT_BYTES = 2L * 1024L * 1024L

    /** 切分步长对齐粒度（256 KiB），与磁盘缓存标准分片对齐减少碎片。 */
    const val SEGMENT_ALIGNMENT_BYTES = 256L * 1024L

    /**
     * 为连续空洞 `[start, endExclusive)` 生成单流或多流读取计划。
     *
     * @param allowParallel 仅 WebDAV 且当前未触发服务端限流降级时为 true。
     * @param maxStreams 调用方可进一步收紧并发上限（测试/降级用）。
     */
    fun plan(
        start: Long,
        endExclusive: Long,
        allowParallel: Boolean,
        maxStreams: Int = MAX_CONCURRENCY,
        minSegmentBytes: Long = MIN_SEGMENT_BYTES,
    ): ParallelRangePlan {
        require(start >= 0L && endExclusive > start) { "非法空洞范围：[$start, $endExclusive)" }
        require(minSegmentBytes > 0L) { "最小分段长度必须大于 0：$minSegmentBytes" }
        val total = endExclusive - start
        val full = ByteRange(start, endExclusive)
        val cap = minOf(MAX_CONCURRENCY, maxStreams)
        if (!allowParallel || cap <= 1) return ParallelRangePlan(primary = full)

        val desired =
            if (total >= LARGE_HOLE_THRESHOLD_BYTES) {
                minOf(MAX_CONCURRENCY, cap)
            } else {
                minOf(DEFAULT_CONCURRENCY, cap)
            }
        val maxBySize = (total / minSegmentBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val streamCount = minOf(desired, maxBySize)
        if (streamCount <= 1) return ParallelRangePlan(primary = full)

        val rawStep = total / streamCount
        val alignedStep =
            if (rawStep >= SEGMENT_ALIGNMENT_BYTES && minSegmentBytes >= SEGMENT_ALIGNMENT_BYTES) {
                ((rawStep / SEGMENT_ALIGNMENT_BYTES) * SEGMENT_ALIGNMENT_BYTES).coerceAtLeast(minSegmentBytes)
            } else {
                rawStep.coerceAtLeast(minSegmentBytes)
            }

        val ranges = ArrayList<ByteRange>(streamCount)
        var cursor = start
        for (i in 0 until streamCount) {
            val isLast = i == streamCount - 1
            val nextEnd =
                if (isLast) {
                    endExclusive
                } else {
                    val candidate = cursor + alignedStep
                    val remainingAfter = endExclusive - candidate
                    if (remainingAfter < minSegmentBytes) endExclusive else candidate
                }
            ranges += ByteRange(cursor, nextEnd)
            cursor = nextEnd
            if (cursor >= endExclusive) break
        }
        return ParallelRangePlan(
            primary = ranges.first(),
            auxiliaries = ranges.drop(1),
        )
    }
}
