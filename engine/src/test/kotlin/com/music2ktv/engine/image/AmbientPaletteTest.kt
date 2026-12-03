package com.music2ktv.engine.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientPaletteTest {
    private fun brightness(argb: Long): Int {
        val r = (argb shr 16 and 0xFF).toInt()
        val g = (argb shr 8 and 0xFF).toInt()
        val b = (argb and 0xFF).toInt()
        return maxOf(r, g, b)
    }

    @Test
    fun emptyOrTransparentReturnsNull() {
        assertNull(AmbientPalette.extract(intArrayOf()))
        assertNull(AmbientPalette.extract(IntArray(16) { 0x00FF0000 }))
    }

    @Test
    fun vibrantCoverProducesHarmonizedDarkGradientAndOpaqueAccent() {
        val brightRed = 0xFFFF2030.toInt()
        val pixels = IntArray(64) { brightRed }
        val result = AmbientPalette.extract(pixels)
        assertNotNull(result)
        result!!
        assertEquals(0xFFL, result.topArgb ushr 24)
        assertEquals(0xFFL, result.bottomArgb ushr 24)
        assertEquals(0xFFL, result.accentArgb ushr 24)
        // 顶部和底部色阶都收敛到暗背景亮度范围，保证亮色歌词可读
        assertTrue(brightness(result.topArgb) in 50..100)
        assertTrue(brightness(result.bottomArgb) in 20..55)
        assertTrue(brightness(result.accentArgb) > brightness(result.topArgb))
    }

    @Test
    fun dualToneCoverPicksDistinctSecondaryHue() {
        val cyan = 0xFF00E5FF.toInt()
        val magenta = 0xFFFF2EC4.toInt()
        val pixels = IntArray(100) { idx -> if (idx < 65) cyan else magenta }
        val result = AmbientPalette.extract(pixels)!!
        assertNotEquals(result.topArgb, result.bottomArgb)
        assertTrue((result.topArgb and 0xFFL) > ((result.topArgb shr 16) and 0xFFL))
    }

    @Test
    fun grayscaleCoverFallsBackWithoutCrash() {
        val gray = 0xFF9A9A9A.toInt()
        val result = AmbientPalette.extract(IntArray(32) { gray })
        assertNotNull(result)
        result!!
        assertEquals(0xFFL, result.topArgb ushr 24)
        assertEquals(0xFFL, result.bottomArgb ushr 24)
        assertTrue(brightness(result.topArgb) > brightness(result.bottomArgb))
    }
}
