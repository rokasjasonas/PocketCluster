package com.rokapps.pocketcluster.host

import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Thin wrapper around the `adb` client: device list, port forwards, and the app's TestControl. */
class Adb(private val adb: String = "adb") {

    data class Device(val serial: String, val state: String, val usb: Boolean, val model: String) {
        val emulator get() = serial.startsWith("emulator-")
        val ready get() = state == "device"
    }

    fun run(vararg args: String, timeoutS: Long = 30): Pair<Int, String> {
        val p = ProcessBuilder(listOf(adb) + args).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread { out.append(p.inputStream.bufferedReader().readText()) }.apply { isDaemon = true; start() }
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) { p.destroyForcibly(); return -1 to "timeout: adb ${args.joinToString(" ")}" }
        reader.join(2000)
        return p.exitValue() to out.toString()
    }

    fun devices(): List<Device> = parseDevices(run("devices", "-l").second)

    fun shell(serial: String, cmd: String, timeoutS: Long = 30) = run("-s", serial, "shell", cmd, timeoutS = timeoutS).second

    fun hasApp(serial: String) = shell(serial, "pm path $PKG").contains("package:")

    fun forward(serial: String, local: Int, remote: Int) = run("-s", serial, "forward", "tcp:$local", "tcp:$remote").first == 0

    /** On the phone, 127.0.0.1:[remote] leads to this computer's port [local]. */
    fun reverse(serial: String, remote: Int, local: Int) = run("-s", serial, "reverse", "tcp:$remote", "tcp:$local").first == 0

    fun removeForward(serial: String, local: Int) { run("-s", serial, "forward", "--remove", "tcp:$local") }

    /** CPUs the phone's rpc-server may run on, and all CPUs the phone has (both like "0-7"); null if it isn't running. */
    fun workerCpus(serial: String): Pair<String, String>? {
        val pid = shell(serial, "pidof libggml-rpc-server.so").trim().split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val allowed = shell(serial, "grep Cpus_allowed_list /proc/$pid/status").substringAfter(':').trim()
        val possible = shell(serial, "cat /sys/devices/system/cpu/possible").trim()
        return allowed to possible
    }

    /** CPUs clock-capped right now ([CpuProbe.capped]); null = frequencies unreadable. */
    fun cappedCpus(serial: String): List<Int>? = CpuProbe.capped(CpuProbe.parse(shell(serial, CpuProbe.CMD)))

    /** Screen on (PowerManager "Awake"), not dozing or asleep. */
    fun screenOn(serial: String): Boolean = shell(serial, "dumpsys power").contains("mWakefulness=Awake")

    /** Wakes the phone and brings the app to the front (it then runs in the "top-app" cpuset). */
    fun bringAppToFront(serial: String) {
        shell(serial, "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; am start -n $PKG/.MainActivity")
    }

    fun sendHomeAndSleep(serial: String) { shell(serial, "input keyevent KEYCODE_HOME; input keyevent KEYCODE_SLEEP") }

    /**
     * Keeps the app on screen for as long as the phone is on USB: screen never times out (`svc power
     * stayon usb`), brightness at its minimum, no swipe lock in front of the app. For phones that move
     * the worker along with the app's cgroup (Android 16 / One UI 8): there the worker only keeps the
     * big cores while the app is the top app with the screen on. And for phones that clock-cap their
     * cores with the screen off (Red Magic 6S Pro: A78s at 1.2 of 2.4 GHz).
     */
    fun keepAppOnScreen(serial: String) {
        shell(serial, "svc power stayon usb; settings put system screen_brightness_mode 0; settings put system screen_brightness 1; " +
            "locksettings get-disabled | grep -q true || locksettings set-disabled true; " +
            "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; am start -n $PKG/.MainActivity")
    }

    /** Sends a TestControl command to the app (see app core/TestControl.kt) and returns its JSON reply. */
    fun control(serial: String, cmd: String, arg: String = "_"): JSONObject? {
        require(cmd.none { it == '\'' } && arg.none { it == '\'' })
        val out = shell(serial, "am broadcast -a $PKG.TEST -n $PKG/.core.TestControl --es cmd '$cmd' --es arg '$arg'")
        return parseBroadcast(out)
    }

    companion object {
        const val PKG = "com.rokapps.pocketcluster"

        /** `adb devices -l` → devices; "usb:" marks a USB transport (absent for emulators and Wi-Fi adb). */
        fun parseDevices(out: String): List<Device> = out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("List of devices") && !it.startsWith("*") }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 2) return@mapNotNull null
                val attrs = parts.drop(2).filter { ':' in it }.associate { it.substringBefore(':') to it.substringAfter(':') }
                Device(parts[0], parts[1], "usb" in attrs, attrs["model"] ?: "")
            }.toList()

        /** `Broadcast completed: result=0, data="{...}"` → the JSON (it contains quotes, so cut to the last one). */
        fun parseBroadcast(out: String): JSONObject? {
            val start = out.indexOf("data=\"").takeIf { it >= 0 } ?: return null
            val end = out.lastIndexOf('"').takeIf { it > start + 6 } ?: return null
            return runCatching { JSONObject(out.substring(start + 6, end)) }.getOrNull()
        }
    }
}
