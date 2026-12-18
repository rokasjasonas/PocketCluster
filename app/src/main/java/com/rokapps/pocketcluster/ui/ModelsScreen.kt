package com.rokapps.pocketcluster.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.rokapps.pocketcluster.core.Models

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

        Section("On this phone") {
            if (local.isEmpty()) Muted("No models yet. Download one below.")
            local.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.name)
                        Muted(bytes(m.sizeBytes))
                    }
                    TextButton(onClick = { models.delete(m) }) { Text("Delete") }
                }
            }
        }

        if (transfers.isNotEmpty()) Section("Transfers") {
            transfers.values.forEach { t ->
                Text(t.name)
                LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Muted("${bytes(t.doneBytes)} / ${bytes(t.totalBytes)}" + (t.error?.let { " · failed: $it" } ?: ""), Modifier.weight(1f))
                    TextButton(onClick = { models.cancel(t.name) }) { Text(if (t.error != null) "Dismiss" else "Cancel") }
                }
            }
        }

        Section("Download") {
            Models.presets.forEach { p ->
                val have = local.any { it.name == p.fileName }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.title)
                        Muted("${mb(p.sizeMb)} · ${p.note}")
                    }
                    if (have) Muted("✓ downloaded")
                    else OutlinedButton(onClick = { cluster.downloadModel(p.url) }, enabled = p.fileName !in transfers) {
                        Text("Get")
                    }
                }
            }
            var url by remember { mutableStateOf("") }
            OutlinedTextField(
                value = url, onValueChange = { url = it }, singleLine = true,
                label = { Text("Any .gguf URL (Hugging Face …/resolve/main/…)") }, modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { cluster.downloadModel(url.trim()); url = "" }, enabled = url.trim().startsWith("http")) { Text("Download URL") }
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Import file") }
            }
            Muted("Multi-part GGUFs (…-00001-of-0000N.gguf) are not supported yet; use single-file quantisations.", )
        }
        Muted("Stored in ${models.dir.path}", Modifier.padding(top = 4.dp))
        Text(" ", style = MaterialTheme.typography.bodySmall)
    }
}
