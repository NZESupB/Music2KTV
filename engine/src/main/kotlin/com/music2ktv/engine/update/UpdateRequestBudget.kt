package com.music2ktv.engine.update

/** 元数据检查共用一个单调时钟预算；直连保留窗口，镜像均分尚未保留的时间。 */
class UpdateRequestBudget(
    private val directAttempts: List<Boolean>,
    totalBudgetMs: Long = 20_000L,
    maxAttemptMs: Long = 8_000L,
    private val clockNs: () -> Long = System::nanoTime,
) {
    init {
        require(totalBudgetMs > 0L && totalBudgetMs <= Long.MAX_VALUE / NANOS_PER_MS)
        require(maxAttemptMs > 0L && maxAttemptMs <= Long.MAX_VALUE / NANOS_PER_MS)
    }

    private val startedNs = clockNs()
    private val totalNs = totalBudgetMs * NANOS_PER_MS
    private val maxAttemptNs = maxAttemptMs * NANOS_PER_MS
    private val directReserveNs = minOf(maxAttemptNs, totalNs / (directAttempts.count { it } + 1))
    private val mirrorReserveNs =
        (totalNs - directAttempts.count { it } * directReserveNs) / directAttempts.count { !it }.coerceAtLeast(1)

    fun beginAttempt(index: Int): Window? {
        require(index in directAttempts.indices)
        val now = clockNs()
        val remaining = (totalNs - (now - startedNs)).coerceAtLeast(0L)
        val later = directAttempts.drop(index + 1)
        val reserved = later.count { it } * directReserveNs + later.count { !it } * mirrorReserveNs
        val allowance = minOf(maxAttemptNs, (remaining - reserved).coerceAtLeast(0L))
        return if (allowance > 0L) Window(now, allowance, clockNs) else null
    }

    /** 一次节点尝试内的所有请求、重定向及正文共用此窗口，不能重开计时。 */
    class Window internal constructor(
        private val startedNs: Long,
        private val allowanceNs: Long,
        private val clockNs: () -> Long,
    ) {
        fun remainingNanos(): Long = (allowanceNs - (clockNs() - startedNs)).coerceAtLeast(0L)
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
