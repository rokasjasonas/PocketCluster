package com.rokapps.pocketcluster.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

data class Peer(
    val id: String,
    val name: String,
    val host: String,
    val statusPort: Int,
    val rpcPort: Int,
    val availMb: Long? = null,
    val totalMb: Long? = null,
    val role: String? = null,
    val soc: String? = null,
    /** App versionName the peer reports; null on versions before v0.10.0, which did not send it. */
    val version: String? = null,
    /** RAM limit the phone's owner set on that phone (0 = none). */
    val limitMb: Long = 0,
    /** What the worker says it is doing ("Receiving model weights 40%"), null on older versions. */
    val activity: String? = null,
    /** [WorkerActivity.Phase] name, null on older versions. */
    val activityPhase: String? = null,
    /** Battery / temperature / throttling, null on older versions. */
    val health: DeviceInfo.Health? = null,
    /** Live worker numbers for the Server tab; null on versions before v0.11.0. */
    val work: PeerWork? = null,
    /** Resident memory of the peer's rpc-server, MB (0 when unknown). */
    val heldMb: Long = 0,
    val cpuCores: Int = 0,
    /** When the last /status answer arrived (0 = never). */
    val seenAt: Long = 0,
    val online: Boolean = false,
    val manual: Boolean = false,
) {
    val rpcEndpoint get() = "$host:$rpcPort"
    val isWorker get() = role == "worker"

    /** Label for the UI: "v0.10.0", or "older than v0.10.0" for peers too old to report a version. */
    val versionLabel get() = version?.let { "v$it" } ?: "older than v0.10.0"

    /** Different app version from [mine]: the llama.cpp RPC protocol may differ too. */
    fun versionDiffers(mine: String) = version?.removeSuffix("-dev") != mine.removeSuffix("-dev")
}

/** What a worker reports about its rpc-server beyond the one-line activity (v0.11.0+). */
data class PeerWork(
    val detail: String,
    /** CPU cores busy (1.0 = one core). */
    val cores: Double,
    val stepsPerSec: Double,
    val weightsMb: Long,
    val allocatedMb: Long,
    val connections: Int,
    /** Receive progress 0..1, null when not receiving. */
    val progress: Float?,
    /** How long the worker has been in its current phase. */
    val phaseForMs: Long,
)

/**
 * Finds other PocketCluster phones on the LAN with Android NSD (mDNS/DNS-SD), and keeps
 * manually added peers (e.g. over Tailscale, where multicast does not travel).
 * Each peer's live RAM is polled from its StatusServer.
 */
class Discovery(private val ctx: Context, private val scope: CoroutineScope) {
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val wifi = ctx.applicationContext.getSystemService(WifiManager::class.java)
    private var multicastLock: WifiManager.MulticastLock? = null

    private val _peers = MutableStateFlow<Map<String, Peer>>(emptyMap())
    val peers: StateFlow<Map<String, Peer>> = _peers.asStateFlow()

    @Volatile var ownServiceName: String? = null
        private set

    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var pollJob: Job? = null
    private val resolveQueue = Channel<NsdServiceInfo>(Channel.UNLIMITED)

    init {
        // Pre-34 NsdManager can resolve only one service at a time (FAILURE_ALREADY_ACTIVE).
        scope.launch(Dispatchers.IO) { for (info in resolveQueue) resolve(info)?.let(::onResolved) }
    }

    // ---- advertising (workers) ----

