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

/** A model on disk: one .gguf, or all parts of a split set (llama.cpp is given part 1). */
data class LocalModel(val parts: List<File>) {
    val file: File get() = parts.first()
    val name: String get() = GgufFiles.displayName(file.name)
    val sizeBytes: Long get() = parts.sumOf { it.length() }
    val complete: Boolean get() = GgufFiles.expectedParts(file.name)?.let { it == parts.size } ?: true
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

    private fun scan(): List<LocalModel> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf") }.orEmpty()
            .groupBy { GgufFiles.groupKey(it.name) }
            .map { (_, files) -> LocalModel(files.sortedBy { GgufFiles.partIndex(it.name) ?: 0 }) }
            .filter { GgufFiles.partIndex(it.file.name) in setOf(null, 1) }
            .sortedBy { it.sizeBytes }

    fun delete(m: LocalModel) {
        m.parts.forEach { it.delete() }
        rescan()
    }

    fun isDownloading(name: String) = jobs[name]?.isActive == true

    /**
     * Downloads one model — a single URL, or every part of a split set — in order, each part
     * resumable via a .part file. [expectedBytes] (sum of parts) makes the progress bar honest
     * before later parts have reported their size.
     */
    fun download(urls: List<String>, expectedBytes: Long = 0, onDone: () -> Unit = {}) {
        require(urls.isNotEmpty())
        val names = urls.map { it.substringAfterLast('/').substringBefore('?').ifBlank { "model.gguf" } }
        val key = GgufFiles.displayName(names.first())
        if (isDownloading(key)) return
        jobs[key] = scope.launch(Dispatchers.IO) {
            var doneBefore = 0L
            var total = expectedBytes
            try {
                for ((url, name) in urls.zip(names)) {
                    val target = File(dir, name)
                    if (target.exists()) { doneBefore += target.length(); continue }
                    val part = File(dir, "$name.part")
                    var have = if (part.exists()) part.length() else 0L
                    val c = (URL(url).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 15000
                        readTimeout = 30000
                        if (have > 0) setRequestProperty("Range", "bytes=$have-")
                    }
                    val code = c.responseCode
                    when (code) {
                        200 -> have = 0 // server ignored Range
                        206 -> {}
                        401, 403 -> error("HTTP $code — gated or private model (needs a Hugging Face login)")
                        else -> error("HTTP $code")
                    }
                    if (expectedBytes <= 0) total = maxOf(total, doneBefore + have + c.contentLengthLong.coerceAtLeast(0))
                    c.inputStream.use { input -> copy(input, part, append = have > 0, key, doneBefore, have, total) }
                    if (!isActive) return@launch
                    part.renameTo(target)
                    doneBefore += target.length()
                }
                _transfers.update { it - key }
                rescan()
            } catch (e: Exception) {
                if (!isActive) return@launch
                _transfers.update { it + (key to Transfer(key, it[key]?.doneBytes ?: doneBefore, total, e.message ?: e.javaClass.simpleName)) }
            }
        }.also { it.invokeOnCompletion { onDone() } }
    }

    fun import(uri: Uri, onDone: () -> Unit = {}) {
        val name = displayName(uri)?.takeIf { it.endsWith(".gguf") } ?: "imported-${System.currentTimeMillis()}.gguf"
        val size = ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        jobs[name] = scope.launch(Dispatchers.IO) {
            val part = File(dir, "$name.part")
            try {
                ctx.contentResolver.openInputStream(uri)!!.use { copy(it, part, append = false, name, 0, 0, size) }
                part.renameTo(File(dir, name))
                _transfers.update { it - name }
                rescan()
            } catch (e: Exception) {
                part.delete()
                _transfers.update { it + (name to Transfer(name, 0, size, e.message ?: e.javaClass.simpleName)) }
            }
        }.also { it.invokeOnCompletion { onDone() } }
    }

    fun cancel(name: String) {
        jobs.remove(name)?.cancel()
        _transfers.update { it - name }
    }

    private fun CoroutineScope.copy(
        input: InputStream, out: File, append: Boolean, key: String, before: Long, start: Long, total: Long,
    ) {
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
                    _transfers.update { it + (key to Transfer(key, before + done, total)) }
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
