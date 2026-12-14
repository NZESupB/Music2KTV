package com.music2ktv.data.vocal

import androidx.annotation.Keep
import com.music2ktv.engine.vocal.VocalModelBlock
import java.io.Closeable
import java.io.File

/** 仅由后台分离任务调用；每次推理的样本量由分块规划限制。 */
@Keep
class SherpaSeparator(
    modelDir: File,
    threads: Int = 2,
) : Closeable {
    private var handle: Long

    init {
        require(threads in 1..4)
        System.loadLibrary("music2ktv_vocal")
        handle =
            create(
                File(modelDir, "vocals.fp16.onnx").absolutePath,
                File(modelDir, "accompaniment.fp16.onnx").absolutePath,
                threads,
            )
        check(handle != 0L) { "Spleeter 模型初始化失败" }
    }

    @Synchronized
    fun separate(
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int = SAMPLE_RATE,
    ): Array<FloatArray> {
        check(handle != 0L) { "Spleeter 已关闭" }
        require(sampleRate == SAMPLE_RATE) { "Spleeter 分块必须使用 44100 Hz" }
        require(left.isNotEmpty() && left.size == right.size && left.size <= MAX_SAMPLES)
        require(left.all(Float::isFinite) && right.all(Float::isFinite))
        // 非整编码帧会被模型截去尾部；先补齐，JNI 按真实输出长度读取，再裁回请求范围。
        val output = process(handle, VocalModelBlock.pad(left), VocalModelBlock.pad(right))
        return VocalModelBlock.cropOutput(output, left.size)
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            destroy(handle)
            handle = 0
        }
    }

    private external fun create(
        vocals: String,
        accompaniment: String,
        threads: Int,
    ): Long

    private external fun process(
        handle: Long,
        left: FloatArray,
        right: FloatArray,
    ): Array<FloatArray>

    private external fun destroy(handle: Long)

    companion object {
        const val SAMPLE_RATE = VocalModelBlock.SAMPLE_RATE
        const val MAX_SAMPLES = VocalModelBlock.MAX_INPUT_FRAMES
    }
}
