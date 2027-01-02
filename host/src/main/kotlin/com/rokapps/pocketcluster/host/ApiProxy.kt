package com.rokapps.pocketcluster.host

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.time.LocalDate
import java.util.concurrent.Executors

/**
 * What the host does to chat requests before the phones see them (`prompt=` in host.properties).
 *
 * Coding agents send a whole harness with every request: OpenCode's build agent sent ~19,100 tokens
 * for "hello" (51-skill list 9.5K, 10 tool definitions 5.1K, rules and base prompt the rest). Phones
 * read a prompt at ~2 tok/s, so that preamble alone took 2.6 h before the first word. [SLIM] replaces
 * it with a short system prompt and drops the tools; the conversation and thinking are kept.
 */
enum class PromptMode {
    /** Requests reach llama-server unchanged; no proxy runs. */
    FULL,
    /** Agent-harness requests get [Slim.DEFAULT_PROMPT] (or `promptFile`) and no tools. */
    SLIM;

    companion object {
        fun parse(s: String) = entries.firstOrNull { it.name.equals(s, ignoreCase = true) }
            ?: throw IllegalArgumentException("prompt must be full or slim, not $s")
    }
}

/** The rewrite [PromptMode.SLIM] applies to one `/chat/completions` body. Pure, see HostTest. */
object Slim {
    const val DEFAULT_PROMPT =
        "You are a careful, knowledgeable assistant. Think the question through, then answer clearly " +
            "and correctly. If you are not sure, say so instead of guessing."

    /**
     * A system prompt longer than this is an agent harness, not something a person typed. OpenCode's
     * is ~70 KB and Claude Code's is bigger; a hand-written one is rarely past a few hundred words.
     */
    const val HARNESS_SYSTEM_CHARS = 6000

    data class Result(val body: JSONObject, val droppedTools: Int, val systemCharsBefore: Int, val systemCharsAfter: Int)

    fun text(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> (0 until content.length()).mapNotNull { content.optJSONObject(it)?.optString("text") }.joinToString("\n")
        else -> ""
    }

    private fun isSystem(m: JSONObject) = m.optString("role") in setOf("system", "developer")

    fun isHarness(req: JSONObject): Boolean {
        if ((req.optJSONArray("tools")?.length() ?: 0) > 0) return true
        val msgs = req.optJSONArray("messages") ?: return false
        val sys = (0 until msgs.length()).mapNotNull { msgs.optJSONObject(it) }.filter(::isSystem).sumOf { text(it.opt("content")).length }
        return sys > HARNESS_SYSTEM_CHARS
    }

    /** Null when [req] is not an agent harness (it then passes unchanged). */
    fun rewrite(req: JSONObject, prompt: String = DEFAULT_PROMPT, today: LocalDate = LocalDate.now()): Result? {
        if (!isHarness(req)) return null
        val out = JSONObject(req.toString())
        val tools = out.optJSONArray("tools")?.length() ?: 0
        listOf("tools", "tool_choice", "parallel_tool_calls").forEach { out.remove(it) }
        val msgs = out.optJSONArray("messages") ?: JSONArray()
        var before = 0
        val kept = JSONArray()
        val sysText = "${prompt.trim()}\nToday's date: $today."
        kept.put(JSONObject().put("role", "system").put("content", sysText))
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            when {
                isSystem(m) -> before += text(m.opt("content")).length
                // Without tool definitions a template can't render earlier tool traffic: keep what was said.
                m.optString("role") == "tool" -> {}
                m.has("tool_calls") -> {
                    m.remove("tool_calls")
                    if (text(m.opt("content")).isNotBlank()) kept.put(m)
                }
                else -> kept.put(m)
            }
        }
        out.put("messages", kept)
        return Result(out, tools, before, sysText.length)
    }
}

/**
 * The API port when `prompt=slim` or `guard=true`: llama-server listens on 127.0.0.1:[upstreamPort]
 * and this passes every request through, streaming the reply as it comes (SSE included). With [slim],
 * chat completions that [Slim.isHarness] are rewritten. New generation requests wait while [gate]
 * names a reason (a hot or flat phone, see [Guard]) and get HTTP 503 after [maxWaitS]. When a
 * *streaming* client goes away, the next chunk write fails, the upstream connection is closed and
 * llama-server stops generating. A non-streaming client that goes away is NOT noticed: HttpExchange
 * gives no way to see the socket close while we wait for upstream headers, so its answer runs to the
 * end (seen 2026-12-31: a killed smart.py run kept the phones busy). Eval scripts stream for that reason.
 */
