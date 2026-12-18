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
import com.rokapps.pocketcluster.core.Planner
import kotlinx.coroutines.delay

@SuppressLint("BatteryLife")
@Composable
fun ClusterScreen(cluster: Cluster) {
    val ctx = LocalContext.current
    val role by cluster.role.collectAsStateWithLifecycle()
    val peers by cluster.discovery.peers.collectAsStateWithLifecycle()
    val selected by cluster.selected.collectAsStateWithLifecycle()
    val clients by cluster.workerClients.collectAsStateWithLifecycle()
    val caps by cluster.caps.collectAsStateWithLifecycle()
    var mem by remember { mutableStateOf(DeviceInfo.memory(ctx)) }
    var cacheBytes by remember { mutableLongStateOf(cluster.workerCacheBytes()) }
    LaunchedEffect(Unit) {
        while (true) { mem = DeviceInfo.memory(ctx); cacheBytes = cluster.workerCacheBytes(); delay(3000) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("This phone") {
            var name by remember { mutableStateOf(cluster.deviceName) }
            OutlinedTextField(
                value = name, onValueChange = { name = it; cluster.deviceName = it },
                label = { Text("Name in the cluster") }, singleLine = true,
                enabled = role == Cluster.Role.Idle, modifier = Modifier.fillMaxWidth(),
            )
            Muted("${DeviceInfo.soc()} · ${DeviceInfo.abi()} · RAM ${mb(mem.availMb)} free of ${mb(mem.totalMb)}")
            var limit by remember { mutableLongStateOf(cluster.ownLimitMb) }
            RamLimitSlider(
                label = "Max RAM this phone lends",
                limitMb = limit,
                maxMb = Planner.usableMb(mem.availMb, false), // slider spans what is actually available
                autoMb = Planner.usableMb(mem.availMb, false),
            ) { limit = it; cluster.ownLimitMb = it }
            Muted("Applies as a worker and as the coordinator. Coordinators never place more than this here.")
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
                    Text(if (clients > 0) "Lending to a coordinator" else "Waiting for a coordinator…", color = MaterialTheme.colorScheme.primary)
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
                        maxMb = Planner.usableMb(p.availMb ?: 0, false),
                        autoMb = Planner.usableMb(p.availMb ?: 0, false),
                    ) { cluster.setPeerCap(p.id, it) }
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
