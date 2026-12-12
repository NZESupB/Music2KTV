package com.music2ktv.engine.vocal

/** 模型输入固定为约 11.9 秒；相邻块保留交叠区，供后台拼接消除边缘伪影。单位均为 PCM 帧。 */
class VocalChunkPlanner(
    val blockFrames: Int = 512 * 1024,
    val overlapFrames: Int = 8192,
) {
    init {
        require(blockFrames > 0)
        require(overlapFrames in 0 until blockFrames)
        require(overlapFrames <= blockFrames / 2)
    }

    val strideFrames: Int = blockFrames - overlapFrames

    /** 交叠区归属较新的块；读取该区时仍需与前一块交叉淡化。 */
    fun indexAt(
        frame: Long,
        totalFrames: Long? = null,
    ): Long {
        require(frame >= 0L)
        require(totalFrames == null || frame < totalFrames)
        val index = frame / strideFrames
        return totalFrames?.let { minOf(index, lastIndex(it)) } ?: index
    }

    /** 曲尾返回实际帧数，不足模型输入的部分由推理层补零且不写入分轨缓存。 */
    fun chunk(
        index: Long,
        totalFrames: Long? = null,
    ): VocalChunk? {
        require(index >= 0L)
        require(totalFrames == null || totalFrames >= 0L)
        if (totalFrames != null && (totalFrames == 0L || index > lastIndex(totalFrames))) return null
        val start = Math.multiplyExact(index, strideFrames.toLong())
        if (totalFrames != null && start >= totalFrames) return null
        val count = totalFrames?.let { minOf(blockFrames.toLong(), it - start).toInt() } ?: blockFrames
        val isLast = totalFrames != null && count.toLong() == totalFrames - start
        return VocalChunk(
            index = index,
            startFrame = start,
            frameCount = count,
            fadeInFrames = if (index == 0L) 0 else minOf(overlapFrames, count),
            fadeOutFrames = if (isLast) 0 else minOf(overlapFrames, count),
        )
    }

    private fun lastIndex(totalFrames: Long): Long =
        if (totalFrames <= blockFrames) 0L else 1L + (totalFrames - blockFrames - 1L) / strideFrames

    companion object {
        fun frameAtPositionUs(
            positionUs: Long,
            sampleRate: Int,
        ): Long {
            require(positionUs >= 0L)
            require(sampleRate > 0)
            return Math.addExact(
                Math.multiplyExact(positionUs / 1_000_000L, sampleRate.toLong()),
                positionUs % 1_000_000L * sampleRate / 1_000_000L,
            )
        }
    }
}

data class VocalChunk(
    val index: Long,
    val startFrame: Long,
    val frameCount: Int,
    val fadeInFrames: Int,
    val fadeOutFrames: Int,
)
