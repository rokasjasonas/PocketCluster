package com.rokapps.pocketcluster.core.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ToolCall(val id: String, val name: String, val arguments: String)

data class Turn(
    val content: String, val reasoning: String, val toolCalls: List<ToolCall>, val finishReason: String,
    val tokensPerSecond: Double,
    /** Tokens in the context after this turn (prompt incl. cache + generated); 0 if the server didn't say. */
    val contextUsed: Int = 0,
)

/** Live progress of one request, for the status line. */
sealed interface Progress {
    /** Prompt processing (llama-server `return_progress`): [done] of [total] tokens. */
    data class Prompt(val done: Int, val total: Int) : Progress
    /** Model is producing a tool call; arguments streamed so far. */
    data class ToolCallStreaming(val name: String, val argChars: Int) : Progress
    /** Tokens generated so far, as counted by the server (`/slots`), including text it holds back. */
    data class Decoded(val tokens: Int) : Progress
}

/** The request does not fit in the server's context window. */
class ContextFullException(val promptTokens: Int, val contextSize: Int, message: String) : Exception(message)

/**
 * OpenAI-style chat completion with tools, streamed so the phone shows progress token by token.
 * Tool-call deltas arrive in pieces keyed by `index` and are stitched together here.
 * Works against llama-server (jinja templates are on by default) or any OpenAI-compatible server.
 */
