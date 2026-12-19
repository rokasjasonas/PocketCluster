package com.rokapps.pocketcluster.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokapps.pocketcluster.core.ChatSession
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.agent.Agent
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedButton
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToLong
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val Colors = darkColorScheme(
    primary = Color(0xFF7FDBCA),
    secondary = Color(0xFF82AAFF),
    tertiary = Color(0xFFFFCB6B),
    background = Color(0xFF0F1226),
    surface = Color(0xFF0F1226),
    surfaceVariant = Color(0xFF1B1F3B),
    error = Color(0xFFFF6E6E),
)

private enum class Tab(val label: String, val glyph: String) {
    Cluster("Cluster", "◎"), Models("Models", "▤"), Server("Server", "⇄"), Chat("Chat", "✎"), Agent("Agent", "⌘")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PocketClusterApp(cluster: Cluster, agent: Agent, chat: ChatSession) {
    MaterialTheme(colorScheme = Colors) {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        // The tab bar would otherwise sit between the keyboard and the text field.
        val imeOpen = WindowInsets.isImeVisible
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                if (!imeOpen) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                    Tab.entries.forEachIndexed { i, t ->
                        NavigationBarItem(
                            selected = tab == i,
                            onClick = { tab = i },
                            icon = { Text(t.glyph, fontSize = 20.sp) },
                            label = { Text(t.label, maxLines = 1) },
                        )
                    }
                }
            },
        ) { pad ->
            // consumeWindowInsets: the Scaffold padding already covers the navigation bar, so
            // imePadding() below only adds what the keyboard covers beyond it. Without this the
            // prompt field floated a navigation-bar-height above the keyboard.
            Box(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()) {
                when (Tab.entries[tab]) {
                    Tab.Cluster -> ClusterScreen(cluster)
                    Tab.Models -> ModelsScreen(cluster)
                    Tab.Server -> ServerScreen(cluster)
                    Tab.Chat -> ChatScreen(cluster, chat)
                    Tab.Agent -> AgentScreen(cluster, agent)
                }
            }
        }
    }
}

@Composable
fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    Text(text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA3C7),
        maxLines = maxLines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)

/** Collapsible tail of a process log. */
@Composable
fun LogView(log: StateFlow<List<String>>, title: String = "Log") {
    val lines by log.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    Column {
        TextButton(onClick = { open = !open }) { Text((if (open) "▾ " else "▸ ") + "$title (${lines.size} lines)") }
        if (open) {
            val state = rememberLazyListState()
            LaunchedEffect(lines.size) { if (lines.isNotEmpty()) state.scrollToItem(lines.lastIndex) }
            LazyColumn(
                state = state,
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)
                    .background(Color(0xFF070914), RoundedCornerShape(8.dp)).padding(8.dp),
            ) {
                items(lines) { l ->
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        Text(l, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Color(0xFFC8D0F0), softWrap = false)
                    }
                }
            }
        }
    }
}

fun mb(v: Long): String = if (v >= 1024) "%.1f GB".format(v / 1024.0) else "$v MB"
fun bytes(v: Long): String = mb(v / (1024 * 1024))

/**
 * RAM limit slider in 256 MB steps. The far RIGHT is "Max available" (stored as 0 = no limit):
 * the phone lends whatever the planner considers safe from its live free RAM at load time.
 * Anything left of that is a fixed cap. [autoMb] is what "max available" means right now.
 */
@Composable
fun RamLimitSlider(label: String, limitMb: Long, maxMb: Long, autoMb: Long, onChange: (Long) -> Unit) {
    val step = 256L
    // One extra notch past the largest fixed cap is "max available".
    val top = (maxOf(maxMb, autoMb, limitMb) / step).coerceAtLeast(1) + 1
    fun posOf(mb: Long) = if (mb <= 0) top.toFloat() else (mb / step).coerceIn(1, top - 1).toFloat()
    var pos by remember(limitMb, top) { mutableStateOf(posOf(limitMb)) }
    val isMax = pos.toLong() >= top
    val shownMb = pos.toLong() * step
    Column {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(
                "$label: " + if (isMax) "max available (≈ ${mb(autoMb)} now)" else mb(shownMb) +
                    if (shownMb > autoMb) " · only ${mb(autoMb)} free now" else "",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { pos = top.toFloat(); onChange(0) }, enabled = !isMax) { Text("Max") }
        }
        androidx.compose.material3.Slider(
            value = pos,
            onValueChange = { pos = it.roundToLong().coerceAtLeast(1).toFloat() },
            onValueChangeFinished = { onChange(if (pos.toLong() >= top) 0 else pos.toLong() * step) },
            valueRange = 1f..top.toFloat(),
        )
    }
}

/** "Context 2.3K / 4.1K" with a thin bar that turns amber past 75% and red past 90%. */
@Composable
fun ContextMeter(used: Int, limit: Int?, modifier: Modifier = Modifier) {
    fun k(n: Int) = if (n >= 1000) "%.1fK".format(java.util.Locale.US, n / 1000.0) else "$n"
    val frac = if (limit == null || limit <= 0) 0f else (used.toFloat() / limit).coerceIn(0f, 1f)
    val color = when {
        frac > 0.9f -> MaterialTheme.colorScheme.error
        frac > 0.75f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Column(modifier) {
        Text(
            "Context " + k(used) + (limit?.let { " / ${k(it)} · ${(frac * 100).toInt()}%" } ?: " tokens"),
            style = MaterialTheme.typography.labelSmall, color = if (frac > 0.75f) color else Color(0xFF9AA3C7),
        )
        if (limit != null) androidx.compose.material3.LinearProgressIndicator(
            progress = { frac }, color = color, trackColor = Color(0xFF2A2F55),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        )
    }
}
