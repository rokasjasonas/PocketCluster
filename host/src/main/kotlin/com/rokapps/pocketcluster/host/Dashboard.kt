package com.rokapps.pocketcluster.host

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Per-core load and clock limits of a phone from one `adb shell` ([CMD]): `/proc/stat` core lines and
 * each core's cpufreq (current, the policy's max, the hardware max). A core whose policy max is well below
 * its hardware max is capped, e.g. the Red Magic 6S Pro's A78 cluster at 1209 of 2419 MHz.
 */
object CpuProbe {
    const val CMD = "grep '^cpu[0-9]' /proc/stat; for c in /sys/devices/system/cpu/cpu[0-9]*; do n=\${c##*cpu}; " +
        "echo freq \$n \$(cat \$c/cpufreq/scaling_cur_freq 2>/dev/null || echo 0) \$(cat \$c/cpufreq/scaling_max_freq 2>/dev/null || echo 0) " +
        "\$(cat \$c/cpufreq/cpuinfo_max_freq 2>/dev/null || echo 0); done"

    data class Times(val busy: Long, val total: Long)
    /**
     * kHz; 0 = unreadable (the Red Magic hides scaling_max_freq of its little cores). Capped = the policy
     * max is under 90 % of the chip's: Samsung trims its little cores to 1728 of 1824 MHz all the time.
     */
    data class Freq(val cur: Long, val max: Long, val hw: Long) {
        val capped get() = max > 0 && max * 10 < hw * 9
    }
    data class Sample(val times: Map<Int, Times>, val freqs: Map<Int, Freq>)

    private val stat = Regex("""^cpu(\d+)\s+(.*)$""")
    private val freq = Regex("""^freq\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s*$""")

    fun parse(out: String): Sample {
        val times = HashMap<Int, Times>()
        val freqs = HashMap<Int, Freq>()
        for (line in out.lineSequence().map { it.trim() }) {
            stat.matchEntire(line)?.let { m ->
                val v = m.groupValues[2].split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
                if (v.size >= 4) {
                    val total = v.take(8).sum()
                    val idle = v[3] + v.getOrElse(4) { 0 } // idle + iowait
                    times[m.groupValues[1].toInt()] = Times(total - idle, total)
                }
            }
            freq.matchEntire(line)?.let { m ->
                freqs[m.groupValues[1].toInt()] = Freq(m.groupValues[2].toLong(), m.groupValues[3].toLong(), m.groupValues[4].toLong())
            }
        }
        return Sample(times, freqs)
    }

    /** CPUs whose clock is [Freq.capped], in order; null when no frequency could be read at all. */
    fun capped(sample: Sample): List<Int>? =
        if (sample.freqs.isEmpty()) null else sample.freqs.filterValues { it.capped }.keys.sorted()

    /** Busy percent per core between two samples (cores that went offline in between are left out). */
    fun loads(prev: Sample, cur: Sample): Map<Int, Int> = cur.times.mapNotNull { (i, t) ->
        val p = prev.times[i] ?: return@mapNotNull null
        val dt = t.total - p.total
        if (dt <= 0) null else i to ((t.busy - p.busy) * 100 / dt).toInt().coerceIn(0, 100)
    }.toMap()
}

/** Speed of the last finished generation, from the `timings` llama-server puts at the end of a reply. */
object Stats {
    @Volatile var promptTps = 0.0; private set
    @Volatile var genTps = 0.0; private set
    @Volatile var promptN = 0; private set
    @Volatile var genN = 0; private set
    @Volatile var at = 0L; private set
    @Volatile var requests = 0; private set

    /** Reads the last `"timings":{…}` in the tail of a reply; true when it found one. */
    fun scan(tail: String, now: Long = System.currentTimeMillis()): Boolean {
        val t = Timings.parse(tail) ?: return false
        promptTps = t.promptTps; genTps = t.genTps
        promptN = t.promptN; genN = t.genN
        at = now; requests++
        return true
    }

    fun json(): JSONObject = JSONObject().put("promptTps", promptTps).put("genTps", genTps)
        .put("promptN", promptN).put("genN", genN).put("at", at).put("requests", requests)
}

