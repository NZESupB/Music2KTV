package com.music2ktv.engine.dsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorDspTest {
    @Test
    fun dryAudioAtUnityGainIsBitExact() {
        val input = shortArrayOf(Short.MIN_VALUE, -12000, -1, 0, 1, 12000, Short.MAX_VALUE)
        val output = input.copyOf()
        MonitorDsp(48_000).process(output, output.size, 1f, false)
        assertArrayEquals(input, output)
    }

    @Test
    fun zeroGainMutesAndHalfGainAttenuates() {
        val samples = shortArrayOf(16000, -16000)
        val dsp = MonitorDsp(48_000)
        dsp.process(samples, 2, 0.5f, false)
        assertArrayEquals(shortArrayOf(8000, -8000), samples)
        dsp.process(samples, 2, 0f, true)
        assertArrayEquals(shortArrayOf(0, 0), samples)
    }

    @Test
    fun reverbProducesDecayingTailAndClearsWhenDisabled() {
        val dsp = MonitorDsp(48_000)
        val impulse = ShortArray(4800).apply { this[0] = 20000 }
        dsp.process(impulse, impulse.size, 1f, true)
        assertTrue(impulse.drop(1).any { it != 0.toShort() })
        val tail = ShortArray(4800)
        dsp.process(tail, tail.size, 1f, true)
        assertTrue(tail.maxOf { kotlin.math.abs(it.toInt()) } < 3000)
        dsp.process(tail, tail.size, 1f, false)
        val silence = ShortArray(4800)
        dsp.process(silence, silence.size, 1f, true)
        assertTrue(silence.all { it == 0.toShort() })
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidSampleRateFailsBeforeBufferAllocation() {
        MonitorDsp(Int.MAX_VALUE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun nanGainIsRejected() {
        MonitorDsp(48_000).process(ShortArray(1), 1, Float.NaN, false)
    }
}
