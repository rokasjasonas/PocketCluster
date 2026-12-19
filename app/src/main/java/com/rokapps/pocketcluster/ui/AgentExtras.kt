package com.rokapps.pocketcluster.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.rokapps.pocketcluster.core.agent.Agent
import com.rokapps.pocketcluster.core.agent.ProjectStore
import com.rokapps.pocketcluster.core.agent.TermuxRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Setup → Shell: Android sh or Termux (with the three things Termux needs, checked live). */
@Composable
fun ColumnScope.TermuxSetup(agent: Agent) {
    val ctx = LocalContext.current
    var use by remember { mutableStateOf(agent.useTermux) }
    var installed by remember { mutableStateOf(agent.termux.installed) }
    var permitted by remember { mutableStateOf(agent.termux.permitted) }
    var check by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(Unit) { installed = agent.termux.installed; permitted = agent.termux.permitted; onPauseOrDispose {} }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permitted = it }

    Text("Shell", fontWeight = FontWeight.SemiBold)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Use Termux")
            Muted("Real Linux tools (bash, git, python, Java, Gradle) for building apps. Project files then live in Termux at ~/projects/${agent.project}.")
        }
        Switch(use, { use = it; agent.useTermux = it }, enabled = installed || use)
    }
    if (use || !installed) {
        Muted("1. Install Termux from F-Droid or GitHub (the Play Store build is outdated)." + if (installed) " ✓" else "")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Muted("2. Allow PocketCluster to run Termux commands." + if (permitted) " ✓" else "", Modifier.weight(1f))
            if (installed && !permitted) TextButton(onClick = { ask.launch(TermuxRunner.PERMISSION) }) { Text("Allow") }
        }
        Muted("3. In Termux, run once:")
        CommandRow(TermuxRunner.SETUP_COMMAND)
        Muted("For Android builds also install the tools:")
        CommandRow(TermuxRunner.DEV_TOOLS_COMMAND)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = installed && permitted, onClick = {
                check = "Checking…"
                scope.launch {
                    check = runCatching { agent.termux.exec("echo \"$(uname -m) · bash ${'$'}BASH_VERSION\"; command -v java gradle git python 2>/dev/null | xargs -n1 basename 2>/dev/null | tr '\\n' ' '", null, 30) }
                        .fold({ r -> r.error ?: if (r.exitCode == 0) "Works: " + r.stdout.trim().replace("\n", " · ") else "exit ${r.exitCode}: ${r.stderr.trim()}" }, { it.message })
                }
            }) { Text("Test Termux") }
            if (installed) TextButton(onClick = {
                ctx.packageManager.getLaunchIntentForPackage(TermuxRunner.PACKAGE)?.let { ctx.startActivity(it) }
            }) { Text("Open Termux") }
        }
        check?.let { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
    }
}

@Composable
private fun CommandRow(cmd: String) {
    val ctx = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(cmd, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { copy(ctx, cmd) }) { Text("Copy") }
    }
}

/** Setup → Fallback model: used for the rest of a task when the main model is stuck. */
@Composable
fun ColumnScope.FallbackSetup(agent: Agent) {
    var url by remember { mutableStateOf(agent.fallbackUrl) }
    var key by remember { mutableStateOf(agent.fallbackKey) }
    var model by remember { mutableStateOf(agent.fallbackModel) }
    Text("Fallback model", fontWeight = FontWeight.SemiBold)
    Muted("When the main model loops, keeps stopping without finishing, or fails 4 tool calls in a row, the agent continues the task with this one (also used when the local server is off).")
    OutlinedTextField(url, { url = it; agent.fallbackUrl = it }, Modifier.fillMaxWidth(),
        label = { Text("Base URL (empty = no fallback)") }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    if (url.isNotBlank()) {
        OutlinedTextField(key, { key = it; agent.fallbackKey = it }, Modifier.fillMaxWidth(), label = { Text("API key") }, singleLine = true)
        OutlinedTextField(model, { model = it; agent.fallbackModel = it }, Modifier.fillMaxWidth(), label = { Text("Model (optional)") }, singleLine = true)
    }
}

/** Browse, view, edit and delete the project's files; share it as a zip. */
@Composable
fun FilesPanel(agent: Agent, running: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(agent.project, agent.useTermux) { agent.store() }
    var entries by remember { mutableStateOf<List<ProjectStore.Entry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var dirty by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(store, refresh, running) {
        error = null
        runCatching { store.list() }.onSuccess { entries = it }.onFailure { error = it.message; entries = emptyList() }
    }

    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val path = open
        if (path == null) {
            Muted(store.location)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { refresh++ }) { Text("Refresh") }
                OutlinedButton(enabled = !busy && entries?.isNotEmpty() == true, onClick = {
                    busy = true
                    scope.launch {
                        if (store is ProjectStore.Local) runCatching {
                            val zip = withContext(Dispatchers.IO) { agent.exportZip() }
                            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", zip)
                            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share ${zip.name}"))
                        }.onFailure { error = it.message }
                        else Toast.makeText(ctx, runCatching { agent.exportTermux() }.getOrElse { it.message ?: "failed" }, Toast.LENGTH_LONG).show()
                        busy = false
                    }
                }) { Text(if (store is ProjectStore.Local) "Share as zip" else "Zip to Downloads") }
                if (busy) CircularProgressIndicator(Modifier.padding(4.dp))
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val list = entries
            when {
                list == null -> CircularProgressIndicator()
                list.isEmpty() && error == null -> Muted("The project is empty. Ask the agent to create something.")
                else -> LazyColumn(Modifier.weight(1f)) {
                    items(list, key = { it.path }) { e ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !e.isDir) {
                                scope.launch {
                                    runCatching { store.read(e.path) }.onSuccess { text = it; dirty = false; open = e.path }.onFailure { error = it.message }
                                }
                            }.padding(start = (e.depth * 14).dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(if (e.isDir) "${e.name}/" else e.name, fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                                modifier = Modifier.weight(1f), color = if (e.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            if (!e.isDir) Muted(bytes(e.size).let { if (e.size < 1024 * 1024) "${(e.size + 1023) / 1024} KB" else it })
                        }
                    }
                }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(path, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                TextButton(onClick = { confirmDelete = path }, enabled = !running) { Text("Delete") }
                TextButton(onClick = { open = null; refresh++ }) { Text("Close") }
            }
            OutlinedTextField(text, { text = it; dirty = true }, Modifier.fillMaxWidth().weight(1f),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = dirty && !running, onClick = {
                    scope.launch {
                        runCatching { store.write(path, text) }.onSuccess { dirty = false; Toast.makeText(ctx, "Saved", Toast.LENGTH_SHORT).show() }
                            .onFailure { error = it.message }
                    }
                }) { Text("Save") }
                if (running) Muted("The agent is working: editing is paused.")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete $p?") },
            confirmButton = { TextButton(onClick = {
                confirmDelete = null
                scope.launch { runCatching { store.delete(p) }.onFailure { error = it.message }; open = null; refresh++ }
            }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}
