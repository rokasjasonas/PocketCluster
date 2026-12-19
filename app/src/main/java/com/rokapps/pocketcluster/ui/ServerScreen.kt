package com.rokapps.pocketcluster.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.DeviceInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.delay

@Composable
fun ServerScreen(cluster: Cluster) {
    val ctx = LocalContext.current
    val myVersion = remember { DeviceInfo.appVersion(ctx) }
    val role by cluster.role.collectAsStateWithLifecycle()
    val state by cluster.serverState.collectAsStateWithLifecycle()
    val local by cluster.models.local.collectAsStateWithLifecycle()
    val peers by cluster.discovery.peers.collectAsStateWithLifecycle()
    val selected by cluster.selected.collectAsStateWithLifecycle()
    var modelName by remember { mutableStateOf(cluster.lastModel) }
    val model = local.firstOrNull { it.name == modelName } ?: local.firstOrNull()
    var ctxSize by remember { mutableIntStateOf(cluster.contextSize) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(3000); tick++ } }
    // While serving, show the plan the model was loaded with: live free RAM drops once it is loaded.
    var tuning by remember { mutableIntStateOf(0) }
    val livePlan = remember(model, peers, selected, ctxSize, tick, tuning, local) { cluster.currentPlan(model) }
    val plan = (state as? Cluster.ServerState.Ready)?.plan ?: livePlan
    val idle = role == Cluster.Role.Idle
    val caps by cluster.caps.collectAsStateWithLifecycle()
    // Limits, ticks and context changed while the model is loaded: they need a restart.
    val pending = remember(state, peers, selected, caps, ctxSize, tick, tuning) { cluster.pendingChanges() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("Model") {
            if (local.isEmpty()) Muted("Download a model on the Models tab first.")
            local.forEach { m ->
                Row(
                    Modifier.fillMaxWidth().selectable(selected = m == model, enabled = idle) { modelName = m.name },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = m == model, onClick = null, enabled = idle)
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(m.name)
                        lowBitWarning(m.name)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                    Muted(bytes(m.sizeBytes))
                }
            }
            // Keep the raw text: clamping on every keystroke made the field impossible to clear
            // and retype (deleting to "" was ignored, "8" jumped to 512).
            var ctxText by remember { mutableStateOf(ctxSize.toString()) }
            val ctxValid = ctxText.toIntOrNull()?.let { it in 512..131072 } == true
            OutlinedTextField(
                value = ctxText,
                onValueChange = { v ->
                    ctxText = v.filter(Char::isDigit).take(6)
                    ctxText.toIntOrNull()?.takeIf { it in 512..131072 }?.let { ctxSize = it; cluster.contextSize = it }
                },
                label = { Text("Context size (tokens)") }, singleLine = true, enabled = idle,
                isError = !ctxValid,
                supportingText = { Text(if (ctxValid) "Agent work: 8192–16384 recommended" else "512 – 131072") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(4096, 8192, 16384, 32768).forEach { n ->
                    OutlinedButton(onClick = { ctxText = n.toString(); ctxSize = n; cluster.contextSize = n }, enabled = idle,
                        contentPadding = PaddingValues(horizontal = 10.dp)) { Text("${n / 1024}K") }
                }
            }
            model?.let { m -> cluster.layoutOf(m) }?.takeIf { it.maxContext in 1 until ctxSize }?.let {
                Text("This model was trained for ${it.maxContext} tokens; more may degrade answers.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
        }

        Section("Memory & speed") {
            ServerTuning(cluster, model, local, enabled = true) { tuning++ }
        }

        if (plan != null) Section(if (state is Cluster.ServerState.Ready) "Memory plan (as loaded)" else "Memory plan") {
            if (pending.isNotEmpty() && state is Cluster.ServerState.Ready) {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.15f), RoundedCornerShape(10.dp)).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Changed since the model was loaded", color = MaterialTheme.colorScheme.tertiary)
                    pending.forEach { Muted("• $it") }
                    Muted("llama.cpp fixes the split when it loads the model, so these apply after a restart.")
                    Button(onClick = { cluster.restartServer() }) { Text("Restart server to apply") }
                }
            }
            plan.shares.forEach { s ->
                val peer = peers.values.firstOrNull { !s.device.isLocal && it.rpcEndpoint == s.device.endpoint }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.device.label)
                        Muted("${s.device.endpoint} · lends ${mb(s.usableMb)}" + if (s.device.limited) " (RAM limit)" else "")
                        ShareDetail(plan, s)
                        if (peer != null && peer.online && peer.versionDiffers(myVersion)) VersionLine(peer, myVersion)
                        peer?.health?.takeIf { peer.online && it.hot }?.let {
                            Text("Hot: ${it.label} — it will slow the whole pool", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        }
                        peer?.activity?.takeIf { peer.online }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Text("${(s.fraction * 100).toInt()}% · ${mb(plan.loadMb(s))}")
                }
                LinearProgressIndicator(
                    progress = { (plan.loadMb(s).toFloat() / s.usableMb.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = if (s.overloaded) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            val missing = selected.size - (plan.shares.size - 1)
            if (state !is Cluster.ServerState.Ready && missing > 0) {
                Muted("$missing ticked phone(s) are offline or not running as workers and are left out.")
            }
            Text(
                (if (plan.exact) "Needs ${mb(plan.neededMb)}" else "Needs ≈ ${mb(plan.neededMb)}") +
                    // Exact plans count a tied output layer's copy of the embedding too, so "weights", not the file size.
                    " (${if (plan.exact) "weights" else "model"} ${mb(plan.modelMb)} + context ${mb(plan.kvMb)}" +
                    (if (plan.draftMb > 0) " + draft ${mb(plan.draftMb)}" else "") +
                    (if (plan.exact) " + buffers" else "") + ") · pool lends ${mb(plan.usableMb)}",
                color = if (plan.fits) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
            Muted(if (plan.exact) "Per-layer plan from the model file — the same split llama.cpp will use."
                else "Estimated from the file size (the model's header could not be read).")
            if (!plan.fits) Muted("Add workers on the Cluster tab, lower the context, quantize the KV cache, or pick a smaller model.")
        }

        Section("AI server") {
            when (val s = state) {
                is Cluster.ServerState.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp))
                    Text(s.step)
                }
                is Cluster.ServerState.Ready -> {
                    Text("Serving ${s.model}", color = MaterialTheme.colorScheme.primary)
                    s.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                    Muted("OpenAI-compatible endpoint, reachable by any device on the network:")
                    DeviceInfo.addresses().forEach { a ->
                        val url = "http://${a.ip}:${cluster.serverPort}/v1"
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(url, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                            TextButton(onClick = { copy(ctx, url) }) { Text("Copy") }
                        }
                        Muted(a.label)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("API key: ${cluster.apiKey}", fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                        TextButton(onClick = { copy(ctx, cluster.apiKey) }) { Text("Copy") }
                    }
                }
                is Cluster.ServerState.Failed -> Text(s.reason, color = MaterialTheme.colorScheme.error)
                Cluster.ServerState.Off -> Muted(
                    if (role == Cluster.Role.Worker) "This phone is running as a worker. Stop it on the Cluster tab to coordinate."
                    else "Starting loads the model across this phone and the ticked workers, then serves it on port ${cluster.serverPort}."
                )
            }
            if (role == Cluster.Role.Coordinator) {
                OutlinedButton(onClick = { cluster.stopServer() }) { Text("Stop server") }
            } else {
                Button(onClick = { model?.let(cluster::startServer) }, enabled = idle && model != null && plan?.fits == true) {
                    Text("Start server")
                }
            }
            LogView(cluster.server.log, "llama-server log")
            LogView(cluster.localRpc.log, "Local worker log")
        }

        SpeedTestSection(cluster, ready = state is Cluster.ServerState.Ready)
    }
}

internal fun copy(ctx: Context, text: String, toast: String = "Copied") {
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("PocketCluster", text))
    Toast.makeText(ctx, toast, Toast.LENGTH_SHORT).show()
}


/**
 * 1–2-bit quants of small models produce gibberish (seen: Qwen3-0.6B UD-IQ1_S answering a task
 * with "(4, power and is Presentation- 4,4"12…"). Big MoE models survive them better.
 */
fun lowBitWarning(fileName: String): String? {
    val q = Regex("""(?i)(?:^|[-_.])(UD-)?(IQ1_[A-Z]+|IQ2_[A-Z]+|Q2_K(?:_[A-Z]+)?)(?:[-_.]|$)""").find(fileName)?.groupValues?.get(2)
        ?: return null
    return "${q.uppercase()}: very low-bit — small models produce gibberish at this size"
}
