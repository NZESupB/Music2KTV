package com.music2ktv.engine.layout

/** 网格布局纯计算逻辑。 */
object GridLayout {
    /**
     * 按可用宽度与最小列宽计算自适应列数，至少返回 1，至多返回 [maxColumns]。
     */
    fun columnCount(
        availableWidthDp: Float,
        minColumnWidthDp: Float = 280f,
        spacingDp: Float = 8f,
        maxColumns: Int = 4,
        horizontalPaddingDp: Float = 0f,
    ): Int {
        val contentWidthDp = availableWidthDp - horizontalPaddingDp.coerceAtLeast(0f)
        if (contentWidthDp <= 0f || minColumnWidthDp <= 0f) return 1
        val gap = spacingDp.coerceAtLeast(0f)
        val raw = ((contentWidthDp + gap) / (minColumnWidthDp + gap)).toInt()
        return raw.coerceIn(1, maxColumns.coerceAtLeast(1))
    }
}
