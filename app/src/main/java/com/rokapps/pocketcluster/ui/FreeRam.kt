package com.rokapps.pocketcluster.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.rokapps.pocketcluster.core.RamCleaner
import kotlinx.coroutines.launch

/** "Free up RAM" button: closes other apps' background processes and reports what it gained. */
@Composable
fun FreeRamControl(onFreed: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var method by remember { mutableStateOf(RamCleaner.method()) }

    fun run() {
        busy = true
        message = null
        scope.launch {
            if (RamCleaner.method() == RamCleaner.Method.ShizukuNeedsPermission) {
                if (!RamCleaner.requestShizukuPermission()) {
                    message = "Shizuku permission was not granted."
                    busy = false
                    method = RamCleaner.method()
                    return@launch
                }
            }
            val r = runCatching { RamCleaner.free(ctx) }
            message = r.fold(
                onSuccess = { res ->
                    when (res.method) {
                        RamCleaner.Method.NeedsShizuku -> null
                        else -> "Freed ${mb(res.freedMb)} · ${mb(res.beforeMb)} → ${mb(res.afterMb)} free" +
                            (if (res.method == RamCleaner.Method.Shizuku) " (via Shizuku)" else "")
                    }
                },
                onFailure = { "Could not free RAM: ${it.message ?: it.javaClass.simpleName}" },
            )
            method = RamCleaner.method()
            busy = false
            onFreed()
        }
    }

    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = ::run, enabled = !busy && method != RamCleaner.Method.NeedsShizuku) {
                Text("Free up RAM")
            }
            Spacer(Modifier.width(12.dp))
            if (busy) CircularProgressIndicator(Modifier.size(24.dp))
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) }
        when (method) {
            RamCleaner.Method.NeedsShizuku -> {
                Muted(
                    "Android 14+ only lets an app close other apps with Shizuku. Install Shizuku, start it " +
                        "with wireless debugging (once per reboot), then come back and tap Check again."
                )
                Row {
                    TextButton(onClick = {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
                    }) { Text("Get Shizuku") }
                    TextButton(onClick = { method = RamCleaner.method() }) { Text("Check again") }
                }
            }
            RamCleaner.Method.ShizukuNeedsPermission ->
                Muted("Shizuku is running: the first tap asks you to allow PocketCluster to use it.")
            else -> Muted("Closes background apps (not the foreground one). They reopen normally when you use them.")
        }
    }
}
