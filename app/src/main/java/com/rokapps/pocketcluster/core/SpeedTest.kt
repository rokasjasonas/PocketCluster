package com.rokapps.pocketcluster.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fixed benchmark against the running server: one ~300-token prompt (prompt processing, pp) and
 * 128 generated tokens (generation, tg), no prompt cache. Each result keeps the configuration it
 * ran with, so splits, KV types and draft models can be compared over time.
 */
class SpeedTest(ctx: Context) {
    data class Result(
        val at: Long,
        val model: String,
        val devices: List<String>,
        val ctx: Int,
        val kv: String,
        val flash: String,
        val draft: String?,
        val ppTps: Double,
        val tgTps: Double,
        val promptTokens: Int,
        val genTokens: Int,
        /** Accepted / drafted tokens when a draft model ran. */
        val draftAccepted: Int = 0,
        val drafted: Int = 0,
    ) {
        val config get() = buildList {
            add("${devices.size} device(s)"); add("ctx ${ctx / 1024}K"); add("KV $kv"); add("FA $flash")
            draft?.let { add("draft $it") }
        }.joinToString(" · ")

        fun toJson() = JSONObject().apply {
            put("at", at); put("model", model); put("devices", JSONArray(devices)); put("ctx", ctx); put("kv", kv)
            put("flash", flash); put("draft", draft ?: JSONObject.NULL); put("pp", ppTps); put("tg", tgTps)
            put("promptTokens", promptTokens); put("genTokens", genTokens)
            put("draftAccepted", draftAccepted); put("drafted", drafted)
        }

        companion object {
            fun fromJson(o: JSONObject) = Result(
                o.getLong("at"), o.getString("model"),
                o.getJSONArray("devices").let { a -> List(a.length()) { a.getString(it) } },
                o.getInt("ctx"), o.getString("kv"), o.optString("flash", "auto"),
                o.optString("draft").takeIf { it.isNotEmpty() && it != "null" },
                o.getDouble("pp"), o.getDouble("tg"), o.getInt("promptTokens"), o.getInt("genTokens"),
                o.optInt("draftAccepted"), o.optInt("drafted"),
            )
        }
    }

    sealed interface State {
        data object Idle : State
        data object Running : State
        data class Failed(val error: String) : State
    }

    private val prefs = ctx.getSharedPreferences("speed", Context.MODE_PRIVATE)
    private val _history = MutableStateFlow(load())
    val history: StateFlow<List<Result>> = _history.asStateFlow()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private fun load(): List<Result> = runCatching {
        val a = JSONArray(prefs.getString("history", "[]"))
        List(a.length()) { Result.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun clear() { prefs.edit().remove("history").apply(); _history.value = emptyList() }

    suspend fun run(port: Int, apiKey: String, config: (pp: Double, tg: Double, pn: Int, gn: Int, acc: Int, dr: Int) -> Result) {
        if (_state.value == State.Running) return
        _state.value = State.Running
        val r = runCatching { withContext(Dispatchers.IO) { request(port, apiKey) } }
        r.onSuccess { t ->
            val res = config(t.getDouble("prompt_per_second"), t.getDouble("predicted_per_second"),
                t.getInt("prompt_n"), t.getInt("predicted_n"), t.optInt("draft_n_accepted"), t.optInt("draft_n"))
            _history.value = (listOf(res) + _history.value).take(MAX)
            prefs.edit().putString("history", JSONArray(_history.value.map { it.toJson() }).toString()).apply()
            _state.value = State.Idle
        }.onFailure { _state.value = State.Failed(it.message ?: it.javaClass.simpleName) }
    }

    /** llama-server's native /completion: its `timings` carry pp/tg tok/s directly. */
    private fun request(port: Int, apiKey: String): JSONObject {
        val c = URL("http://127.0.0.1:$port/completion").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 3000
        c.readTimeout = 10 * 60_000
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("Authorization", "Bearer $apiKey")
        val body = JSONObject().apply {
            put("prompt", PROMPT)
            put("n_predict", 128)
            put("cache_prompt", false)
            put("temperature", 0)
            put("ignore_eos", true)
        }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) error("HTTP $code: ${text.take(200)}")
            return JSONObject(text).getJSONObject("timings")
        } finally { c.disconnect() }
    }

    companion object {
        private const val MAX = 50
        /** ~300 tokens of neutral text, the same for every run. */
        val PROMPT = buildString {
            append("Below are notes about building small computer clusters from old phones. ")
            repeat(6) { i ->
                append("Note ${i + 1}: Each phone contributes memory and processor time. The coordinator splits the ")
                append("model's layers across all devices in proportion to the memory each one can lend, and every ")
                append("token travels through the devices in order. Network latency adds a fixed cost per token. ")
            }
            append("\n\nWrite a detailed, numbered list of practical tips for running such a cluster reliably:\n1.")
        }
    }
}
