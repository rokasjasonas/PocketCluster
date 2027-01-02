package com.rokapps.pocketcluster.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun `capped lists the clock-capped cores, null when nothing is readable`() {
        val rm = "freq 0 1804800 0 1804800\nfreq 4 710400 1209600 2419200\nfreq 5 710400 1209600 2419200\nfreq 7 844800 2995200 2995200"
        assertEquals(listOf(4, 5), CpuProbe.capped(CpuProbe.parse(rm)))
        val samsung = "freq 0 576000 1728000 1824000\nfreq 4 2515000 2515000 2515000"
        assertEquals(emptyList<Int>(), CpuProbe.capped(CpuProbe.parse(samsung)))
        assertNull(CpuProbe.capped(CpuProbe.parse("cpu0 1 2 3 4")))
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
        assertEquals(12 * 1000 / 1300.5, Stats.promptTps, 1e-9)
        assertEquals(2.5, Stats.genTps, 1e-9)
        assertEquals(40, Stats.genN)
        assertEquals(42L, Stats.at)
        assertFalse(Stats.scan("""{"object":"list","data":[]}"""))
        assertEquals("a reply without timings leaves the last speed", 2.5, Stats.genTps, 1e-9)
    }

    private fun slot(processing: Boolean, prompt: Int = 2520, processed: Int = 0, cache: Int = 0, decoded: Int = 0) =
        Activity.Slot(processing, 16384, prompt, processed, cache, decoded)

    @Test fun `activity follows the supervisor state and the slot`() {
        assertEquals("waiting", Activity.of("waiting", "no USB phone", 0, null, null, null, null).code)
        assertEquals("preparing", Activity.of("preparing", "", 0, null, null, null, null).code)
        val loading = Activity.of("loading", "", 125, null, 0.4, null, null)
        assertEquals("loading", loading.code)
        assertEquals(0.4, loading.progress!!, 1e-9)
        assertTrue(loading.detail, loading.detail.contains("2 min"))
        assertNull("weights all sent: warming up, no bar", Activity.of("loading", "", 30, null, 1.0, null, null).progress)
        assertEquals("idle", Activity.of("ready", "", 0, slot(false, decoded = 40), null, null, null).code)
        val reading = Activity.of("ready", "", 0, slot(true, processed = 1000, cache = 260), null, null, null)
        assertEquals("reading", reading.code)
        assertEquals(0.5, reading.progress!!, 1e-9)
        assertEquals("generating", Activity.of("ready", "", 0, slot(true, processed = 2520, decoded = 3), null, 0.3, "S22 is hot").code)
        assertEquals("held", Activity.of("ready", "", 0, slot(false), null, 0.3, "S22 is hot").code)
        assertEquals("warming", Activity.of("ready", "", 0, slot(false), null, 0.3, null).code)
    }

    @Test fun `context used is prompt plus generated, capped at the window`() {
        assertEquals(2560, slot(false, decoded = 40).used)
        assertEquals(16384, Activity.Slot(true, 16384, 16000, 0, 0, 900).used)
    }

    @Test fun `weights progress is weighted by each phone's planned MB`() {
        fun st(phase: String, p: Double? = null) = JSONObject().put("activityPhase", phase).also { o -> p?.let { o.put("progress", it) } }
        val w = Activity.weights(listOf(11000L to st("Receiving", 0.5), 3000L to st("Loaded"), 2000L to st("Waiting"), 2000L to null))
        assertEquals((5500 + 3000) / 18000.0, w!!, 1e-9)
        assertNull(Activity.weights(emptyList()))
    }
}
