@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class KaraokeAudioProcessorTest {
    private fun processor(
        channels: Int,
        encoding: Int = C.ENCODING_PCM_16BIT,
    ): KaraokeAudioProcessor =
        KaraokeAudioProcessor().apply {
            configure(AudioProcessor.AudioFormat(48000, channels, encoding))
            flush()
        }

    @Test
    fun disabledPcm16IsBitExact() {
        val bytes =
            ByteBuffer
                .allocateDirect(8)
                .order(ByteOrder.nativeOrder())
                .putShort(-32768)
                .putShort(32767)
                .putShort(0)
                .putShort(2345)
        bytes.flip()
        val expected = ByteArray(8).also { bytes.duplicate().get(it) }
        val p = processor(2)
        p.queueInput(bytes)
        val actual = ByteArray(8).also { p.output.get(it) }
        assertArrayEquals(expected, actual)
    }

    @Test
    fun enabledMonoRemainsUnchanged() {
        val p = processor(1).apply { vocalCut = true }
        val input =
            ByteBuffer
                .allocateDirect(4)
                .order(ByteOrder.nativeOrder())
                .putShort(1234)
                .putShort(-5678)
        input.flip()
        p.queueInput(input)
        val output = p.output.order(ByteOrder.nativeOrder())
        assertTrue(output.short == 1234.toShort() && output.short == (-5678).toShort())
    }

    @Test
    fun floatCenterToneIsAttenuatedAndSpectrumPublished() {
        val p = processor(2, C.ENCODING_PCM_FLOAT).apply { vocalCut = true }
        val input = ByteBuffer.allocateDirect(4800 * 8).order(ByteOrder.nativeOrder())
        repeat(4800) {
            val v = (0.5 * sin(2 * PI * 1000 * it / 48000)).toFloat()
            input.putFloat(v).putFloat(v)
        }
        input.flip()
        p.queueInput(input)
        val output = p.output.order(ByteOrder.nativeOrder())
        var tail = 0f
        repeat(4800) { frame ->
            val l = output.float
            output.float
            if (frame >= 4000) tail += abs(l)
        }
        assertTrue(tail / 800 < 0.12f)
        assertTrue(p.levels.value.any { it > 0f })
    }
}
