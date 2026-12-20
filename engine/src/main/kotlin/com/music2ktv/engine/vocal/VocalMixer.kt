package com.music2ktv.engine.vocal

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
}
