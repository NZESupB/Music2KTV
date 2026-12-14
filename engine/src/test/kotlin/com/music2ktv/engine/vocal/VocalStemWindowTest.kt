package com.music2ktv.engine.vocal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class VocalStemWindowTest {
    private val planner = VocalChunkPlanner(8, 2)

    @Test
    fun missingSuccessorRetainsOverlapAndDurationChangeRetiresOnlyWrongSizedChunks() {
        val first = FloatArray(16) { 0.25f }
        val second = FloatArray(10) { 0.75f }
        val old = VocalStemWindow(mapOf(0L to first, 1L to second), 11L)
        val revised = old.withDuration(21L, planner)
        assertEquals(setOf(0L), revised.chunks.keys)
        assertTrue(revised.missingNext(6.0, planner))
        assertEquals(0.25f, revised.sample(6.0, 0, planner), 0f)
        assertEquals(0.25f, revised.sample(7.9, 1, planner), 0f)
        assertTrue(revised.sample(8.0, 0, planner).isNaN())
        assertEquals(0.75f, old.sample(10.0, 0, planner), 0f)
    }

    @Test
    fun overlapUsesComplementaryWeightsAndNeedsBothChunks() {
        val first = FloatArray(16) { 0.25f }
        val second = FloatArray(16) { 0.75f }
        val window = VocalStemWindow(mapOf(0L to first, 1L to second))
        assertEquals(0.25f, window.sample(5.0, 0, planner), 0f)
        assertEquals(0.25f * 2 / 3 + 0.75f / 3, window.sample(6.0, 0, planner), 1e-7f)
        assertEquals(0.75f, window.sample(8.0, 0, planner), 0f)
        assertTrue(VocalStemWindow(mapOf(1L to second)).sample(6.0, 0, planner).isNaN())
    }

    @Test
    fun shortTailKeepsLastRealChunkAndInterpolatesChannels() {
        val samples = FloatArray(16) { if (it % 2 == 0) it / 2f else -it / 2f }
        val window = VocalStemWindow(mapOf(0L to samples), totalFrames = 8)
        assertEquals(2.5f, window.sample(2.5, 0, planner), 0f)
        assertEquals(-3f, window.sample(2.5, 1, planner), 0f)
        assertEquals(7f, window.sample(7.0, 0, planner), 0f)
        assertTrue(window.sample(8.0, 0, planner).isNaN())
    }

    @Test
    fun productionSamplePreservesStereoSineAcrossOverlapSeekAndTail() {
        val planner = VocalChunkPlanner(blockFrames = 8192, overlapFrames = 512)
        val totalFrames = 20_003L

        fun signal(
            frame: Long,
            channel: Int,
        ): Float = (sin(2.0 * PI * 997 * frame / 44_100) * if (channel == 0) 0.8 else 0.3).toFloat()

        val chunks =
            (0L..2L).associateWith { index ->
                val chunk = requireNotNull(planner.chunk(index, totalFrames))
                FloatArray(chunk.frameCount * 2) { sample -> signal(chunk.startFrame + sample / 2, sample % 2) }
            }
        val window = VocalStemWindow(chunks, totalFrames)
        var largestError = 0f
        for (frame in 0L until totalFrames) {
            for (channel in 0..1) {
                val accompaniment = window.sample(frame.toDouble(), channel, planner)
                val output = VocalMixer.sample(0.9f, accompaniment, 1f)
                largestError = maxOf(largestError, abs(output - signal(frame, channel)))
            }
        }
        assertTrue("拼接误差应低于 -80 dB，实际最大误差为 $largestError", largestError < 0.0001f)

        // 处理器 seek 后直接按新位置读取，同一快照不依赖先前的读取顺序。
        for (frame in listOf(19_999L, 7680L, 0L, 15_360L, 8191L)) {
            for (channel in 0..1) {
                val expected = (signal(frame, channel) + signal(frame + 1, channel)) * 0.5f
                assertEquals(expected, window.sample(frame + 0.5, channel, planner), 0.000001f)
            }
        }
        assertTrue(window.sample(totalFrames.toDouble(), 0, planner).isNaN())
    }
}
