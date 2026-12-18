package com.rokapps.pocketcluster.core

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import kotlin.coroutines.resume

/**
 * "Free up RAM": closes other apps' background processes so this phone has more to lend.
 *
 * - Android 13 and older: ActivityManager.killBackgroundProcesses() for every installed package.
 * - Android 14+: that call only affects the caller's own app, so the shell's `am kill-all` is run
 *   through Shizuku (which holds shell privileges once started via wireless debugging / adb).
 *   Shizuku also gets used on older versions when it is available, because kill-all is thorough.
 *
 * Only background (cached / not visible) processes are affected; foreground apps, the launcher and
 * apps with foreground services survive, and closed apps start again normally when opened.
 */
object RamCleaner {

    sealed interface Method {
        data object Shizuku : Method
        data object Direct : Method
        /** Shizuku is running but this app has not been allowed to use it yet. */
        data object ShizukuNeedsPermission : Method
        /** Android 14+ without a running Shizuku. */
        data object NeedsShizuku : Method
    }

    data class Result(val beforeMb: Long, val afterMb: Long, val method: Method, val closedApps: Int) {
        val freedMb get() = (afterMb - beforeMb).coerceAtLeast(0)
    }

    fun method(): Method = when {
        shizukuRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> Method.Shizuku
        shizukuRunning() -> Method.ShizukuNeedsPermission
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU -> Method.Direct
        else -> Method.NeedsShizuku
    }

    private fun shizukuRunning() = runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false)

    /** Asks Shizuku for permission; resumes with whether it was granted. */
    suspend fun requestShizukuPermission(): Boolean = suspendCancellableCoroutine { cont ->
        val code = 4711
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != code) return
                Shizuku.removeRequestPermissionResultListener(this)
                if (cont.isActive) cont.resume(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        Shizuku.addRequestPermissionResultListener(listener)
        cont.invokeOnCancellation { Shizuku.removeRequestPermissionResultListener(listener) }
        Shizuku.requestPermission(code)
    }

    suspend fun free(ctx: Context): Result = withContext(Dispatchers.IO) {
        val before = DeviceInfo.memory(ctx).availMb
        val method = method()
        val closed = when (method) {
            Method.Shizuku -> { shell("am", "kill-all"); -1 }
            Method.Direct -> killDirect(ctx)
            else -> 0
        }
        // Kills are asynchronous: give the system a moment to reclaim the memory.
        var after = before
        repeat(6) {
            delay(500)
            after = maxOf(after, DeviceInfo.memory(ctx).availMb)
        }
        Result(before, after, method, closed)
    }

    @Suppress("DEPRECATION")
    private fun killDirect(ctx: Context): Int {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val packages = ctx.packageManager.getInstalledPackages(0).map { it.packageName }
            .filter { it != ctx.packageName }
        packages.forEach { runCatching { am.killBackgroundProcesses(it) } }
        return packages.size
    }

    /**
     * Shizuku.newProcess is private in API 13 (the recommended route is a bound UserService), but
     * for one fire-and-forget shell command reflection is far simpler and stable across 13.x.
     */
    private fun shell(vararg cmd: String): Int {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
        ).apply { isAccessible = true }
        val p = m.invoke(null, cmd, null, null) as ShizukuRemoteProcess
        return p.waitFor()
    }
}