/** What the cluster is doing right now, in one word: the page's status line ([of] is pure, see DashboardTest). */
data class Activity(val code: String, val label: String, val detail: String, val progress: Double?) {
    /** llama-server's one slot, from `/slots`. */
    data class Slot(val processing: Boolean, val nCtx: Int, val nPrompt: Int, val nProcessed: Int, val nCache: Int, val nDecoded: Int) {
        /** Tokens in the KV cache: the prompt plus what was generated (the last request's, once it is done). */
        val used get() = (nPrompt + nDecoded).coerceAtMost(nCtx)
    }

    companion object {
        /**
         * [weights] = share of the model the phones have received (0..1, null = not loading), [warm] =
         * share of the lookup table read into the file cache (null = not warming), [held] = why the guard
         * holds new requests.
         */
        fun of(
            state: String, note: String, elapsedS: Long, slot: Slot?, weights: Double?, warm: Double?, held: String?,
            readingS: Long = 0, promptTps: Double = 0.0,
        ): Activity {
            fun mins(s: Long) = if (s < 90) "${s}s" else "${s / 60} min"
            return when (state) {
                "stopped" -> Activity("stopped", "Stopped", note, null)
                "waiting" -> Activity("waiting", "Waiting for phones", note, null)
                "failed" -> Activity("failed", "Failed", note, null)
                "preparing" -> Activity("preparing", "Preparing phones", note, null)
                "loading" ->
                    if (weights == null || weights <= 0.0) Activity("loading", "Loading model", "reading the model file; the phones get their layers next · ${mins(elapsedS)}", null)
                    else if (weights < 0.995) Activity("loading", "Loading model", "sending weights to the phones · ${mins(elapsedS)}", weights)
                    else Activity("loading", "Loading model", "weights sent, warming up · ${mins(elapsedS)}", null)
                "ready" -> when {
                    slot?.processing == true && slot.nDecoded == 0 -> {
                        // llama-server's processed count stays 0 until the prompt is read (seen 2027-01-02),
                        // so estimate from the last measured prompt speed
                        val fresh = slot.nPrompt - slot.nCache
                        val done = slot.nCache + slot.nProcessed
                        when {
                            slot.nProcessed > 0 && slot.nPrompt > 0 ->
                                Activity("reading", "Reading prompt", "$done of ${slot.nPrompt} tokens · ${mins(readingS)}", done.toDouble() / slot.nPrompt)
                            promptTps > 0 && fresh > 0 -> {
                                val p = (readingS * promptTps / fresh).coerceAtMost(0.99)
                                val left = ((fresh - readingS * promptTps) / promptTps).toLong().coerceAtLeast(0)
                                Activity("reading", "Reading prompt", "$fresh new tokens · ${mins(readingS)} so far · about ${mins(left)} left at ${"%.1f".format(promptTps)} tok/s (estimate)", p)
                            }
                            else -> Activity("reading", "Reading prompt", "$fresh new tokens · ${mins(readingS)} so far", null)
                        }
                    }
                    slot?.processing == true -> Activity("generating", "Generating", "${slot.nDecoded} tokens so far", null)
                    held != null -> Activity("held", "Holding requests", held, null)
                    warm != null -> Activity("warming", "Warming cache", "reading the lookup table into RAM; requests are served meanwhile", warm)
                    else -> Activity("idle", "Idle", "ready for requests", null)
                }
                else -> Activity("unknown", state.ifEmpty { "Unknown" }, note, null)
            }
        }

        /** Share of the model the phones hold: each phone's receive progress, weighted by its planned MB. */
        fun weights(parts: List<Pair<Long, JSONObject?>>): Double? {
            val total = parts.sumOf { it.first }
            if (total <= 0) return null
            return parts.sumOf { (mb, st) ->
                val p = when (st?.optString("activityPhase")) {
                    "Receiving" -> st.optDouble("progress", 0.0).takeIf { it.isFinite() } ?: 0.0
                    "Loaded", "Computing" -> 1.0
                    else -> 0.0
                }
                mb * p
            } / total
        }
    }
}

