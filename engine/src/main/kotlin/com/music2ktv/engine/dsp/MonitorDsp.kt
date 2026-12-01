package com.music2ktv.engine.dsp

/** 单声道返听的音量与轻混响；两个短延迟反馈，处理过程不分配内存。 */
class MonitorDsp(
    sampleRate: Int,
) {
    init {
        require(sampleRate in 8_000..192_000)
    }

    private val first = FloatArray((sampleRate * 0.037f).toInt().coerceAtLeast(1))
    private val second = FloatArray((sampleRate * 0.053f).toInt().coerceAtLeast(1))
    private var a = 0
    private var b = 0
    private var wasReverb = false

    fun process(
        samples: ShortArray,
        count: Int,
        gain: Float,
        reverb: Boolean,
    ) {
        require(count in 0..samples.size && gain.isFinite() && gain in 0f..1f)
        if (wasReverb != reverb) {
            first.fill(0f)
            second.fill(0f)
            a = 0
            b = 0
            wasReverb = reverb
        }
        for (i in 0 until count) {
            val dry = samples[i].toFloat()
            val mixed =
                if (reverb) {
                    val tail = (first[a] + second[b]) * 0.5f
                    first[a] = dry + first[a] * 0.28f
                    second[b] = dry + second[b] * 0.23f
                    a = (a + 1) % first.size
                    b = (b + 1) % second.size
                    dry * 0.78f + tail * 0.22f
                } else {
                    dry
                }
            samples[i] = (mixed * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
