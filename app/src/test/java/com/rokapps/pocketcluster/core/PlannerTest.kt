package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    private val gb = 1024L * 1024 * 1024
    private fun local(avail: Long) = Planner.Device("me", "127.0.0.1:50053", avail, isLocal = true)
    private fun worker(n: Int, avail: Long) = Planner.Device("w$n", "10.0.0.$n:50052", avail, isLocal = false)

    @Test fun `tiny model fits on one phone`() {
        val plan = Planner.plan(listOf(local(3000)), 640L * 1024 * 1024, ctx = 4096)
        assertTrue(plan.fits)
        assertEquals("127.0.0.1:50053", plan.rpcList)
    }

    @Test fun `30B-A3B needs about four 8 GB phones`() {
        val model = 18_556_685_824L
        val three = Planner.plan(listOf(local(6000), worker(1, 6000), worker(2, 6000)), model, 4096)
        assertFalse(three.fits)
        val four = Planner.plan(listOf(local(6000), worker(1, 6000), worker(2, 6000), worker(3, 6000)), model, 4096)
        assertTrue(four.fits)
    }

    @Test fun `split is proportional to what each phone can lend, coordinator first`() {
        val plan = Planner.plan(listOf(local(4000), worker(1, 8000)), 2 * gb, 2048)
        assertEquals("127.0.0.1:50053,10.0.0.1:50052", plan.rpcList)
        val (me, w) = plan.shares
        assertEquals(Planner.usableMb(4000, true), me.usableMb)
        assertEquals(Planner.usableMb(8000, false), w.usableMb)
        assertEquals("${me.usableMb},${w.usableMb}", plan.tensorSplit)
        assertEquals(1.0, plan.shares.sumOf { it.fraction }, 1e-9)
    }

    @Test fun `phones with nothing to lend are left out`() {
        val plan = Planner.plan(listOf(local(4000), worker(1, 200)), gb, 2048)
        assertEquals(1, plan.shares.size)
    }
}
