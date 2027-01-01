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

    private val timings = Regex(""""timings"\s*:\s*(\{[^{}]*\})""")

    /** Looks for the last `"timings":{…}` in the tail of a reply; true when it found one. */
    fun scan(tail: String, now: Long = System.currentTimeMillis()): Boolean {
        val m = timings.findAll(tail).lastOrNull() ?: return false
        val t = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: return false
        promptTps = t.optDouble("prompt_per_second", 0.0).takeIf { it.isFinite() } ?: 0.0
        genTps = t.optDouble("predicted_per_second", 0.0).takeIf { it.isFinite() } ?: 0.0
        promptN = t.optInt("prompt_n"); genN = t.optInt("predicted_n")
        at = now; requests++
        return true
    }

    fun json(): JSONObject = JSONObject().put("promptTps", promptTps).put("genTps", genTps)
        .put("promptN", promptN).put("genN", genN).put("at", at).put("requests", requests)
}

/**
 * A read-only web page of the cluster (`dashboard=true`, http://dashboardListen:dashboardPort/): every
 * device in token order with its layers, RAM, CPU cores and clock caps, temperature, battery, USB round
 * trip, plus live speed and the supervisor's log. The rack idea comes from The-Geek-Freaks'
 * smartphone-llm-cluster dashboard (MIT); this is a new page on PocketCluster's own data.
 *
 * Its data: the state file the Supervisor writes, each phone's `/status` through the adb forwards
 * (timed: that is the USB round trip), one `adb shell` [CpuProbe] per phone every [CPU_EVERY_MS],
 * llama-server's `/slots` (tokens decoded so far → live tok/s) and [Stats].
 */
class Dashboard(
    private val cfg: Config,
    private val adb: Adb,
    private val stateFile: File,
    private val logFile: File,
    private val apiKey: () -> String?,
) {
    private data class PhoneView(
        val status: JSONObject?, val rttMs: Long, val sample: CpuProbe.Sample?, val loads: Map<Int, Int>,
        val statusAt: Long, val cpuAt: Long,
    )

    private val views = ConcurrentHashMap<String, PhoneView>()
    @Volatile private var live: Double? = null
    @Volatile private var processing = false
    @Volatile private var decoded = 0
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
        while (true) {
            runCatching {
                val phones = state().optJSONArray("phones") ?: JSONArray()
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
                // live speed: tokens decoded by the one slot since the last look
                val slots = runCatching { JSONArray(get("http://127.0.0.1:${cfg.serverPort}/slots", 2000, auth = true)) }.getOrNull()
                val slot = slots?.optJSONObject(0)
                processing = slot?.optBoolean("is_processing") == true
                val n = slot?.optJSONArray("next_token")?.optJSONObject(0)?.optInt("n_decoded") ?: 0
                val t = System.currentTimeMillis()
                live = if (processing && lastDecoded in 0..n && n > lastDecoded && lastSlot > 0) (n - lastDecoded) * 1000.0 / (t - lastSlot) else if (processing) live else null
                decoded = n; lastDecoded = if (processing) n else -1; lastSlot = t
            }
            Thread.sleep(SAMPLE_MS)
        }
    }

    private fun get(url: String, timeoutMs: Int, auth: Boolean = false): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        if (auth) apiKey()?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        try { return c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    fun snapshot(): JSONObject {
        val st = state()
        val now = System.currentTimeMillis()
        val phones = st.optJSONArray("phones") ?: JSONArray()
        val outPhones = JSONArray()
        for (i in 0 until phones.length()) {
            val p = phones.getJSONObject(i)
            val v = views[p.optString("serial")]
            val o = JSONObject().put("name", p.optString("name")).put("rpcPort", p.optInt("rpcPort")).put("version", p.optString("version"))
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
        val pid = st.optLong("pid")
        val rssMb = if (pid > 0) runCatching {
            File("/proc/$pid/status").readLines().first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong() / 1024
        }.getOrDefault(0) else 0
        val log = runCatching { logFile.readLines().takeLast(14) }.getOrDefault(emptyList())
        return JSONObject()
            .put("now", now)
            .put("host", JSONObject().put("name", Supervisor.hostName()).put("version", st.optString("version")).put("llamaTag", st.optString("llamaTag"))
                .put("state", st.optString("state")).put("note", st.optString("note")).put("since", st.optLong("since"))
                .put("model", st.optString("model")).put("ctx", st.optInt("ctx")).put("kv", st.optString("kv")).put("split", st.optString("split"))
                .put("nLayers", st.optInt("nLayers")).put("hostOutputMb", st.optLong("hostOutputMb"))
                .put("memAvailMb", Supervisor.memAvailableMb()).put("serverRssMb", rssMb))
            .put("shares", st.optJSONArray("shares") ?: JSONArray())
            .put("phones", outPhones)
            .put("speed", JSONObject().put("processing", processing).put("liveTps", live ?: JSONObject.NULL).put("decoded", decoded).put("last", Stats.json()))
            .put("log", JSONArray(log))
    }

    companion object {
        /** The page for a supervisor that runs elsewhere (another process, an older build without it). */
        fun standalone(cfg: Config) {
            val dir = Config.STATE_DIR
            Dashboard(cfg, Adb(), java.io.File(dir, "state.json"), java.io.File(dir, "supervisor.log")) {
                cfg.apiKeyFile?.takeIf { it.isFile }?.readLines()?.firstOrNull { it.isNotBlank() }?.trim()
            }.start()
        }

        const val SAMPLE_MS = 2000L
        const val CPU_EVERY_MS = 6000L
        /** The /status fields the page uses (never the whole object: a phone may grow private fields). */
        val STATUS_KEYS = listOf(
            "role", "availMb", "totalMb", "limitMb", "batteryPct", "charging", "tempC", "thermal", "cpuCores",
            "activity", "activityPhase", "activityDetail", "heldMb", "weightsMb", "allocatedMb", "stepsPerSec", "connections", "soc",
        )
    }
}
