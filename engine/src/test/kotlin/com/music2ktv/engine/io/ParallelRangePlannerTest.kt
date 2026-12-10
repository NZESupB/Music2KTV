package com.music2ktv.engine.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallelRangePlannerTest {
    private val mib = 1024L * 1024L

    @Test
    fun `non-webdav or disallowed stays single stream`() {
        val plan = ParallelRangePlanner.plan(0L, 20L * mib, allowParallel = false)
        assertFalse(plan.isParallel)
        assertEquals(ByteRange(0L, 20L * mib), plan.primary)
        assertTrue(plan.auxiliaries.isEmpty())
    }

    @Test
    fun `maxStreams 1 acts as rollback switch to single stream`() {
        val plan = ParallelRangePlanner.plan(0L, 30L * mib, allowParallel = true, maxStreams = 1)
        assertFalse(plan.isParallel)
        assertEquals(1, plan.allRanges.size)
        assertEquals(ByteRange(0L, 30L * mib), plan.primary)
    }

    @Test
    fun `small hole under two min segments stays single stream`() {
        val plan1 = ParallelRangePlanner.plan(0L, 1L * mib, allowParallel = true)
        assertFalse(plan1.isParallel)

        val plan2 = ParallelRangePlanner.plan(0L, 3L * mib, allowParallel = true)
        assertFalse(plan2.isParallel)
    }

    @Test
    fun `medium 8 MiB hole splits into 3 contiguous non-overlapping segments`() {
        val plan = ParallelRangePlanner.plan(0L, 8L * mib, allowParallel = true)
        assertTrue(plan.isParallel)
        assertEquals(3, plan.allRanges.size)
        assertContiguousAndBounded(plan, 0L, 8L * mib, ParallelRangePlanner.MIN_SEGMENT_BYTES)
    }

    @Test
    fun `large 20 MiB hole splits into 4 contiguous segments`() {
        val size = 21_847_615L // Alone.flac exact size
        val plan = ParallelRangePlanner.plan(0L, size, allowParallel = true)
        assertTrue(plan.isParallel)
        assertEquals(4, plan.allRanges.size)
        assertContiguousAndBounded(plan, 0L, size, ParallelRangePlanner.MIN_SEGMENT_BYTES)
    }

    @Test
    fun `non-aligned seek offset preserves exact start and end without gaps`() {
        val start = 10_923_807L
        val end = 21_847_615L
        val plan = ParallelRangePlanner.plan(start, end, allowParallel = true)
        assertTrue(plan.isParallel)
        assertEquals(3, plan.allRanges.size)
        assertContiguousAndBounded(plan, start, end, ParallelRangePlanner.MIN_SEGMENT_BYTES)
    }

    @Test
    fun `4 MiB hole splits into 2 segments of 2 MiB each`() {
        val plan = ParallelRangePlanner.plan(0L, 4L * mib, allowParallel = true)
        assertTrue(plan.isParallel)
        assertEquals(2, plan.allRanges.size)
        assertContiguousAndBounded(plan, 0L, 4L * mib, ParallelRangePlanner.MIN_SEGMENT_BYTES)
    }

    private fun assertContiguousAndBounded(
        plan: ParallelRangePlan,
        expectedStart: Long,
        expectedEnd: Long,
        minLen: Long,
    ) {
        val all = plan.allRanges
        assertEquals(expectedStart, all.first().start)
        assertEquals(expectedEnd, all.last().endExclusive)
        for (i in all.indices) {
            assertTrue("segment $i len=${all[i].length} < $minLen", all[i].length >= minLen)
            if (i > 0) {
                assertEquals(all[i - 1].endExclusive, all[i].start)
            }
        }
    }
}
