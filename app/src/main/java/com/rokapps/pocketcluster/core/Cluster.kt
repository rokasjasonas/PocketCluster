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
    val speedTest = SpeedTest(ctx)

    val worker = NativeProcess("worker", scope)
    val localRpc = NativeProcess("local-rpc", scope)
    val server = NativeProcess("server", scope)

    enum class Role { Idle, Worker, Coordinator }

    sealed interface ServerState {
        data object Off : ServerState
        data class Loading(val step: String) : ServerState
        /** [note]: what auto-recovery did, e.g. "Reloaded without Galaxy S9 (went offline)". */
        data class Ready(val model: String, val plan: Planner.Plan, val note: String? = null) : ServerState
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

    /** Same counters for this phone's own rpc-server (127.0.0.1:28053) while coordinating. */
    private val localRpcLog = RpcLog()
    private val localClients = MutableStateFlow(0)

    /** What this phone does while coordinating: its rpc-server's share plus llama-server itself. */
    data class LocalUsage(
        val activity: WorkerActivity = WorkerActivity(),
        /** llama-server's resident memory (input embedding, draft model, host buffers) and CPU. */
        val serverMb: Long = 0,
        val serverCores: Double = 0.0,
    ) {
        val heldMb get() = activity.heldMb + serverMb
        val cores get() = activity.cores + serverCores
    }
    private val _localUsage = MutableStateFlow(LocalUsage())
    val localUsage: StateFlow<LocalUsage> = _localUsage.asStateFlow()

    /** Parses rpc-server debug lines (GGML_RPC_DEBUG=1) into [log] and the connection count. */
    private fun rpcLineHandler(log: RpcLog, clients: MutableStateFlow<Int>): (String) -> Unit = { line ->
        when {
            "Accepted client connection" in line -> clients.update { it + 1 }
            "Client connection closed" in line -> {
                clients.update { (it - 1).coerceAtLeast(0) }
                // rpc-server frees a client's buffers when it goes away.
                if (clients.value == 0) log.reset()
            }
            line.startsWith("[alloc_buffer]") -> WorkerActivity.allocMb(line)?.let { mb ->
                if (log.weightsMb == 0L) log.weightsMb = mb // weights come first, then KV + compute
                log.allocatedMb += mb
            }
            line.startsWith("[set_tensor] saved to") -> log.cached++
            // One line per step (≈ per token) at debug level 1: compute, or recompute of a cached graph.
            line.startsWith("[graph_compute]") || line.startsWith("[graph_recompute]") -> {
                val now = System.currentTimeMillis()
                log.computed = true
                log.lastStepAt = now
                log.steps.addLast(now)
            }
        }
    }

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

    /** KV cache type (`-ctk/-ctv`). Quantized types need flash attention, so they force it on. */
    var kvType: KvType
        get() = runCatching { KvType.valueOf(prefs.getString("kvType", null) ?: "F16") }.getOrDefault(KvType.F16)
        set(v) = prefs.edit().putString("kvType", v.name).apply()

    enum class FlashAttn(val flag: String) { Auto("auto"), On("on"), Off("off") }

    var flashAttn: FlashAttn
        get() = runCatching { FlashAttn.valueOf(prefs.getString("flashAttn", null) ?: "Auto") }.getOrDefault(FlashAttn.Auto)
        set(v) = prefs.edit().putString("flashAttn", v.name).apply()

    /** What is actually passed: quantized V cache only works with flash attention. */
    val effectiveFlashAttn get() = if (kvType != KvType.F16) FlashAttn.On else flashAttn

    /** Draft model name for speculative decoding (runs on this phone's CPU), null = off. */
    var draftModel: String?
        get() = prefs.getString("draftModel", null)
        set(v) = prefs.edit().apply { if (v == null) remove("draftModel") else putString("draftModel", v) }.apply()

    /** Reload with the remaining phones when a worker drops or llama-server dies. */
    var autoRecover: Boolean
        get() = prefs.getBoolean("autoRecover", true)
        set(v) = prefs.edit().putBoolean("autoRecover", v).apply()

    private val manualPeers get() = prefs.getStringSet("manual", emptySet())!!.toSet()

    init {
        discovery.statusQuery = { p ->
            val using = _role.value == Role.Coordinator && activePlan?.shares?.any { it.device.endpoint == p.rpcEndpoint } == true
            "from=" + java.net.URLEncoder.encode(deviceName, "UTF-8") + "&using=" + (if (using) "1" else "0")
        }
        PidFile.killStrays(ctx)
        discovery.start(manualPeers)
        // Read GGUF headers off the main thread so the Server tab's plan never waits on disk.
        scope.launch(Dispatchers.IO) { models.local.collect { list -> list.forEach { layoutOf(it) } } }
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
            onLine = rpcLineHandler(rpcLog, _workerClients),
        )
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

    private var localMonitor: kotlinx.coroutines.Job? = null

    /** True while this phone computes its layers inside llama-server (no local rpc-server). */
    @Volatile private var localDirect = false

    /** Once a second while coordinating: this phone's rpc-server + llama-server → [localUsage]. */
    private suspend fun monitorLocal(plan: Planner.Plan) {
        var rpcSampler: ProcSampler? = null
        var serverSampler: ProcSampler? = null
        _localUsage.value = LocalUsage(WorkerActivity(WorkerActivity.Phase.Starting))
        val share = plan.shares.firstOrNull { it.device.isLocal }
        while (localRpc.isAlive || server.isAlive) {
            if (rpcSampler == null && localRpc.pid > 0) rpcSampler = ProcSampler(localRpc.pid)
            if (serverSampler == null && server.pid > 0) serverSampler = ProcSampler(server.pid)
            val rpc = rpcSampler?.sample()
            val srv = serverSampler?.sample()
            if (localDirect) {
                // llama-server itself is this phone's worker: show its memory and CPU as the local share.
                val ready = _serverState.value is ServerState.Ready
                _localUsage.update { prev ->
                    LocalUsage(
                        WorkerActivity.next(
                            prev.activity, alive = server.isAlive, exitedWithError = false,
                            clients = 1, weightsMb = share?.loadMb ?: 0, allocatedMb = share?.loadMb ?: 0,
                            computedOnce = ready, heldMb = srv?.rssMb ?: prev.activity.heldMb,
                            rateMbps = srv?.rateMbps ?: 0.0, cores = srv?.cores ?: 0.0, cached = 0, coordinator = null,
                        ),
                    )
                }
                delay(1000)
                continue
            }
            _localUsage.update { prev ->
                LocalUsage(
                    WorkerActivity.next(
                        prev.activity, alive = localRpc.isAlive, exitedWithError = false,
                        clients = localClients.value, weightsMb = localRpcLog.weightsMb, allocatedMb = localRpcLog.allocatedMb,
                        computedOnce = localRpcLog.computed, heldMb = rpc?.rssMb ?: prev.activity.heldMb,
                        rateMbps = rpc?.rateMbps ?: 0.0, cores = rpc?.cores ?: 0.0, cached = 0, coordinator = null,
                        lastStepAt = localRpcLog.lastStepAt, stepsPerSec = localRpcLog.stepsPerSec(System.currentTimeMillis()),
                    ),
                    serverMb = srv?.rssMb ?: prev.serverMb,
                    serverCores = srv?.cores ?: 0.0,
                )
            }
            delay(1000)
        }
        _localUsage.value = LocalUsage()
    }

    /** The coordinator currently using this worker, if one said so recently. */
    fun coordinatorName(): String? = coordinatorSeen?.takeIf { System.currentTimeMillis() - it.second < COORDINATOR_SEEN_MS }?.first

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

    /** GGUF layouts by "path:size:mtime"; null when the header could not be read. */
    private val layouts = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<ModelLayout>>()

    /** The model's tensor layout from its GGUF header (cached; a header read takes ~10–100 ms). */
    fun layoutOf(model: LocalModel): ModelLayout? {
        if (!model.complete) return null
        val key = model.parts.joinToString("|") { "${it.path}:${it.length()}:${it.lastModified()}" }
        return layouts.getOrPut(key) {
            java.util.Optional.ofNullable(runCatching { ModelLayout.from(Gguf.read(model.parts)) }
                .onFailure { android.util.Log.w("PocketCluster", "GGUF header of ${model.name}", it) }
                .getOrNull()?.takeIf { it.nLayers > 0 })
        }.orElse(null)
    }

    fun draftLocalModel(): LocalModel? = draftModel?.let { n -> models.local.value.firstOrNull { it.name == n } }

    /** Why [draft] can't speed up [model] (different tokenizer), or null when it can. */
    fun draftProblem(model: LocalModel, draft: LocalModel): String? {
        if (draft.name == model.name) return "the draft is the model itself"
        val a = layoutOf(model) ?: return null
        val b = layoutOf(draft) ?: return "can't read the draft's GGUF header"
        if (a.vocabSize > 0 && b.vocabSize > 0 && a.vocabSize != b.vocabSize)
            return "different vocabulary (${b.vocabSize} vs ${a.vocabSize} tokens): pick a smaller model of the same family"
        if (b.totalBytes * 4 > a.totalBytes) return "the draft should be at most a quarter of the model's size, or checking its guesses costs more than it saves"
        return null
    }

    private fun planDevices(): List<Planner.Device> {
        val mem = DeviceInfo.memory(ctx)
        return listOf(
            Planner.Device("$deviceName (this phone)", "127.0.0.1:$LOCAL_RPC_PORT", mem.availMb, true, ownLimitMb)
        ) + selectedPeers().filter { it.online && it.isWorker }.map {
            Planner.Device(it.name, it.rpcEndpoint, it.availMb ?: 0, false,
                Planner.combineLimits(it.limitMb, _caps.value[it.id] ?: 0))
        }
    }

    /** Exact plan from the GGUF layout when the header is readable, else the size-based estimate. */
    fun currentPlan(model: LocalModel?): Planner.Plan? {
        model ?: return null
        val layout = layoutOf(model) ?: return planFor(model.sizeBytes)
        val draft = draftLocalModel()?.takeIf { draftProblem(model, it) == null }?.let { layoutOf(it) }
        return Planner.plan(planDevices(), layout, Planner.Options(contextSize, kvType, draft))
    }

    /** Size-only estimate (used for capacity and for models whose header can't be read). */
    fun planFor(modelBytes: Long): Planner.Plan = Planner.plan(planDevices(), modelBytes, contextSize)

    // ---------------- coordinator ----------------

    /** The plan and context the running (or loading) server was started with. */
    @Volatile var activePlan: Planner.Plan? = null
        private set
    @Volatile private var activeCtx = 0
    @Volatile private var activeModel: LocalModel? = null
    @Volatile private var activeKv = KvType.F16
    @Volatile private var activeFlash = FlashAttn.Auto
    @Volatile private var activeDraft: String? = null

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
        if (activeKv != kvType) out += "KV cache: ${activeKv.flag} → ${kvType.flag}"
        if (activeFlash != effectiveFlashAttn) out += "Flash attention: ${activeFlash.flag} → ${effectiveFlashAttn.flag}"
        if (activeDraft != draftModel) out += "Draft model: ${activeDraft ?: "off"} → ${draftModel ?: "off"}"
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
        recoveries.clear()
        launchServer(model, recovering = null)
    }

    /** [recovering] = why auto-recovery restarts the server; unreachable workers are then skipped instead of fatal. */
    private fun launchServer(model: LocalModel, recovering: String?) {
        if (_role.value != Role.Idle) return
        _role.value = Role.Coordinator
        lastModel = model.name
        activeModel = model
        ClusterService.sync(ctx)
        scope.launch(Dispatchers.IO) {
            try {
                runCoordinator(model, recovering)
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun runCoordinator(model: LocalModel, recovering: String?) {
        _serverState.value = ServerState.Loading(if (recovering != null) "Recovering: $recovering" else "Checking workers")
        discovery.refreshAll()
        val peers = selectedPeers()
        val unreachable = peers.filter { !it.online || !it.isWorker || !tcpReachable(it.host, it.rpcPort) }
        if (unreachable.isNotEmpty() && recovering == null) {
            return fail("Not reachable as workers: ${unreachable.joinToString { it.name }}. Start them as workers or deselect them.")
        }
        val skipped = unreachable.map { it.rpcEndpoint }.toSet()
        val plan = currentPlan(model)!!.let { p ->
            if (skipped.isEmpty()) p
            // Recovery: plan again without the phones that are gone (currentPlan only drops offline ones).
            else layoutOf(model)?.let { l ->
                val draft = draftLocalModel()?.takeIf { draftProblem(model, it) == null }?.let { layoutOf(it) }
                Planner.plan(planDevices().filter { it.endpoint !in skipped }, l, Planner.Options(contextSize, kvType, draft))
            } ?: Planner.plan(planDevices().filter { it.endpoint !in skipped }, model.sizeBytes, contextSize)
        }
        activePlan = plan
        activeCtx = contextSize
        activeKv = kvType
        activeFlash = effectiveFlashAttn
        val draft = draftLocalModel()?.takeIf { draftProblem(model, it) == null }
        activeDraft = draftModel
        if (!plan.fits) {
            val why = if (plan.exact && plan.overloaded.isNotEmpty())
                plan.overloaded.joinToString("; ") { "${it.device.label} would hold ${it.loadMb} MB of ${it.usableMb} MB" }
            else "model needs ~${plan.neededMb} MB but the selected phones can lend ${plan.usableMb} MB"
            val lead = if (recovering != null) "Could not recover ($recovering): " else ""
            return fail("$lead${why.replaceFirstChar { it.uppercase() }}. Add workers, lower the context, quantize the KV cache or pick a smaller model.")
        }

        localRpcLog.reset()
        localClients.value = 0
        localDirect = plan.directLocal
        if (!plan.directLocal) {
            // Non-exact plans can't say which layers are ours, so this phone lends through its own rpc-server.
            _serverState.value = ServerState.Loading("Starting local worker")
            localRpc.start(
                ctx, listOf(NativeBinaries.rpcServer(ctx).path, "-H", "127.0.0.1", "-p", LOCAL_RPC_PORT.toString()),
                extraEnv = mapOf("GGML_RPC_DEBUG" to "1"),
                keepInLog = { line -> RPC_CHATTER.none { line.startsWith(it) } },
                onLine = rpcLineHandler(localRpcLog, localClients),
            )
        }
        localMonitor?.cancel()
        localMonitor = scope.launch { monitorLocal(plan) }
        if (!plan.directLocal && !waitForPort("127.0.0.1", LOCAL_RPC_PORT, 10_000)) return fail("Local rpc-server did not start")

        _serverState.value = ServerState.Loading("Loading model across ${plan.shares.size} device(s)")
        var rpcError: String? = null
        val extra = buildList {
            add("-fa"); add(effectiveFlashAttn.flag)
            if (kvType != KvType.F16) { add("-ctk"); add(kvType.flag); add("-ctv"); add(kvType.flag) }
            if (draft != null) {
                // The draft runs on this phone's CPU inside llama-server: over RPC every drafted token
                // would cost a network round trip, which is exactly what drafting is meant to save.
                addAll(listOf("-md", draft.file.path, "-devd", "none", "--spec-type", "draft-simple"))
                if (kvType != KvType.F16) addAll(listOf("-ctkd", kvType.flag, "-ctvd", kvType.flag))
            }
        }
        server.start(ctx, listOf(
            NativeBinaries.server(ctx).path,
            "-m", model.file.path,
            "--host", "0.0.0.0", "--port", serverPort.toString(),
            "--api-key", apiKey,
            "-c", contextSize.toString(),
            "-np", "1",
            "-ngl", plan.gpuLayers.toString(),
            "--fit", "off",
        ) + (if (plan.remoteShares.isEmpty()) emptyList() else listOf(
            "--rpc", plan.serverRpcList,
            "--tensor-split", plan.serverTensorSplit,
        )) + listOf(
            "--alias", model.name.removeSuffix(".gguf"),
        ) + CpuTopology.serverArgs() + extra) { line ->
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
                val note = recovering?.let { r ->
                    "Recovered after: $r" + if (skipped.isNotEmpty()) " · running without " +
                        peers.filter { it.rpcEndpoint in skipped }.joinToString { it.name } else ""
                }
                _serverState.value = ServerState.Ready(model.name, plan, note)
                startWatchdog(model, plan)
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

    /** Benchmarks the running server and records the result with the configuration it ran on. */
    fun runSpeedTest() = scope.launch {
        val ready = _serverState.value as? ServerState.Ready ?: return@launch
        speedTest.run(serverPort, apiKey) { pp, tg, pn, gn, acc, dr ->
            SpeedTest.Result(
                System.currentTimeMillis(), ready.model, ready.plan.shares.map { it.device.label.removeSuffix(" (this phone)") },
                activeCtx, activeKv.flag, activeFlash.flag, activeDraft, pp, tg, pn, gn, acc, dr,
            )
        }
    }

    private var watchdog: kotlinx.coroutines.Job? = null
    /** When auto-recovery restarted the server, to stop a crash loop. */
    private val recoveries = java.util.concurrent.ConcurrentLinkedDeque<Long>()

    /**
     * While serving: a worker in the plan that goes offline or reports "Waiting" (its app restarted
     * and dropped its part) for [RECOVER_AFTER_MS], or llama-server exiting on its own, triggers a
     * reload with whatever phones are left. At most [MAX_RECOVERIES] per 10 minutes.
     */
    private fun startWatchdog(model: LocalModel, plan: Planner.Plan) {
        watchdog?.cancel()
        watchdog = scope.launch {
            val badSince = HashMap<String, Long>()
            while (true) {
                delay(2000)
                val st = _serverState.value
                if (st !is ServerState.Ready || activePlan !== plan) return@launch
                var reason: String? = null
                if (!server.isAlive) reason = "llama-server stopped unexpectedly"
                else {
                    val now = System.currentTimeMillis()
                    val peers = discovery.peers.value.values.associateBy { it.rpcEndpoint }
                    for (s in plan.shares.filter { !it.device.isLocal }) {
                        val p = peers[s.device.endpoint]
                        val bad = when {
                            p == null || !p.online -> "went offline"
                            !p.isWorker -> "stopped being a worker"
                            p.activityPhase == WorkerActivity.Phase.Waiting.name -> "restarted and lost its part"
                            else -> null
                        }
                        if (bad == null) { badSince.remove(s.device.endpoint); continue }
                        val since = badSince.getOrPut(s.device.endpoint) { now }
                        if (now - since >= RECOVER_AFTER_MS) { reason = "${s.device.label} $bad"; break }
                    }
                }
                if (reason == null) continue
                if (!autoRecover) {
                    if (!server.isAlive) fail("$reason — see log (auto-recover is off)")
                    return@launch
                }
                val now = System.currentTimeMillis()
                while (recoveries.peekFirst()?.let { now - it > 10 * 60_000 } == true) recoveries.pollFirst()
                if (recoveries.size >= MAX_RECOVERIES) {
                    fail("$reason. Gave up after $MAX_RECOVERIES automatic restarts in 10 minutes.")
                    return@launch
                }
                recoveries.addLast(now)
                server.append("[auto-recover: $reason]")
                stopProcesses()
                _serverState.value = ServerState.Loading("Recovering: $reason")
                launchServer(model, reason)
                return@launch
            }
        }
    }

    private suspend fun stopProcesses() {
        // The watchdog itself stops the server when it recovers or gives up: don't cancel it mid-stop.
        watchdog?.takeIf { it !== kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job] }?.cancel()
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
        put("version", DeviceInfo.appVersion(ctx))
        put("role", _role.value.name.lowercase())
        put("rpcPort", Discovery.RPC_PORT)
        put("availMb", mem.availMb)
        put("totalMb", mem.totalMb)
        put("abi", DeviceInfo.abi())
        put("soc", DeviceInfo.soc())
        put("clients", _workerClients.value)
        put("limitMb", ownLimitMb)
        DeviceInfo.health(ctx).let { h ->
            put("batteryPct", h.batteryPct)
            put("charging", h.charging)
            h.tempC?.let { put("tempC", it) }
            put("thermal", h.thermal)
        }
        put("cpuCores", Runtime.getRuntime().availableProcessors())
        if (_role.value == Role.Worker) _workerActivity.value.let {
            put("activity", it.summary)
            put("activityPhase", it.phase.name)
            put("heldMb", it.heldMb)
            // v0.11: the coordinator's Server tab shows these per device.
            put("activityDetail", it.detail)
            put("cores", it.cores)
            put("stepsPerSec", it.stepsPerSec)
            put("weightsMb", it.weightsMb)
            put("allocatedMb", it.allocatedMb)
            put("connections", it.clients)
            it.progress?.let { p -> put("progress", p.toDouble()) }
            put("phaseForMs", System.currentTimeMillis() - it.since)
        }
    }

    val needsForeground get() = _role.value != Role.Idle || models.busy

    private fun newKey(): String {
        val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
        return "pc-" + bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val LOCAL_RPC_PORT = 28053
        private const val RECOVER_AFTER_MS = 15_000L
        private const val MAX_RECOVERIES = 3

        private const val COORDINATOR_SEEN_MS = 20_000L
        /** rpc-server debug lines that are parsed but not worth showing in the worker log. */
        private val RPC_CHATTER = listOf("[accept]", "[hello]", "[rpc_serve_client]", "recv returned", "[~impl]", "[set_tensor]",
            "[graph_compute]", "[graph_recompute]", "[alloc_buffer]")
        private fun mbLabel(v: Long) = if (v >= 1024) "%.1f GB".format(java.util.Locale.US, v / 1024.0) else "$v MB"
    }
}

fun Context.startForegroundServiceCompat(intent: Intent) = ContextCompat.startForegroundService(this, intent)
