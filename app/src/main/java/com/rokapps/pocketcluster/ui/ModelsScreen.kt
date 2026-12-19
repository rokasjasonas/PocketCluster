package com.rokapps.pocketcluster.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.HuggingFace
import com.rokapps.pocketcluster.core.Models
import com.rokapps.pocketcluster.core.Recommend
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ModelsScreen(cluster: Cluster) {
    val models = cluster.models
    val local by models.local.collectAsStateWithLifecycle()
    val transfers by models.transfers.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { cluster.importModel(it) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Muted("Models are needed only on the coordinator phone. Workers receive their slice over the network and cache it.")

        var pendingDelete by remember { mutableStateOf<com.rokapps.pocketcluster.core.LocalModel?>(null) }
        pendingDelete?.let { m ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("Delete ${m.name}?") },
                text = { Text("Frees ${bytes(m.sizeBytes)}. You would have to download it again.") },
                confirmButton = { TextButton(onClick = { models.delete(m); pendingDelete = null }) { Text("Delete") } },
                dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Keep") } },
            )
        }

        Section("On this phone") {
            if (local.isEmpty()) Muted("No models yet. Find one below.")
            local.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.name)
                        Muted(
                            bytes(m.sizeBytes) + (if (m.parts.size > 1) " · ${m.parts.size} parts" else "") +
                                (if (!m.complete) " · incomplete" else "")
                        )
                    }
                    TextButton(onClick = { pendingDelete = m }) { Text("Delete") }
                }
            }
        }

        if (transfers.isNotEmpty()) Section("Downloads") {
            transfers.values.forEach { t ->
                Text(t.name)
                LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Muted("${bytes(t.doneBytes)} / ${bytes(t.totalBytes)}" + (t.error?.let { " · failed: $it" } ?: ""), Modifier.weight(1f))
                    if (t.error != null) TextButton(onClick = { models.cancel(t.name) }) { Text("Dismiss") }
                    else TextButton(onClick = { models.cancel(t.name) }) { Text("Pause") }
                }
            }
            Muted("Paused or failed downloads resume where they stopped when started again.")
        }

        Recommendations(cluster)
        HuggingFaceBrowser(cluster)

        Section("Quick picks") {
            Models.presets.forEach { p ->
                val have = local.any { it.name == p.fileName }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.title)
                        Muted("${mb(p.sizeMb)} · ${p.note}")
                    }
                    if (have) Muted("✓ on phone")
                    else OutlinedButton(
                        onClick = { cluster.downloadModel(listOf(p.url), p.sizeMb * 1024 * 1024) },
                        enabled = !models.isDownloading(p.fileName),
                    ) { Text("Get") }
                }
            }
        }

        Section("Other sources") {
            var url by remember { mutableStateOf("") }
            OutlinedTextField(
                value = url, onValueChange = { url = it }, singleLine = true,
                label = { Text("Direct .gguf URL") }, modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { cluster.downloadModel(listOf(url.trim())); url = "" }, enabled = url.trim().startsWith("http")) { Text("Download URL") }
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Import file") }
            }
        }
        Muted("Stored in ${models.dir.path}", Modifier.padding(top = 4.dp))
    }
}

/**
 * The best models for the pool as it is right now: popular GGUF repos (plus a MoE search), filtered
 * by what fits, MoE first, each with the largest sensible quant that fits.
 */
@Composable
private fun Recommendations(cluster: Cluster) {
    val scope = rememberCoroutineScope()
    val local by cluster.models.local.collectAsStateWithLifecycle()
    val transfers by cluster.models.transfers.collectAsStateWithLifecycle()
    var picks by remember { mutableStateOf<List<Recommend.Pick>?>(null) }
    val best = remember { mutableStateMapOf<String, HuggingFace.Variant?>() }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var roomMb by remember { mutableStateOf(0L) }

    fun refresh() {
        loading = true; error = null; best.clear()
        scope.launch {
            val plan = cluster.planFor(0)
            roomMb = (plan.usableMb - plan.neededMb).coerceAtLeast(0)
            val room = roomMb * 1024 * 1024
            runCatching {
                val popular = HuggingFace.search("GGUF", limit = 100)
                // The overall top 100 misses small and MoE models a phone pool can actually run.
                val more = listOf("A3B GGUF", "Qwen3 GGUF", "Instruct GGUF").flatMap { q ->
                    runCatching { HuggingFace.search(q, limit = 50) }.getOrDefault(emptyList())
                }
                Recommend.repos((popular + more).distinctBy { it.id }, room, max = 16)
            }.onSuccess { list ->
                picks = list
                list.forEach { p ->
                    launch {
                        best[p.repo.id] = runCatching { Recommend.bestVariant(HuggingFace.variants(p.repo.id), room, p.repo.params) }.getOrNull()
                    }
                }
            }.onFailure { error = it.message }
            loading = false
        }
    }
    LaunchedEffect(Unit) { if (picks == null) refresh() }

    Section("Recommended for your pool") {
        Muted("Best fits for this phone + ticked workers (≈ ${mb(roomMb)} free for weights at the current context). MoE models first: they generate about as fast as their active size.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = ::refresh, enabled = !loading) { Text(if (loading) "Checking…" else "Refresh") }
            if (loading) CircularProgressIndicator(Modifier.padding(4.dp))
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val list = picks
        if (list != null && list.isEmpty() && !loading) Muted("Nothing popular fits yet. Add workers on the Cluster tab or lower the context.")
        // Once a repo's files are known, drop those where no file actually fits.
        val shown = list?.filter { p -> p.repo.id !in best || best[p.repo.id] != null }?.take(6)
        if (list != null && list.isNotEmpty() && shown?.isEmpty() == true && !loading)
            Muted("No file of the popular models fits right now. Add workers on the Cluster tab or lower the context.")
        shown?.forEach { p ->
            HorizontalDivider(color = Color(0x22FFFFFF))
            val v = best[p.repo.id]
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(p.repo.id)
                    Text(
                        "${HuggingFace.formatParams(p.repo.params)} params" + (if (p.repo.isMoe) " · MoE" else "") +
                            (v?.let { " · ${it.quant ?: it.name} · ${bytes(it.sizeBytes)}" } ?: " · ≈ ${bytes(p.estBytes)}"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                    )
                }
                when {
                    v == null -> {}
                    local.any { it.name == v.name && it.complete } -> Muted("✓ on phone")
                    v.name in transfers && transfers[v.name]?.error == null -> Muted("downloading…")
                    else -> OutlinedButton(onClick = { cluster.downloadModel(v.urls, v.sizeBytes) }) { Text("Get") }
                }
            }
        }
    }
}

