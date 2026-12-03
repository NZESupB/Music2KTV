package com.music2ktv.engine.layout

import org.junit.Assert.assertEquals
import org.junit.Test

class GridLayoutTest {
    @Test
    fun columnCountHandlesInvalidAndSmallWidths() {
        assertEquals(1, GridLayout.columnCount(0f))
        assertEquals(1, GridLayout.columnCount(-100f))
        assertEquals(1, GridLayout.columnCount(460f, minColumnWidthDp = 280f, spacingDp = 8f))
    }

    @Test
    fun columnCountAdaptsAcrossPhoneAndTvWidths() {
        // 典型手机横屏扣除侧栏与内边距约 710-780dp -> 2 列；更宽横屏 >= 856dp -> 3 列
        assertEquals(2, GridLayout.columnCount(712f, minColumnWidthDp = 280f, spacingDp = 8f))
        assertEquals(2, GridLayout.columnCount(780f, minColumnWidthDp = 280f, spacingDp = 8f))
        assertEquals(3, GridLayout.columnCount(860f, minColumnWidthDp = 280f, spacingDp = 8f))
        // 受 maxColumns 限制
        assertEquals(4, GridLayout.columnCount(2000f, minColumnWidthDp = 280f, spacingDp = 8f, maxColumns = 4))
    }

    @Test
    fun columnCountDeductsHorizontalPaddingAtTwoColumnBoundary() {
        // 两侧各 4dp（共 8dp）网格内边距：568dp 扣除后仅 560dp，单列；576dp 扣除后 568dp（280 + 8 + 280），两列
        assertEquals(1, GridLayout.columnCount(568f, minColumnWidthDp = 280f, spacingDp = 8f, horizontalPaddingDp = 8f))
        assertEquals(2, GridLayout.columnCount(576f, minColumnWidthDp = 280f, spacingDp = 8f, horizontalPaddingDp = 8f))
    }
}
