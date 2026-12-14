package com.music2ktv.data.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class VocalDemandPriorityTest {
    @Test
    fun playbackSeekPreemptsEarlierBackgroundSeparationDemand() {
        val demand = PlaybackDemand(2_000_000)
        val empty = ByteRangeIndex { from, _ -> from }
        demand.request(100, background = true)
        demand.request(1_000_000)
        assertEquals(1_000_000L, demand.nextTarget(empty))
        assertEquals(1_000_000L, demand.preemptionOutside(100, 200, empty))
        demand.complete(1_000_000)
        assertEquals(100L, demand.nextTarget(empty))
        demand.complete(100, background = true)
        assertEquals(0L, demand.nextTarget(empty))
    }
}
