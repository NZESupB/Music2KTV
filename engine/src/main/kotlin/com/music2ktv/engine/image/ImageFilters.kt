package com.music2ktv.engine.image

import java.util.Random

/**
 * 玻璃质感所需的像素级滤镜，作用于 ARGB_8888 整型像素数组。
 *
 * 模糊在降采样后的小图上执行一次（背景变化时才重算），而不是逐帧对 4K 画面做实时模糊：
 * 低端 TV 盒子 GPU 无法承受，且 API 31 以下没有 RenderEffect。
 */
object ImageFilters {
    /** 多次盒式模糊近似高斯（3 次即与高斯误差很小），原地处理；边缘按夹取像素处理。 */
    fun blur(
        pixels: IntArray,
        width: Int,
        height: Int,
        radius: Int,
        passes: Int = 3,
    ) {
        require(width > 0 && height > 0 && pixels.size >= width * height) { "像素尺寸非法：${width}x$height size=${pixels.size}" }
        require(radius >= 0 && passes >= 1) { "radius=$radius passes=$passes 非法" }
        if (radius == 0) return
        val tmp = IntArray(width * height)
        repeat(passes) {
            boxPass(pixels, tmp, width, height, radius, horizontal = true)
            boxPass(tmp, pixels, width, height, radius, horizontal = false)
        }
    }

    /** 生成 [size]×[size] 不透明灰度噪点，平铺后以低透明度叠加，用于掩盖大面积渐变在 8bit 面板上的色带。 */
    fun grain(
        size: Int,
        seed: Long = 7L,
    ): IntArray {
        require(size > 0) { "size=$size 非法" }
        val rnd = Random(seed)
        return IntArray(size * size) {
            val v = rnd.nextInt(256)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }

    private fun boxPass(
        src: IntArray,
        dst: IntArray,
        w: Int,
        h: Int,
        r: Int,
        horizontal: Boolean,
    ) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val window = 2 * r + 1
        val half = window / 2
        for (line in 0 until lines) {
            var a = 0
            var red = 0
            var green = 0
            var blue = 0
            for (i in -r..r) {
                val p = src[index(line, i, len, w, horizontal)]
                a += p ushr 24
                red += p shr 16 and 0xFF
                green += p shr 8 and 0xFF
                blue += p and 0xFF
            }
            for (i in 0 until len) {
                dst[index(line, i, len, w, horizontal)] =
                    ((a + half) / window shl 24) or ((red + half) / window shl 16) or ((green + half) / window shl 8) or
                    ((blue + half) / window)
                val out = src[index(line, i - r, len, w, horizontal)]
                val inn = src[index(line, i + r + 1, len, w, horizontal)]
                a += (inn ushr 24) - (out ushr 24)
                red += (inn shr 16 and 0xFF) - (out shr 16 and 0xFF)
                green += (inn shr 8 and 0xFF) - (out shr 8 and 0xFF)
                blue += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }

    private fun index(
        line: Int,
        pos: Int,
        len: Int,
        w: Int,
        horizontal: Boolean,
    ): Int {
        val c = pos.coerceIn(0, len - 1)
        return if (horizontal) line * w + c else c * w + line
    }
}
