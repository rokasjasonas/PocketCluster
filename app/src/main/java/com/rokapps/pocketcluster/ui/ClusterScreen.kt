package com.rokapps.pocketcluster.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.DeviceInfo
import com.rokapps.pocketcluster.core.Peer
import com.rokapps.pocketcluster.core.Planner
import com.rokapps.pocketcluster.core.WorkerActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.produceState
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay

@SuppressLint("BatteryLife")
@Composable
fun ClusterScreen(cluster: Cluster) {
    val ctx = LocalContext.current
    val myVersion = remember { DeviceInfo.appVersion(ctx) }
    val role by cluster.role.collectAsStateWithLifecycle()
    val peers by cluster.discovery.peers.collectAsStateWithLifecycle()
    val selected by cluster.selected.collectAsStateWithLifecycle()
    val caps by cluster.caps.collectAsStateWithLifecycle()
    val activity by cluster.workerActivity.collectAsStateWithLifecycle()
    val serverState by cluster.serverState.collectAsStateWithLifecycle()
    // Limits only take effect when a model is loaded; say so where they are changed.
    val applyLater = when {
        role == Cluster.Role.Coordinator && serverState !is Cluster.ServerState.Off && serverState !is Cluster.ServerState.Failed ->
            "The server is running: limit changes apply after \"Restart server\" on the Server tab."
        role == Cluster.Role.Worker && activity.weightsMb > 0 ->
            "A model is loaded here: a new limit applies the next time the coordinator loads it."
        else -> null
    }
    var mem by remember { mutableStateOf(DeviceInfo.memory(ctx)) }
    var health by remember { mutableStateOf(DeviceInfo.health(ctx)) }
    var cacheBytes by remember { mutableLongStateOf(cluster.workerCacheBytes()) }
    LaunchedEffect(Unit) {
        while (true) { mem = DeviceInfo.memory(ctx); health = DeviceInfo.health(ctx); cacheBytes = cluster.workerCacheBytes(); delay(3000) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // A worker's owner opens the app to see what the phone is doing: put that first.
        if (role == Cluster.Role.Worker) WorkerStatusCard(activity)

        Section("This phone") {
            var name by remember { mutableStateOf(cluster.deviceName) }
            OutlinedTextField(
                value = name, onValueChange = { name = it; cluster.deviceName = it },
                label = { Text("Name in the cluster") }, singleLine = true,
                enabled = role == Cluster.Role.Idle, modifier = Modifier.fillMaxWidth(),
            )
            Muted("PocketCluster v$myVersion · ${DeviceInfo.soc()} · ${DeviceInfo.abi()} · RAM ${mb(mem.availMb)} free of ${mb(mem.totalMb)}")
            HealthLine(health, role != Cluster.Role.Idle)
            var limit by remember { mutableLongStateOf(cluster.ownLimitMb) }
            RamLimitSlider(
                label = "Max RAM this phone lends",
                limitMb = limit,
                // Span TOTAL RAM, not free RAM: free RAM drops once a model is loaded, which used to
                // shrink the slider under a saved limit (it then showed less than was stored) and
                // reset it mid-drag every few seconds.
                maxMb = Planner.usableMb(mem.totalMb, false),
                autoMb = Planner.usableMb(mem.availMb, false),
            ) { limit = it; cluster.ownLimitMb = it }
            Muted("Applies as a worker and as the coordinator. Coordinators never place more than this here.")
            applyLater?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            FreeRamControl(onFreed = { mem = DeviceInfo.memory(ctx) })
            DeviceInfo.addresses().forEach { Muted("${it.label}: ${it.ip}") }
            val pm = ctx.getSystemService(PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
                TextButton(onClick = {
                    ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                }) { Text("Allow running in background (battery)") }
            }
        }

        Section("Worker") {
            Muted("A worker lends this phone's RAM and CPU to a coordinator on the same network. Keep it plugged in.")
            when (role) {
                Cluster.Role.Worker -> {
                    Text("Running as a worker · status at the top of this tab", color = MaterialTheme.colorScheme.primary)
                    OutlinedButton(onClick = { cluster.stopWorker() }) { Text("Stop worker") }
                }
                Cluster.Role.Coordinator -> Muted("This phone is the coordinator. Stop the server to use it as a worker.")
                Cluster.Role.Idle -> Button(onClick = { cluster.startWorker() }) { Text("Start as worker") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Muted("Tensor cache: ${bytes(cacheBytes)}")
                Spacer(Modifier.width(8.dp))
                if (cacheBytes > 0 && role != Cluster.Role.Worker) TextButton(onClick = { cluster.clearWorkerCache(); cacheBytes = 0 }) { Text("Clear") }
            }
            Muted("⚠ The RPC protocol has no authentication. Only run workers on a network you trust.")
            LogView(cluster.worker.log, "Worker log")
        }

        Section("Other phones") {
            Muted("Tick the workers the coordinator should use. Phones on the same Wi-Fi appear automatically.")
            val scan by cluster.scan.collectAsStateWithLifecycle()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { cluster.scanNetwork() }, enabled = scan !is Cluster.Scan.Running) { Text("Search network") }
                Muted(
                    when (val sc = scan) {
                        is Cluster.Scan.Running -> if (sc.total == 0) "Scanning…" else "Scanning ${sc.done}/${sc.total} addresses…"
                        is Cluster.Scan.Finished -> if (sc.error != null) "Scan failed: ${sc.error}" else if (sc.found == 0) "No new workers found on this network." else "Found ${sc.found} new worker(s)."
                        Cluster.Scan.Idle -> "Checks every address on this Wi-Fi for running workers."
                    },
                    Modifier.weight(1f),
                )
            }
            if (scan is Cluster.Scan.Running) {
                val sc = scan as Cluster.Scan.Running
                LinearProgressIndicator(progress = { if (sc.total == 0) 0f else sc.done / sc.total.toFloat() }, modifier = Modifier.fillMaxWidth())
            }
            if (peers.isEmpty()) Muted("None found yet. Start PocketCluster as a worker on another phone.")
            peers.values.sortedBy { it.name }.forEach { p ->
                var editing by remember(p.id) { mutableStateOf(false) }
                val cap = caps[p.id] ?: 0L
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = p.id in selected, onCheckedChange = { cluster.toggleSelected(p.id) })
                    Column(Modifier.weight(1f)) {
                        Text(p.name)
                        val device = Planner.Device(p.name, p.rpcEndpoint, p.availMb ?: 0, false, Planner.combineLimits(p.limitMb, cap))
                        val state = when {
                            !p.online -> "offline"
                            p.isWorker -> "worker · ${mb(p.availMb ?: 0)} free · lends ≈ ${mb(device.usableMb)}"
                            else -> p.role ?: "?"
                        }
                        Muted("${p.host} · $state" + (p.soc?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""))
                        if (p.online) VersionLine(p, myVersion)
                        if (p.online && p.activity != null) Text(p.activity, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        if (p.online) p.health?.let { HealthLine(it, p.isWorker) }
                        val limits = listOfNotNull(
                            p.limitMb.takeIf { it > 0 }?.let { "owner limit ${mb(it)}" },
                            cap.takeIf { it > 0 }?.let { "your cap ${mb(it)}" },
                        )
                        if (limits.isNotEmpty()) Muted(limits.joinToString(" · "))
                    }
                    TextButton(onClick = { editing = !editing }) { Text(if (editing) "Done" else "Limit") }
                    if (p.manual) TextButton(onClick = { cluster.removeManualPeer(p) }) { Text("✕") }
                }
                if (editing) {
                    RamLimitSlider(
                        label = "Use at most",
                        limitMb = cap,
                        maxMb = Planner.usableMb(p.totalMb ?: p.availMb ?: 0, false),
                        autoMb = Planner.usableMb(p.availMb ?: 0, false),
                    ) { cluster.setPeerCap(p.id, it) }
                    applyLater?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                }
            }
            var addr by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = addr, onValueChange = { addr = it }, singleLine = true,
                    label = { Text("Add by IP (e.g. Tailscale)") }, modifier = Modifier.weight(1f),
                )
                Button(onClick = { cluster.addManualPeer(addr); addr = "" }, enabled = addr.isNotBlank()) { Text("Add") }
            }
        }
    }
}

