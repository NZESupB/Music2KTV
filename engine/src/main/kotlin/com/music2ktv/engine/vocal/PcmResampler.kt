package com.music2ktv.engine.vocal

import kotlin.math.floor

/** 后台有限块的线性重采样；所有声道共享帧坐标，保持左右声道对齐。 */
object PcmResampler {
    fun sampleAt(
        samples: FloatArray,
        channels: Int,
        framePosition: Double,
        channel: Int,
    ): Float {
        require(channels > 0 && samples.isNotEmpty() && samples.size % channels == 0)
        require(channel in 0 until channels)
        require(framePosition.isFinite() && framePosition >= 0.0)
        val lastFrame = samples.size / channels - 1
        val frame = minOf(floor(framePosition).toLong(), lastFrame.toLong()).toInt()
        val next = minOf(frame + 1, lastFrame)
        val fraction = if (framePosition >= lastFrame) 0.0 else framePosition - frame
        return (samples[frame * channels + channel] * (1.0 - fraction) + samples[next * channels + channel] * fraction).toFloat()
    }
}
