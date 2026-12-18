package com.rokapps.pocketcluster.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

data class ModelPreset(val title: String, val url: String, val sizeMb: Long, val note: String) {
    val fileName get() = url.substringAfterLast('/').substringBefore('?')
}

data class LocalModel(val file: File) {
    val name: String get() = file.name
    val sizeBytes: Long get() = file.length()
}

data class Transfer(val name: String, val doneBytes: Long, val totalBytes: Long, val error: String? = null) {
    val fraction get() = if (totalBytes > 0) doneBytes.toFloat() / totalBytes else 0f
}

/** GGUF models live only on the coordinator: workers receive their tensors over RPC. */
class Models(private val ctx: Context, private val scope: CoroutineScope) {
    val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models").apply { mkdirs() }

    private val _local = MutableStateFlow(scan())
    val local: StateFlow<List<LocalModel>> = _local.asStateFlow()

    private val _transfers = MutableStateFlow<Map<String, Transfer>>(emptyMap())
    val transfers: StateFlow<Map<String, Transfer>> = _transfers.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()

    val busy get() = jobs.values.any { it.isActive }

    fun rescan() { _local.value = scan() }

    private fun scan() = dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf") }
        .orEmpty().sortedBy { it.length() }.map { LocalModel(it) }

    fun delete(m: LocalModel) { m.file.delete(); rescan() }

    /** Resumable download into models/<name>.part, renamed when complete. */
    fun download(url: String, onDone: () -> Unit = {}) {
        val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "model.gguf" }
        if (jobs[name]?.isActive == true) return
        jobs[name] = scope.launch(Dispatchers.IO) {
            val part = File(dir, "$name.part")
            try {
                var have = if (part.exists()) part.length() else 0L
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    if (have > 0) setRequestProperty("Range", "bytes=$have-")
                }
                val code = c.responseCode
                if (code == 200) have = 0 // server ignored Range
                else if (code != 206) error("HTTP $code")
                val total = have + c.contentLengthLong.coerceAtLeast(0)
                c.inputStream.use { input -> copy(input, part, append = have > 0, name, have, total) }
                if (!isActive) return@launch
                part.renameTo(File(dir, name))
                _transfers.update { it - name }
                rescan()
                onDone()
            } catch (e: Exception) {
                _transfers.update { it + (name to Transfer(name, part.length(), it[name]?.totalBytes ?: 0, e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun import(uri: Uri, onDone: () -> Unit = {}) {
        val name = displayName(uri)?.takeIf { it.endsWith(".gguf") } ?: "imported-${System.currentTimeMillis()}.gguf"
        val size = ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        jobs[name] = scope.launch(Dispatchers.IO) {
            val part = File(dir, "$name.part")
            try {
                ctx.contentResolver.openInputStream(uri)!!.use { copy(it, part, append = false, name, 0, size) }
                part.renameTo(File(dir, name))
                _transfers.update { it - name }
                rescan()
                onDone()
            } catch (e: Exception) {
                part.delete()
                _transfers.update { it + (name to Transfer(name, 0, size, e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun cancel(name: String) {
        jobs.remove(name)?.cancel()
        _transfers.update { it - name }
    }

    private fun CoroutineScope.copy(input: InputStream, out: File, append: Boolean, name: String, start: Long, total: Long) {
        var done = start
        var lastPublish = 0L
        java.io.FileOutputStream(out, append).use { os ->
            val buf = ByteArray(1 shl 20)
            while (isActive) {
                val n = input.read(buf)
                if (n < 0) break
                os.write(buf, 0, n)
                done += n
                val now = System.currentTimeMillis()
                if (now - lastPublish > 250) {
                    lastPublish = now
                    _transfers.update { it + (name to Transfer(name, done, total)) }
                }
            }
        }
    }

    private fun displayName(uri: Uri): String? =
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    companion object {
        private const val HF = "https://huggingface.co/Qwen"
        val presets = listOf(
            ModelPreset("Qwen3 0.6B · Q8_0", "$HF/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf", 610, "Smoke test · 1 phone"),
            ModelPreset("Qwen3 1.7B · Q8_0", "$HF/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q8_0.gguf", 1750, "1 phone"),
            ModelPreset("Qwen3 4B · Q4_K_M", "$HF/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf", 2380, "1–2 phones"),
            ModelPreset("Qwen3 8B · Q4_K_M", "$HF/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q4_K_M.gguf", 4800, "2 phones"),
            ModelPreset("Qwen3 14B · Q4_K_M", "$HF/Qwen3-14B-GGUF/resolve/main/Qwen3-14B-Q4_K_M.gguf", 8580, "2–3 phones"),
            ModelPreset("Qwen3 30B-A3B · Q4_K_M", "$HF/Qwen3-30B-A3B-GGUF/resolve/main/Qwen3-30B-A3B-Q4_K_M.gguf", 17700, "MoE · 3–4 phones"),
        )
    }
}
