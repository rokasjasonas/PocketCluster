package com.rokapps.pocketcluster.core

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom

/**
 * The phone's role in the pool and the processes behind it.
 *
 * Worker      : ggml-rpc-server on 0.0.0.0:28052 (+ tensor cache) and the status endpoint on
 *               28051, advertised over NSD. Lends RAM/CPU to whichever coordinator connects.
 * Coordinator : a private rpc-server on 127.0.0.1:28053 for its own RAM, plus llama-server on
 *               0.0.0.0:<port> with --rpc <local,peers…> — the OpenAI-compatible AI server.
 */
class Cluster(private val ctx: Context) {
    // Safety net: a stray exception in background work is logged instead of killing the app
    // (and with it every llama.cpp child process).
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
        android.util.Log.e("PocketCluster", "background task failed", e)
    })
    private val prefs = ctx.getSharedPreferences("cluster", Context.MODE_PRIVATE)

    val discovery = Discovery(ctx, scope)
    val models = Models(ctx, scope)

    val worker = NativeProcess("worker", scope)
    val localRpc = NativeProcess("local-rpc", scope)
    val server = NativeProcess("server", scope)

    enum class Role { Idle, Worker, Coordinator }

    sealed interface ServerState {
        data object Off : ServerState
        data class Loading(val step: String) : ServerState
        data class Ready(val model: String, val plan: Planner.Plan) : ServerState
        data class Failed(val reason: String) : ServerState
    }

    private val _role = MutableStateFlow(Role.Idle)
    val role: StateFlow<Role> = _role.asStateFlow()

    private val _serverState = MutableStateFlow<ServerState>(ServerState.Off)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _workerClients = MutableStateFlow(0)
    val workerClients: StateFlow<Int> = _workerClients.asStateFlow()

    private val _selected = MutableStateFlow(prefs.getStringSet("selected", emptySet())!!.toSet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val statusServer = StatusServer(Discovery.STATUS_PORT) { q, remote -> statusJson(q, remote) }

    private val _workerActivity = MutableStateFlow(WorkerActivity())
    val workerActivity: StateFlow<WorkerActivity> = _workerActivity.asStateFlow()

    /** Counters parsed from the worker's rpc-server log (GGML_RPC_DEBUG=1). */
    private class RpcLog {
        @Volatile var weightsMb = 0L
        @Volatile var allocatedMb = 0L
        @Volatile var computed = false
        @Volatile var cached = 0
        @Volatile var lastStepAt = 0L
        /** Timestamps of recent graph computes, for steps/s. */
        val steps = java.util.concurrent.ConcurrentLinkedDeque<Long>()
        fun reset() { weightsMb = 0; allocatedMb = 0; computed = false; cached = 0; lastStepAt = 0; steps.clear() }
        fun stepsPerSec(now: Long): Double {
            while (steps.peekFirst()?.let { now - it > 3000 } == true) steps.pollFirst()
            return steps.size / 3.0
        }
    }
    private val rpcLog = RpcLog()

    /** "Name (ip)" of the coordinator that last said it uses this worker, and when. */
    @Volatile private var coordinatorSeen: Pair<String, Long>? = null

    var deviceName: String
        get() = prefs.getString("name", null) ?: DeviceInfo.model()
        set(v) = prefs.edit().putString("name", v.trim().ifEmpty { DeviceInfo.model() }).apply()

    val apiKey: String
        get() = prefs.getString("apiKey", null) ?: newKey().also { prefs.edit().putString("apiKey", it).apply() }

    var serverPort: Int
        get() = prefs.getInt("port", 8080)
        set(v) = prefs.edit().putInt("port", v).apply()

    var contextSize: Int
        get() = prefs.getInt("ctx", 4096)
        set(v) = prefs.edit().putInt("ctx", v).apply()

    /** RAM this phone lends at most, as worker or coordinator (0 = automatic). */
    var ownLimitMb: Long
        get() = prefs.getLong("limitMb", 0)
        set(v) = prefs.edit().putLong("limitMb", v.coerceAtLeast(0)).apply()

    /** Coordinator-side caps per worker id (0/absent = none). */
    private val _caps = MutableStateFlow(
        prefs.all.filterKeys { it.startsWith("cap:") }
            .mapNotNull { (k, v) -> (v as? Long)?.let { k.removePrefix("cap:") to it } }.toMap()
    )
    val caps: StateFlow<Map<String, Long>> = _caps.asStateFlow()

    fun setPeerCap(id: String, mb: Long) {
        if (mb > 0) prefs.edit().putLong("cap:$id", mb).apply() else prefs.edit().remove("cap:$id").apply()
        _caps.update { if (mb > 0) it + (id to mb) else it - id }
    }

    var lastModel: String?
        get() = prefs.getString("model", null)
        set(v) = prefs.edit().putString("model", v).apply()

    private val manualPeers get() = prefs.getStringSet("manual", emptySet())!!.toSet()

    init {
        discovery.statusQuery = { p ->
            val using = _role.value == Role.Coordinator && activePlan?.shares?.any { it.device.endpoint == p.rpcEndpoint } == true
            "from=" + java.net.URLEncoder.encode(deviceName, "UTF-8") + "&using=" + (if (using) "1" else "0")
        }
        PidFile.killStrays(ctx)
        discovery.start(manualPeers)
    }

    // ---------------- worker ----------------

    fun startWorker() {
        if (_role.value != Role.Idle) return
        _role.value = Role.Worker
        _workerClients.value = 0
        rpcLog.reset()
        coordinatorSeen = null
        _workerActivity.value = WorkerActivity(WorkerActivity.Phase.Starting)
        worker.start(
            ctx, listOf(
                NativeBinaries.rpcServer(ctx).path,
                "-H", "0.0.0.0", "-p", Discovery.RPC_PORT.toString(),
                "-c",
            ),
            // Level 1: connections, buffer allocations, graph computes. No per-tensor/per-token spam.
            extraEnv = mapOf("GGML_RPC_DEBUG" to "1"),
            keepInLog = { line -> RPC_CHATTER.none { line.startsWith(it) } },
        ) { line ->
            when {
                "Accepted client connection" in line -> _workerClients.update { it + 1 }
                "Client connection closed" in line -> {
                    _workerClients.update { (it - 1).coerceAtLeast(0) }
                    // rpc-server frees a client's buffers when it goes away.
                    if (_workerClients.value == 0) rpcLog.reset()
                }
                line.startsWith("[alloc_buffer]") -> WorkerActivity.allocMb(line)?.let { mb ->
                    if (rpcLog.weightsMb == 0L) rpcLog.weightsMb = mb // weights come first, then KV + compute
                    rpcLog.allocatedMb += mb
                }
                line.startsWith("[set_tensor] saved to") -> rpcLog.cached++
                // One line per step (≈ per token) at debug level 1: compute, or recompute of a cached graph.
                line.startsWith("[graph_compute]") || line.startsWith("[graph_recompute]") -> {
                    val now = System.currentTimeMillis()
                    rpcLog.computed = true
                    rpcLog.lastStepAt = now
                    rpcLog.steps.addLast(now)
                }
            }
        }
        val status = runCatching { statusServer.start() }
        if (status.isFailure) {
            worker.append("[status port ${Discovery.STATUS_PORT} unavailable: ${status.exceptionOrNull()?.message}]")
            stopWorker()
            return
        }
        discovery.register(deviceName, Discovery.STATUS_PORT, Discovery.RPC_PORT)
        ClusterService.sync(ctx)
        // rpc-server exits immediately if its port is taken; drop back to Idle instead of
        // advertising a worker that is not there.
        scope.launch {
            worker.state.first { it is NativeProcess.State.Exited }
            if (_role.value == Role.Worker) stopWorker()
        }
        monitorJob?.cancel()
        monitorJob = scope.launch { monitorWorker() }
    }

    private var monitorJob: kotlinx.coroutines.Job? = null

    /** Once a second while the worker runs: log counters + /proc sample → [workerActivity]. */
    private suspend fun monitorWorker() {
        var sampler: ProcSampler? = null
        while (_role.value == Role.Worker) {
            val pid = worker.pid
            if (pid > 0 && sampler == null) sampler = ProcSampler(pid)
            val sample = sampler?.sample()
            val seen = coordinatorSeen?.takeIf { System.currentTimeMillis() - it.second < COORDINATOR_SEEN_MS }?.first
            _workerActivity.update { prev ->
                WorkerActivity.next(
                    prev, alive = worker.isAlive, exitedWithError = worker.state.value is NativeProcess.State.Exited,
                    clients = _workerClients.value, weightsMb = rpcLog.weightsMb, allocatedMb = rpcLog.allocatedMb,
                    computedOnce = rpcLog.computed, heldMb = sample?.rssMb ?: prev.heldMb,
                    rateMbps = sample?.rateMbps ?: 0.0, cores = sample?.cores ?: 0.0,
                    cached = rpcLog.cached, coordinator = seen,
                    lastStepAt = rpcLog.lastStepAt, stepsPerSec = rpcLog.stepsPerSec(System.currentTimeMillis()),
                )
            }
            delay(1000)
        }
        _workerActivity.update { it.copy(phase = WorkerActivity.Phase.Stopped, clients = 0) }
    }

    fun stopWorker() = scope.launch {
        discovery.unregister()
        statusServer.stop()
        worker.stop()
        if (_role.value == Role.Worker) _role.value = Role.Idle
        ClusterService.sync(ctx)
    }

    fun workerCacheBytes(): Long =
        NativeBinaries.rpcCacheDir(ctx).walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    fun clearWorkerCache() { NativeBinaries.rpcCacheDir(ctx).deleteRecursively() }

    // ---------------- peers ----------------

    fun toggleSelected(id: String) = _selected.update { s ->
        (if (id in s) s - id else s + id).also { prefs.edit().putStringSet("selected", it).apply() }
    }

    /** Accepts "host" or "host:statusPort"; stored normalised as "host:statusPort". */
    fun addManualPeer(address: String) {
        val host = address.trim().substringBefore(':')
        if (host.isEmpty()) return
        val port = address.substringAfter(':', "").trim().toIntOrNull() ?: Discovery.STATUS_PORT
        prefs.edit().putStringSet("manual", manualPeers + "$host:$port").apply()
        discovery.addManual("$host:$port")
    }

    sealed interface Scan {
        data object Idle : Scan
        data class Running(val done: Int, val total: Int) : Scan
        data class Finished(val found: Int, val error: String? = null) : Scan
    }

    private val _scan = MutableStateFlow<Scan>(Scan.Idle)
    val scan: StateFlow<Scan> = _scan.asStateFlow()

    /** LAN sweep for other PocketCluster phones; hits are added (and remembered) like manual peers. */
    fun scanNetwork() {
        if (_scan.value is Scan.Running) return
        _scan.value = Scan.Running(0, 0)
        scope.launch {
            val result = runCatching { discovery.scanSubnets { d, t -> _scan.value = Scan.Running(d, t) } }
            result.exceptionOrNull()?.let { android.util.Log.w("PocketCluster", "network scan failed", it) }
            val found = result.getOrDefault(emptyList())
            found.forEach { addManualPeer(it) }
            _scan.value = Scan.Finished(found.size, result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName })
        }
    }

    fun removeManualPeer(p: Peer) {
        prefs.edit().putStringSet("manual", manualPeers - "${p.host}:${p.statusPort}").apply()
        discovery.removeManual(p.id)
        _selected.update { (it - p.id).also { s -> prefs.edit().putStringSet("selected", s).apply() } }
    }

    // ---------------- models ----------------

    fun downloadModel(urls: List<String>, expectedBytes: Long = 0) {
        models.download(urls, expectedBytes) { ClusterService.sync(ctx) }
        ClusterService.sync(ctx)
    }

    fun importModel(uri: android.net.Uri) {
        models.import(uri) { ClusterService.sync(ctx) }
        ClusterService.sync(ctx)
    }

    fun selectedPeers(): List<Peer> = discovery.peers.value.values.filter { it.id in _selected.value }

    fun currentPlan(model: LocalModel?): Planner.Plan? = model?.let { planFor(it.sizeBytes) }

    fun planFor(modelBytes: Long): Planner.Plan {
        val mem = DeviceInfo.memory(ctx)
        val devices = listOf(
            Planner.Device("$deviceName (this phone)", "127.0.0.1:$LOCAL_RPC_PORT", mem.availMb, true, ownLimitMb)
        ) + selectedPeers().filter { it.online && it.isWorker }.map {
            Planner.Device(it.name, it.rpcEndpoint, it.availMb ?: 0, false,
                Planner.combineLimits(it.limitMb, _caps.value[it.id] ?: 0))
        }
        return Planner.plan(devices, modelBytes, contextSize)
    }

    // ---------------- coordinator ----------------

    /** The plan and context the running (or loading) server was started with. */
    @Volatile var activePlan: Planner.Plan? = null
        private set
    @Volatile private var activeCtx = 0
    @Volatile private var activeModel: LocalModel? = null

    /**
     * Settings changed since the model was loaded, as readable lines ("Samsung: limit 2.0 GB → 1.0 GB").
     * They only take effect on a restart: llama.cpp fixes the split at load time.
     */
    fun pendingChanges(): List<String> {
        val plan = activePlan ?: return emptyList()
        val out = mutableListOf<String>()
        fun lim(v: Long) = if (v > 0) mbLabel(v) else "max"
        val local = plan.shares.firstOrNull { it.device.isLocal }?.device
        if (local != null && local.limitMb != ownLimitMb) out += "This phone: limit ${lim(local.limitMb)} → ${lim(ownLimitMb)}"
        val inPlan = plan.shares.filter { !it.device.isLocal }.associateBy { it.device.endpoint }
        val wanted = selectedPeers().filter { it.online && it.isWorker }
        for (p in wanted) {
            val now = Planner.combineLimits(p.limitMb, _caps.value[p.id] ?: 0)
            val share = inPlan[p.rpcEndpoint]
            if (share == null) out += "${p.name}: added"
            else if (share.device.limitMb != now) out += "${p.name}: limit ${lim(share.device.limitMb)} → ${lim(now)}"
            // The worker app was restarted: it no longer holds its part, so requests will fail.
            if (share != null && _serverState.value is ServerState.Ready && p.activityPhase == WorkerActivity.Phase.Waiting.name)
                out += "${p.name}: worker restarted and lost its part of the model"
        }
        val wantedEndpoints = wanted.map { it.rpcEndpoint }.toSet()
        inPlan.values.filter { it.device.endpoint !in wantedEndpoints }.forEach { out += "${it.device.label}: unticked or offline" }
        if (activeCtx != 0 && activeCtx != contextSize) out += "Context: $activeCtx → $contextSize tokens"
        return out
    }

    /** Stops the server and loads the same model again with the current limits. */
    fun restartServer() = scope.launch {
        val model = activeModel ?: return@launch
        stopProcesses()
        _serverState.value = ServerState.Off
        startServer(model)
    }

    fun startServer(model: LocalModel) {
        if (_role.value != Role.Idle) return
        _role.value = Role.Coordinator
        lastModel = model.name
        activeModel = model
        ClusterService.sync(ctx)
        scope.launch(Dispatchers.IO) {
            try {
                runCoordinator(model)
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun runCoordinator(model: LocalModel) {
        _serverState.value = ServerState.Loading("Checking workers")
        discovery.refreshAll()
        val peers = selectedPeers()
        val unreachable = peers.filter { !it.online || !it.isWorker || !tcpReachable(it.host, it.rpcPort) }
        if (unreachable.isNotEmpty()) {
            return fail("Not reachable as workers: ${unreachable.joinToString { it.name }}. Start them as workers or deselect them.")
        }
        val plan = currentPlan(model)!!
        activePlan = plan
        activeCtx = contextSize
        if (!plan.fits) {
            return fail("Model needs ~${plan.neededMb} MB but the selected phones can lend ${plan.usableMb} MB. Add workers or pick a smaller model.")
        }

        _serverState.value = ServerState.Loading("Starting local worker")
        localRpc.start(ctx, listOf(NativeBinaries.rpcServer(ctx).path, "-H", "127.0.0.1", "-p", LOCAL_RPC_PORT.toString()))
        if (!waitForPort("127.0.0.1", LOCAL_RPC_PORT, 10_000)) return fail("Local rpc-server did not start")

        _serverState.value = ServerState.Loading("Loading model across ${plan.shares.size} device(s)")
        var rpcError: String? = null
        server.start(ctx, listOf(
            NativeBinaries.server(ctx).path,
            "-m", model.file.path,
            "--host", "0.0.0.0", "--port", serverPort.toString(),
            "--api-key", apiKey,
            "-c", contextSize.toString(),
            "-np", "1",
            "-ngl", "999",
            "--fit", "off",
            "--rpc", plan.rpcList,
            "--tensor-split", plan.tensorSplit,
            "--alias", model.name.removeSuffix(".gguf"),
        )) { line ->
            // llama-server does NOT abort when an RPC endpoint is unreachable: it silently loads
            // everything onto the remaining devices. Treat that as a hard failure.
            if ("Failed to connect" in line) rpcError = line.substringAfter("E ").trim()
            if ("load_tensors" in line && "RPC" in line) _serverState.value = ServerState.Loading(line.substringAfter("load_tensors:").trim())
        }

        val deadline = System.currentTimeMillis() + 30 * 60_000L // 20 GB over Wi-Fi takes a while
        while (System.currentTimeMillis() < deadline) {
            rpcError?.let { return fail(it) }
            if (!server.isAlive) return fail("llama-server exited — see log")
            if (health()) {
                _serverState.value = ServerState.Ready(model.name, plan)
                return
            }
            delay(1000)
        }
        fail("Timed out loading the model")
    }

    private suspend fun fail(reason: String) {
        stopProcesses()
        _serverState.value = ServerState.Failed(reason)
    }

    fun stopServer() = scope.launch {
        stopProcesses()
        _serverState.value = ServerState.Off
    }

    private suspend fun stopProcesses() {
        activePlan = null
        activeCtx = 0
        server.stop()
        localRpc.stop()
        if (_role.value == Role.Coordinator) _role.value = Role.Idle
        ClusterService.sync(ctx)
    }

    private fun health(): Boolean = runCatching {
        val c = URL("http://127.0.0.1:$serverPort/health").openConnection() as HttpURLConnection
        c.connectTimeout = 1000
        c.readTimeout = 1000
        try { c.responseCode == 200 } finally { c.disconnect() }
    }.getOrDefault(false)

    private suspend fun waitForPort(host: String, port: Int, timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (tcpReachable(host, port)) return true
            delay(200)
        }
        return false
    }

    private suspend fun tcpReachable(host: String, port: Int) = withContext(Dispatchers.IO) {
        runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 1500) }; true }.getOrDefault(false)
    }

    private fun statusJson(query: Map<String, String> = emptyMap(), remote: String = "") = JSONObject().apply {
        // A coordinator polling with using=1 has this phone in its running plan.
        if (query["using"] == "1") coordinatorSeen = "${query["from"] ?: "a coordinator"} ($remote)" to System.currentTimeMillis()
        val mem = DeviceInfo.memory(ctx)
        put("app", "PocketCluster")
        put("name", deviceName)
        put("role", _role.value.name.lowercase())
        put("rpcPort", Discovery.RPC_PORT)
        put("availMb", mem.availMb)
        put("totalMb", mem.totalMb)
        put("abi", DeviceInfo.abi())
        put("soc", DeviceInfo.soc())
        put("clients", _workerClients.value)
        put("limitMb", ownLimitMb)
        if (_role.value == Role.Worker) _workerActivity.value.let {
            put("activity", it.summary)
            put("activityPhase", it.phase.name)
            put("heldMb", it.heldMb)
        }
    }

    val needsForeground get() = _role.value != Role.Idle || models.busy

    private fun newKey(): String {
        val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
        return "pc-" + bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val LOCAL_RPC_PORT = 28053
        private const val COORDINATOR_SEEN_MS = 20_000L
        /** rpc-server debug lines that are parsed but not worth showing in the worker log. */
        private val RPC_CHATTER = listOf("[accept]", "[hello]", "[rpc_serve_client]", "recv returned", "[~impl]", "[set_tensor]",
            "[graph_compute]", "[graph_recompute]", "[alloc_buffer]")
        private fun mbLabel(v: Long) = if (v >= 1024) "%.1f GB".format(java.util.Locale.US, v / 1024.0) else "$v MB"
    }
}

fun Context.startForegroundServiceCompat(intent: Intent) = ContextCompat.startForegroundService(this, intent)
