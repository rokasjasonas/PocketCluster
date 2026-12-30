package com.rokapps.pocketcluster.host

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicReference

class SlimTest {
    private val day = LocalDate.of(2026, 12, 29)

    private fun harness() = JSONObject()
        .put("model", "cluster").put("max_tokens", 8192).put("stream", true)
        .put("tools", JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject().put("name", "bash"))))
        .put("tool_choice", "auto")
        .put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", "You are opencode. ".repeat(500)))
            .put(JSONObject().put("role", "user").put("content", "list files"))
            .put(JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(JSONObject().put("id", "1"))))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "1").put("content", "a.txt"))
            .put(JSONObject().put("role", "assistant").put("content", "There is a.txt.").put("reasoning_content", "ok"))
            .put(JSONObject().put("role", "user").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "thanks")))))

    @Test fun `an agent harness loses its tools and long system prompt, the conversation stays`() {
        val r = Slim.rewrite(harness(), "Be brief.", day)!!
        val b = r.body
        assertFalse(b.has("tools")); assertFalse(b.has("tool_choice"))
        assertEquals(1, r.droppedTools)
        assertEquals(9000, r.systemCharsBefore)
        assertEquals(8192, b.getInt("max_tokens")) // everything else (thinking, limits) untouched
        val m = b.getJSONArray("messages")
        assertEquals(listOf("system", "user", "assistant", "user"), (0 until m.length()).map { m.getJSONObject(it).getString("role") })
        assertEquals("Be brief.\nToday's date: 2026-12-29.", m.getJSONObject(0).getString("content"))
        assertEquals("There is a.txt.", m.getJSONObject(2).getString("content"))
        assertEquals("ok", m.getJSONObject(2).getString("reasoning_content"))
    }

    @Test fun `a plain chat passes unchanged`() {
        val chat = JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", "You are a pirate."))
            .put(JSONObject().put("role", "user").put("content", "hi")))
        assertNull(Slim.rewrite(chat))
        assertFalse(Slim.isHarness(JSONObject().put("messages", JSONArray())))
    }

    @Test fun `tools alone or a huge system prompt alone mark a harness`() {
        val tools = JSONObject().put("tools", JSONArray().put(JSONObject())).put("messages", JSONArray())
        assertTrue(Slim.isHarness(tools))
        val longSys = JSONObject().put("messages", JSONArray().put(JSONObject().put("role", "developer").put("content", "x".repeat(Slim.HARNESS_SYSTEM_CHARS + 1))))
        assertTrue(Slim.isHarness(longSys))
    }

    @Test fun `prompt setting moves llama-server behind the proxy`() {
        val f = File.createTempFile("host", ".properties").apply { writeText("prompt=slim\nport=18080\n"); deleteOnExit() }
        val c = Config.load(emptyMap(), f)
        assertEquals(PromptMode.SLIM, c.prompt)
        assertEquals(18081, c.serverPort)
        assertEquals("127.0.0.1", c.serverListen)
        // Only with the guard off as well does nothing sit in front of llama-server.
        val full = Config.load(mapOf("prompt" to "full", "guard" to "false", "listen" to "0.0.0.0"), f)
        assertEquals(18080, full.serverPort)
        assertEquals("0.0.0.0", full.serverListen)
        assertTrue(runCatching { Config.load(mapOf("prompt" to "tiny"), f) }.isFailure)
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    @Test fun `proxy rewrites harness requests, streams the reply and passes the rest through`() {
        val up = freePort(); val front = freePort()
        val seen = AtomicReference<String>()
        val seenAuth = AtomicReference<String>()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", up), 8).apply {
            createContext("/v1/chat/completions") { ex ->
                seen.set(ex.requestBody.readBytes().toString(Charsets.UTF_8)); seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
                ex.responseHeaders.set("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.use { o -> listOf("data: {\"a\":1}\n\n", "data: [DONE]\n\n").forEach { o.write(it.toByteArray()); o.flush() } }
            }
            createContext("/health") { ex -> val b = "{\"status\":\"ok\"}".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
            start()
        }
        val proxy = ApiProxy("127.0.0.1", front, up, "Short.", {}).apply { start() }
        try {
            val c = URL("http://127.0.0.1:$front/v1/chat/completions").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer k"); c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(harness().toString().toByteArray()) }
            assertEquals(200, c.responseCode)
            assertEquals("data: {\"a\":1}\n\ndata: [DONE]\n\n", c.inputStream.readBytes().toString(Charsets.UTF_8))
            val sent = JSONObject(seen.get())
            assertFalse(sent.has("tools"))
            assertTrue(sent.getJSONArray("messages").getJSONObject(0).getString("content").startsWith("Short.\n"))
            assertEquals("Bearer k", seenAuth.get())

            val h = URL("http://127.0.0.1:$front/health").openConnection() as HttpURLConnection
            assertEquals(200, h.responseCode)
            assertEquals("{\"status\":\"ok\"}", h.inputStream.readBytes().toString(Charsets.UTF_8))
        } finally { proxy.stop(); upstream.stop(0) }
    }

    @Test fun `proxy answers 503 while llama-server is down`() {
        val front = freePort()
        val proxy = ApiProxy("127.0.0.1", front, freePort(), "x", {}).apply { start() }
        try {
            val c = URL("http://127.0.0.1:$front/health").openConnection() as HttpURLConnection
            assertEquals(503, c.responseCode)
            assertTrue(c.errorStream.readBytes().toString(Charsets.UTF_8).contains("not up yet"))
        } finally { proxy.stop() }
    }

    @Test fun `guard holds generation requests, lets health through, refuses after the wait`() {
        val up = freePort(); val front = freePort()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", up), 8).apply {
            listOf("/v1/chat/completions", "/health").forEach { path ->
                createContext(path) { ex -> ex.requestBody.readBytes(); val b = "{}".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
            }
            start()
        }
        val hold = AtomicReference<String?>("S22 44.0°C")
        val proxy = ApiProxy("127.0.0.1", front, up, "x", {}, slim = false, gate = { hold.get() }, maxWaitS = 1).apply { start() }
        fun post(): HttpURLConnection = (URL("http://127.0.0.1:$front/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; outputStream.use { it.write("{}".toByteArray()) }
        }
        try {
            assertEquals(200, (URL("http://127.0.0.1:$front/health").openConnection() as HttpURLConnection).responseCode)
            val refused = post()
            assertEquals(503, refused.responseCode)
            assertTrue(refused.errorStream.readBytes().toString(Charsets.UTF_8).contains("S22 44.0°C"))
            // Released while waiting: the request goes through.
            Thread { Thread.sleep(500); hold.set(null) }.start()
            hold.set("S22 44.0°C")
            assertEquals(200, post().responseCode)
        } finally { proxy.stop(); upstream.stop(0) }
    }
}
