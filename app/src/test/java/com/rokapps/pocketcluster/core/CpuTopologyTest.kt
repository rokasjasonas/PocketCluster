package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CpuTopologyTest {
    // Galaxy S22 (Exynos 2200): 4× A510 @1.82 GHz, 3× A710 @2.52, 1× X2 @2.8.
    private val s22 = mapOf(0 to 1824000L, 1 to 1824000L, 2 to 1824000L, 3 to 1824000L,
        4 to 2515000L, 5 to 2515000L, 6 to 2515000L, 7 to 2803000L)

    @Test fun `little cores are skipped`() {
        assertEquals(listOf(4, 5, 6, 7), CpuTopology.performanceCores(s22, (0..7).toSet()))
        assertEquals("f0", CpuTopology.mask(listOf(4, 5, 6, 7)))
    }

    @Test fun `only cores in the cpuset count`() {
        // Android's foreground cpuset on the S22 is 0-6.
        assertEquals(listOf(4, 5, 6), CpuTopology.performanceCores(s22, (0..6).toSet()))
    }

    @Test fun `background cpuset of little cores means no pinning`() {
        assertEquals(emptyList<Int>(), CpuTopology.performanceCores(s22, setOf(0, 1, 2)))
    }

    @Test fun `one cluster uses every core`() {
        val same = (0..3).associateWith { 2000000L }
        assertEquals(listOf(0, 1, 2, 3), CpuTopology.performanceCores(same, (0..3).toSet()))
    }

    @Test fun `cpu lists parse`() {
        assertEquals(setOf(0, 1, 2, 3, 5, 7, 8), CpuTopology.parseList("0-3,5,7-8\n"))
    }
}
