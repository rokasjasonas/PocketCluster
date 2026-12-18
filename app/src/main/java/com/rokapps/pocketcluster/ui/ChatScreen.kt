package com.rokapps.pocketcluster.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokapps.pocketcluster.core.ChatClient
import com.rokapps.pocketcluster.core.ChatMessage
import com.rokapps.pocketcluster.core.Cluster
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class Bubble(val role: String, val text: String, val thinking: String = "", val meta: String = "")

@Composable
fun ChatScreen(cluster: Cluster) {
    val state by cluster.serverState.collectAsStateWithLifecycle()
    val ready = state is Cluster.ServerState.Ready
    val bubbles = remember { mutableStateListOf<Bubble>() }
    var input by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var showThinking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    LaunchedEffect(bubbles.size, bubbles.lastOrNull()?.text?.length) {
        if (bubbles.isNotEmpty()) list.scrollToItem(bubbles.lastIndex)
    }

    fun send() {
        val text = input.trim().ifEmpty { return }
        input = ""
        bubbles += Bubble("user", text)
        val history = bubbles.filter { it.text.isNotEmpty() }.map { ChatMessage(it.role, it.text) }
        bubbles += Bubble("assistant", "")
        val idx = bubbles.lastIndex
        job = scope.launch {
            val started = System.currentTimeMillis()
            try {
                val client = ChatClient("http://127.0.0.1:${cluster.serverPort}", cluster.apiKey)
                val stats = client.stream(history) { thinking, delta ->
                    scope.launch {
                        val b = bubbles[idx]
                        bubbles[idx] = if (thinking) b.copy(thinking = b.thinking + delta) else b.copy(text = b.text + delta)
                    }
                }
                val secs = (System.currentTimeMillis() - started) / 1000.0
                bubbles[idx] = bubbles[idx].copy(
                    meta = stats?.let { "%d tokens · %.1f tok/s · prompt %.0f tok/s · %.0fs".format(it.tokens, it.tokensPerSecond, it.promptTokensPerSecond, secs) } ?: ""
                )
            } catch (e: Exception) {
                bubbles[idx] = bubbles[idx].copy(meta = "error: ${e.message}")
            } finally {
                job = null
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Muted(
                when (val s = state) {
                    is Cluster.ServerState.Ready -> "${s.model} · ${s.plan.shares.size} device(s)"
                    else -> "Start the server on the Server tab to chat."
                },
                Modifier.weight(1f),
            )
            TextButton(onClick = { showThinking = !showThinking }) { Text(if (showThinking) "Hide thinking" else "Show thinking") }
            TextButton(onClick = { bubbles.clear() }, enabled = job == null) { Text("Clear") }
        }
        LazyColumn(
            state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(bubbles) { _, b ->
                val mine = b.role == "user"
                Column(
                    Modifier.fillMaxWidth().padding(start = if (mine) 48.dp else 0.dp, end = if (mine) 0.dp else 48.dp),
                    horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
                ) {
                    Column(
                        Modifier.background(
                            if (mine) MaterialTheme.colorScheme.secondary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(14.dp),
                        ).padding(12.dp),
                    ) {
                        if (b.thinking.isNotEmpty()) {
                            if (showThinking) Text(b.thinking.trim(), fontStyle = FontStyle.Italic, color = Color(0xFF8A93B8), style = MaterialTheme.typography.bodySmall)
                            else if (b.text.isEmpty()) Muted("thinking… (${b.thinking.length} chars)")
                        }
                        if (b.text.isNotEmpty() || b.thinking.isEmpty()) {
                            if (mine || b.text.isBlank()) Text(b.text.trim().ifEmpty { "…" }) else MarkdownText(b.text.trim())
                        }
                    }
                    if (b.meta.isNotEmpty()) Muted(b.meta)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                placeholder = { Text(if (ready) "Message (add /no_think to skip Qwen3 thinking)" else "Server not running") },
                enabled = ready, maxLines = 5,
            )
            if (job != null) OutlinedButton(onClick = { job?.cancel() }) { Text("Stop") }
            else Button(onClick = ::send, enabled = ready && input.isNotBlank()) { Text("Send") }
        }
    }
}
