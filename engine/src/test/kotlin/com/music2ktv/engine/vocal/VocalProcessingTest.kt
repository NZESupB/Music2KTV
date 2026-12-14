package com.music2ktv.engine.vocal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class VocalProcessingTest {
    @Test
    fun `seek prioritizes the current block and restart drops the old demand`() {
        val planner = VocalChunkPlanner(blockFrames = 441_000)
        val target = planner.indexAt(VocalChunkPlanner.frameAtPositionUs(150_000_000L, 44_100))
        assertEquals(listOf(15L, 14L, 16L, 17L), VocalChunkPriority.at(target))
        assertEquals(listOf(0L, 1L, 2L), VocalChunkPriority.at(planner.indexAt(0)))
    }

    @Test
    fun `chunk positions cover boundaries seek and short final chunk`() {
        val planner = VocalChunkPlanner(blockFrames = 100, overlapFrames = 10)
        assertEquals(90, planner.strideFrames)
        assertEquals(0L, planner.indexAt(89))
        assertEquals(1L, planner.indexAt(90))
        assertEquals(2L, planner.indexAt(180))
        assertEquals(VocalChunk(0, 0, 100, 0, 10), planner.chunk(0, 201))
        assertEquals(VocalChunk(1, 90, 100, 10, 10), planner.chunk(1, 201))
        assertEquals(VocalChunk(2, 180, 21, 10, 0), planner.chunk(2, 201))
        assertNull(planner.chunk(3, 201))
        assertNull(planner.chunk(0, 0))
        assertEquals(VocalChunk(0, 0, 3, 0, 0), planner.chunk(0, 3))
        assertEquals(VocalChunk(1, 90, 95, 10, 0), planner.chunk(1, 185))
        assertNull(planner.chunk(2, 185))
        assertEquals(1L, planner.indexAt(184, 185))
        for (frame in 0L until 201L) {
            val chunk = requireNotNull(planner.chunk(planner.indexAt(frame), 201))
            assertTrue(frame >= chunk.startFrame && frame < chunk.startFrame + chunk.frameCount)
        }
    }

    @Test
    fun `time mapping does not overflow intermediate microsecond product`() {
        assertEquals(44_100L, VocalChunkPlanner.frameAtPositionUs(1_000_000, 44_100))
        assertEquals(22_050L, VocalChunkPlanner.frameAtPositionUs(500_000, 44_100))
        assertEquals(4_410_000_000_000_000L, VocalChunkPlanner.frameAtPositionUs(100_000_000_000_000_000L, 44_100))
    }

    @Test
    fun `crossfade preserves aligned stereo sine below minus 80 dB error`() {
        val channels = 2
        val frames = 8192
        val overlap = 512

        fun signal(start: Int) =
            FloatArray(frames * channels) { i ->
                val frame = start + i / channels
                (sin(2.0 * PI * 997 * frame / 44_100) * if (i % channels == 0) 0.8 else 0.3).toFloat()
            }
        val first = signal(0)
        val second = signal(frames - overlap)
        val joined = VocalChunkStitcher.join(first, second, overlap, channels)
        assertEquals((2 * frames - overlap) * channels, joined.size)
        val expected =
            FloatArray(joined.size) { i ->
                (sin(2.0 * PI * 997 * (i / channels) / 44_100) * if (i % channels == 0) 0.8 else 0.3).toFloat()
            }
        assertTrue(joined.indices.maxOf { abs(joined[it] - expected[it]) } < 0.0001f)
    }

    @Test
    fun `crossfade has complementary weights independently per stereo frame`() {
        val blended = VocalChunkStitcher.blendOverlap(floatArrayOf(1f, -1f, 1f, -1f), FloatArray(4))
        assertArrayEquals(floatArrayOf(2f / 3f, -2f / 3f, 1f / 3f, -1f / 3f), blended, 0.000001f)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f, 4f), VocalChunkStitcher.join(floatArrayOf(1f, 2f), floatArrayOf(3f, 4f), 0), 0f)
    }

    @Test
    fun `mix zero bypasses bit for bit and one returns accompaniment without clipping`() {
        val original = floatArrayOf(-0.0f, -1.2f, 0.001f, 1.3f)
        val accompaniment = floatArrayOf(0.3f, 0.2f, -0.4f, 0.8f)
        val bypass = VocalMixer.mix(original, accompaniment, 0f)
        assertTrue(original.indices.all { original[it].toRawBits() == bypass[it].toRawBits() })
        assertFalse(original === bypass)
        assertArrayEquals(accompaniment, VocalMixer.mix(original, accompaniment, 1f), 0f)
        assertArrayEquals(floatArrayOf(0.15f, -0.5f, -0.1995f, 1.05f), VocalMixer.mix(original, accompaniment, 0.5f), 0.000001f)
        val pcm = shortArrayOf(Short.MIN_VALUE, -1, 0, Short.MAX_VALUE)
        val acc = shortArrayOf(Short.MAX_VALUE, 1, 0, Short.MIN_VALUE)
        assertArrayEquals(pcm, VocalMixer.mixPcm16(pcm, acc, 0f))
        assertArrayEquals(acc, VocalMixer.mixPcm16(pcm, acc, 1f))
    }

    @Test
    fun `production sample path bypasses and blends one frame at a time`() {
        // 处理器逐帧调用 sample()，此处直接覆盖生产路径，而非只验证数组辅助方法。
        assertEquals(0.25f, VocalMixer.sample(0.25f, -0.8f, 0f), 0f)
        assertEquals(-0.8f, VocalMixer.sample(0.25f, -0.8f, 1f), 0f)
        assertEquals(-0.275f, VocalMixer.sample(0.25f, -0.8f, 0.5f), 0.000001f)
        assertEquals((-0.0f).toRawBits(), VocalMixer.sample(-0.0f, Float.NaN, 0f).toRawBits())

        val planner = VocalChunkPlanner(blockFrames = 4, overlapFrames = 1)
        val first = floatArrayOf(0.1f, -0.1f, 0.2f, -0.2f, 0.3f, -0.3f, 0.4f, -0.4f)
        val second = floatArrayOf(0.5f, -0.5f, 0.6f, -0.6f, 0.7f, -0.7f, 0.8f, -0.8f)
        val window = VocalStemWindow(mapOf(0L to first, 1L to second), totalFrames = 7)
        val original = FloatArray(7) { 1f }
        val mixed =
            FloatArray(7) { frame ->
                val accompaniment = window.sample(frame.toDouble(), 0, planner)
                VocalMixer.sample(original[frame], accompaniment, 1f)
            }
        assertArrayEquals(
            floatArrayOf(0.1f, 0.2f, 0.3f, 0.45f, 0.6f, 0.7f, 0.8f),
            mixed,
            0.000001f,
        )
        // 曲尾的分数位置保持最后有效采样，超出真实曲尾则返回缺块标记。
        assertTrue(window.sample(6.5, 0, planner).isFinite())
        assertTrue(window.sample(7.0, 0, planner).isNaN())
    }

    @Test
    fun `fade in starts at zero and ends at unity keeping stereo aligned`() {
        val samples = FloatArray(10) { 1f }
        VocalMixer.fadeIn(samples, frames = 4)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f / 3f, 1f / 3f, 2f / 3f, 2f / 3f, 1f, 1f, 1f, 1f), samples, 0.000001f)
    }

    @Test
    fun `cache key ignores load token and changes with content or model`() {
        val uri = "ktv://song/42?load=first&v=100x200"
        val first = VocalCacheKey.fromUri(uri, "spleeter-fp16-v1")
        assertEquals(first, VocalCacheKey.fromUri("ktv://song/42?load=second&v=100x200", "spleeter-fp16-v1"))
        assertNotEquals(first, VocalCacheKey.fromUri(uri, "spleeter-fp16-v2"))
        assertNotEquals(first, VocalCacheKey.fromUri("ktv://song/42?load=first&v=100x201", "spleeter-fp16-v1"))
        assertNull(VocalCacheKey.fromUri("file:///music/song.wav", "spleeter-fp16-v1"))
        assertTrue(requireNotNull(first).matches(Regex("vocal-[0-9a-f]{64}")))
    }

    @Test
    fun `resampling preserves stereo time coordinates and identity`() {
        val samples = floatArrayOf(0f, 0f, 1f, -1f, 2f, -2f, 3f, -3f)
        assertArrayEquals(samples, PcmResampler.resample(samples, 44_100, 44_100), 0f)
        assertArrayEquals(floatArrayOf(0f, 0f, 2f, -2f), PcmResampler.resample(samples, 4, 2), 0f)
        assertEquals(1.5f, PcmResampler.sampleAt(samples, 2, 1.5, 0), 0f)
        assertEquals(-1.5f, PcmResampler.sampleAt(samples, 2, 1.5, 1), 0f)
        assertEquals(3f, PcmResampler.sampleAt(samples, 2, 100.0, 0), 0f)
        assertArrayEquals(FloatArray(0), PcmResampler.resample(FloatArray(0), 48_000, 44_100), 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `nonfinite strength fails explicitly`() {
        VocalMixer.mix(floatArrayOf(1f), floatArrayOf(0f), Float.NaN)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `invalid overlap fails explicitly`() {
        VocalChunkPlanner(100, 51)
    }
}
