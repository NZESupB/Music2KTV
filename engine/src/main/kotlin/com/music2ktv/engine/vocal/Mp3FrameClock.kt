package com.music2ktv.engine.vocal

class Mp3FrameClock(
    private val sampleRate: Int,
    startUs: Long,
) {
    private val samplesPerPacket = if (sampleRate >= 32_000) 1152L else 576L
    val skipPackets = VocalChunkPlanner.frameAtPositionUs(startUs, sampleRate) / samplesPerPacket
    private var samples = skipPackets * samplesPerPacket

    fun nextTimeUs(): Long {
        val time = samples * 1_000_000L / sampleRate
        samples += samplesPerPacket
        return time
    }
}
