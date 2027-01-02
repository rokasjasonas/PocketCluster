package com.rokapps.pocketcluster.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Keeps one llama-server running on this computer over every USB phone that has PocketCluster:
 * phones are switched to Worker, reached through `adb forward`, planned with the app's Planner,
 * and the server is restarted (re-planned) when a phone drops out or a new one is plugged in.
 */
class Supervisor(private val cfg: Config, private val adb: Adb = Adb(), private val info: BuildInfo = BuildInfo.load()) {

    private val stateDir = Config.STATE_DIR.apply { mkdirs() }
    private val stateFile = File(stateDir, "state.json")
    private val pidFile = File(stateDir, "llama-server.pid")
    private val serverLog = File(stateDir, "llama-server.log")
    private val portsFile = File(Config.FILE.parentFile, "host-ports.properties")
    @Volatile private var server: Process? = null
    /** Models llama.cpp refused to split by tensor (architecture not supported): they get layer mode. */
    private val noTensor = HashSet<String>()
    private val squeeze by lazy { Squeeze(adb, cfg.squeezeFloorMb, ::log) }
    private val guard = Guard(cfg.guardHotC, cfg.guardResumeC, cfg.guardLowPct, cfg.guardLowPct + 10)
    /** Phones whose charge-limit result was already logged (it's checked on every prepare). */
    private val chargeLogged = HashSet<String>()

    fun log(msg: String) = println("${java.time.LocalTime.now().withNano(0)} $msg")

    // ---- phones ----

    /** Stable forwarded ports per phone serial, so a replug gets the same endpoint. */
    private fun portIndex(serial: String): Int {
        val p = Properties()
        if (portsFile.isFile) portsFile.reader().use { p.load(it) }
        p.getProperty(serial)?.toIntOrNull()?.let { return it }
        val idx = (p.values.mapNotNull { (it as String).toIntOrNull() }.maxOrNull() ?: -1) + 1
        p.setProperty(serial, idx.toString())
        portsFile.parentFile.mkdirs()
        portsFile.writer().use { p.store(it, "pocketcluster-host: forwarded port slot per phone") }
        return idx
    }

    /** USB phones (and emulators when enabled) that have the app installed. */
    fun candidates(): List<Adb.Device> = adb.devices()
        .filter { it.ready && (it.usb || (cfg.emulators && it.emulator)) }
        .filter { adb.hasApp(it.serial) }
        .sortedBy { it.serial }

    /** Makes [d] a worker, forwards its ports and reads its status. Null when it can't be used. */
    fun prepare(d: Adb.Device): Phone? {
        // Squeeze first: Samsung's low-memory killer may take the app (and its worker) down with the
        // pulse, and the worker start below brings it back. Squeezing after the start lost the S22.
        if (cfg.squeeze) runCatching { squeeze.run(d.serial) }.onFailure { log("${d.serial}: squeeze failed: ${it.message}") }
        if (cfg.chargeLimit) runCatching { ChargeLimit.apply(adb, d.serial) }.getOrNull()?.let { r ->
            if (r == ChargeLimit.Result.ENABLED || chargeLogged.add(d.serial)) log("${d.serial}: " + when (r) {
                ChargeLimit.Result.ENABLED -> "switched on battery protection (Samsung stops charging early)"
                ChargeLimit.Result.ALREADY_ON -> "battery protection is on"
                ChargeLimit.Result.UNSUPPORTED -> "no charge limit adb can switch on: it stays at 100% on USB (set one in the phone's battery settings if it has one)"
            })
        }
        val st = adb.control(d.serial, "state") ?: run { log("${d.serial}: app did not answer"); return null }
        if (st.optString("role") != "Worker") {
            if (st.optString("server") != "Off") {
                log("${d.serial}: stopping its own server (it becomes a worker)")
                adb.control(d.serial, "server-stop"); Thread.sleep(2500)
            }
            adb.control(d.serial, "worker-start")
            Thread.sleep(2000)
        }
        ensureFastCores(d)
        val i = portIndex(d.serial)
        val statusPort = BASE_PORT + 2 * i
        val rpcPort = statusPort + 1
        if (!adb.forward(d.serial, statusPort, STATUS_PORT) || !adb.forward(d.serial, rpcPort, RPC_PORT)) {
            log("${d.serial}: adb forward failed"); return null
        }
        resetIfBusy(d, statusPort)
        repeat(15) {
            val s = status(statusPort)
            if (s != null && s.optString("role") == "worker") {
                return Phone(
                    d.serial, s.optString("name").ifEmpty { d.model.ifEmpty { d.serial } } + " (${d.serial.takeLast(4)})",
                    statusPort, rpcPort, s.optLong("availMb"), s.optLong("limitMb"), s.optString("version"),
                )
            }
            Thread.sleep(1000)
        }
        log("${d.serial}: worker did not come up"); return null
    }

