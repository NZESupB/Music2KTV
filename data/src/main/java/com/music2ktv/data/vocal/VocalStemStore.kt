package com.music2ktv.data.vocal

import com.music2ktv.engine.vocal.VocalChunkPlanner
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 独立的 300MB PCM16 分轨缓存；文件只由后台 owner 读写，音频线程持有不可变内存快照。 */
internal class VocalStemStore(
    private val directory: File,
) {
    companion object {
        const val MAX_BYTES = 300L * 1024L * 1024L
    }

    private fun file(
        key: String,
        index: Long,
    ) = File(directory, "$key-$index.pcm")

    @Synchronized
    fun read(
        key: String,
        index: Long,
    ): FloatArray? {
        val target = file(key, index)
        if (!target.exists()) return null
        if (target.length() <= 0 || target.length() % 4L != 0L || target.length() > 4L * VocalChunkPlanner().blockFrames) {
            throw IOException("分轨缓存损坏，请清理缓存后重试")
        }
        val bytes = target.readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val result = FloatArray(bytes.size / 2) { buffer.short / 32768f }
        if (!target.setLastModified(System.currentTimeMillis())) throw IOException("无法更新分轨缓存访问时间")
        return result
    }

    @Synchronized
    fun write(
        key: String,
        index: Long,
        samples: FloatArray,
    ): FloatArray {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建分轨缓存目录")
        val target = file(key, index)
        val temporary = File(directory, "${target.name}.part")
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            if (!sample.isFinite()) throw IOException("AI 分离输出包含无效采样")
            buffer.putShort((sample.coerceIn(-1f, 1f) * 32768f).toInt().coerceIn(-32768, 32767).toShort())
        }
        try {
            temporary.writeBytes(buffer.array())
            if (!temporary.renameTo(target)) throw IOException("无法提交分轨缓存")
            trim()
        } finally {
            if (temporary.exists() && !temporary.delete()) throw IOException("无法清理未完成分轨缓存")
        }
        // 首次与后续命中使用相同量化结果，避免重播产生不同的混合音量。
        buffer.flip()
        return FloatArray(samples.size) { buffer.short / 32768f }
    }

    @Synchronized
    fun clear(keys: Set<String>? = null): Long {
        var freed = 0L
        for (file in directory.listFiles().orEmpty()) {
            if (keys != null && keys.none { file.name.startsWith("$it-") }) continue
            val bytes = file.length()
            if (!file.delete()) throw IOException("无法清理分轨缓存")
            freed += bytes
        }
        return freed
    }

    private fun trim() {
        val files =
            directory
                .listFiles()
                .orEmpty()
                .filter { it.extension == "pcm" }
                .sortedBy { it.lastModified() }
        var used = files.sumOf { it.length() }
        for (file in files) {
            if (used <= MAX_BYTES) break
            val bytes = file.length()
            if (!file.delete()) throw IOException("分轨缓存回收失败")
            used -= bytes
        }
    }
}
