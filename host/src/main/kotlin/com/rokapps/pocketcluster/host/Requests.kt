package com.rokapps.pocketcluster.host

import org.json.JSONObject
import java.io.File

/** llama-server's `timings` object from the end of a reply (streamed or not). */
data class Timings(val promptN: Int, val cacheN: Int, val promptMs: Double, val genN: Int, val genMs: Double) {
    val promptTps get() = if (promptMs > 0) promptN * 1000.0 / promptMs else 0.0
    val genTps get() = if (genMs > 0) genN * 1000.0 / genMs else 0.0

    companion object {
        private val re = Regex(""""timings"\s*:\s*(\{[^{}]*\})""")
        private val finish = Regex(""""finish_reason"\s*:\s*"(\w+)"""")

        /** The last `"timings":{…}` in [tail], or null. */
        fun parse(tail: String): Timings? {
            val m = re.findAll(tail).lastOrNull() ?: return null
            val t = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: return null
            fun d(k: String) = t.optDouble(k, 0.0).takeIf { it.isFinite() } ?: 0.0
            return Timings(t.optInt("prompt_n"), t.optInt("cache_n"), d("prompt_ms"), t.optInt("predicted_n"), d("predicted_ms"))
        }

        /** The last non-null finish reason ("stop", "length", "tool_calls"), or null. */
        fun finishReason(tail: String): String? = finish.findAll(tail).lastOrNull()?.groupValues?.get(1)
    }
}

/**
 * One finished generation request, as the dashboard lists it. Only metadata: never the prompt or the
 * reply (the page is readable on the LAN).
 */
data class RequestRecord(
    val start: Long,
    val end: Long,
    val path: String,
    /** "agent" (slim rewrote a harness prompt), "chat", "completion". */
    val kind: String,
    val client: String,
    val stream: Boolean,
    val waitedMs: Long,
    val status: Int,
    /** "done", "client left", "refused", "error". */
    val outcome: String,
    val finish: String?,
    val timings: Timings?,
    /** Streamed chunks seen (≈ tokens) when no timings came, e.g. the client left. */
    val chunks: Int = 0,
) {
    fun json(): JSONObject = JSONObject().put("start", start).put("end", end).put("path", path).put("kind", kind).put("client", client)
        .put("stream", stream).put("waitedMs", waitedMs).put("status", status).put("outcome", outcome).put("finish", finish ?: JSONObject.NULL)
        .put("chunks", chunks)
        .put("timings", timings?.let {
            JSONObject().put("promptN", it.promptN).put("cacheN", it.cacheN).put("promptMs", it.promptMs).put("genN", it.genN).put("genMs", it.genMs)
        } ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject) = RequestRecord(
            o.optLong("start"), o.optLong("end"), o.optString("path"), o.optString("kind"), o.optString("client"), o.optBoolean("stream"),
            o.optLong("waitedMs"), o.optInt("status"), o.optString("outcome"), o.optString("finish").takeIf { o.has("finish") && !o.isNull("finish") },
            o.optJSONObject("timings")?.let { t -> Timings(t.optInt("promptN"), t.optInt("cacheN"), t.optDouble("promptMs"), t.optInt("genN"), t.optDouble("genMs")) },
            o.optInt("chunks"),
        )

        /** A short client name from the User-Agent: the first product token ("opencode/1.2" → "opencode"). */
        fun clientOf(userAgent: String?): String {
            val ua = userAgent?.trim().orEmpty()
            if (ua.isEmpty()) return "unknown"
            return ua.substringBefore(' ').substringBefore('/').take(32).ifEmpty { "unknown" }
        }
    }
}

/**
 * The request history: one JSON line per finished request in `requests.jsonl` under the state dir, so it
 * survives host restarts. The proxy appends; the dashboard reads the tail (also from another process).
 */
class RequestLog(private val file: File = File(Config.STATE_DIR, "requests.jsonl")) {
    @Synchronized fun add(r: RequestRecord) {
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText(r.json().toString() + "\n")
        }
    }

    private var cacheKey = Pair(-1L, -1L)
    private var cache: List<RequestRecord> = emptyList()

    /** The last [n] records, newest first (re-read only when the file changed: the page asks every 2 s). */
    @Synchronized fun recent(n: Int): List<RequestRecord> = runCatching {
        if (!file.isFile) return emptyList()
        val key = file.length() to file.lastModified()
        if (key != cacheKey) {
            cache = file.readLines().takeLast(MAX_READ).mapNotNull { l -> runCatching { RequestRecord.from(JSONObject(l)) }.getOrNull() }.reversed()
            cacheKey = key
        }
        cache.take(n)
    }.getOrDefault(emptyList())

    companion object {
        const val MAX_READ = 200
    }

    /** Keeps the file at its last [keep] lines (called once at start). */
    @Synchronized fun trim(keep: Int = 2000) {
        runCatching {
            if (!file.isFile) return
            val lines = file.readLines()
            if (lines.size > keep) file.writeText(lines.takeLast(keep).joinToString("\n", postfix = "\n"))
        }
    }
}