    fun register(name: String, statusPort: Int, rpcPort: Int) {
        if (registration != null) return
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE
            port = statusPort
            setAttribute("rpc", rpcPort.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { ownServiceName = i.serviceName }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "register failed $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        registration = listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun unregister() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        ownServiceName = null
    }

    // ---- browsing ----

    fun start(manual: Set<String>) {
        manual.forEach { addManual(it) }
        if (discovery == null) {
            multicastLock = wifi.createMulticastLock("pocketcluster-nsd").apply { setReferenceCounted(false); acquire() }
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onStartDiscoveryFailed(type: String, code: Int) { Log.w(TAG, "discovery failed $code") }
                override fun onStopDiscoveryFailed(type: String, code: Int) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    if (info.serviceName != ownServiceName) resolveQueue.trySend(info)
                }
                override fun onServiceLost(info: NsdServiceInfo) {
                    _peers.update { m -> m - nsdId(info.serviceName) }
                }
            }
            discovery = listener
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
        if (pollJob == null) pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) { refreshAll(); delay(if (fastPoll) 1000 else 5000) }
        }
    }

    fun stop() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        multicastLock?.release()
        multicastLock = null
        pollJob?.cancel()
        pollJob = null
    }

    /** "host" or "host:statusPort". */
    fun addManual(address: String) {
        val host = address.substringBefore(':').trim()
        if (host.isEmpty()) return
        val port = address.substringAfter(':', "").toIntOrNull() ?: STATUS_PORT
        val id = "manual:$host:$port"
        _peers.update { it + (id to (it[id] ?: Peer(id, host, host, port, RPC_PORT, manual = true))) }
        scope.launch(Dispatchers.IO) { refresh(id) }
    }

    fun removeManual(id: String) = _peers.update { it - id }

    /**
     * Sweeps every /24 this phone is on (Wi-Fi, USB tether, … — not Tailscale's /10) for a
     * PocketCluster status endpoint. Catches phones NSD misses: routers that drop multicast,
     * guest networks, client isolation off but mDNS filtered. Returns "host:port" of each hit.
     */
    suspend fun scanSubnets(onProgress: (done: Int, total: Int) -> Unit): List<String> = coroutineScope {
        val own = DeviceInfo.addresses().map { it.ip }.toSet()
        val known = _peers.value.values.map { it.host }.toSet()
        val targets = own.filterNot { it.startsWith("100.") } // Tailscale CGNAT range is far too big
            .map { it.substringBeforeLast('.') }.distinct()
            .flatMap { net -> (1..254).map { "$net.$it" } }
            .filter { it !in own && it !in known }
        val done = java.util.concurrent.atomic.AtomicInteger()
        val gate = Semaphore(64)
        targets.map { ip ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    // One HTTP request per address (no separate TCP probe: an empty connection can
                    // stall a single-threaded status server long enough to miss it).
                    val hit = StatusServer.fetch(ip, STATUS_PORT, connectTimeoutMs = 500)?.optString("app") == "PocketCluster"
                    onProgress(done.incrementAndGet(), targets.size)
                    if (hit) "$ip:$STATUS_PORT" else null
                }
            }
        }.awaitAll().filterNotNull()
    }

    /** Query sent with each /status poll: tells a worker who is asking and whether it is in use. */
    var statusQuery: (Peer) -> String = { "" }

    /** Poll every second instead of every 5 s (the Server tab is open and shows live numbers). */
    @Volatile var fastPoll = false

    /** Polls all peers in parallel, so one offline phone's timeout doesn't delay the others. */
    suspend fun refreshAll() = kotlinx.coroutines.coroutineScope {
        _peers.value.keys.forEach { id -> launch(Dispatchers.IO) { refresh(id) } }
    }

    private fun refresh(id: String) {
        val p = _peers.value[id] ?: return
        val s = StatusServer.fetch(p.host, p.statusPort, query = runCatching { statusQuery(p) }.getOrDefault(""))
        _peers.update { m ->
            val cur = m[id] ?: return@update m
            m + (id to if (s == null) cur.copy(online = false) else cur.copy(
                name = s.optString("name", cur.name),
                rpcPort = s.optInt("rpcPort", cur.rpcPort),
                availMb = s.optLong("availMb"),
                totalMb = s.optLong("totalMb"),
                role = s.optString("role"),
                soc = s.optString("soc"),
                version = s.optString("version").takeIf { it.isNotEmpty() },
                limitMb = s.optLong("limitMb", 0),
                activity = s.optString("activity").takeIf { it.isNotEmpty() },
                activityPhase = s.optString("activityPhase").takeIf { it.isNotEmpty() },
                health = if (s.has("thermal")) DeviceInfo.Health(
                    batteryPct = s.optInt("batteryPct", -1),
                    charging = s.optBoolean("charging"),
                    tempC = s.optDouble("tempC").takeIf { !it.isNaN() },
                    thermal = s.optInt("thermal", -1),
                ) else null,
                work = if (s.has("cores")) PeerWork(
                    detail = s.optString("activityDetail"),
                    cores = s.optDouble("cores", 0.0),
                    stepsPerSec = s.optDouble("stepsPerSec", 0.0),
                    weightsMb = s.optLong("weightsMb"),
                    allocatedMb = s.optLong("allocatedMb"),
                    connections = s.optInt("connections"),
                    progress = s.optDouble("progress").takeIf { !it.isNaN() }?.toFloat(),
                    phaseForMs = s.optLong("phaseForMs"),
                ) else null,
                heldMb = s.optLong("heldMb", 0),
                cpuCores = s.optInt("cpuCores", 0),
                seenAt = System.currentTimeMillis(),
                online = true,
            ))
        }
    }

    private fun onResolved(info: NsdServiceInfo) {
        val host = hostOf(info) ?: return
        if (host in DeviceInfo.addresses().map { it.ip }) return
        val id = nsdId(info.serviceName)
        val rpc = info.attributes["rpc"]?.let { String(it).toIntOrNull() } ?: RPC_PORT
        _peers.update { it + (id to (it[id]?.copy(host = host, statusPort = info.port, rpcPort = rpc)
            ?: Peer(id, info.serviceName, host, info.port, rpc))) }
        refresh(id)
    }

    @Suppress("DEPRECATION")
    private fun hostOf(info: NsdServiceInfo): String? =
        if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.firstOrNull { it is java.net.Inet4Address }?.hostAddress
            ?: info.hostAddresses.firstOrNull()?.hostAddress
        else info.host?.hostAddress

    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo): NsdServiceInfo? = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT >= 34) {
            val exec = Executors.newSingleThreadExecutor()
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(code: Int) { if (cont.isActive) cont.resume(null) }
                override fun onServiceUpdated(i: NsdServiceInfo) {
                    if (cont.isActive) cont.resume(i)
                    runCatching { nsd.unregisterServiceInfoCallback(this) }
                }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() { exec.shutdown() }
            }
            nsd.registerServiceInfoCallback(info, exec, cb)
        } else {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) { if (cont.isActive) cont.resume(null) }
                override fun onServiceResolved(i: NsdServiceInfo) { if (cont.isActive) cont.resume(i) }
            })
        }
    }

    private fun nsdId(serviceName: String) = "nsd:$serviceName"

    companion object {
        const val SERVICE_TYPE = "_pocketcluster._tcp."
        // Fixed ports sit below Linux's ephemeral range (32768–60999): on a real Pixel, 50012–50059
        // (incl. llama.cpp's default 50052 and gRPC's 50051) were already taken by other listeners.
        const val STATUS_PORT = 28051
        const val RPC_PORT = 28052
        private const val TAG = "Discovery"
    }
}
