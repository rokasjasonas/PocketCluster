package com.rokapps.pocketcluster.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardTest {
    // Red Magic 6S Pro: little cores hide scaling_max_freq, the A78s are capped at half.
    private val a = """
        cpu0 100 0 100 800 0 0 0 0 0 0
        cpu4 500 0 100 400 0 0 0 0 0 0
        freq 0 1804800 0 1804800
        freq 4 1209600 1209600 2419200
        freq 7 2841600 2841600 2841600
    """.trimIndent()
    private val b = """
        cpu0 150 0 150 900 0 0 0 0 0 0
        cpu4 590 0 110 400 0 0 0 0 0 0
        freq 0 1804800 0 1804800
        freq 4 1209600 1209600 2419200
        freq 7 2841600 2841600 2841600
    """.trimIndent()

    @Test fun `cpu sample parses cores and caps`() {
        val s = CpuProbe.parse(a)
        assertEquals(setOf(0, 4), s.times.keys)
        assertEquals(CpuProbe.Times(busy = 200, total = 1000), s.times[0])
        assertTrue(s.freqs[4]!!.capped)
        assertFalse("an unreadable max (0) is unknown, not capped", s.freqs[0]!!.capped)
        assertFalse(s.freqs[7]!!.capped)
        assertFalse("Samsung's standing 1728 of 1824 MHz is no cap", CpuProbe.Freq(576000, 1728000, 1824000).capped)
    }

    @Test fun `loads are busy percent between samples`() {
        val l = CpuProbe.loads(CpuProbe.parse(a), CpuProbe.parse(b))
        assertEquals(50, l[0]!!) // busy +100 of total +200
        assertEquals(100, l[4]!!) // busy +100 of total +100
    }

    @Test fun `a core that went offline is left out`() {
        val l = CpuProbe.loads(CpuProbe.parse(a), CpuProbe.parse(b.lines().filterNot { it.startsWith("cpu4") }.joinToString("\n")))
        assertEquals(setOf(0), l.keys)
    }

    @Test fun `stats read the last timings of a stream`() {
        val tail = """data: {"choices":[{"delta":{"content":"x"}}]}

data: {"choices":[{"finish_reason":"stop","delta":{}}],"timings":{"cache_n":0,"prompt_n":12,"prompt_ms":1300.5,"prompt_per_second":9.22,"predicted_n":40,"predicted_ms":16000,"predicted_per_second":2.5}}

data: [DONE]
"""
        assertTrue(Stats.scan(tail, now = 42))
        assertEquals(9.22, Stats.promptTps, 1e-9)
        assertEquals(2.5, Stats.genTps, 1e-9)
        assertEquals(40, Stats.genN)
        assertEquals(42L, Stats.at)
        assertFalse(Stats.scan("""{"object":"list","data":[]}"""))
        assertEquals("a reply without timings leaves the last speed", 2.5, Stats.genTps, 1e-9)
    }
}
