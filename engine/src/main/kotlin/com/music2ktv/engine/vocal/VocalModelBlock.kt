package com.music2ktv.engine.vocal

import java.io.IOException
import java.nio.ByteBuffer

/** Spleeter 的时频编码帧为 1024；补零后推理，再按实际返回长度裁去补齐部分。 */
object VocalModelBlock {
    const val SAMPLE_RATE = 44_100
    const val CONTEXT_FRAMES = SAMPLE_RATE / 2
    const val ALIGNMENT = 1024
    const val MAX_INPUT_FRAMES = 600_000
    const val EOF_TOLERANCE_FRAMES = 4096L

    fun playbackTotal(
        durationUs: Long,
        verifiedEnd: Long?,
    ): Long? {
        val reported = VocalChunkPlanner.frameAtPositionUs(durationUs.coerceAtLeast(0), SAMPLE_RATE).takeIf { it > 0 }
        if (verifiedEnd == null || verifiedEnd <= 0) return reported
        return if (reported == null || kotlin.math.abs(verifiedEnd - reported) <= EOF_TOLERANCE_FRAMES) verifiedEnd else reported
    }

    fun paddedFrameCount(frameCount: Int): Int {
        require(frameCount in 1..MAX_INPUT_FRAMES) { "Spleeter 分块长度无效" }
        return ((frameCount + ALIGNMENT - 1) / ALIGNMENT) * ALIGNMENT
    }

    fun pad(samples: FloatArray): FloatArray {
        val paddedCount = paddedFrameCount(samples.size)
        return if (samples.size == paddedCount) samples else samples.copyOf(paddedCount)
    }

    fun cropOutput(
        channels: Array<FloatArray>,
        frameCount: Int,
    ): Array<FloatArray> {
        paddedFrameCount(frameCount)
        require(channels.size == 2 && channels.all { it.size >= frameCount }) {
            "Spleeter 输出未覆盖输入分块：需要 $frameCount 帧"
        }
        require(channels[0].size == channels[1].size) { "Spleeter 输出声道长度不一致" }
        return if (channels[0].size == frameCount) channels else Array(2) { channel -> channels[channel].copyOf(frameCount) }
    }
}

class VocalDecodeWindow(
    private val chunk: VocalChunk,
) {
    private val firstFrame = chunk.startFrame - VocalModelBlock.CONTEXT_FRAMES
    private val frameCount = chunk.frameCount + 2 * VocalModelBlock.CONTEXT_FRAMES
    val startUs = timeUs(firstFrame.coerceAtLeast(0L))
    val endUs = timeUs(firstFrame + frameCount)

    private fun timeUs(frame: Long): Long = (frame * 1_000_000L + VocalModelBlock.SAMPLE_RATE - 1) / VocalModelBlock.SAMPLE_RATE

    fun resolveTotal(
        reportedFrames: Long?,
        decodedFrames: Int,
        sampleRate: Int,
        endOfStream: Boolean,
    ): Long? {
        require(sampleRate > 0)
        if (decodedFrames <= 0) throw IOException("分块没有有效的音频采样")
        val sourceEnd = VocalChunkPlanner.frameAtPositionUs(startUs, sampleRate) + decodedFrames
        val decodedEnd = (sourceEnd * VocalModelBlock.SAMPLE_RATE + sampleRate - 1) / sampleRate
        if (decodedEnd <= chunk.startFrame) throw IOException("音频未覆盖分块核心区")
        if (!endOfStream) {
            if (decodedEnd < chunk.startFrame + chunk.frameCount) throw IOException("分块音频解码不完整")
            return reportedFrames?.takeIf { it >= decodedEnd }
        }
        if (reportedFrames != null && reportedFrames - decodedEnd > VocalModelBlock.EOF_TOLERANCE_FRAMES) {
            throw IOException("音频提前结束，未覆盖播放时长")
        }
        return decodedEnd
    }

    fun input(
        samples: FloatArray,
        sampleRate: Int,
    ): FloatArray {
        val sourceStart = VocalChunkPlanner.frameAtPositionUs(startUs, sampleRate)
        val lastSource = (chunk.startFrame + chunk.frameCount - 1) * sampleRate / VocalModelBlock.SAMPLE_RATE
        require(lastSource < sourceStart + samples.size) { "解码 PCM 未覆盖分块核心区" }
        val output = FloatArray(frameCount)
        val offset = (-firstFrame).coerceAtLeast(0L).toInt()
        if (sampleRate == VocalModelBlock.SAMPLE_RATE) {
            samples.copyInto(output, offset, endIndex = minOf(samples.size, frameCount - offset))
        } else {
            for (index in offset until frameCount) {
                val source = (firstFrame + index).toDouble() * sampleRate / VocalModelBlock.SAMPLE_RATE - sourceStart
                if (source >= samples.size) break
                output[index] = PcmResampler.sampleAt(samples, 1, source.coerceAtLeast(0.0), 0)
            }
        }
        return output
    }

    fun core(channels: Array<FloatArray>): FloatArray {
        require(channels.size == 2 && channels.all { it.size >= VocalModelBlock.CONTEXT_FRAMES + chunk.frameCount }) {
            "AI 输出未覆盖分块核心区"
        }
        return FloatArray(chunk.frameCount * 2) { channels[it % 2][VocalModelBlock.CONTEXT_FRAMES + it / 2] }
    }
}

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

class Mp3PacketWindow {
    private val tail = arrayOfNulls<ByteArray>(96)
    private var first = 0L
    private var next = 0L
    private var cursor = 0L

    fun canResume(target: Long): Boolean = target >= first

    fun reset() {
        tail.fill(null)
        first = 0L
        next = 0L
        cursor = 0L
    }

    fun position(
        target: Long,
        advance: () -> Boolean,
    ) {
        require(canResume(target))
        while (next < target) {
            if (!advance()) throw IOException("MP3 音频早于目标分块结束")
            next++
            first = next
        }
        cursor = target
    }

    fun hasBufferedPacket(): Boolean = cursor < next

    fun replay(input: ByteBuffer): Int {
        check(hasBufferedPacket())
        val packet = checkNotNull(tail[(cursor % tail.size).toInt()])
        input.put(packet)
        cursor++
        return packet.size
    }

    fun record(
        input: ByteBuffer,
        size: Int,
    ) {
        check(cursor == next)
        require(size in 1..4096) { "MP3 压缩帧长度异常" }
        val packet = ByteArray(size)
        input.duplicate().apply { position(0) }.get(packet)
        tail[(next % tail.size).toInt()] = packet
        next++
        cursor = next
        first = maxOf(first, next - tail.size)
    }
}
