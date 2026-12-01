package com.music2ktv.engine.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ImageFiltersTest {
    private fun red(p: Int) = p shr 16 and 0xFF

    @Test
    fun uniformImageIsUnchanged() {
        val c = 0xC0336699.toInt()
        val px = IntArray(16 * 9) { c }
        ImageFilters.blur(px, 16, 9, radius = 3)
        assertTrue(px.all { it == c })
    }

    @Test
    fun radiusZeroIsNoOp() {
        val px = IntArray(25) { it * 1000 }
        val before = px.copyOf()
        ImageFilters.blur(px, 5, 5, radius = 0)
        assertTrue(before.contentEquals(px))
    }

    @Test
    fun impulseSpreadsSymmetricallyAndConservesEnergy() {
        val w = 31
        val black = 0xFF000000.toInt()
        val px = IntArray(w * w) { black }
        px[15 * w + 15] = 0xFFFFFFFF.toInt()
        ImageFilters.blur(px, w, w, radius = 2)
        val center = red(px[15 * w + 15])
        assertTrue("中心应被摊薄：$center", center in 1..254)
        assertEquals(red(px[15 * w + 13]), red(px[15 * w + 17]))
        assertEquals(red(px[13 * w + 15]), red(px[17 * w + 15]))
        assertTrue(red(px[15 * w + 13]) < center)
        assertTrue(px.all { it ushr 24 == 0xFF })
        val total = px.sumOf { red(it) }
        assertTrue("能量应近似守恒：$total", abs(total - 255) <= 40)
    }

    @Test
    fun thinImagesUseEdgeClamp() {
        val px = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        ImageFilters.blur(px, 1, 3, radius = 4)
        assertEquals(red(px[0]), red(px[2]))
        ImageFilters.blur(px, 3, 1, radius = 4)
        assertEquals(red(px[0]), red(px[2]))
    }

    @Test
    fun invalidArgumentsRejected() {
        assertThrows(IllegalArgumentException::class.java) { ImageFilters.blur(IntArray(3), 2, 2, 1) }
        assertThrows(IllegalArgumentException::class.java) { ImageFilters.blur(IntArray(4), 2, 2, -1) }
        assertThrows(IllegalArgumentException::class.java) { ImageFilters.grain(0) }
    }

    @Test
    fun grainIsDeterministicOpaqueAndVaried() {
        val a = ImageFilters.grain(32, seed = 1)
        assertTrue(a.contentEquals(ImageFilters.grain(32, seed = 1)))
        assertFalse(a.contentEquals(ImageFilters.grain(32, seed = 2)))
        assertEquals(32 * 32, a.size)
        assertTrue(a.all { it ushr 24 == 0xFF && red(it) == (it and 0xFF) })
        assertTrue(a.map { red(it) }.toSet().size > 100)
    }
}