/** Search Hugging Face for GGUF repos, list their quantisations with size and whether they fit the pool. */
@Composable
private fun HuggingFaceBrowser(cluster: Cluster) {
    val scope = rememberCoroutineScope()
    val local by cluster.models.local.collectAsStateWithLifecycle()
    val transfers by cluster.models.transfers.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("Qwen3 GGUF") }
    var results by remember { mutableStateOf<List<HuggingFace.Repo>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val variants = remember { mutableStateMapOf<String, List<HuggingFace.Variant>>() }
    // Pool capacity refreshes with peers' live RAM, so the fit badges stay current.
    var capacityMb by remember { mutableStateOf(cluster.planFor(0).usableMb) }
    var needOverheadMb by remember { mutableStateOf(cluster.planFor(0).neededMb) }
    LaunchedEffect(Unit) {
        while (true) {
            cluster.planFor(0).let { capacityMb = it.usableMb; needOverheadMb = it.neededMb }
            delay(3000)
        }
    }

    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    fun search() {
        keyboard?.hide()
        focus.clearFocus()
        searching = true
        error = null
        scope.launch {
            runCatching { HuggingFace.search(query) }
                .onSuccess { results = it; open = null }
                .onFailure { error = it.message }
            searching = false
        }
    }
    LaunchedEffect(Unit) { if (results.isEmpty()) search() }

    Section("Find models on Hugging Face") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text("Search GGUF models") }, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }),
            )
            Button(onClick = ::search, enabled = !searching && query.isNotBlank()) { Text("Search") }
        }
        Muted("Pool can hold ≈ ${mb((capacityMb - needOverheadMb).coerceAtLeast(0))} of model right now (this phone + ticked workers, context included).")
        if (searching) CircularProgressIndicator()
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        results.forEach { repo ->
            HorizontalDivider(color = Color(0x22FFFFFF))
            Row(
                Modifier.fillMaxWidth().clickable {
                    open = if (open == repo.id) null else repo.id
                    if (open != null && repo.id !in variants) scope.launch {
                        runCatching { HuggingFace.variants(repo.id) }
                            .onSuccess { variants[repo.id] = it }
                            .onFailure { error = "${repo.id}: ${it.message}" }
                    }
                }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(repo.id)
                    if (repo.params > 0) {
                        val q4Mb = repo.q4Bytes / (1024 * 1024)
                        val fits = q4Mb + needOverheadMb <= capacityMb
                        Text(
                            "${HuggingFace.formatParams(repo.params)} params" + (if (repo.isMoe) " · MoE" else "") +
                                " · ≈ ${mb(q4Mb)} at Q4_K_M" + if (fits) " · fits" else " · needs more phones",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (fits) MaterialTheme.colorScheme.primary else Color(0xFFFFCB6B),
                        )
                    }
                    Muted(
                        "↓ ${compact(repo.downloads)} · ♥ ${compact(repo.likes)}" +
                            if (repo.gated) " · gated (needs Hugging Face login)" else ""
                    )
                }
                Text(if (open == repo.id) "▾" else "▸")
            }
            if (open == repo.id) {
                val list = variants[repo.id]
                if (list == null) CircularProgressIndicator(Modifier.padding(8.dp))
                else if (list.isEmpty()) Muted("No downloadable GGUF files in this repo.")
                else list.forEach { v ->
                    val sizeMb = v.sizeBytes / (1024 * 1024)
                    val fits = sizeMb + needOverheadMb <= capacityMb
                    val have = local.any { it.name == v.name && it.complete }
                    val downloading = v.name in transfers && transfers[v.name]?.error == null
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(v.quant ?: v.name, style = MaterialTheme.typography.bodyMedium)
                            if (v.quant != null) Muted(v.name)
                            Text(
                                mb(sizeMb) + (if (v.parts > 1) " · ${v.parts} parts" else "") +
                                    if (fits) " · fits" else " · needs more phones",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (fits) MaterialTheme.colorScheme.primary else Color(0xFFFFCB6B),
                            )
                        }
                        when {
                            have -> Muted("✓ on phone")
                            downloading -> Muted("downloading…")
                            else -> OutlinedButton(onClick = { cluster.downloadModel(v.urls, v.sizeBytes) }) { Text("Get") }
                        }
                    }
                }
            }
        }
        Muted("Gated models (e.g. some Llama/Gemma repos) need a Hugging Face login and will fail with HTTP 401.")
    }
}

private fun compact(n: Long): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
    n >= 1_000 -> "%.1fk".format(n / 1_000.0)
    else -> n.toString()
}
