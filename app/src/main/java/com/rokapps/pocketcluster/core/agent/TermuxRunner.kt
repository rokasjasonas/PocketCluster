package com.rokapps.pocketcluster.core.agent

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs commands inside Termux through its RUN_COMMAND intent, so the agent gets a real Linux
 * userland (bash, coreutils, python, git, openjdk, gradle…) that Android's own sh lacks.
 *
 * Needs: Termux installed (F-Droid/GitHub build), the `com.termux.permission.RUN_COMMAND`
 * runtime permission granted to this app, and `allow-external-apps=true` in
 * ~/.termux/termux.properties. Results come back through a PendingIntent broadcast carrying
 * Termux's result bundle (stdout/stderr are cut at ~100 KB by Termux).
 */
class TermuxRunner(private val ctx: Context) : TermuxTools.Exec {
    data class Result(val exitCode: Int, val stdout: String, val stderr: String, val err: Int = -1, val errmsg: String = "")

    val installed: Boolean
        get() = runCatching { ctx.packageManager.getPackageInfo(PACKAGE, 0); true }.getOrDefault(false)

    val permitted: Boolean
        get() = ContextCompat.checkSelfPermission(ctx, PERMISSION) == PackageManager.PERMISSION_GRANTED

    private val ids = AtomicInteger((System.currentTimeMillis() % 100_000).toInt())

    @Volatile private var probedAt = 0L

    /**
     * When Termux refuses a command (allow-external-apps not set, Termux never opened) it only posts
     * its own notification and never answers, so a 30-minute build would wait 30 minutes to fail.
     * A trivial command first, at most every few minutes, turns that into a quick, clear error.
     */
    private suspend fun probe(): String? {
        if (System.currentTimeMillis() - probedAt < PROBE_VALID_MS) return null
        val r = send("true", null, 5, waitMs = 12_000)
            ?: return "Termux did not answer. Open Termux once and run: $SETUP_COMMAND"
        if (r.err != -1) return r.errmsg.ifEmpty { "Termux refused the command (err ${r.err}). Run in Termux: $SETUP_COMMAND" }
        probedAt = System.currentTimeMillis()
        return null
    }

    /** Runs `bash -lc <command>` in Termux's home. [stdin] is passed as the command's standard input. */
    override suspend fun exec(command: String, stdin: String?, timeoutSec: Int): TermuxTools.ExecResult {
        check(installed) { "Termux is not installed" }
        check(permitted) { "PocketCluster does not have the Termux RUN_COMMAND permission (Agent → Setup → Shell)" }
        probe()?.let { return TermuxTools.ExecResult(-1, "", "", it) }
        val r = send(command, stdin, timeoutSec, waitMs = (timeoutSec + 20) * 1000L)
            ?: return TermuxTools.ExecResult(124, "", "", "Termux did not answer within ${timeoutSec + 20}s.")
        // err != RESULT_OK (-1): Termux refused to run it.
        if (r.err != -1) { probedAt = 0; return TermuxTools.ExecResult(r.exitCode, r.stdout, r.stderr, r.errmsg.ifEmpty { "Termux error ${r.err}" }) }
        return TermuxTools.ExecResult(r.exitCode, r.stdout, r.stderr)
    }

    private suspend fun send(command: String, stdin: String?, timeoutSec: Int, waitMs: Long): Result? {
        val id = ids.incrementAndGet()
        val done = CompletableDeferred<Result>()
        pending[id] = done
        // Explicit, manifest-declared receiver: a dynamically registered one never got Termux's reply.
        val reply = Intent(ctx, TermuxResultReceiver::class.java).putExtra("id", id)
        val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(ctx, id, reply, flags)
        val intent = Intent(ACTION).setClassName(PACKAGE, SERVICE)
            .putExtra(EXTRA_PATH, "$PREFIX/bin/bash")
            .putExtra(EXTRA_ARGUMENTS, arrayOf("-lc", "timeout -k 5 $timeoutSec bash -c ${TermuxTools.q(command)}"))
            .putExtra(EXTRA_WORKDIR, HOME)
            .putExtra(EXTRA_BACKGROUND, true)
            .putExtra(EXTRA_PENDING_INTENT, pi)
        if (stdin != null) intent.putExtra(EXTRA_STDIN, stdin)
        try {
            runCatching { ctx.startService(intent) }.getOrElse {
                // Background start restrictions: a foreground-service start is allowed for Termux's service.
                ContextCompat.startForegroundService(ctx, intent)
            }
        } catch (e: Exception) {
            pending.remove(id)
            throw IllegalStateException("could not reach Termux: ${e.message}", e)
        }
        val r = withTimeoutOrNull(waitMs) { done.await() }
        pending.remove(id)
        return r
    }

    /** Receives Termux's reply (the PendingIntent above) and completes the waiting call. */
    class TermuxResultReceiver : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val id = intent.getIntExtra("id", -1)
            val b = intent.getBundleExtra("result")
            pending.remove(id)?.complete(
                if (b == null) Result(-1, "", "", 1, "Termux returned no result")
                else Result(
                    exitCode = b.getInt("exitCode", -1),
                    stdout = b.getString("stdout").orEmpty(),
                    stderr = b.getString("stderr").orEmpty(),
                    err = b.getInt("err", -1),
                    errmsg = b.getString("errmsg").orEmpty(),
                )
            )
        }
    }

    companion object {
        private val pending = ConcurrentHashMap<Int, CompletableDeferred<Result>>()
        const val PACKAGE = "com.termux"
        private const val PROBE_VALID_MS = 5 * 60_000L
        const val PERMISSION = "com.termux.permission.RUN_COMMAND"
        private const val SERVICE = "com.termux.app.RunCommandService"
        private const val ACTION = "com.termux.RUN_COMMAND"
        private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
        private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val EXTRA_STDIN = "com.termux.RUN_COMMAND_STDIN"
        private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
        const val PREFIX = "/data/data/com.termux/files/usr"
        const val HOME = "/data/data/com.termux/files/home"

        /** What the user types in Termux once. */
        const val SETUP_COMMAND = "mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings"
        const val DEV_TOOLS_COMMAND = "pkg install -y git python openjdk-17 gradle aapt2 apksigner d8 zip unzip"
    }
}