/** The worker's live state: phase, receive progress, memory/CPU, and who it is lending to. */
@Composable
private fun WorkerStatusCard(a: WorkerActivity) {
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }
    val busy = a.phase in setOf(WorkerActivity.Phase.Starting, WorkerActivity.Phase.Connected, WorkerActivity.Phase.Receiving, WorkerActivity.Phase.Computing)
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f), RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            if (busy) Spacer(Modifier.width(8.dp))
            Text(
                a.headline, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                color = if (a.phase == WorkerActivity.Phase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Muted(elapsed(now - a.since))
        }
        a.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        if (a.detail.isNotEmpty()) Muted(a.detail)
        val coordinator = a.coordinator
        if (coordinator != null) Muted("Lending to $coordinator")
        else if (a.clients > 0) Muted("${a.clients} coordinator connection(s)")
    }
}

private fun elapsed(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60} min"
        else -> "${s / 3600} h ${s % 3600 / 60} min"
    }
}


/** Battery, temperature and throttling; red with advice when the phone is hot. */
/** The peer's app version; red with a hint when it differs from this phone's. */
@Composable
fun VersionLine(p: Peer, myVersion: String) {
    if (p.versionDiffers(myVersion)) Text(
        "${p.versionLabel} — this phone has v$myVersion. Update both to the same version, or the model may fail to load.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
    ) else Muted(p.versionLabel)
}

@Composable
fun HealthLine(h: DeviceInfo.Health, working: Boolean) {
    if (h.label.isEmpty()) return
    if (h.hot) Text(
        "${h.label} — hot phones cut their CPU clocks" + if (working) " and slow the whole pool. Take the case off, keep it out of the sun or lower its share." else ".",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
    )
    else Muted(h.label + if (working && !h.charging && h.batteryPct in 0..30) " — plug it in" else "")
}
