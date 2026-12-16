package com.music2ktv.engine.vocal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class VocalModelBlockTest {
    @Test
    fun verifiedEndSurvivesRoundingAndPaddingButNotLargeCorrections() {
        assertEquals(15_001_600L, VocalModelBlock.playbackTotal(340_172_000L, 15_001_600L))
        assertEquals(4_851_000L, VocalModelBlock.playbackTotal(110_027_000L, 4_851_000L))
        assertEquals(352_815L, VocalModelBlock.playbackTotal(0, 352_815L))
        assertEquals(441_000L, VocalModelBlock.playbackTotal(10_000_000, 441_000L - 4097))
        assertEquals(441_000L, VocalModelBlock.playbackTotal(10_000_000, 441_000L + 4097))
        assertNull(VocalModelBlock.playbackTotal(0, null))
    }

    @Test
    fun unknownDurationFollowsRealEofWithoutPaddingCore() {
        val planner = VocalChunkPlanner(441_000)
        val request = VocalDecodeWindow(requireNotNull(planner.chunk(1)))
        val sourceStart = VocalChunkPlanner.frameAtPositionUs(request.startUs, 44_100)
        val actualEnd = 441_119L
        val decoded = (actualEnd - sourceStart).toInt()
        val total = request.resolveTotal(null, decoded, 44_100, true)
        assertEquals(actualEnd, total)
        val tail = requireNotNull(planner.chunk(1, total))
        assertEquals(8311, tail.frameCount)
        assertNull(planner.chunk(2, total))
        val window = VocalDecodeWindow(tail)
        val input = window.input(FloatArray(decoded) { 0.25f }, 44_100)
        assertEquals(0.25f, window.core(arrayOf(input, input)).last(), 0f)
        assertEquals(0f, input.last(), 0f)
        assertEquals(actualEnd, request.resolveTotal(actualEnd + 1200, decoded, 44_100, true))
    }

    @Test
    fun decodedAudioBeyondShortEstimateRemovesLimitAndRejectsIncompleteCore() {
        val request = VocalDecodeWindow(requireNotNull(VocalChunkPlanner(441_000).chunk(1)))
        assertNull(request.resolveTotal(15 * 44_100L, 485_100, 44_100, false))
        assertEquals(30 * 44_100L, request.resolveTotal(30 * 44_100L, 485_100, 44_100, false))
        assertThrows(IOException::class.java) { request.resolveTotal(null, 0, 44_100, true) }
        assertThrows(IOException::class.java) { request.resolveTotal(null, 22_050, 44_100, true) }
        assertThrows(IOException::class.java) { request.resolveTotal(30 * 44_100L, 100_000, 44_100, true) }
        assertThrows(IOException::class.java) { request.resolveTotal(null, 100_000, 44_100, false) }
        assertThrows(IllegalArgumentException::class.java) { request.input(FloatArray(463_049), 44_100) }
    }

    @Test
    fun mp3OverlapReplaysOnlyTheBufferedTailAndAdvancesOncePerNewPacket() {
        val window = Mp3PacketWindow()
        var advances = 0
        window.position(40) {
            advances++
            true
        }
        for (packet in 40 until 160) window.record(ByteBuffer.wrap(byteArrayOf(packet.toByte())), 1)
        assertFalse(window.canResume(63))
        assertTrue(window.canResume(64))
        window.position(88) { error("交叠区无需重新读取") }
        for (packet in 88 until 160) {
            val input = ByteBuffer.allocate(8)
            assertEquals(1, window.replay(input))
            assertEquals(packet.toByte(), input.get(0))
        }
        assertFalse(window.hasBufferedPacket())
        window.position(165) {
            advances++
            true
        }
        assertEquals(45, advances)
        assertFalse(window.canResume(164))
        window.reset()
        assertTrue(window.canResume(0))
        assertFalse(window.hasBufferedPacket())
    }

    @Test(expected = IOException::class)
    fun mp3ClockRejectsTruncatedSeekInsteadOfWritingSilentAudio() {
        Mp3PacketWindow().position(1) { false }
    }

    @Test
    fun mp3PacketClockPreservesSamplePositionsAtLateSeekWithoutRoundingDrift() {
        for (rate in listOf(44_100, 48_000, 22_050, 12_000)) {
            val packetSamples = if (rate >= 32_000) 1152L else 576L
            val seekUs = 281_234_567L
            val expected = seekUs * rate / 1_000_000 / packetSamples
            val clock = Mp3FrameClock(rate, seekUs)
            assertEquals(expected, clock.skipPackets)
            repeat(10_000) { offset ->
                val actualFrame = (clock.nextTimeUs() * rate + 500_000L) / 1_000_000L
                assertEquals((expected + offset) * packetSamples, actualFrame)
            }
        }
    }

    @Test
    fun contextAndCoreStayOnAbsoluteFramesAfterSeekAndAtShortTail() {
        val planner = VocalChunkPlanner(441_000)
        val total = planner.strideFrames * 3L + 8_311L
        for (index in listOf(3L, 1L, 0L, 2L)) {
            val chunk = requireNotNull(planner.chunk(index, total))
            val window = VocalDecodeWindow(chunk)
            val first = VocalChunkPlanner.frameAtPositionUs(window.startUs, 44_100)
            val end = minOf(VocalChunkPlanner.frameAtPositionUs(window.endUs, 44_100), total)
            assertEquals(maxOf(0, chunk.startFrame - 22_050), first)
            val input = window.input(FloatArray((end - first).toInt()) { (first + it).toFloat() }, 44_100)
            assertEquals(chunk.frameCount + 44_100, input.size)
            val padded = VocalModelBlock.pad(input)
            val core = window.core(VocalModelBlock.cropOutput(arrayOf(padded, padded), input.size))
            assertEquals(chunk.frameCount * 2, core.size)
            assertEquals(chunk.startFrame.toFloat(), core.first(), 0f)
            assertEquals((chunk.startFrame + chunk.frameCount - 1).toFloat(), core.last(), 0f)
            if (index == 3L) assertEquals(0f, input.last(), 0f)
        }
    }

    @Test
    fun resamplingMatchesAcrossIndependentOverlappingWindows() {
        val planner = VocalChunkPlanner(441_000)

        fun input(index: Long): FloatArray {
            val window = VocalDecodeWindow(requireNotNull(planner.chunk(index)))
            val first = VocalChunkPlanner.frameAtPositionUs(window.startUs, 48_000)
            val end = VocalChunkPlanner.frameAtPositionUs(window.endUs, 48_000)
            return window.input(FloatArray((end - first).toInt()) { ((first + it) % 100) / 100f }, 48_000)
        }
        val previous = input(1L)
        val current = input(2L)
        repeat(planner.overlapFrames) { offset ->
            val frame = VocalModelBlock.CONTEXT_FRAMES + offset
            assertEquals(previous[planner.strideFrames + frame], current[frame], 0.000001f)
        }
    }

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
