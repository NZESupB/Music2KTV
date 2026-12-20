package com.music2ktv.engine.dsp

/** 关闭动画或暂停时将全部频段归零，确保画面静止。 */
object SpectrumLevels {
    fun effectiveLevels(
        levels: List<Float>,
        animate: Boolean,
    ): List<Float> =
        if (animate) {
            levels.map { it.coerceIn(0f, 1f) }
        } else {
            List(levels.size) { 0f }
        }
}
