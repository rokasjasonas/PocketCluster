package com.rokapps.pocketcluster.core.agent

import kotlinx.coroutines.Dispatchers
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

/** The request does not fit in the server's context window. */
class ContextFullException(val promptTokens: Int, val contextSize: Int, message: String) : Exception(message)

/**
 * OpenAI-style chat completion with tools, streamed so the phone shows progress token by token.
 * Tool-call deltas arrive in pieces keyed by `index` and are stitched together here.
 * Works against llama-server (jinja templates are on by default) or any OpenAI-compatible server.
 */
class AgentClient(private val baseUrl: String, private val apiKey: String, private val model: String, private val thinking: Boolean = true) {

    suspend fun complete(
        messages: JSONArray, tools: JSONArray,
        onDelta: (thinking: Boolean, text: String) -> Unit,
    ): Turn = withContext(Dispatchers.IO) {
        val body = JSONObject().put("stream", true).put("messages", messages).put("tools", tools)
            .put("stream_options", JSONObject().put("include_usage", true))
        if (model.isNotBlank()) body.put("model", model)
        // llama-server passes this to the chat template (Qwen3: no <think> block). Other servers ignore it.
        if (!thinking) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        val c = (URL(baseUrl.trimEnd('/').removeSuffix("/v1") + "/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 15 * 60_000
            setRequestProperty("Content-Type", "application/json")
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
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
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    ensureActive()
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val json = JSONObject(data)
                    json.optJSONObject("error")?.let { error(it.optString("message", it.toString())) }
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
        } finally {
            c.disconnect()
        }
    }

    /** llama-server's context window (`/props`), or null for servers that don't say. */
    suspend fun contextSize(): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val c = (URL(baseUrl.trimEnd('/').removeSuffix("/v1") + "/props").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000; readTimeout = 4000
                if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
            }
            try {
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                (j.optJSONObject("default_generation_settings")?.optInt("n_ctx") ?: 0).takeIf { it > 0 }
            } finally { c.disconnect() }
        }.getOrNull()
    }

    private fun JSONObject.str(k: String): String? =
        if (isNull(k)) null else optString(k).takeIf { it.isNotEmpty() }
}
