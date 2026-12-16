package com.music2ktv.engine.vocal

/** 先准备播放所在块，再补交叠所需前块和后续两块。 */
object VocalChunkPriority {
    fun at(index: Long): List<Long> {
        require(index >= 0)
        return listOf(index, (index - 1).coerceAtLeast(0), index + 1, index + 2).distinct()
    }
}
