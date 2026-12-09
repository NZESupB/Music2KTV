package com.music2ktv.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRequestBudgetTest {
    @Test
    fun `all mirrors timing out still leaves both direct routes a usable window`() {
        var now = 0L
        val routes = listOf(false, false, false, false, true, false, true)
        val budget = UpdateRequestBudget(routes, clockNs = { now })
        for (index in routes.indices) {
            val window = budget.beginAttempt(index)
            assertNotNull("节点 $index 应有尝试预算", window)
            val allowance = window!!.remainingNanos()
            assertTrue(allowance <= 8_000_000_000L)
            if (routes[index]) assertTrue(allowance >= 6_000_000_000L)
            now += allowance
            assertEquals(0L, window.remainingNanos())
        }
        assertEquals(20_000_000_000L, now)
        assertNull(budget.beginAttempt(routes.lastIndex))
    }

    @Test
    fun `redirects and web latest plus expanded assets consume one window`() {
        var now = 0L
        val window = UpdateRequestBudget(listOf(true), clockNs = { now }).beginAttempt(0)!!
        assertEquals(8_000_000_000L, window.remainingNanos())
        now += 2_000_000_000L
        assertEquals(6_000_000_000L, window.remainingNanos())
        now += 3_000_000_000L
        assertEquals(3_000_000_000L, window.remainingNanos())
        now += 4_000_000_000L
        assertEquals(0L, window.remainingNanos())
    }

    @Test
    fun `fast failures donate unused time but never extend total deadline`() {
        var now = 0L
        val budget = UpdateRequestBudget(listOf(false, true, true), clockNs = { now })
        budget.beginAttempt(0)
        now += 100_000_000L
        assertEquals(8_000_000_000L, budget.beginAttempt(1)!!.remainingNanos())
        now = 19_999_000_000L
        assertEquals(1_000_000L, budget.beginAttempt(2)!!.remainingNanos())
        now = 20_000_000_000L
        assertNull(budget.beginAttempt(2))
    }

    @Test
    fun `tiny budgets reserve proportionally instead of starving direct requests`() {
        var now = 0L
        val budget = UpdateRequestBudget(listOf(false, true, false, true), totalBudgetMs = 3, clockNs = { now })
        for (index in 0..3) {
            val window = budget.beginAttempt(index)!!
            assertTrue(window.remainingNanos() > 0L)
            now += window.remainingNanos()
        }
        assertEquals(3_000_000L, now)
    }

    @Test
    fun `monotonic clock wrapping still measures elapsed durations`() {
        var now = Long.MAX_VALUE - 1_000_000L
        val window = UpdateRequestBudget(listOf(true), totalBudgetMs = 10, clockNs = { now }).beginAttempt(0)!!
        now += 3_000_000L
        assertEquals(7_000_000L, window.remainingNanos())
        now += 7_000_000L
        assertEquals(0L, window.remainingNanos())
    }
}
