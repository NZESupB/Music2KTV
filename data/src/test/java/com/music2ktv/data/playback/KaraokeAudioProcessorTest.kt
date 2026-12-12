package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.music2ktv.data.vocal.VocalStemSource
import com.music2ktv.engine.vocal.VocalChunkPlanner
import com.music2ktv.engine.vocal.VocalStemWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 处理器是生产消声路径：覆盖渲染器流偏移、开关旁路、强度混合与 seek 后位置重置。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KaraokeAudioProcessorTest {
    @Test
    fun `renderer stream offset is removed before mapping song position`() {
        val processor = processor()
        // Media3 用 10^12 微秒的初始流偏移给渲染 PTS；不移除就会把整首歌映射到分轨窗口之外。
        processor.setOutputStreamOffsetUs(STREAM_OFFSET_US)
        processor.positionInput(STREAM_OFFSET_US)
        assertEquals(ACCOMPANIMENT_LEVEL, processor.lastSample(), 0.001f)
        assertTrue(processor.accompanimentActive)
    }

    @Test
    fun `seek keeps song timeline and unready position falls back to original`() {
        val processor = processor()
        processor.setOutputStreamOffsetUs(STREAM_OFFSET_US)
        processor.positionInput(STREAM_OFFSET_US)
        assertEquals(ACCOMPANIMENT_LEVEL, processor.lastSample(), 0.001f)
        // seek 到 90 秒：该块尚未准备，必须回落到原唱，而不是继续使用上一块的采样。
        processor.resetPosition()
        processor.positionInput(STREAM_OFFSET_US + 90_000_000L)
        assertEquals(ORIGINAL_LEVEL, processor.lastSample(), 0.001f)
        assertFalse(processor.accompanimentActive)
        // 就绪块到达后同一歌曲时间轴重新生效，目标位置来自渲染 PTS 而非旧轮询结果。
        processor.separation = FakeSource(window(90_000_000L))
        processor.resetPosition()
        processor.positionInput(STREAM_OFFSET_US + 90_000_000L)
        assertEquals(ACCOMPANIMENT_LEVEL, processor.lastSample(), 0.001f)
        assertTrue(processor.accompanimentActive)
    }

    @Test
    fun `flush repositions on the next buffer and disabled switch stays original`() {
        val processor = processor()
        processor.setOutputStreamOffsetUs(STREAM_OFFSET_US)
        processor.positionInput(STREAM_OFFSET_US)
        assertEquals(ACCOMPANIMENT_LEVEL, processor.lastSample(), 0.001f)
        processor.flush()
        processor.positionInput(STREAM_OFFSET_US + 90_000_000L)
        assertEquals(ORIGINAL_LEVEL, processor.lastSample(), 0.001f)
        processor.vocalCut = false
        processor.positionInput(STREAM_OFFSET_US)
        assertEquals(ORIGINAL_LEVEL, processor.lastSample(), 0.001f)
        assertFalse(processor.accompanimentActive)
    }

    @Test
    fun `strength blends between original and accompaniment`() {
        val processor = processor()
        processor.vocalStrength = 0.5f
        processor.setOutputStreamOffsetUs(STREAM_OFFSET_US)
        processor.positionInput(STREAM_OFFSET_US)
        assertEquals((ORIGINAL_LEVEL + ACCOMPANIMENT_LEVEL) / 2f, processor.lastSample(), 0.001f)
    }

    private fun processor() =
        KaraokeAudioProcessor().apply {
            vocalCut = true
            vocalStrength = 1f
            separation = FakeSource(window(0L))
            configure(AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_16BIT))
            // BaseAudioProcessor 在 flush() 才提交输入格式，音频线程随后才会看到真实声道数。
            flush()
        }

    private fun KaraokeAudioProcessor.lastSample(): Float {
        queueInput(buffer(FRAMES))
        val output = getOutput().order(ByteOrder.nativeOrder())
        return output.getShort(output.limit() - 2) / 32768f
    }

    /** 单一就绪块覆盖起始位置；其余位置返回缺块，模拟“播放附近块已就绪”。 */
    private class FakeSource(
        override val window: VocalStemWindow,
    ) : VocalStemSource {
        override val planner = VocalChunkPlanner(blockFrames = 441_000, overlapFrames = 8192)
    }

    private fun window(startUs: Long): VocalStemWindow {
        val planner = VocalChunkPlanner(blockFrames = 441_000, overlapFrames = 8192)
        val frame = VocalChunkPlanner.frameAtPositionUs(startUs, SAMPLE_RATE)
        val index = planner.indexAt(frame, TOTAL_FRAMES)
        val chunk = requireNotNull(planner.chunk(index, TOTAL_FRAMES))
        val samples = FloatArray(chunk.frameCount * 2) { ACCOMPANIMENT }
        return VocalStemWindow(mapOf(index to samples), TOTAL_FRAMES)
    }

    private fun buffer(frames: Int): ByteBuffer {
        val bytes = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.nativeOrder())
        repeat(frames * 2) { bytes.putShort(ORIGINAL_SAMPLE.toInt().toShort()) }
        bytes.flip()
        return bytes
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
        const val FRAMES = 4_410
        const val STREAM_OFFSET_US = 1_000_000_000_000L
        const val TOTAL_FRAMES = 180L * 44_100L
        const val ORIGINAL_SAMPLE = 16_384f
        const val ORIGINAL_LEVEL = ORIGINAL_SAMPLE / 32_768f
        const val ACCOMPANIMENT = 0.25f
        const val ACCOMPANIMENT_LEVEL = ACCOMPANIMENT
    }
}
