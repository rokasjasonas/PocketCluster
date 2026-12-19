package com.rokapps.pocketcluster.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.background
import kotlinx.coroutines.delay
import androidx.compose.runtime.produceState
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.agent.Agent

@Composable
fun AgentScreen(cluster: Cluster, agent: Agent) {
    val events by agent.events.collectAsStateWithLifecycle()
    val running by agent.running.collectAsStateWithLifecycle()
    val approval by agent.approval.collectAsStateWithLifecycle()
    val server by cluster.serverState.collectAsStateWithLifecycle()
    val context by agent.context.collectAsStateWithLifecycle()
    val status by agent.status.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    var settings by rememberSaveable { mutableStateOf(false) }
    var showThinking by rememberSaveable { mutableStateOf(false) }
    var files by rememberSaveable { mutableStateOf(false) }
    var auto by remember { mutableStateOf(agent.autoApprove) }
    var project by remember { mutableStateOf(agent.project) }
    var endpoint by remember { mutableStateOf(agent.endpoint) }
    val local = endpoint.isBlank()
    val ready = !local || server is Cluster.ServerState.Ready
    val list = rememberLazyListState()
    val ctx = LocalContext.current
    val copyDiagnostics = { copy(ctx, agent.diagnostics(), "Diagnostics copied: paste them into a message") }
    LaunchedEffect(events.size, (events.lastOrNull() as? Agent.Event.Assistant)?.let { it.text.length + it.thinking.length }) {
        if (events.isNotEmpty()) list.scrollToItem(events.lastIndex)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Muted(
            (if (local) when (val s = server) {
                is Cluster.ServerState.Ready -> s.model
                else -> "AI server not running"
            } else "remote: $endpoint") + " · ${agent.project}/" + if (agent.useTermux) " (Termux)" else "",
            maxLines = 1,
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { files = !files }) { Text(if (files) "Chat" else "Files") }
            TextButton(onClick = { showThinking = !showThinking }) { Text(if (showThinking) "Hide thinking" else "Thinking") }
            TextButton(onClick = copyDiagnostics, enabled = events.isNotEmpty()) { Text("Copy") }
            TextButton(onClick = { agent.reset() }, enabled = !running && events.isNotEmpty()) { Text("Clear") }
            TextButton(onClick = { settings = !settings }) { Text(if (settings) "Done" else "Setup") }
        }
        if (context.used > 0 || context.limit != null) {
            ContextMeter(context.used, context.limit ?: (if (local) cluster.contextSize else null), Modifier.fillMaxWidth().padding(bottom = 6.dp))
        }
        if (settings) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState())
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    project, { project = it; agent.project = it }, Modifier.fillMaxWidth(),
                    label = { Text("Project folder") }, singleLine = true, enabled = !running,
                )
                val others = agent.projects().filter { it != agent.project }
                if (others.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    others.forEach { p -> OutlinedButton(onClick = { project = p; agent.project = p }, enabled = !running) { Text(p) } }
                }
                Muted(if (agent.useTermux) "Files live in Termux at ~/projects/${agent.project}." else "Files live in ${agent.workspace.path} (app-private storage: scripts run with `sh file.sh`).")
                TermuxSetup(agent)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-approve writes and shell")
                        Muted("Off: you confirm every file change and command.")
                    }
                    Switch(auto, { auto = it; agent.autoApprove = it })
                }
                var think by remember { mutableStateOf(agent.thinking) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Let the model think")
                        Muted("Qwen3 thinking: sometimes smarter, but each step can take minutes on a phone and fills the context.")
                    }
                    Switch(think, { think = it; agent.thinking = it })
                }
                Text("Web", fontWeight = FontWeight.SemiBold)
                var web by remember { mutableStateOf(agent.webEnabled) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Search and read the web")
                        Muted("Keyless search engines often block apps; a SearXNG instance or a Brave Search API key (free tier) is reliable.")
                    }
                    Switch(web, { web = it; agent.webEnabled = it })
                }
                if (web) {
                    var searx by remember { mutableStateOf(agent.searxUrl) }
                    var brave by remember { mutableStateOf(agent.braveKey) }
                    OutlinedTextField(searx, { searx = it; agent.searxUrl = it }, Modifier.fillMaxWidth(),
                        label = { Text("SearXNG URL (optional)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    OutlinedTextField(brave, { brave = it; agent.braveKey = it }, Modifier.fillMaxWidth(),
                        label = { Text("Brave Search API key (optional)") }, singleLine = true)
                }
                PhoneControlSetup(agent)
                AgentInstructions(agent)
                Text("Model endpoint", fontWeight = FontWeight.SemiBold)
                Muted("Leave empty to use this phone's AI server. Or point at a bigger model elsewhere: another phone's PocketCluster server, LM Studio, OpenRouter…")
                OutlinedTextField(
                    endpoint, { endpoint = it; agent.endpoint = it }, Modifier.fillMaxWidth(),
                    label = { Text("Base URL (e.g. http://192.168.0.10:8080)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                if (!local) {
                    var key by remember { mutableStateOf(agent.endpointKey) }
                    var model by remember { mutableStateOf(agent.endpointModel) }
                    OutlinedTextField(key, { key = it; agent.endpointKey = it }, Modifier.fillMaxWidth(), label = { Text("API key") }, singleLine = true)
                    OutlinedTextField(model, { model = it; agent.endpointModel = it }, Modifier.fillMaxWidth(), label = { Text("Model (optional)") }, singleLine = true)
                }
                if (local && cluster.contextSize < 8192) Text(
                    "Context is ${cluster.contextSize} tokens. Agent work fills that fast (tool results, file contents): " +
                        "set 16384 on the Server tab and restart the server.",
                    color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall,
                )
                FallbackSetup(agent)
                Muted("Tools: list/read/write/edit files, search, run shell commands — Android's toybox sh, or Termux " +
                    "(bash + pkg: git, python, openjdk-17, gradle) for building APKs. No root.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { agent.reset() }, enabled = !running) { Text("New session") }
                    OutlinedButton(onClick = copyDiagnostics) { Text("Copy diagnostics") }
                }
                Muted("Copy diagnostics puts the transcript, tool output, settings and the server log tail on the clipboard (API keys left out).")
            }
        }
        if (files) FilesPanel(agent, running, Modifier.weight(1f))
        else LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (events.isEmpty()) item {
                Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Agent", style = MaterialTheme.typography.titleMedium)
                    Muted("Give it a task, like \"create a README for this folder\" or \"write a Python-free shell script that counts lines in every .kt file\". " +
                        "It reads and edits files in the project folder and runs commands, asking you first unless auto-approve is on.")
                    Muted("Small models (≤4B) often fumble tool calls; Qwen3 8B+ or a 30B-A3B across the cluster works much better.")
                }
            }
            items(events, key = { it.id }) { e -> EventRow(e, showThinking) }
        }
        status?.let { AgentStatusLine(it) }
        approval?.let { a ->
            Column(
                Modifier.fillMaxWidth().padding(vertical = 6.dp)
                    .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.15f), RoundedCornerShape(12.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Allow ${a.name}?", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.tertiary)
                Text(a.summary.lines().take(6).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 6)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { agent.answer(true) }) { Text("Allow") }
                    OutlinedButton(onClick = { agent.answer(false) }) { Text("Deny") }
                    TextButton(onClick = { auto = true; agent.autoApprove = true; agent.answer(true) }) { Text("Allow all") }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                placeholder = { Text(if (ready) "Task for the agent" else "Start the server or set an endpoint") },
                enabled = ready && !running, maxLines = 5,
            )
            if (running) OutlinedButton(onClick = { agent.stop() }) { Text("Stop") }
            else Button(onClick = { agent.send(input.trim()); input = "" }, enabled = ready && input.isNotBlank()) { Text("Run") }
        }
    }
}

