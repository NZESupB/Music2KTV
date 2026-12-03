package com.music2ktv.engine.image

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 从封面提取出的深色氛围背景渐变（顶/底）与点缀亮色，ARGB 均不透明。 */
data class AmbientColors(
    val topArgb: Long,
    val bottomArgb: Long,
    val accentArgb: Long,
)

/**
 * 从降采样封面像素提取深色 KTV 氛围色，保证亮色歌词与白色文字在玻璃和背景上维持高对比度。
 */
object AmbientPalette {
    private const val HUE_BINS = 24
    private const val MIN_ALPHA = 128

    /** 提取失败（空数组或全透明）时返回 null，由调用方退回模板默认渐变。 */
    fun extract(pixels: IntArray): AmbientColors? {
        if (pixels.isEmpty()) return null

        val binWeight = FloatArray(HUE_BINS)
        val binR = FloatArray(HUE_BINS)
        val binG = FloatArray(HUE_BINS)
        val binB = FloatArray(HUE_BINS)

        var validCount = 0
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f

        for (p in pixels) {
            val a = (p ushr 24) and 0xFF
            if (a < MIN_ALPHA) continue
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            validCount++
            sumR += r
            sumG += g
            sumB += b

            val (h, s, v) = rgbToHsv(r, g, b)
            // 忽略过暗与接近纯白的高光像素，避免稀释主色调
            if (v < 0.08f || (v > 0.96f && s < 0.12f)) continue
            if (s >= 0.18f && v >= 0.12f) {
                val bin = ((h / 360f) * HUE_BINS).toInt().coerceIn(0, HUE_BINS - 1)
                val w = s * (0.4f + 0.6f * v)
                binWeight[bin] += w
                binR[bin] += r * w
                binG[bin] += g * w
                binB[bin] += b * w
            }
        }

        if (validCount == 0) return null

        val primaryBin = binWeight.indices.maxByOrNull { binWeight[it] } ?: 0
        val hasChroma = binWeight[primaryBin] > 0f
        val baseHsv =
            if (hasChroma) {
                val w = binWeight[primaryBin]
                rgbToHsv((binR[primaryBin] / w).roundToInt(), (binG[primaryBin] / w).roundToInt(), (binB[primaryBin] / w).roundToInt())
            } else {
                rgbToHsv((sumR / validCount).roundToInt(), (sumG / validCount).roundToInt(), (sumB / validCount).roundToInt())
            }

        val secondaryBin =
            if (hasChroma) {
                binWeight.indices
                    .filter { hueDistanceDeg(it * (360f / HUE_BINS), primaryBin * (360f / HUE_BINS)) >= 45f }
                    .maxByOrNull { binWeight[it] }
                    ?.takeIf { binWeight[it] >= binWeight[primaryBin] * 0.20f }
            } else {
                null
            }

        val secondHsv =
            if (secondaryBin != null) {
                val w = binWeight[secondaryBin]
                rgbToHsv(
                    (binR[secondaryBin] / w).roundToInt(),
                    (binG[secondaryBin] / w).roundToInt(),
                    (binB[secondaryBin] / w).roundToInt(),
                )
            } else {
                floatArrayOf((baseHsv[0] + 38f) % 360f, baseHsv[1], baseHsv[2])
            }

        val topSat = if (hasChroma) baseHsv[1].coerceIn(0.38f, 0.78f) else baseHsv[1].coerceAtMost(0.18f)
        val topVal = if (hasChroma) baseHsv[2].coerceIn(0.24f, 0.36f) else 0.22f
        val bottomSat = if (hasChroma) secondHsv[1].coerceIn(0.32f, 0.72f) else secondHsv[1].coerceAtMost(0.16f)
        val bottomVal = if (hasChroma) secondHsv[2].coerceIn(0.11f, 0.18f) else 0.10f
        val accentSat = if (hasChroma) max(baseHsv[1], 0.65f).coerceAtMost(0.92f) else 0.25f
        val accentVal = if (hasChroma) 0.72f else 0.45f

        return AmbientColors(
            topArgb = hsvToArgb(baseHsv[0], topSat, topVal),
            bottomArgb = hsvToArgb(secondHsv[0], bottomSat, bottomVal),
            accentArgb = hsvToArgb(baseHsv[0], accentSat, accentVal),
        )
    }

    private fun hueDistanceDeg(
        a: Float,
        b: Float,
    ): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    private fun rgbToHsv(
        r: Int,
        g: Int,
        b: Int,
    ): FloatArray {
        val rf = r.coerceIn(0, 255) / 255f
        val gf = g.coerceIn(0, 255) / 255f
        val bf = b.coerceIn(0, 255) / 255f
        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC
        val h =
            when {
                delta < 1e-5f -> 0f
                maxC == rf -> 60f * (((gf - bf) / delta) % 6f)
                maxC == gf -> 60f * (((bf - rf) / delta) + 2f)
                else -> 60f * (((rf - gf) / delta) + 4f)
            }.let { if (it < 0f) it + 360f else it }
        val s = if (maxC < 1e-5f) 0f else delta / maxC
        return floatArrayOf(h, s, maxC)
    }

    private fun hsvToArgb(
        h: Float,
        s: Float,
        v: Float,
    ): Long {
        val c = v * s
        val hh = ((h % 360f) + 360f) % 360f / 60f
        val x = c * (1f - abs(hh % 2f - 1f))
        val m = v - c
        val (rf, gf, bf) =
            when {
                hh < 1f -> Triple(c, x, 0f)
                hh < 2f -> Triple(x, c, 0f)
                hh < 3f -> Triple(0f, c, x)
                hh < 4f -> Triple(0f, x, c)
                hh < 5f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
        val r = ((rf + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((gf + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((bf + m) * 255f).roundToInt().coerceIn(0, 255)
        return 0xFF000000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
    }
}