    /**
     * Android puts a process into the cpuset its app had when the process was STARTED and never moves
     * it: a worker started while the app sat in the background (screen off, started over adb) runs
     * its rpc-server on the little cores only (Galaxy S22: cpuset "background" = 0-2, a 1.7B model
     * took over 10 minutes for one 585-token request). adb can't move it (cpuset files belong to
     * system), so the worker is restarted with the app on screen: it is then born in "top-app"
     * (0-7) and keeps that after Home and screen-off.
     */
    private fun ensureFastCores(d: Adb.Device) {
        for (attempt in 0..1) {
            val (allowed, possible) = adb.workerCpus(d.serial) ?: return
            if (allowed == possible) break
            log("${d.serial}: worker may only use CPUs $allowed of $possible — restarting it with the app on screen")
            restartWorkerInForeground(d)
            if (attempt == 1) adb.workerCpus(d.serial)?.let { (a, p) ->
                if (a != p) log("${d.serial}: still limited to CPUs $a — unlock the phone (no PIN) so the app can come to the front")
            }
        }
    }

    /**
     * Phones whose worker follows the app between cgroups (Android 16 / One UI 8, Galaxy S22+): all
     * cores right after a restart with the app on screen, CPUs 0-2 (cpuset moderate, cpu background)
     * some seconds after Home + screen off, and the whole cluster generated ~0.2 tok/s instead of 3.3.
     * There the worker can only keep the big cores while the app stays on screen.
     */
    private val keptAwake = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * While serving: a worker that lost the big cores gets its app brought back to the front. If the
     * worker follows it back, the phone is kept awake from then on ([Adb.keepAppOnScreen]); if it
     * doesn't (Android 15 and older never move a running worker), the screen setting is undone.
     */
    private fun recheckWorkers(phones: Collection<Phone>) {
        for (ph in phones) {
            val (allowed, possible) = adb.workerCpus(ph.serial) ?: continue
            if (allowed == possible) continue
            adb.keepAppOnScreen(ph.serial); Thread.sleep(3000)
            val back = adb.workerCpus(ph.serial)?.let { (a, p) -> a == p } ?: false
            if (back) {
                if (keptAwake.add(ph.serial)) log("${ph.name}: worker had dropped to CPUs $allowed with its app (Android 16 moves it along) — keeping the app on screen, screen on at minimum brightness while on USB")
                else log("${ph.name}: app had left the screen (worker on CPUs $allowed) — brought it back")
            } else {
                adb.shell(ph.serial, "svc power stayon false")
                log("${ph.name}: worker is stuck on CPUs $allowed and bringing the app back didn't help")
            }
        }
    }

    /** Phones whose clock cap the screen didn't lift: not tried again every 30 s. */
    private val capStays = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Consecutive 30 s checks that found a phone capped with its screen off. */
    private val capSeen = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * While serving: a phone with clock-capped cores ([CpuProbe.capped]) gets its screen kept on, and
     * keeps that only if the cap then lifts. The Red Magic 6S Pro caps its three A78s at 1209 of
     * 2419 MHz whenever the screen is off; with it on (minimum brightness) the whole cluster went from
     * 8.6 / 3.0 to 15.5 / 3.9 tok/s (prompt / generation), as it holds more than half of the layers.
     */
    private fun liftClockCaps(phones: Collection<Phone>) {
        for (ph in phones) {
            if (ph.serial in capStays) continue
            val capped = adb.cappedCpus(ph.serial)?.takeIf { it.isNotEmpty() }
            // Only a cap with the screen off that persists over two checks (30 s apart) counts: a
            // Galaxy S22 under load briefly caps one A710 with the screen off or on (thermal), and
            // the screen can't lift that.
            if (capped == null || adb.screenOn(ph.serial)) { capSeen.remove(ph.serial); continue }
            if (capSeen.merge(ph.serial, 1, Int::plus)!! < 2) continue
            capSeen.remove(ph.serial)
            adb.keepAppOnScreen(ph.serial); Thread.sleep(5000)
            val after = adb.cappedCpus(ph.serial).orEmpty()
            when {
                after.isNotEmpty() && ph.serial !in keptAwake -> {
                    adb.shell(ph.serial, "svc power stayon false"); adb.sendHomeAndSleep(ph.serial)
                    capStays.add(ph.serial)
                    log("${ph.name}: CPUs $capped are clock-capped and a screen that stays on doesn't lift it — left as it was")
                }
                after.isNotEmpty() -> log("${ph.name}: CPUs $after still clock-capped with the screen on")
                keptAwake.add(ph.serial) -> log("${ph.name}: CPUs $capped were clock-capped with the screen off — keeping the app on screen, minimum brightness, while on USB (lifts the cap)")
                else -> log("${ph.name}: screen had gone off and CPUs $capped clock-capped — woke it again")
            }
        }
    }

