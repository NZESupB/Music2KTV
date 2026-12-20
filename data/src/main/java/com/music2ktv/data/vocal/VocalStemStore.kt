package com.music2ktv.data.vocal

import com.music2ktv.data.core.commitAtomically
import com.music2ktv.engine.vocal.VocalChunk
import com.music2ktv.engine.vocal.VocalChunkPlanner
import com.music2ktv.engine.vocal.VocalModelBlock
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 独立的 300MB PCM16 分轨缓存；文件只由后台 owner 读写，音频线程持有不可变内存快照。 */
internal class VocalStemStore(
    private val directory: File,
    private val maxBytes: Long = MAX_BYTES,
) {
    companion object {
        const val MAX_BYTES = 300L * 1024L * 1024L
    }

    private fun file(
        key: String,
        index: Long,
    ) = File(directory, "$key-$index.pcm")

    private fun tail(key: String) = File(directory, "$key-end.tail")

    @Synchronized
    fun playbackTotal(
        key: String,
        planner: VocalChunkPlanner,
        durationUs: Long,
    ): Long? {
        val verified = verifiedEnd(key, planner)
        val total = VocalModelBlock.playbackTotal(durationUs, verified)
        val target = tail(key)
        if ((verified == null || total != verified) && target.exists() && !target.delete()) {
            throw IOException("无法回收失效的分轨末块")
        }
        return total
    }

    @Synchronized
    fun verifiedEnd(
        key: String,
        planner: VocalChunkPlanner,
    ): Long? {
        val target = tail(key)
        if (!target.isFile || target.length() <= Long.SIZE_BYTES) return null
        val end = DataInputStream(target.inputStream()).use { it.readLong() }
        if (end <= 0) return null
        val last = planner.chunk(planner.indexAt(end - 1, end), end) ?: return null
        return end.takeIf { target.length() == Long.SIZE_BYTES + 4L * last.frameCount }
    }

    @Synchronized
    fun reuseVerifiedTail(
        key: String,
        planner: VocalChunkPlanner,
        end: Long,
        beforeCommit: () -> Unit,
    ): FloatArray? {
        val last = requireNotNull(planner.chunk(planner.indexAt(end - 1, end), end))
        val samples = read(key, last) ?: return null
        if (verifiedEnd(key, planner) == end) return samples
        return write(key, last.index, samples, end, beforeCommit)
    }

    @Synchronized
    fun read(
        key: String,
        chunk: VocalChunk,
    ): FloatArray? {
        val last = tail(key)
        val useTail = chunk.fadeOutFrames == 0 && last.isFile && last.length() == Long.SIZE_BYTES + 4L * chunk.frameCount
        val target = if (useTail) last else file(key, chunk.index)
        if (!useTail && (!target.isFile || target.length() != 4L * chunk.frameCount)) return null
        val bytes = ByteArray(chunk.frameCount * 4)
        DataInputStream(target.inputStream()).use { input ->
            if (useTail && input.readLong() != chunk.startFrame + chunk.frameCount) return null
            input.readFully(bytes)
        }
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
        verifiedEnd: Long? = null,
        beforeCommit: () -> Unit = {},
    ): FloatArray {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建分轨缓存目录")
        val target = if (verifiedEnd != null) tail(key) else file(key, index)
        val temporary = File(directory, "${target.name}.part")
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            if (!sample.isFinite()) throw IOException("AI 分离输出包含无效采样")
            buffer.putShort((sample.coerceIn(-1f, 1f) * 32768f).toInt().coerceIn(-32768, 32767).toShort())
        }
        try {
            DataOutputStream(temporary.outputStream()).use { output ->
                if (verifiedEnd != null) output.writeLong(verifiedEnd)
                output.write(buffer.array())
            }
            beforeCommit()
            commitAtomically(temporary, target, "无法提交分轨缓存")
            if (verifiedEnd != null) {
                val previous = file(key, index)
                if (previous.exists() && !previous.delete()) throw IOException("无法清理已替换的分轨末块")
            }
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
            if (keys != null && file.name.substringBeforeLast('-') !in keys) continue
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
                .filter { it.extension == "pcm" || it.extension == "tail" }
                .sortedBy { it.lastModified() }
        var used = files.sumOf { it.length() }
        for (file in files) {
            if (used <= maxBytes) break
            val bytes = file.length()
            if (!file.delete()) throw IOException("分轨缓存回收失败")
            used -= bytes
        }
    }
}
