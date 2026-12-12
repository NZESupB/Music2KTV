package com.music2ktv.engine.vocal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VocalModelBlockTest {
    @Test
    fun normalBlockKeepsBothContextAndCore() {
        val frames = 441_000 + 2 * 22_050
        val left = FloatArray(frames) { it.toFloat() }
        val padded = VocalModelBlock.pad(left)
        assertEquals(485_376, padded.size)
        assertEquals(left.last(), padded[frames - 1])
        assertTrue(padded.copyOfRange(frames, padded.size).all { it == 0f })
        val cropped = VocalModelBlock.cropOutput(arrayOf(padded, padded), frames)
        assertArrayEquals(left, cropped[0], 0f)
        assertArrayEquals(left, cropped[1], 0f)
    }

    @Test
    fun arbitraryTailAndBoundaryLengthsPreserveEveryRequestedFrame() {
        for (frames in listOf(1, 1023, 1024, 1025, 52_411, 53_248, 599_999, 600_000)) {
            val input = FloatArray(frames) { index -> index.toFloat() / frames }
            val padded = VocalModelBlock.pad(input)
            assertEquals(0, padded.size % 1024)
            assertTrue(padded.size >= frames && padded.size - frames < 1024)
            val output = VocalModelBlock.cropOutput(arrayOf(padded, padded), frames)
            assertArrayEquals(input, output[0], 0f)
        }
        assertEquals(53_248, VocalModelBlock.paddedFrameCount(52_411))
    }

    @Test(expected = IllegalArgumentException::class)
    fun truncatedNativeOutputFailsBeforeCoreRead() {
        VocalModelBlock.cropOutput(arrayOf(FloatArray(484_352), FloatArray(484_352)), 485_100)
    }

    @Test(expected = IllegalArgumentException::class)
    fun truncatedTailFailsBeforeCoreRead() {
        VocalModelBlock.cropOutput(arrayOf(FloatArray(52_224), FloatArray(52_224)), 52_411)
    }

    @Test(expected = IllegalArgumentException::class)
    fun oversizedInputIsRejectedBeforeAllocation() {
        VocalModelBlock.paddedFrameCount(600_001)
    }
}
