package com.music2ktv.engine.vocal

/** 对交叠区使用互补权重；两份相同波形拼接后保持原幅度，不引入 3 dB 增益。 */
object VocalChunkStitcher {
    fun blendOverlap(
        previousTail: FloatArray,
        currentHead: FloatArray,
        channels: Int = 2,
    ): FloatArray {
        require(channels > 0)
        require(previousTail.size == currentHead.size && previousTail.size % channels == 0)
        val frames = previousTail.size / channels
        return FloatArray(previousTail.size) { sample ->
            val weight = (sample / channels + 1).toDouble() / (frames + 1.0)
            (previousTail[sample] * (1.0 - weight) + currentHead[sample] * weight).toFloat()
        }
    }

    fun join(
        previous: FloatArray,
        current: FloatArray,
        overlapFrames: Int,
        channels: Int = 2,
    ): FloatArray {
        require(channels > 0)
        require(previous.size % channels == 0 && current.size % channels == 0)
        require(overlapFrames >= 0 && overlapFrames <= minOf(previous.size, current.size) / channels)
        val overlapSamples = Math.multiplyExact(overlapFrames, channels)
        val prefixSamples = previous.size - overlapSamples
        val result = FloatArray(Math.addExact(prefixSamples, current.size))
        previous.copyInto(result, endIndex = prefixSamples)
        blendOverlap(previous.copyOfRange(prefixSamples, previous.size), current.copyOfRange(0, overlapSamples), channels)
            .copyInto(result, destinationOffset = prefixSamples)
        current.copyInto(result, destinationOffset = previous.size, startIndex = overlapSamples)
        return result
    }
}
