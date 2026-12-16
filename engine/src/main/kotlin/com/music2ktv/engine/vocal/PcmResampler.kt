package com.music2ktv.engine.vocal

import kotlin.math.floor
import kotlin.math.roundToLong

/** 后台有限块的线性重采样；所有声道共享帧坐标，保持左右声道对齐。 */
object PcmResampler {
    fun resample(
        samples: FloatArray,
        inputSampleRate: Int,
        outputSampleRate: Int,
        channels: Int = 2,
    ): FloatArray {
        require(channels > 0 && samples.size % channels == 0)
        require(inputSampleRate > 0 && outputSampleRate > 0)
        if (inputSampleRate == outputSampleRate || samples.isEmpty()) return samples.copyOf()
        val inputFrames = samples.size / channels
        val outputFrames = (inputFrames.toDouble() * outputSampleRate / inputSampleRate).roundToLong()
        require(outputFrames <= Int.MAX_VALUE / channels)
        return FloatArray(outputFrames.toInt() * channels) { sample ->
            val position = (sample / channels).toDouble() * inputSampleRate / outputSampleRate
            sampleAt(samples, channels, position, sample % channels)
        }
    }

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
