package com.rokapps.pocketcluster.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ChatMessage(val role: String, val content: String)

data class ChatStats(val tokens: Int, val tokensPerSecond: Double, val promptTokensPerSecond: Double, val contextUsed: Int = 0)

/** Streams /v1/chat/completions from the local llama-server (OpenAI SSE format). */
class ChatClient(private val baseUrl: String, private val apiKey: String) {

    suspend fun stream(messages: List<ChatMessage>, onDelta: (thinking: Boolean, text: String) -> Unit): ChatStats? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("stream", true)
            .put("messages", JSONArray(messages.map { JSONObject().put("role", it.role).put("content", it.content) }))
        val c = (URL("$baseUrl/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 10 * 60_000 // prompt processing on phones can take minutes
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode != 200) {
                error("HTTP ${c.responseCode}: " + (c.errorStream?.bufferedReader()?.readText() ?: ""))
            }
            var stats: ChatStats? = null
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    ensureActive()
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ").trim()
                    if (data == "[DONE]") break
                    val json = JSONObject(data)
                    json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.let { d ->
                        // Qwen3 "thinking" arrives separately as reasoning_content.
                        d.optString("reasoning_content").takeIf { it.isNotEmpty() && it != "null" }?.let { onDelta(true, it) }
                        d.optString("content").takeIf { it.isNotEmpty() && it != "null" }?.let { onDelta(false, it) }
                    }
                    json.optJSONObject("timings")?.let { t ->
                        stats = ChatStats(t.optInt("predicted_n"), t.optDouble("predicted_per_second"), t.optDouble("prompt_per_second"),
                            t.optInt("cache_n") + t.optInt("prompt_n") + t.optInt("predicted_n"))
                    }
                }
            }
            stats
        } finally {
            c.disconnect()
        }
    }
}