/** Setup → the Android rules appended to the system prompt, editable and resettable. */
@Composable
private fun AgentInstructions(agent: Agent) {
    var text by remember { mutableStateOf(agent.instructions) }
    var custom by remember { mutableStateOf(agent.instructionsCustomized) }
    Text("Agent instructions", fontWeight = FontWeight.SemiBold)
    Muted("Added to every task's system prompt. The defaults teach small models how Android differs from Linux " +
        "(sh script.sh, no bash/python, no /tmp). Edit to add your own rules; changes apply on the next message.")
    OutlinedTextField(
        text, { text = it; agent.instructions = it; custom = agent.instructionsCustomized },
        Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp),
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted(if (custom) "Customized" else "Default", Modifier.weight(1f))
        TextButton(onClick = { agent.resetInstructions(); text = agent.instructions; custom = false }, enabled = custom) { Text("Reset to default") }
    }
}

@Composable
private fun EventRow(e: Agent.Event, showThinking: Boolean) {
    when (e) {
        is Agent.Event.User -> Row(Modifier.fillMaxWidth().padding(start = 48.dp), horizontalArrangement = Arrangement.End) {
            Text(
                e.text,
                Modifier.background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.25f), RoundedCornerShape(14.dp)).padding(12.dp),
            )
        }
        is Agent.Event.Assistant -> Column {
            if (e.thinking.isNotEmpty()) {
                if (showThinking) Text(e.thinking.trim(), fontStyle = FontStyle.Italic, color = Color(0xFF8A93B8), style = MaterialTheme.typography.bodySmall)
                else if (e.text.isEmpty() && !e.done) {
                    // Live tail of the thinking, so a long think visibly moves.
                    Column(
                        Modifier.fillMaxWidth().background(Color(0xFF151933), RoundedCornerShape(10.dp)).padding(10.dp),
                    ) {
                        Muted("Thinking · ${e.thinking.length} chars")
                        Text(
                            e.thinking.trim().takeLast(260).substringAfter(' ').let { "…$it" },
                            fontStyle = FontStyle.Italic, color = Color(0xFF8A93B8),
                            style = MaterialTheme.typography.bodySmall, maxLines = 4,
                        )
                    }
                } else Muted("Thought for ${e.thinking.length} chars · tap Thinking to read")
            }
            if (e.text.isNotBlank()) MarkdownText(e.text.trim())
            else if (e.thinking.isEmpty()) Muted("…")
            if (e.meta.isNotEmpty()) Muted(e.meta)
        }
        is Agent.Event.Tool -> ToolCard(e)
        is Agent.Event.Info -> Text(
            e.text, style = MaterialTheme.typography.bodySmall,
            color = if (e.error) MaterialTheme.colorScheme.error else Color(0xFF9AA3C7),
        )
    }
}

