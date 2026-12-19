package com.rokapps.pocketcluster.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rokapps.pocketcluster.core.DeviceStatus
import com.rokapps.pocketcluster.core.DeviceStatus.State
import java.util.Locale

/** One line above the cards: who is computing right now. */
@Composable
fun WorkingNowLine(devices: List<DeviceStatus>, serving: Boolean) {
    if (!serving) return
    val working = devices.filter { it.state == State.Working }
    val steps = working.maxOfOrNull { it.stepsPerSec } ?: 0.0
    if (working.isEmpty()) Muted("Nobody is computing: the server is idle between requests.")
    else Text(
        "Working now: " + working.joinToString { it.name } +
            (if (steps > 0) " · ≈ %.1f tokens/s".format(Locale.US, steps) else ""),
        color = Working, fontWeight = FontWeight.SemiBold,
    )
    if (working.size > 1) Muted("Layers run one device after another for every token, so all of them show as working while it generates. The CPU bars show who carries more.")
}

@Composable
fun DeviceCard(d: DeviceStatus, myVersion: String) {
    val accent = stateColor(d.state)
    Column(
        Modifier.fillMaxWidth()
            .border(if (d.state == State.Working) 2.dp else 1.dp, accent.copy(alpha = if (d.state == State.Working) 0.9f else 0.35f), RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Name + state chip
        Row(verticalAlignment = Alignment.CenterVertically) {
            StateDot(d.state, accent)
            Spacer(Modifier.width(8.dp))
            Text(d.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(end = 6.dp), maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            Text(
                stateLabel(d.state), style = MaterialTheme.typography.labelSmall, color = accent,
                modifier = Modifier.border(1.dp, accent, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        Text(
            d.headline + if (d.stateForMs >= 1000 && d.state != State.Offline) " · ${ago(d.stateForMs)}" else "",
            style = MaterialTheme.typography.bodyMedium, color = if (d.state in setOf(State.Lost, State.Problem, State.Offline)) MaterialTheme.colorScheme.error else accent,
        )
        if (d.detail.isNotEmpty()) Muted(d.detail)
        d.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }

        // CPU
        d.cpuLoad?.let { load ->
            Meter(
                "CPU", listOf(load to (if (d.state == State.Working) Working else MaterialTheme.colorScheme.primary)),
                "%.1f of %d cores".format(Locale.US, d.cores, d.cpuCores) +
                    if (d.stepsPerSec > 0) " · %.1f steps/s".format(Locale.US, d.stepsPerSec) else "",
            )
        }

        // RAM: PocketCluster | other apps | free, over total
        if (d.totalMb > 0) {
            val t = d.totalMb.toFloat()
            Meter(
                "RAM",
                listOf(
                    d.appMb / t to MaterialTheme.colorScheme.primary,
                    d.otherMb / t to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                ),
                "PocketCluster ${mb(d.appMb)} · other apps ${mb(d.otherMb)} · free ${mb(d.freeMb)} of ${mb(d.totalMb)}",
            )
        }
        // The plan against what it actually got
        val planLine = buildList {
            if (d.plannedMb > 0) add("planned ${mb(d.plannedMb)} of ${mb(d.lendsMb)} it lends")
            if (d.allocatedMb > 0) add("allocated ${mb(d.allocatedMb)}")
        }
        if (planLine.isNotEmpty()) Muted(planLine.joinToString(" · ").replaceFirstChar { it.uppercase() })

        d.health?.let { HealthLine(it, working = d.state == State.Working || d.state == State.Ready) }
        Muted(
            listOfNotNull(
                d.endpoint, d.soc, d.version?.let { "v$it" } ?: "older than v0.10.0".takeIf { !d.isLocal },
                d.connections.takeIf { it > 0 }?.let { if (it == 1) "1 connection" else "$it connections" },
                d.seenAgoMs?.let { "updated ${ago(it)} ago" },
            ).joinToString(" · "),
        )
        if (!d.isLocal && d.version?.removeSuffix("-dev") != myVersion.removeSuffix("-dev") && d.state != State.Offline) Text(
            "Different app version from this phone (v$myVersion): update both, or loading may fail.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
        )
    }
}

/** A labelled bar with stacked segments (fractions of the whole). */
@Composable
private fun Meter(label: String, segments: List<Pair<Float, Color>>, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(34.dp))
        Row(
            Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(5.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            var left = 1f
            segments.forEach { (f, c) ->
                val w = f.coerceIn(0f, left)
                left -= w
                if (w > 0.001f) Box(Modifier.weight(w).fillMaxHeight().background(c))
            }
            if (left > 0.001f) Spacer(Modifier.weight(left))
        }
    }
    Muted(text)
}

@Composable
private fun StateDot(state: State, color: Color) {
    val pulse = if (state == State.Working) {
        val t = rememberInfiniteTransition(label = "working")
        val a by t.animateFloat(0.3f, 1f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "pulse")
        a
    } else 1f
    Box(Modifier.size(12.dp).alpha(pulse).clip(CircleShape).background(color))
}

private val Working = Color(0xFF4CD964)

@Composable
private fun stateColor(s: State): Color = when (s) {
    State.Working -> Working
    State.Ready -> MaterialTheme.colorScheme.primary
    State.Loading -> MaterialTheme.colorScheme.tertiary
    State.Waiting, State.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
    State.Lost, State.Offline, State.Problem -> MaterialTheme.colorScheme.error
}

private fun stateLabel(s: State) = when (s) {
    State.Working -> "WORKING NOW"
    State.Ready -> "LOADED · IDLE"
    State.Loading -> "LOADING"
    State.Waiting -> "WAITING"
    State.Idle -> "NOT STARTED"
    State.Lost -> "LOST ITS PART"
    State.Offline -> "OFFLINE"
    State.Problem -> "PROBLEM"
}

private fun ago(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        else -> "${s / 3600}h ${s / 60 % 60}m"
    }
}
