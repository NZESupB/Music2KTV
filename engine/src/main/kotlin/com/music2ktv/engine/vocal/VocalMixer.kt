package com.music2ktv.engine.vocal

import kotlin.math.roundToInt

/** 原唱与已分离伴奏线性混合；不再串联中置抵消 DSP。 */
object VocalMixer {
    fun sample(
        original: Float,
        accompaniment: Float,
        strength: Float,
    ): Float =
        when (strength) {
            0f -> original
            1f -> accompaniment
            else -> original * (1f - strength) + accompaniment * strength
        }

    fun mix(
        original: FloatArray,
        accompaniment: FloatArray,
        strength: Float,
    ): FloatArray {
        require(original.size == accompaniment.size)
        require(strength.isFinite() && strength in 0f..1f)
        if (strength == 0f) return original.copyOf()
        if (strength == 1f) return accompaniment.copyOf()
        return FloatArray(original.size) { original[it] * (1f - strength) + accompaniment[it] * strength }
    }

    fun mixPcm16(
        original: ShortArray,
        accompaniment: ShortArray,
        strength: Float,
    ): ShortArray {
        require(original.size == accompaniment.size)
        require(strength.isFinite() && strength in 0f..1f)
        if (strength == 0f) return original.copyOf()
        if (strength == 1f) return accompaniment.copyOf()
        return ShortArray(original.size) {
            (original[it] * (1f - strength) + accompaniment[it] * strength)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    /** 仅用于整曲开头；第一帧归零，避免模型边缘伪影在起播时产生瞬态。 */
    fun fadeIn(
        samples: FloatArray,
        frames: Int,
        channels: Int = 2,
    ) {
        require(channels > 0 && samples.size % channels == 0)
        require(frames >= 0)
        val count = minOf(frames, samples.size / channels)
        for (frame in 0 until count) {
            val gain = if (frames <= 1) 0f else frame.toFloat() / (frames - 1)
            repeat(channels) { channel -> samples[frame * channels + channel] *= gain }
        }
    }
}
