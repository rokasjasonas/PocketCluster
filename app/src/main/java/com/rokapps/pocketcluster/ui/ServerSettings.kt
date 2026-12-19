package com.rokapps.pocketcluster.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.KvType
import com.rokapps.pocketcluster.core.LocalModel
import com.rokapps.pocketcluster.core.Planner
import com.rokapps.pocketcluster.core.SpeedTest
import java.text.DateFormat
import java.util.Date

/** Settings that change memory use and speed; [onChange] re-plans. */
@Composable
fun ServerTuning(cluster: Cluster, model: LocalModel?, local: List<LocalModel>, enabled: Boolean, onChange: () -> Unit) {
    var kv by remember { mutableStateOf(cluster.kvType) }
    var fa by remember { mutableStateOf(cluster.flashAttn) }
    var draft by remember { mutableStateOf(cluster.draftModel) }
    var recover by remember { mutableStateOf(cluster.autoRecover) }

    Text("KV cache", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        KvType.entries.forEach { t ->
            FilterChip(selected = kv == t, enabled = enabled, onClick = { kv = t; cluster.kvType = t; onChange() }, label = { Text(t.label) })
        }
    }
    Muted("The context's memory. q8_0 halves it with almost no quality loss — use it for long agent sessions.")

    Text("Flash attention", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Cluster.FlashAttn.entries.forEach { f ->
            val sel = cluster.effectiveFlashAttn == f && (kv != KvType.F16 || fa == f)
            FilterChip(selected = sel, enabled = enabled && kv == KvType.F16,
                onClick = { fa = f; cluster.flashAttn = f; onChange() }, label = { Text(f.name) })
        }
    }
    if (kv != KvType.F16) Muted("On: a quantized KV cache needs flash attention.")

    Text("Draft model (speculative decoding)", style = MaterialTheme.typography.titleSmall)
    // 1–2-bit drafts guess so badly that drafting only costs time (measured: 28 of 271 accepted, 9 → 1 tok/s).
    val candidates = local.filter { it != model && lowBitWarning(it.name) == null && (model == null || it.sizeBytes * 4 <= model.sizeBytes) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = draft == null, enabled = enabled, onClick = { draft = null; cluster.draftModel = null; onChange() }, label = { Text("Off") })
        candidates.forEach { m ->
            FilterChip(selected = draft == m.name, enabled = enabled,
                onClick = { draft = m.name; cluster.draftModel = m.name; onChange() },
                label = { Text("${m.name.removeSuffix(".gguf")} · ${bytes(m.sizeBytes)}") })
        }
    }
    val chosen = local.firstOrNull { it.name == draft }
    val problem = remember(model, chosen) { if (model != null && chosen != null) cluster.draftProblem(model, chosen) else null }
    when {
        draft != null && chosen == null -> Muted("$draft is no longer on this phone: no draft will be used.")
        problem != null -> Text("Not used: $problem", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        chosen != null -> Muted("Runs on this phone's CPU and guesses a few tokens ahead; the pool checks them in one pass. Only pays off when the main model is much bigger and the draft guesses well — check \"accepted\" in Speed test and turn it off if generation got slower.")
        else -> Muted(if (candidates.isEmpty()) "Needs a Q4+ model of the same family at most ¼ the size (e.g. Qwen3 0.6B Q8 for a Qwen3 30B)." else "A small model of the same family (e.g. Qwen3 0.6B for a Qwen3 30B) can speed up generation.")
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Auto-recover")
            Muted("Reload with the remaining phones when a worker drops out or the server crashes (max 3 times in 10 min).")
        }
        Switch(recover, { recover = it; cluster.autoRecover = it })
    }
}

/** One device row of an exact plan: which layers it holds and whether it fits. */
@Composable
fun ShareDetail(plan: Planner.Plan, s: Planner.Share) {
    if (!plan.exact) return
    val parts = buildList {
        s.layers?.let { add(if (it.first == it.last) "layer ${it.first}" else "layers ${it.first}–${it.last}") }
        if (s.hasOutput) add("output")
        if (s.device.isLocal) { add("input"); if (plan.draftMb > 0) add("draft") }
    }
    if (s.overloaded) Text("${parts.joinToString(" + ")} · ${mb(s.loadMb - s.usableMb)} over what it can lend",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    else Muted(parts.joinToString(" + "))
}

@Composable
fun SpeedTestSection(cluster: Cluster, ready: Boolean) {
    val history by cluster.speedTest.history.collectAsStateWithLifecycle()
    val state by cluster.speedTest.state.collectAsStateWithLifecycle()
    Section("Speed test") {
        Muted("Fixed ~300-token prompt + 128 generated tokens. Results keep the configuration, so you can compare splits, KV types and draft models.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { cluster.runSpeedTest() }, enabled = ready && state != SpeedTest.State.Running) {
                Text(if (state == SpeedTest.State.Running) "Running…" else "Run speed test")
            }
            if (history.isNotEmpty()) TextButton(onClick = { cluster.speedTest.clear() }) { Text("Clear") }
        }
        if (!ready) Muted("Start the server first.")
        (state as? SpeedTest.State.Failed)?.let { Text(it.error, color = MaterialTheme.colorScheme.error) }
        history.forEach { r ->
            Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                Text("%.1f tok/s generation · %.0f tok/s prompt".format(r.tgTps, r.ppTps), color = MaterialTheme.colorScheme.primary)
                Muted("${r.model.removeSuffix(".gguf")} · ${r.config}" +
                    if (r.drafted > 0) " · accepted ${r.draftAccepted}/${r.drafted}" else "")
                Muted(r.devices.joinToString(", ") + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(r.at)))
            }
        }
    }
}