    /** Worker restart that keeps it on all cores (see [ensureFastCores]). */
    private fun restartWorkerInForeground(d: Adb.Device) {
        adb.control(d.serial, "worker-stop"); Thread.sleep(1500)
        if (d.serial in keptAwake) adb.keepAppOnScreen(d.serial) else adb.bringAppToFront(d.serial)
        Thread.sleep(2500)
        adb.control(d.serial, "worker-start"); Thread.sleep(3000)
        if (d.serial !in keptAwake) adb.sendHomeAndSleep(d.serial)
    }

    /**
     * Before planning nothing of ours is connected, so a worker should be "Waiting". rpc-server
     * serves one client at a time: one still busy with a dead coordinator (e.g. blocked in a
     * tensor-mode comm_init) would make the next load hang behind it, holding its RAM too.
     */
    private fun resetIfBusy(d: Adb.Device, statusPort: Int) {
        repeat(5) {
            val phase = status(statusPort)?.optString("activityPhase").orEmpty()
            if (phase.isEmpty() || phase == "Waiting") return
            Thread.sleep(1000)
        }
        log("${d.serial}: worker is still busy from an earlier coordinator — restarting it")
        restartWorkerInForeground(d)
    }

    fun status(port: Int): JSONObject? = runCatching {
        val c = URL("http://127.0.0.1:$port/status?from=${enc(hostName())}&using=1").openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 2500
        try { JSONObject(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
    }.getOrNull()

    // ---- the loop ----

    fun run() {
        Runtime.getRuntime().addShutdownHook(Thread { stopServer(); writeState("stopped", "supervisor exited") })
        killStray()
        if (cfg.proxied) ApiProxy(
            cfg.listen, cfg.port, cfg.serverPort, ApiProxy.promptText(cfg), ::log,
            slim = cfg.prompt == PromptMode.SLIM, gate = { if (cfg.guard) guard.holding else null }, maxWaitS = cfg.guardWaitS,
            requests = RequestLog().also { it.trim() },
        ).start()
        if (cfg.dashboard) runCatching { Dashboard(cfg, adb, stateFile, File(stateDir, "supervisor.log"), ::apiKey) { if (cfg.guard) guard.holding else null }.start() }
            .onFailure { log("dashboard did not start: ${it.message}") }
        var failures = 0
        while (true) {
            val reason = runOnce()
            failures = if (reason.startsWith("grow:")) 0 else failures + 1
            val wait = if (failures == 0) 2L else minOf(60L, 5L * failures)
            log("restarting in ${wait}s — $reason")
            Thread.sleep(wait * 1000)
        }
    }

    /** One plan → load → serve cycle; returns why it ended. */
    private fun runOnce(): String {
        val found = candidates()
        if (found.isNotEmpty()) writeState("preparing", "getting ${found.size} phone(s) ready (free RAM, start workers)")
        val phones = found.mapNotNull(::prepare)
        if (phones.isEmpty()) {
            writeState("waiting", "no USB phone with PocketCluster")
            return "waiting for phones (plug one in, enable USB debugging)"
        }
        phones.filter { v -> v.version.isNotEmpty() && v.version.removeSuffix("-dev") != info.version.removeSuffix("-dev") }
            .forEach { log("WARNING ${it.name} runs app ${it.version}, host is ${info.version}: llama.cpp/RPC may differ") }

        val (model, hp) = choose(phones) ?: run {
            writeState("failed", "no model fits ${phones.size} phone(s) at ctx ${cfg.ctx}", phones)
            return "nothing fits"
        }
        log("model ${model.name} on ${phones.size} phone(s)\n" + HostPlanner.describe(hp).trimEnd())
        if (!hp.fits) {
            writeState("failed", "${model.name} does not fit", phones, hp, model)
            return "${model.name} does not fit"
        }
        return serve(model, hp, phones)
    }

    /** The configured model, or with `model=auto` the biggest one that fits. */
    fun choose(phones: List<Phone>): Pair<LocalModel, HostPlan>? {
        val hostAvail = memAvailableMb()
        fun planFor(m: LocalModel): HostPlan {
            val mode = if (cfg.split == SplitMode.AUTO && m.name in noTensor) SplitMode.LAYER else cfg.split
            return HostPlanner.plan(phones, m.layout, cfg.ctx, cfg.kv, mode, hostAvail, cfg.hostMb, cfg.outputOnHost)
        }
        if (cfg.model != "auto") {
            val m = Models.resolve(cfg.model, cfg.modelsDir) ?: error("model ${cfg.model} not found (looked in ${cfg.modelsDir})")
            return m to planFor(m)
        }
        return Models.biggestFirst(Models.scan(cfg.modelsDir)).asSequence().map { it to planFor(it) }.firstOrNull { it.second.fits }
    }

    private fun serve(model: LocalModel, hp: HostPlan, phones: List<Phone>): String {
        val dir = cfg.llamaDir(info.llamaTag)
        val bin = File(dir, "llama-server")
        check(bin.canExecute()) { "llama-server not found in $dir — run: pocketcluster-host setup" }
        val cmd = buildList {
            add(bin.path); add("-m"); add(model.file.path)
            addAll(listOf("--host", cfg.serverListen, "--port", cfg.serverPort.toString(), "--alias", cfg.alias))
            cfg.apiKeyFile?.let { addAll(listOf("--api-key-file", it.path)) }
            addAll(listOf("-c", cfg.ctx.toString(), "-np", "1", "-t", cfg.threads.toString()))
            addAll(listOf("-fa", "on", "-ctk", cfg.kv.flag, "-ctv", cfg.kv.flag))
            addAll(hp.args)
            addAll(cfg.extraArgs)
        }
        HostPlanner.commPort(hp)?.let { port ->
            val rank0 = phones.first { it.endpoint == hp.plan.shares.first().device.endpoint }
            val ok = adb.forward(rank0.serial, port, port) &&
                phones.filter { it !== rank0 }.all { adb.reverse(it.serial, port, port) }
            if (!ok) return "could not set up the worker-to-worker tunnel on port $port"
            log("tensor split: workers reach ${rank0.name} on port $port through adb")
        }
        if (serverLog.exists()) serverLog.renameTo(File(stateDir, "llama-server.log.1"))
        log("starting: " + cmd.joinToString(" "))
        writeState("loading", "loading ${model.name}", phones, hp, model)
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = dir.path
        val p = pb.start().also { server = it }
        pidFile.writeText(p.pid().toString())
        val rpcErr = java.util.concurrent.atomic.AtomicReference<String?>(null)
        Thread {
            // The stream closes under this thread when the server is stopped: that ends the copy, it isn't an error.
            serverLog.bufferedWriter().use { w -> runCatching {
                p.inputStream.bufferedReader().forEachLine { line ->
                    w.write(line); w.newLine(); w.flush()
                    // llama-server keeps going on fewer devices when an RPC endpoint is unreachable.
                    if ("Failed to connect" in line) rpcErr.set(line.trim())
                    if ("SPLIT_MODE_TENSOR" in line && ("not implemented" in line || "not supported" in line)) noTensor += model.name
                }
            } }
        }.apply { isDaemon = true; start() }

        val loadStart = System.currentTimeMillis()
        while (true) {
            rpcErr.get()?.let { stopServer(); return "phone unreachable: $it" }
            if (!p.isAlive) {
                if (hp.mode == SplitMode.TENSOR && model.name in noTensor) return "grow: ${model.name} can't be split by tensor, using layers"
                return "llama-server exited (${p.exitValue()}) — see ${serverLog.path}"
            }
            if (health()) break
            if (System.currentTimeMillis() - loadStart > 45 * 60_000L) { stopServer(); return "load timed out" }
            Thread.sleep(1000)
        }
        val loadS = (System.currentTimeMillis() - loadStart) / 1000
        log("READY on http://${cfg.listen}:${cfg.port}/v1 (model \"${cfg.alias}\") after ${loadS}s")
        writeState("ready", "loaded in ${loadS}s", phones, hp, model)
        if (cfg.warmLookup) warmLookup(model)

        // Serving: watch the server, every planned phone, and new phones.
        val planned = phones.associateBy { it.serial }
        val misses = HashMap<String, Int>()
        var idleTicks = 0
        guard.reset()
        var ticks = 0
        while (true) {
            Thread.sleep(3000)
            if (++ticks % 10 == 1) runCatching { recheckWorkers(planned.values); liftClockCaps(planned.values) }
            if (!p.isAlive) return "llama-server exited (${p.exitValue()})"
            rpcErr.get()?.let { stopServer(); return "phone unreachable: $it" }
            val devs = adb.devices()
            val readings = ArrayList<Guard.Reading>()
            for (ph in planned.values) {
                val gone = devs.none { it.serial == ph.serial && it.ready }
                val s = if (gone) null else status(ph.statusPort)
                s?.let { readings += heatOnly(ph, Guard.Reading.of(ph.name, it)) }
                val bad = s == null || s.optString("role") != "worker"
                misses[ph.serial] = if (bad) (misses[ph.serial] ?: 0) + 1 else 0
                if (gone || misses.getValue(ph.serial) >= 5) {
                    stopServer(); return "lost ${ph.name}" + if (gone) " (unplugged)" else " (no status for 15 s)"
                }
            }
            if (cfg.guard) guard.update(readings)?.let { c ->
                log("guard: " + if (c.hold) "new requests wait — ${c.message}" else "released — ${c.message}")
                writeState("ready", guard.holding?.let { "holding new requests: $it" } ?: "loaded in ${loadS}s", phones, hp, model)
            }
            if (cfg.autoGrow) {
                val fresh = devs.filter { it.ready && it.serial !in planned && (it.usb || (cfg.emulators && it.emulator)) }
                    .filter { adb.hasApp(it.serial) }
                idleTicks = if (fresh.isNotEmpty() && idle()) idleTicks + 1 else 0
                if (idleTicks >= 2) { stopServer(); return "grow: new phone ${fresh.joinToString { it.serial }}" }
            }
        }
    }

    /** serial → (time read, temperature-sensor status) from `dumpsys thermalservice`, see [ThermalDump]. */
    private val heatChecked = HashMap<String, Pair<Long, Int?>>()
    private val heatLogged = HashSet<String>()

    /**
     * A thermal status ≥ 2 is checked against the phone's temperature sensors (at most once a
     * minute per phone): a battery-voltage sensor can raise the status on a cool phone.
     */
    /** Reads the model's lookup tables into the file cache in the background ([Warm]); serving goes on meanwhile. */
    private fun warmLookup(model: LocalModel) {
        val ranges = runCatching { Warm.lookupRanges(model.parts) }.getOrElse { log("could not find the lookup tables: ${it.message}"); return }
        if (ranges.isEmpty()) return
        Thread {
            val t0 = System.currentTimeMillis()
            WarmProgress.start(ranges.sumOf { it.length })
            val bytes = runCatching { ranges.sumOf { Warm.read(it, onRead = WarmProgress::add) } }
                .also { WarmProgress.finish() }
                .getOrElse { log("warming the lookup table failed: ${it.message}"); return@Thread }
            log("warmed the %.1f GB lookup table in %ds (tokens read it from the file cache now, not the disk)"
                .format(bytes / 1e9, (System.currentTimeMillis() - t0) / 1000))
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY; name = "warm-lookup"; start() }
    }

    private fun heatOnly(ph: Phone, r: Guard.Reading): Guard.Reading {
        if (r.thermal < Guard.THERMAL_MODERATE) return r
        val now = System.currentTimeMillis()
        val cached = heatChecked[ph.serial]?.takeIf { now - it.first < 60_000 }
        val heat = cached?.second ?: runCatching {
            val sensors = ThermalDump.parse(adb.shell(ph.serial, "dumpsys thermalservice", timeoutS = 10))
            ThermalDump.heatStatus(sensors).also { h ->
                heatChecked[ph.serial] = now to h
                if (h != null && h < r.thermal && heatLogged.add(ph.serial)) log(
                    "${ph.name}: thermal status ${r.thermal} comes from ${ThermalDump.others(sensors, r.thermal).ifEmpty { "a non-temperature sensor" }}, " +
                        "not heat — the guard goes by its temperature sensors (worst status $h)",
                )
            }
        }.getOrNull()
        return if (heat != null && heat < r.thermal) r.copy(thermal = heat) else r
    }

    // ---- server helpers ----

    private fun apiKey() = cfg.apiKeyFile?.takeIf { it.isFile }?.readLines()?.firstOrNull { it.isNotBlank() }?.trim()

    private fun get(path: String, timeoutMs: Int = 2000): Pair<Int, String>? = runCatching {
        val c = URL("http://127.0.0.1:${cfg.serverPort}$path").openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        apiKey()?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        try { c.responseCode to (if (c.responseCode < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty() } finally { c.disconnect() }
    }.getOrNull()

    private fun health() = get("/health")?.first == 200

    /** No slot is busy (so a restart interrupts nobody). */
    private fun idle(): Boolean {
        val (code, body) = get("/slots") ?: return false
        if (code != 200) return false
        return runCatching { JSONArray(body).let { a -> (0 until a.length()).none { a.getJSONObject(it).optBoolean("is_processing") } } }.getOrDefault(false)
    }

    fun stopServer() {
        server?.let { p ->
            p.destroy()
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        server = null
        pidFile.delete()
    }

    /** A llama-server left behind by a supervisor that was killed. */
    private fun killStray() {
        val pid = pidFile.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: return
        ProcessHandle.of(pid).ifPresent { h -> if (h.info().command().orElse("").endsWith("llama-server")) { log("killing stray llama-server $pid"); h.destroy() } }
        pidFile.delete()
    }

    private fun writeState(state: String, note: String, phones: List<Phone> = emptyList(), hp: HostPlan? = null, model: LocalModel? = null) {
        val o = JSONObject()
            .put("state", state).put("note", note).put("since", System.currentTimeMillis())
            .put("version", info.version).put("llamaTag", info.llamaTag)
            .put("url", "http://${cfg.listen}:${cfg.port}/v1").put("alias", cfg.alias).put("prompt", cfg.prompt.name.lowercase())
            .put("ctx", cfg.ctx).put("kv", cfg.kv.flag).put("split", hp?.mode?.flag ?: cfg.split.flag)
            .put("model", model?.name ?: "").put("pid", server?.pid() ?: 0)
            .put("phones", JSONArray(phones.map { JSONObject().put("serial", it.serial).put("name", it.name).put("statusPort", it.statusPort).put("rpcPort", it.rpcPort).put("availMb", it.availMb).put("version", it.version) }))
            .put("plan", hp?.let { HostPlanner.describe(it) } ?: "")
            .put("nLayers", hp?.plan?.nLayers ?: 0).put("hostOutputMb", hp?.hostOutputMb ?: 0)
            .put("shares", JSONArray(hp?.plan?.shares?.map { sh ->
                JSONObject().put("label", sh.device.label).put("endpoint", sh.device.endpoint).put("isLocal", sh.device.isLocal)
                    .put("loadMb", sh.loadMb).put("usableMb", sh.usableMb).put("hasOutput", sh.hasOutput)
                    .put("first", sh.layers?.first ?: -1).put("last", sh.layers?.last ?: -1)
            } ?: emptyList<JSONObject>()))
        stateFile.writeText(o.toString(2))
    }

    companion object {
        const val STATUS_PORT = 28051
        const val RPC_PORT = 28052
        /** Phone i: status on BASE_PORT + 2i, RPC on BASE_PORT + 2i + 1. */
        const val BASE_PORT = 29100

        fun memAvailableMb(): Long = runCatching {
            File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable:") }.split(Regex("\\s+"))[1].toLong() / 1024
        }.getOrDefault(0)

        fun hostName(): String = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("host")
        private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
    }
}

data class BuildInfo(val version: String, val llamaTag: String) {
    companion object {
        fun load(): BuildInfo {
            val p = Properties()
            BuildInfo::class.java.getResourceAsStream("/pocketcluster-host.properties")?.use { p.load(it) }
            return BuildInfo(p.getProperty("version", "dev"), p.getProperty("llamaTag", "b13468"))
        }
    }
}