@Composable
private fun ToolCard(e: Agent.Event.Tool) {
    var open by remember { mutableStateOf(false) }
    val (chip, color) = when (e.status) {
        Agent.Status.WaitingApproval -> "needs approval" to MaterialTheme.colorScheme.tertiary
        Agent.Status.Running -> "running…" to MaterialTheme.colorScheme.secondary
        Agent.Status.Done -> (if (e.result.startsWith("error")) "error" else "done") to
            (if (e.result.startsWith("error")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        Agent.Status.Denied -> "denied" to MaterialTheme.colorScheme.error
    }
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF151933), RoundedCornerShape(10.dp))
            .clickable { open = !open }.padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (open) "▾ " else "▸ ") + e.name, fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "  " + e.args.lineSequence().first().take(60), Modifier.weight(1f),
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFFB0B8DA), maxLines = 1,
            )
            Text(chip, fontSize = 11.sp, color = color)
        }
        if (open) {
            if (e.args.contains('\n') || e.args.length > 60) CodeBox(e.args)
            if (e.result.isNotEmpty()) CodeBox(e.result)
        }
    }
}

@Composable
private fun CodeBox(text: String) {
    Column(
        Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = 320.dp)
            .background(Color(0xFF070914), RoundedCornerShape(6.dp)).padding(8.dp)
            .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
    ) {
        Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color(0xFFC8D0F0), softWrap = false)
    }
}

@Composable
private fun PhoneControlSetup(agent: Agent) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(agent.phoneEnabled) }
    // Re-check whenever the screen comes back from Settings.
    var serviceOn by remember { mutableStateOf(agent.phone.enabled) }
    LifecycleResumeEffect(Unit) { serviceOn = agent.phone.enabled; onPauseOrDispose {} }
    Text("Phone control", fontWeight = FontWeight.SemiBold)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Let the agent use this phone")
            Muted("Reads the screen, taps, types, scrolls and opens apps. Every action asks first unless auto-approve is on.")
        }
        Switch(on, { on = it; agent.phoneEnabled = it })
    }
    if (on) {
        if (serviceOn) Muted("✓ Accessibility service \"PocketCluster agent\" is on.")
        else {
            Text(
                "Turn on \"PocketCluster agent\" in Settings › Accessibility. If Android says it is a restricted setting, " +
                    "open App info › ⋮ › Allow restricted settings first (sideloaded apps on Android 13+).",
                color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) { Text("Accessibility") }
                TextButton(onClick = {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }) { Text("App info") }
            }
        }
        if (agent.endpoint.isNotBlank()) Muted("⚠ With a remote endpoint, what is on your screen is sent to that server.")
        if (agent.autoApprove) Text(
            "⚠ Auto-approve is on: the agent can tap and type anywhere without asking. Consider turning it off while phone control is on.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** Spinner + what the model is doing right now, with elapsed time. */
@Composable
private fun AgentStatusLine(s: Agent.Activity) {
    val now by produceState(System.currentTimeMillis(), s.startedAt) {
        while (true) { value = System.currentTimeMillis(); delay(1000) }
    }
    val secs = ((now - s.startedAt) / 1000).coerceAtLeast(0)
    fun k(n: Int) = Agent.tokens(n)
    val text = when (s.phase) {
        Agent.Phase.Connecting -> "Sending to the model"
        Agent.Phase.Prompt -> "Reading the prompt · ${k(s.promptDone)} / ${k(s.promptTotal)} tokens"
        Agent.Phase.Thinking -> "Thinking · ${k(s.tokens)} tokens"
        Agent.Phase.Writing -> "Writing · ${k(s.tokens)} tokens"
        Agent.Phase.Generating -> "Generating · ${k(s.tokens)} tokens (shown when complete)"
        Agent.Phase.ToolCall -> "Preparing ${s.tool.ifEmpty { "a tool call" }} · ${s.toolChars} chars · ${k(s.tokens)} tokens"
        Agent.Phase.RunningTool -> "Running ${s.tool}"
    } + " · ${secs}s"
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(text, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        if (s.phase == Agent.Phase.Prompt && s.promptTotal > 0) LinearProgressIndicator(
            progress = { s.promptDone.toFloat() / s.promptTotal }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
    }
}