/**
 * A read-only web page of the cluster (`dashboard=true`, http://dashboardListen:dashboardPort/): what it
 * is doing, RAM and context use (now and over the last hour), every device in token order with its
 * layers, CPU cores and clock caps, temperature, battery, USB round trip, live speed and the log. The
 * rack idea comes from The-Geek-Freaks' smartphone-llm-cluster dashboard (MIT); this is a new page on
 * PocketCluster's own data.
 *
 * Its data: the state file the Supervisor writes, each phone's `/status` through the adb forwards
 * (timed: a health check of the tunnel, not the RPC latency), one `adb shell` [CpuProbe] per phone
 * every [CPU_EVERY_MS], llama-server's `/slots` (context use, prompt progress, tokens decoded → live
 * tok/s), [Stats], [WarmProgress] and the guard.
 */
class Dashboard(
    private val cfg: Config,
    private val adb: Adb,
    private val stateFile: File,
    private val logFile: File,
    private val apiKey: () -> String?,
    private val held: () -> String? = { null },
) {
    private data class PhoneView(
        val status: JSONObject?, val rttMs: Long, val sample: CpuProbe.Sample?, val loads: Map<Int, Int>,
        val statusAt: Long, val cpuAt: Long,
    )

    /** One history sample: per device (serial, or "host") MB available and MB held by PocketCluster. */
    private data class Point(val t: Long, val mem: Map<String, Pair<Long, Long>>, val ctxUsed: Int)

    private val views = ConcurrentHashMap<String, PhoneView>()
    private val history = ArrayDeque<Point>()
    @Volatile private var live: Double? = null
    @Volatile private var slot: Activity.Slot? = null
    /** When the slot started its current request (0 = idle). */
    @Volatile private var busySince = 0L
    private val requestLog = RequestLog()
    private var server: HttpServer? = null

    fun start() {
        val s = HttpServer.create(InetSocketAddress(cfg.dashboardListen, cfg.dashboardPort), 16)
        s.executor = Executors.newFixedThreadPool(2) { r -> Thread(r, "dashboard").apply { isDaemon = true } }
        s.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { runCatching { ex.close() } } }
        s.start()
        server = s
        Thread(::sampleLoop, "dashboard-sampler").apply { isDaemon = true; start() }
        println("${java.time.LocalTime.now().withNano(0)} dashboard on http://${cfg.dashboardListen}:${cfg.dashboardPort}/")
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        val (type, body) = when (path) {
            "/", "/index.html" -> "text/html; charset=utf-8" to (Dashboard::class.java.getResourceAsStream("/dashboard.html")?.readBytes() ?: "no page".toByteArray())
            "/api/state" -> "application/json" to snapshot().toString().toByteArray()
            else -> { ex.sendResponseHeaders(404, -1); ex.close(); return }
        }
        ex.responseHeaders.set("Content-Type", type)
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun state(): JSONObject = runCatching { JSONObject(stateFile.readText()) }.getOrDefault(JSONObject())

    private fun sampleLoop() {
        var lastSlot = 0L
        var lastDecoded = -1
        var lastHistory = 0L
        while (true) {
            runCatching {
                val st = state()
                val phones = st.optJSONArray("phones") ?: JSONArray()
                val now = System.currentTimeMillis()
                for (i in 0 until phones.length()) {
                    val p = phones.getJSONObject(i)
                    val serial = p.optString("serial")
                    val old = views[serial]
                    val t0 = System.nanoTime()
                    val status = runCatching { get("http://127.0.0.1:${p.optInt("statusPort")}/status", 2500) }.getOrNull()?.let(::JSONObject)
                    val rtt = (System.nanoTime() - t0) / 1_000_000
                    var sample = old?.sample
                    var loads = old?.loads ?: emptyMap()
                    var cpuAt = old?.cpuAt ?: 0
                    if (now - cpuAt >= CPU_EVERY_MS) {
                        val s = runCatching { CpuProbe.parse(adb.shell(serial, CpuProbe.CMD, timeoutS = 5)) }.getOrNull()
                        if (s != null && s.times.isNotEmpty()) {
                            old?.sample?.let { loads = CpuProbe.loads(it, s) }
                            sample = s; cpuAt = now
                        }
                    }
                    views[serial] = PhoneView(status, if (status != null) rtt else -1, sample, loads, if (status != null) now else old?.statusAt ?: 0, cpuAt)
                }
                // the one slot: context use, prompt progress, and live speed from tokens decoded since the last look
                val o = if (st.optString("state") == "ready")
                    runCatching { JSONArray(get("http://127.0.0.1:${cfg.serverPort}/slots", 2000, auth = true)) }.getOrNull()?.optJSONObject(0) else null
                val sl = o?.let {
                    Activity.Slot(it.optBoolean("is_processing"), it.optInt("n_ctx"), it.optInt("n_prompt_tokens"), it.optInt("n_prompt_tokens_processed"),
                        it.optInt("n_prompt_tokens_cache"), it.optJSONArray("next_token")?.optJSONObject(0)?.optInt("n_decoded") ?: 0)
                }
                slot = sl
                val processing = sl?.processing == true
                busySince = if (!processing) 0L else if (busySince == 0L) System.currentTimeMillis() else busySince
                val n = sl?.nDecoded ?: 0
                val t = System.currentTimeMillis()
                live = if (processing && lastDecoded in 0 until n && lastSlot > 0) (n - lastDecoded) * 1000.0 / (t - lastSlot) else if (processing && n > 0) live else null
                lastDecoded = if (processing) n else -1; lastSlot = t
                if (t - lastHistory >= HISTORY_MS) { lastHistory = t; record(t, phones, sl, st.optLong("pid")) }
            }
            Thread.sleep(SAMPLE_MS)
        }
    }

    private fun record(t: Long, phones: JSONArray, sl: Activity.Slot?, pid: Long) {
        val mem = LinkedHashMap<String, Pair<Long, Long>>()
        mem["host"] = Supervisor.memAvailableMb() to rssMb(pid)
        for (i in 0 until phones.length()) {
            val serial = phones.getJSONObject(i).optString("serial")
            val s = views[serial]?.status ?: continue
            mem[serial] = s.optLong("availMb") to s.optLong("heldMb")
        }
        synchronized(history) {
            history.addLast(Point(t, mem, sl?.used ?: 0))
            while (history.size > HISTORY_POINTS) history.removeFirst()
        }
    }

    private fun get(url: String, timeoutMs: Int, auth: Boolean = false): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        if (auth) apiKey()?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        try { return c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    private fun rssMb(pid: Long): Long = if (pid > 0) runCatching {
        File("/proc/$pid/status").readLines().first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong() / 1024
    }.getOrDefault(0) else 0

    fun snapshot(): JSONObject {
        val st = state()
        val now = System.currentTimeMillis()
        val phones = st.optJSONArray("phones") ?: JSONArray()
        val shares = st.optJSONArray("shares") ?: JSONArray()
        val outPhones = JSONArray()
        val loadByRpc = HashMap<Int, Long>()
        for (i in 0 until shares.length()) shares.getJSONObject(i).let { s ->
            s.optString("endpoint").substringAfterLast(':').toIntOrNull()?.takeIf { !s.optBoolean("isLocal") }?.let { loadByRpc[it] = s.optLong("loadMb") }
        }
        val weightParts = ArrayList<Pair<Long, JSONObject?>>()
        for (i in 0 until phones.length()) {
            val p = phones.getJSONObject(i)
            val v = views[p.optString("serial")]
            loadByRpc[p.optInt("rpcPort")]?.let { weightParts.add(it to v?.status) }
            val o = JSONObject().put("key", p.optString("serial")).put("name", p.optString("name")).put("rpcPort", p.optInt("rpcPort")).put("version", p.optString("version"))
                .put("rttMs", v?.rttMs ?: -1).put("seenAgoMs", v?.statusAt?.takeIf { it > 0 }?.let { now - it } ?: -1)
            v?.status?.let { s -> o.put("status", JSONObject().also { w -> STATUS_KEYS.forEach { k -> if (s.has(k)) w.put(k, s.get(k)) } }) }
            val cores = JSONArray()
            v?.sample?.let { s ->
                for (c in (s.times.keys + s.freqs.keys).toSortedSet()) {
                    val f = s.freqs[c]
                    cores.put(JSONObject().put("load", v.loads[c] ?: -1).put("curMhz", (f?.cur ?: 0) / 1000).put("maxMhz", (f?.max ?: 0) / 1000)
                        .put("hwMhz", (f?.hw ?: 0) / 1000).put("capped", f?.capped == true))
                }
            }
            outPhones.put(o.put("cores", cores))
        }
        val state = st.optString("state")
        val since = st.optLong("since")
        val sl = slot
        val warm = WarmProgress.takeIf { it.running && it.total > 0 }?.let { it.done.toDouble() / it.total }
        val act = Activity.of(state, st.optString("note"), if (since > 0) (now - since) / 1000 else 0, sl,
            if (state == "loading") Activity.weights(weightParts) else null, warm, held(),
            readingS = if (busySince > 0) (now - busySince) / 1000 else 0,
            promptTps = requestLog.recent(20).mapNotNull { it.timings }.firstOrNull { it.promptN >= 64 }?.promptTps ?: Stats.promptTps)
        val log = runCatching { logFile.readLines().takeLast(14) }.getOrDefault(emptyList())
        val hist = synchronized(history) { history.toList() }
        val keys = LinkedHashSet<String>().apply { hist.forEach { addAll(it.mem.keys) } }
        val histJson = JSONObject().put("t", JSONArray(hist.map { it.t })).put("ctxUsed", JSONArray(hist.map { it.ctxUsed }))
            .put("mem", JSONObject().also { m ->
                keys.forEach { k ->
                    m.put(k, JSONObject()
                        .put("avail", JSONArray(hist.map { it.mem[k]?.first ?: JSONObject.NULL }))
                        .put("used", JSONArray(hist.map { it.mem[k]?.second ?: JSONObject.NULL })))
                }
            })
        return JSONObject()
            .put("now", now)
            .put("activity", JSONObject().put("code", act.code).put("label", act.label).put("detail", act.detail).put("progress", act.progress ?: JSONObject.NULL))
            .put("host", JSONObject().put("name", Supervisor.hostName()).put("version", st.optString("version")).put("llamaTag", st.optString("llamaTag"))
                .put("state", state).put("note", st.optString("note")).put("since", since)
                .put("model", st.optString("model")).put("ctx", st.optInt("ctx")).put("kv", st.optString("kv")).put("split", st.optString("split"))
                .put("nLayers", st.optInt("nLayers")).put("hostOutputMb", st.optLong("hostOutputMb"))
                .put("memAvailMb", Supervisor.memAvailableMb()).put("memTotalMb", memTotalMb()).put("serverRssMb", rssMb(st.optLong("pid"))))
            .put("shares", shares)
            .put("phones", outPhones)
            .put("context", sl?.let { JSONObject().put("nCtx", it.nCtx).put("used", it.used).put("prompt", it.nPrompt).put("cached", it.nCache)
                .put("processed", it.nProcessed).put("generated", it.nDecoded).put("processing", it.processing) } ?: JSONObject().put("nCtx", st.optInt("ctx")).put("used", 0))
            .put("speed", JSONObject().put("processing", sl?.processing == true).put("liveTps", live ?: JSONObject.NULL).put("decoded", sl?.nDecoded ?: 0).put("last", Stats.json()))
            .put("history", histJson)
            .put("requests", JSONArray(requestLog.recent(REQUESTS_SHOWN).map { it.json() }))
            .put("busySince", busySince)
            .put("log", JSONArray(log))
    }

    private fun memTotalMb(): Long = runCatching {
        File("/proc/meminfo").readLines().first { it.startsWith("MemTotal:") }.split(Regex("\\s+"))[1].toLong() / 1024
    }.getOrDefault(0)

    companion object {
        /** The page for a supervisor that runs elsewhere (another process, an older build without it). */
        fun standalone(cfg: Config) {
            val dir = Config.STATE_DIR
            Dashboard(cfg, Adb(), java.io.File(dir, "state.json"), java.io.File(dir, "supervisor.log"), {
                cfg.apiKeyFile?.takeIf { it.isFile }?.readLines()?.firstOrNull { it.isNotBlank() }?.trim()
            }).start()
        }

        const val SAMPLE_MS = 2000L
        const val CPU_EVERY_MS = 6000L
        /** History: one point every 10 s, the last hour. */
        const val HISTORY_MS = 10_000L
        const val HISTORY_POINTS = 360
        /** Finished requests the page gets (newest first). */
        const val REQUESTS_SHOWN = 100
        /** The /status fields the page uses (never the whole object: a phone may grow private fields). */
        val STATUS_KEYS = listOf(
            "role", "availMb", "totalMb", "limitMb", "batteryPct", "charging", "tempC", "thermal", "cpuCores",
            "activity", "activityPhase", "activityDetail", "progress", "heldMb", "weightsMb", "allocatedMb", "stepsPerSec", "connections", "soc",
        )
    }
}
