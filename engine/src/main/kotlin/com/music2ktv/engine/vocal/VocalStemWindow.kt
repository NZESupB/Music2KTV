package com.music2ktv.engine.vocal

/** 已分离块的不可变快照；音频线程只读内存，交叠区保持互补权重并按播放采样率插值。 */
data class VocalStemWindow(
    val chunks: Map<Long, FloatArray> = emptyMap(),
    val totalFrames: Long? = null,
) {
    private val indices = chunks.keys.toLongArray()
    private val values = chunks.values.toTypedArray()

    private fun chunkAt(index: Long): FloatArray? {
        for (i in indices.indices) if (indices[i] == index) return values[i]
        return null
    }

    /** NaN 专用于“尚未准备”，模型输出在提交缓存时已验证为有限值；避免逐采样装箱。 */
    fun sample(
        position: Double,
        channel: Int,
        planner: VocalChunkPlanner,
    ): Float {
        require(position.isFinite() && position >= 0 && channel in 0..1)
        val frame = position.toLong()
        val first = frameSample(frame, channel, planner)
        if (!first.isFinite()) return Float.NaN
        val candidate = frameSample(frame + 1, channel, planner)
        val next = if (candidate.isFinite()) candidate else first
        return first + (next - first) * (position - frame).toFloat()
    }

    private fun frameSample(
        frame: Long,
        channel: Int,
        planner: VocalChunkPlanner,
    ): Float {
        if (totalFrames != null && frame >= totalFrames) return Float.NaN
        val index = planner.indexAt(frame, totalFrames)
        val offset = (frame - index * planner.strideFrames).toInt()
        val current = chunkAt(index) ?: return Float.NaN
        val sampleIndex = offset * 2 + channel
        if (sampleIndex !in current.indices) return Float.NaN
        val sample = current[sampleIndex]
        if (index == 0L || offset >= planner.overlapFrames) return sample
        val previous = chunkAt(index - 1) ?: return Float.NaN
        val previousIndex = (planner.strideFrames + offset) * 2 + channel
        if (previousIndex !in previous.indices) return Float.NaN
        val weight = (offset + 1f) / (planner.overlapFrames + 1f)
        return previous[previousIndex] * (1f - weight) + sample * weight
    }
}
