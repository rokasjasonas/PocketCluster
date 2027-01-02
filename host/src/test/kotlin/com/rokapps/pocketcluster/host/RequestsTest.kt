package com.rokapps.pocketcluster.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RequestsTest {
    private val stream = """data: {"choices":[{"delta":{"content":"4"},"finish_reason":null}]}

data: {"choices":[{"delta":{},"finish_reason":"stop"}],"timings":{"cache_n":260,"prompt_n":448,"prompt_ms":50000,"prompt_per_second":8.96,"predicted_n":128,"predicted_ms":51200,"predicted_per_second":2.5}}

data: [DONE]
"""

    @Test fun `timings and finish reason come from the end of a stream`() {
        val t = Timings.parse(stream)!!
        assertEquals(448, t.promptN); assertEquals(260, t.cacheN); assertEquals(128, t.genN)
        assertEquals(8.96, t.promptTps, 1e-9); assertEquals(2.5, t.genTps, 1e-9)
        assertEquals("stop", Timings.finishReason(stream))
        assertNull(Timings.parse("""{"object":"list"}"""))
        assertEquals("length", Timings.finishReason("""{"choices":[{"finish_reason":"length"}],"timings":{}}"""))
    }

    @Test fun `client is the first product token of the user agent`() {
        assertEquals("opencode", RequestRecord.clientOf("opencode/1.4.2 ai-sdk/5"))
        assertEquals("Python-urllib", RequestRecord.clientOf("Python-urllib/3.13"))
        assertEquals("unknown", RequestRecord.clientOf(null))
    }

    @Test fun `the log survives a restart and lists newest first`() {
        val f = File.createTempFile("requests", ".jsonl").apply { delete(); deleteOnExit() }
        val log = RequestLog(f)
        log.add(RequestRecord(1000, 52000, "/v1/chat/completions", "agent", "opencode", true, 0, 200, "done", "stop", Timings.parse(stream)))
        log.add(RequestRecord(60000, 61000, "/v1/chat/completions", "chat", "curl", true, 2000, 200, "client left", null, null, chunks = 7))
        val again = RequestLog(f).recent(10)
        assertEquals(2, again.size)
        assertEquals("client left", again[0].outcome)
        assertEquals(7, again[0].chunks)
        assertNull(again[0].timings)
        assertEquals(448, again[1].timings!!.promptN)
        assertEquals("stop", again[1].finish)
        repeat(5) { log.add(again[1]) }
        log.trim(keep = 3)
        assertEquals(3, f.readLines().size)
    }

    @Test fun `reading prompt without a processed count is estimated from the last prompt speed`() {
        val slot = Activity.Slot(true, 16384, 708, 0, 0, 0)
        val a = Activity.of("ready", "", 0, slot, null, null, null, readingS = 40, promptTps = 8.85)
        assertEquals("reading", a.code)
        assertEquals(40 * 8.85 / 708, a.progress!!, 1e-9)
        assertTrue(a.detail, a.detail.contains("estimate"))
        assertNull("no speed measured yet: no bar", Activity.of("ready", "", 0, slot, null, null, null, readingS = 40).progress)
        assertEquals(0.99, Activity.of("ready", "", 0, slot, null, null, null, readingS = 4000, promptTps = 8.85).progress!!, 1e-9)
    }

    @Test fun `loading before any phone received anything says so`() {
        val a = Activity.of("loading", "", 100, null, 0.0, null, null)
        assertNull(a.progress)
        assertTrue(a.detail, a.detail.contains("reading the model file"))
    }
}
