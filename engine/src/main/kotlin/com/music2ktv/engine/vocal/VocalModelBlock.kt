package com.music2ktv.engine.vocal

/** Spleeter 的时频编码帧为 1024；补零后推理，再按实际返回长度裁去补齐部分。 */
object VocalModelBlock {
    const val ALIGNMENT = 1024
    const val MAX_INPUT_FRAMES = 600_000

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
        return Array(2) { channel -> channels[channel].copyOf(frameCount) }
    }
}