class ApiProxy(
    private val listen: String,
    private val port: Int,
    private val upstreamPort: Int,
    private val prompt: String,
    private val log: (String) -> Unit,
    private val slim: Boolean = true,
    private val gate: () -> String? = { null },
    private val maxWaitS: Int = 900,
    private val requests: RequestLog? = null,
) {
    private var server: HttpServer? = null

    fun start() {
        val s = HttpServer.create(InetSocketAddress(listen, port), 64)
        s.executor = Executors.newCachedThreadPool { r -> Thread(r, "api-proxy").apply { isDaemon = true } }
        s.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { runCatching { ex.close() } } }
        s.start()
        server = s
        log("API on http://$listen:$port (prompt=${if (slim) "slim" else "full"}, llama-server behind it on 127.0.0.1:$upstreamPort)")
    }

    fun stop() { server?.stop(0); server = null }

    private fun handle(ex: HttpExchange) {
        val t0 = System.currentTimeMillis()
        var body = ex.requestBody.readBytes()
        val path = ex.requestURI.rawPath
        val generates = ex.requestMethod == "POST" && GENERATES.any { path.endsWith(it) }
        val stream = generates && runCatching { JSONObject(String(body, Charsets.UTF_8)).optBoolean("stream") }.getOrDefault(false)
        var kind = when { path.endsWith("/chat/completions") -> "chat"; path.endsWith("/messages") -> "messages"; else -> "completion" }
        val client = RequestRecord.clientOf(ex.requestHeaders.getFirst("User-Agent"))
        var waitedMs = 0L
        fun record(status: Int, outcome: String, tail: String = "", chunks: Int = 0) {
            if (!generates) return
            requests?.add(RequestRecord(t0, System.currentTimeMillis(), path, kind, client, stream, waitedMs, status, outcome,
                Timings.finishReason(tail), Timings.parse(tail), chunks))
        }
        if (generates) {
            val why = waitForGate()
            waitedMs = System.currentTimeMillis() - t0
            if (why != null) {
                record(503, "refused")
                reply(ex, 503, JSONObject().put("error", JSONObject().put("code", 503).put("type", "unavailable_error")
                    .put("message", "phones need a break: $why (waited ${maxWaitS}s)")).toString())
                return
            }
        }
        if (slim && ex.requestMethod == "POST" && path.endsWith("/chat/completions") && body.isNotEmpty()) {
            runCatching { Slim.rewrite(JSONObject(String(body, Charsets.UTF_8)), prompt) }.getOrNull()?.let { r ->
                body = r.body.toString().toByteArray(Charsets.UTF_8)
                log("slim: agent request — dropped ${r.droppedTools} tool(s) and a ${r.systemCharsBefore}-char system prompt (now ${r.systemCharsAfter})")
                kind = "agent"
            }
        }
        val c = URL("http://127.0.0.1:$upstreamPort${ex.requestURI.rawPath}${ex.requestURI.rawQuery?.let { "?$it" } ?: ""}")
            .openConnection() as HttpURLConnection
        c.requestMethod = ex.requestMethod
        c.connectTimeout = 5000
        c.readTimeout = 0 // a phone prompt can take an hour before the first byte
        c.instanceFollowRedirects = false
        for ((k, vs) in ex.requestHeaders) if (k.lowercase() !in HOP_HEADERS) vs.forEach { c.addRequestProperty(k, it) }
        try {
            if (body.isNotEmpty()) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = try { c.responseCode } catch (e: IOException) {
                record(503, "error")
                reply(ex, 503, """{"error":{"code":503,"message":"llama-server is not up yet (${e.message})","type":"unavailable_error"}}""")
                return
            }
            for ((k, vs) in c.headerFields) if (k != null && k.lowercase() !in HOP_HEADERS) vs.forEach { ex.responseHeaders.add(k, it) }
            val input = (if (code >= 400) c.errorStream else c.inputStream)
            val noBody = ex.requestMethod == "HEAD" || code == 204 || code == 304 || input == null
            ex.sendResponseHeaders(code, if (noBody) -1 else 0)
            if (noBody) { record(code, if (code < 400) "done" else "error"); return }
            val tail = StringBuilder() // the end of the reply, where llama-server puts its timings
            var chunks = 0
            var writing = false
            try {
                input!!.use { inp ->
                    ex.responseBody.use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            val text = String(buf, 0, n, Charsets.UTF_8)
                            chunks += SSE_DATA.findAll(text).count()
                            tail.append(text)
                            if (tail.length > TAIL_CHARS) tail.delete(0, tail.length - TAIL_CHARS)
                            writing = true
                            out.write(buf, 0, n); out.flush() // SSE: every chunk goes out now
                            writing = false
                        }
                    }
                }
            } catch (e: IOException) {
                record(code, if (writing) "client left" else "error", tail.toString(), chunks)
                throw e
            }
            if (code == 200) Stats.scan(tail.toString())
            record(code, if (code < 400) "done" else "error", tail.toString(), chunks)
        } finally {
            c.disconnect() // the client left (write failed) or we are done: either way free the slot
            ex.close()
        }
    }

    /** Waits while [gate] holds; returns the reason if it still holds after [maxWaitS], else null. */
    private fun waitForGate(): String? {
        var why = gate() ?: return null
        log("guard: request waits — $why")
        val until = System.currentTimeMillis() + maxWaitS * 1000L
        while (System.currentTimeMillis() < until) {
            Thread.sleep(2000)
            why = gate() ?: return null.also { log("guard: request released") }
        }
        log("guard: request refused after ${maxWaitS}s — $why")
        return why
    }

    private fun reply(ex: HttpExchange, code: Int, json: String) {
        val b = json.toByteArray()
        ex.responseHeaders.set("Content-Type", "application/json")
        ex.sendResponseHeaders(code, b.size.toLong())
        ex.responseBody.use { it.write(b) }
    }

    companion object {
        /** Enough for the last SSE chunk with `timings` (≈600 chars) plus `[DONE]`. */
        private const val TAIL_CHARS = 4096
        /** One SSE event ≈ one token while streaming. */
        private val SSE_DATA = Regex("""(?m)^data: \{""")
        /** Endpoints that make the phones work (generation); the rest (/health, /slots, /models) never wait. */
        private val GENERATES = listOf("/chat/completions", "/completions", "/completion", "/infill", "/embeddings", "/responses", "/messages")

        private val HOP_HEADERS = setOf(
            "host", "connection", "content-length", "transfer-encoding", "keep-alive", "proxy-connection", "te", "trailer", "upgrade",
        )

        fun promptText(cfg: Config): String = cfg.promptFile?.takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null } ?: Slim.DEFAULT_PROMPT
    }
}
