package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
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
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** 处理器是生产消声路径：覆盖渲染器流偏移、开关旁路、强度混合与 seek 后位置重置。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KaraokeAudioProcessorTest {
    @Test
    fun `late successor fades to original and returns smoothly across buffers`() {
        for (lateFrames in listOf(500, 9000)) {
            val processor = processor()
            val first = FloatArray(882_000) { -0.25f }
            val second = FloatArray(882_000) { 0.125f }
            processor.separation = FakeSource(VocalStemWindow(mapOf(0L to first), TOTAL_FRAMES))
            processor.setOutputStreamOffsetUs(STREAM_OFFSET_US)
            processor.positionInput(STREAM_OFFSET_US + 9_700_000L)
            var previous = 16_384

            fun feed(count: Int) {
                processor.queueInput(buffer(count))
                val output = processor.getOutput().order(ByteOrder.nativeOrder())
                repeat(count) { frame ->
                    val sample = output.getShort(frame * 4).toInt()
                    assertTrue("相邻帧突变 $previous → $sample", abs(sample - previous) <= 24)
                    previous = sample
                }
            }
            feed(432_808 - 427_770)
            assertEquals(-8192, previous)
            feed(400)
            assertTrue(previous in -8191..16383)
            feed(lateFrames - 400)
            if (lateFrames > 8192) {
                assertEquals(16_384, previous)
                assertFalse(processor.accompanimentActive)
            }
            processor.separation = FakeSource(VocalStemWindow(mapOf(0L to first, 1L to second), TOTAL_FRAMES))
            repeat(40) { feed(256) }
            assertTrue(processor.accompanimentActive)
            assertEquals(4096, previous)
        }
    }

    @Test
    fun `sink forwards original timestamps and reanchors on replay gapless and seek`() {
        val processor = processor()
        val forwarded = mutableListOf<Long>()
        val offsets = mutableListOf<Long>()
        val delegate =
            Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, method, args ->
                when (method.name) {
                    "setOutputStreamOffsetUs" -> offsets.add(args[0] as Long)
                    "handleBuffer" -> {
                        forwarded.add(args[1] as Long)
                        processor.queueInput(args[0] as ByteBuffer)
                        true
                    }
                    "flush" -> processor.flush()
                    else -> Unit
                }
            } as AudioSink
        val sink = VocalAudioSink(delegate, processor)

        fun checkOutput(
            pts: Long,
            level: Float,
        ) {
            assertTrue(sink.handleBuffer(buffer(FRAMES), pts, 1))
            assertEquals(pts, forwarded.last())
            val output = processor.getOutput().order(ByteOrder.nativeOrder())
            assertEquals(level, output.getShort(output.limit() - 2) / 32768f, 0.001f)
        }
        sink.setOutputStreamOffsetUs(STREAM_OFFSET_US)
        checkOutput(STREAM_OFFSET_US, ACCOMPANIMENT_LEVEL)
        sink.handleDiscontinuity()
        checkOutput(STREAM_OFFSET_US + 90_000_000L, ORIGINAL_LEVEL)
        sink.flush()
        checkOutput(STREAM_OFFSET_US, ACCOMPANIMENT_LEVEL)
        val nextStream = STREAM_OFFSET_US + 180_000_000L
        sink.setOutputStreamOffsetUs(nextStream)
        checkOutput(nextStream + 90_000_000L, ORIGINAL_LEVEL)
        sink.setOutputStreamOffsetUs(nextStream + 90_000_000L)
        checkOutput(nextStream + 90_000_000L, ACCOMPANIMENT_LEVEL)
        assertEquals(listOf(STREAM_OFFSET_US, nextStream, nextStream + 90_000_000L), offsets)
    }

    @Test
    fun `gapless trimming before first pcm retains the original anchor and reset keeps preferences`() {
        val processor = processor()
        processor.vocalStrength = 0.75f
        processor.reset()
        processor.configure(AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_16BIT))
        processor.setOutputStreamOffsetUs(STREAM_OFFSET_US)
        processor.positionInput(STREAM_OFFSET_US)
        processor.flush()
        processor.positionInput(STREAM_OFFSET_US + 26_122L)
        val samples = FloatArray(FRAMES * 2) { ACCOMPANIMENT }
        processor.separation = FakeSource(VocalStemWindow(mapOf(0L to samples), FRAMES.toLong()))
        assertEquals(0.3125f, processor.lastSample(), 0.001f)
        assertTrue(processor.accompanimentActive)
    }

    @Test
    fun `production crossfade reaches full accompaniment then bypasses bit exactly`() {
        val processor = processor()
        processor.positionInput(0)
        processor.queueInput(buffer(FRAMES))
        val fadeIn = processor.getOutput().order(ByteOrder.nativeOrder())
        assertTrue(fadeIn.getShort(0).toInt() in 16_370 until 16_384)
        assertEquals(8_192, fadeIn.getShort(1_330 * 4).toInt())
        processor.vocalCut = false
        processor.queueInput(buffer(FRAMES))
        val fadeOut = processor.getOutput().order(ByteOrder.nativeOrder())
        assertTrue(fadeOut.getShort(0).toInt() in 8_193..8_205)
        assertEquals(16_384, fadeOut.getShort(1_330 * 4).toInt())
        val original = buffer(FRAMES)
        repeat(FRAMES * 2) { original.putShort(it * 2, (it * 7919).toShort()) }
        processor.queueInput(original.duplicate())
        assertEquals(original, processor.getOutput())
    }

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
