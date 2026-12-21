package com.music2ktv.data.vocal

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object VocalFloatIpcIo {
    fun write(
        file: File,
        samples: FloatArray,
    ) {
        require(samples.size in 1..SherpaSeparator.MAX_SAMPLES) { "隔离推理采样数量无效" }
        val bytes = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { sample ->
            if (!sample.isFinite()) throw IOException("隔离推理采样包含无效值")
            bytes.putFloat(sample)
        }
        file.writeBytes(bytes.array())
    }

    fun read(
        file: File,
        frames: Int? = null,
    ): FloatArray {
        val length = file.length()
        if (length !in 4L..SherpaSeparator.MAX_SAMPLES * 4L || length % 4L != 0L || (frames != null && length != frames * 4L)) {
            throw IOException("隔离推理输入损坏")
        }
        val data = file.readBytes()
        if (data.size.toLong() != length) throw IOException("隔离推理文件在读取期间发生变化")
        val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray((length / 4L).toInt()) {
            bytes.float.also { if (!it.isFinite()) throw IOException("隔离推理采样包含无效值") }
        }
    }
}
