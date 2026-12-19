package com.rokapps.pocketcluster.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** The llama.cpp executables, shipped as lib*.so so they live in the (executable) nativeLibraryDir. */
object NativeBinaries {
    fun dir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)
    fun server(ctx: Context) = File(dir(ctx), "libllama-server.so")
    fun rpcServer(ctx: Context) = File(dir(ctx), "libggml-rpc-server.so")
    fun rpcCacheDir(ctx: Context) = File(ctx.filesDir, "cache")

    fun env(ctx: Context): Map<String, String> = mapOf(
        // The executables link libllama.so, libggml*.so and libc++_shared.so from the same dir;
        // ggml also dlopen()s the best libggml-cpu-<variant>.so from the executable's dir.
        "LD_LIBRARY_PATH" to dir(ctx).path,
        // rpc-server -c refuses to start without a writable cache dir ($HOME is unset for apps).
        "HOME" to ctx.filesDir.path,
        "LLAMA_CACHE" to rpcCacheDir(ctx).path,
        "TMPDIR" to ctx.cacheDir.path,
    )
}

/** One child process with its merged stdout/stderr kept as a bounded log. */
class NativeProcess(val label: String, private val scope: CoroutineScope) {

    sealed interface State {
        data object Stopped : State
        data object Running : State
        data class Exited(val code: Int) : State
    }

    private val _state = MutableStateFlow<State>(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    @Volatile private var process: Process? = null
    @Volatile private var stopping = false

    val isAlive: Boolean get() = process?.isAlive == true

    /** OS pid of the running process, or -1. */
    val pid: Int get() = process?.let { pidOf(it) } ?: -1

    /**
     * [extraEnv] is added to [NativeBinaries.env]. Lines for which [keepInLog] is false are still
     * passed to [onLine] but not shown (rpc-server's debug output is mostly connection chatter).
     */
    fun start(
        ctx: Context, command: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        keepInLog: (String) -> Boolean = { true },
        onLine: (String) -> Unit = {},
    ) {
        check(!isAlive) { "$label already running" }
        stopping = false
        _log.value = listOf("$ " + command.joinToString(" ") { if (' ' in it) "'$it'" else it })
        val pb = ProcessBuilder(command)
            .directory(ctx.filesDir)
            .redirectErrorStream(true)
        pb.environment().putAll(NativeBinaries.env(ctx) + extraEnv)
        val p = pb.start()
        process = p
        PidFile.add(ctx, pidOf(p))
        _state.value = State.Running
        scope.launch(Dispatchers.IO) {
            // stop() destroys the process, which closes its pipe under a blocked readLine():
            // that is an InterruptedIOException, i.e. end of output, not an error. Uncaught it
            // crashed the whole app on "Stop server".
            try {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (keepInLog(line)) append(line)
                        runCatching { onLine(line) }
                    }
                }
            } catch (_: java.io.IOException) {
            }
            val code = p.waitFor()
            PidFile.remove(ctx, pidOf(p))
            if (process === p) {
                process = null
                append(if (stopping) "[stopped]" else "[exited with code $code]")
                _state.value = if (stopping) State.Stopped else State.Exited(code)
            }
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        val p = process ?: return@withContext
        stopping = true
        p.destroy() // SIGTERM: llama-server shuts down cleanly
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly().waitFor()
    }

    fun append(line: String) = _log.update { (it + line).takeLast(MAX_LINES) }

    private fun pidOf(p: Process): Int =
        runCatching { p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(p) }
            .getOrDefault(-1)

    companion object { const val MAX_LINES = 600 }
}

/**
 * Children are not always killed with the app (e.g. after a crash), and a leftover llama-server
 * keeps the port and the RAM. PIDs are recorded so the next start can kill strays.
 */
object PidFile {
    private fun file(ctx: Context) = File(ctx.filesDir, "children.pid")

    @Synchronized fun add(ctx: Context, pid: Int) {
        if (pid > 0) file(ctx).appendText("$pid\n")
    }

    @Synchronized fun remove(ctx: Context, pid: Int) {
        val f = file(ctx)
        if (!f.exists()) return
        f.writeText(f.readLines().filter { it.isNotBlank() && it.trim() != pid.toString() }.joinToString("") { "$it\n" })
    }

    /** Kills processes left over from a previous app process. Only our own binaries are killed. */
    @Synchronized fun killStrays(ctx: Context) {
        val f = file(ctx)
        if (!f.exists()) return
        f.readLines().mapNotNull { it.trim().toIntOrNull() }.forEach { pid ->
            val cmd = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull() ?: return@forEach
            if ("libllama-server.so" in cmd || "libggml-rpc-server.so" in cmd) {
                android.os.Process.killProcess(pid)
            }
        }
        f.delete()
    }
}