class AgentClient(
    private val baseUrl: String, private val apiKey: String, private val model: String,
    private val thinking: Boolean = true,
    /** Server is llama-server: send its extra fields and poll /slots for progress. */
    private val llamaServer: Boolean = false,
    private val toolCallTag: Boolean = false,
) {
    private val root = baseUrl.trimEnd('/').removeSuffix("/v1")

    suspend fun complete(
        messages: JSONArray, tools: JSONArray,
        onDelta: (thinking: Boolean, text: String) -> Unit,
        onProgress: (Progress) -> Unit = {},
        /**
         * Make the model call a tool this turn. llama-server b13468 accepts tool_choice=required but
         * does NOT enforce it for Qwen3 (verified: plain text came back), so with a `<tool_call>`
         * template the assistant turn is pre-filled with that tag instead; the server parses the
         * prefill + continuation as a normal tool call. Other servers get tool_choice=required.
         */
        forceTool: Boolean = false,
    ): Turn = withContext(Dispatchers.IO) {
        val prefill = forceTool && llamaServer && toolCallTag && !thinking
        val msgs = if (prefill) JSONArray(messages.toString()).put(JSONObject().put("role", "assistant").put("content", "<tool_call>\n")) else messages
        val body = JSONObject().put("stream", true).put("messages", msgs).put("tools", tools)
        if (forceTool && !prefill) body.put("tool_choice", "required")
            .put("stream_options", JSONObject().put("include_usage", true))
            // A broken or tiny model can ramble until the context is full; cap one turn.
            .put("max_tokens", MAX_TOKENS)
        if (model.isNotBlank()) body.put("model", model)
        if (llamaServer) {
            body.put("return_progress", true) // prompt_progress chunks while the prompt is read
            // Passed to the chat template (Qwen3: empty <think> block).
            if (!thinking) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        }
        val c = (URL("$root/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 15 * 60_000
            setRequestProperty("Content-Type", "application/json")
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        // Stop must work even while readLine() is blocked (llama-server holds back text it may
        // still parse as a tool call, so minutes can pass without a line). Closing the connection
        // unblocks the read, and llama-server stops generating when its client goes away.
        val watchdog = launch {
            try { awaitCancellation() } finally { c.disconnect() }
        }
        val poller = if (llamaServer) launch {
            while (true) {
                delay(1000)
                slotTokens()?.let { onProgress(Progress.Decoded(it)) }
            }
        } else null
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode != 200) {
                val err = c.errorStream?.bufferedReader()?.readText() ?: ""
                runCatching { JSONObject(err).getJSONObject("error") }.getOrNull()
                    ?.takeIf { it.optString("type") == "exceed_context_size_error" || "context" in it.optString("message") }
                    ?.let { throw ContextFullException(it.optInt("n_prompt_tokens"), it.optInt("n_ctx"), it.optString("message")) }
                error("HTTP ${c.responseCode}: " + err.take(800))
            }
            val content = StringBuilder()
            val reasoning = StringBuilder()
            val calls = sortedMapOf<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>() // id, name, args
            var finish = ""
            var tps = 0.0
            var used = 0
            var checkedAt = 0
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    ensureActive()
                    // A tiny model can loop on the same sentences until max_tokens (minutes on a
                    // phone). Cut it off; closing the connection stops llama-server generating.
                    if (content.length - checkedAt > 300) {
                        checkedAt = content.length
                        if (repeating(content)) { finish = FINISH_REPEATING; break }
                    }
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val json = JSONObject(data)
                    json.optJSONObject("error")?.let { error(it.optString("message", it.toString())) }
                    json.optJSONObject("prompt_progress")?.let {
                        onProgress(Progress.Prompt(it.optInt("processed") + it.optInt("cache"), it.optInt("total")))
                    }
                    val choice = json.optJSONArray("choices")?.optJSONObject(0)
                    choice?.optString("finish_reason")?.takeIf { it.isNotEmpty() && it != "null" }?.let { finish = it }
                    choice?.optJSONObject("delta")?.let { d ->
                        d.str("reasoning_content")?.let { reasoning.append(it); onDelta(true, it) }
                        d.str("content")?.let { content.append(it); onDelta(false, it) }
                        d.optJSONArray("tool_calls")?.let { arr ->
                            for (k in 0 until arr.length()) {
                                val tc = arr.getJSONObject(k)
                                val slot = calls.getOrPut(tc.optInt("index", k)) { Triple(StringBuilder(), StringBuilder(), StringBuilder()) }
                                tc.str("id")?.let { slot.first.append(it) }
                                tc.optJSONObject("function")?.let { f ->
                                    f.str("name")?.let { slot.second.append(it) }
                                    f.str("arguments")?.let { slot.third.append(it) }
                                }
                                onProgress(Progress.ToolCallStreaming(slot.second.toString(), slot.third.length))
                            }
                        }
                    }
                    json.optJSONObject("timings")?.let {
                        tps = it.optDouble("predicted_per_second", tps)
                        used = maxOf(used, it.optInt("cache_n") + it.optInt("prompt_n") + it.optInt("predicted_n"))
                    }
                    json.optJSONObject("usage")?.let { used = maxOf(used, it.optInt("total_tokens")) }
                }
            }
            Turn(
                content.toString(), reasoning.toString(),
                calls.entries.map { (i, s) -> ToolCall(s.first.toString().ifEmpty { "call_$i" }, s.second.toString(), s.third.toString()) },
                finish, tps, used,
            )
        } catch (e: java.io.IOException) {
            ensureActive() // cancelled → CancellationException, not a confusing "Socket closed"
            throw e
        } finally {
            poller?.cancel()
            watchdog.cancel()
            c.disconnect()
        }
    }

    /** Tokens decoded so far by the busy slot, or null. */
    private fun slotTokens(): Int? = runCatching {
        val c = (URL("$root/slots").openConnection() as HttpURLConnection).apply {
            connectTimeout = 2000; readTimeout = 2000
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            val arr = JSONArray(c.inputStream.bufferedReader().readText())
            (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optBoolean("is_processing") }
                ?.optJSONArray("next_token")?.optJSONObject(0)?.optInt("n_decoded")
        } finally { c.disconnect() }
    }.getOrNull()

    /** llama-server's context window (`/props`), or null for servers that don't say. */
    /** llama-server's `GET /props`: context window and whether the chat template uses `<tool_call>` tags. */
    data class Props(val contextSize: Int?, val toolCallTag: Boolean)

    suspend fun props(): Props? = withContext(Dispatchers.IO) {
        runCatching {
            val c = (URL("$root/props").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000; readTimeout = 4000
                if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
            }
            try {
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                Props(
                    (j.optJSONObject("default_generation_settings")?.optInt("n_ctx") ?: 0).takeIf { it > 0 },
                    "<tool_call>" in j.optString("chat_template"),
                )
            } finally { c.disconnect() }
        }.getOrNull()
    }

    companion object {
        const val FINISH_REPEATING = "repeating"

        /** True when some sentence of 25+ chars occurs 4+ times in the last 3000 chars. */
        fun repeating(text: CharSequence): Boolean {
            val tail = text.takeLast(3000).toString()
            return tail.split(Regex("""(?<=[.!?\n])\s+""")).map { it.trim() }.filter { it.length >= 25 }
                .groupingBy { it }.eachCount().values.any { it >= 4 }
        }

        const val MAX_TOKENS = 4096
    }

    private fun JSONObject.str(k: String): String? =
        if (isNull(k)) null else optString(k).takeIf { it.isNotEmpty() }
}
