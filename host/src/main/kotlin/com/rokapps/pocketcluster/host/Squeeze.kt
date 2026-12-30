package com.rokapps.pocketcluster.host

/**
 * Frees RAM on a worker phone right before a model is planned onto it (`squeeze=true`).
 *
 * Measured on a Pixel 4 (Android 13, idle worker), MemAvailable after each step:
 * `am kill-all` +320 MB, `am compact … full` on the big processes +160 MB (needs compaction switched
 * on and its throttles off, otherwise "Performed: 0"), then a pressure pulse (fill RAM to a floor and
 * let go) +560 MB: Android closes cached apps and moves idle memory into zram on the way down, and
 * that stays free afterwards. Host total 6384 → 7046 MB usable over two phones.
 *
 * The pulse uses `libpcsqueeze.so` from the app's own lib dir (plain C, see scripts/native). It never
 * goes below [floorMb]: with no floor the Pixel's kernel panicked at ~0 MB available, the low-memory
 * killer did not step in for an adj-200 process.
 */
class Squeeze(private val adb: Adb, private val floorMb: Long, private val log: (String) -> Unit) {

    data class Result(val beforeMb: Long, val afterMb: Long, val compacted: Int, val pulse: Pulse?)
    data class Pulse(val beforeMb: Long, val minMb: Long, val heldMb: Long, val reason: String)

    fun run(serial: String): Result? {
        val before = memAvailableMb(serial) ?: return null
        adb.shell(serial, "am kill-all")
        adb.shell(serial, COMPACTION_SETTINGS.joinToString("; ") { "device_config put activity_manager $it" })
        val procs = compactTargets(adb.shell(serial, "ps -A -o PID,UID,RSS,NAME"))
        val modern = modernCompactSyntax(adb.shell(serial, "cmd activity help 2>/dev/null | grep -m1 'compact '"))
        procs.chunked(12).forEach { batch ->
            adb.shell(serial, batch.joinToString("; ") { compactCommand(it, modern) + " >/dev/null 2>&1" }, timeoutS = 120)
        }
        if (modern) adb.shell(serial, "am compact system >/dev/null 2>&1", timeoutS = 120)
        val pulse = libDir(serial)?.let { dir ->
            parsePulse(adb.shell(serial, "${dir}libpcsqueeze.so $floorMb 90", timeoutS = 150))
        }
        Thread.sleep(3000)
        val after = memAvailableMb(serial) ?: before
        return Result(before, after, procs.size, pulse).also {
            log("$serial: squeeze ${it.beforeMb} → ${it.afterMb} MB available" +
                " (compacted ${it.compacted} processes" + when {
                    pulse == null -> ", no pulse helper in the app"
                    pulse.reason == "killed" -> ", pulse ended early by the low-memory killer"
                    else -> ", pulse down to ${pulse.minMb} MB"
                } + ")")
        }
    }

    private fun memAvailableMb(serial: String) = parseMemAvailableMb(adb.shell(serial, "grep MemAvailable /proc/meminfo"))

    /** `/data/app/…/com.rokapps.pocketcluster-…/lib/arm64/` (or x86_64), or null. */
    private fun libDir(serial: String): String? {
        val base = adb.shell(serial, "pm path ${Adb.PKG}").lineSequence().firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")?.trim()?.removeSuffix("base.apk") ?: return null
        return adb.shell(serial, "ls -d ${base}lib/*/libpcsqueeze.so 2>/dev/null").trim().lineSequence().firstOrNull()
            ?.takeIf { it.endsWith("libpcsqueeze.so") }?.removeSuffix("libpcsqueeze.so")
    }

    data class Proc(val pid: Int, val uid: Int, val rssKb: Long, val name: String)

    companion object {
        const val MIN_RSS_KB = 15_000L
        /** App process names (`com.x.y`, `com.x.y:service`); HALs like `…provider@2.7-service` are not app processes. */
        private val APP_PROCESS = Regex("[A-Za-z][\\w]*(\\.[\\w]+)+(:[\\w.]+)?")

        val COMPACTION_SETTINGS = listOf(
            "use_compaction true",
            "compact_throttle_1 0", "compact_throttle_2 0", "compact_throttle_3 0", "compact_throttle_4 0",
            "compact_full_rss_throttle_kb 0", "compact_full_delta_rss_throttle_kb 0",
            "compact_throttle_min_oom_adj -1000",
        )

        /** App processes worth compacting; never our own app, whose status server must stay quick. */
        fun compactTargets(ps: String): List<Proc> = ps.lineSequence().drop(1).mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 4) return@mapNotNull null
            val p = Proc(f[0].toIntOrNull() ?: return@mapNotNull null, f[1].toIntOrNull() ?: return@mapNotNull null,
                f[2].toLongOrNull() ?: return@mapNotNull null, f[3])
            p.takeIf { it.rssKb >= MIN_RSS_KB && APP_PROCESS.matches(it.name) && !it.name.startsWith(Adb.PKG) }
        }.toList()

        /** Android 14+: `compact {some|full} <PROCESS>` (name or pid); Android 13: `compact <name> <uid> [some|full]`. */
        fun modernCompactSyntax(helpLine: String) = helpLine.contains("compact {some|full}") || helpLine.contains("compact [some|full]")

        fun compactCommand(p: Proc, modern: Boolean) =
            if (modern) "am compact full ${p.pid}" else "am compact ${p.name} ${p.uid} full"

        fun parseMemAvailableMb(out: String): Long? =
            Regex("MemAvailable:\\s+(\\d+)\\s*kB").find(out)?.groupValues?.get(1)?.toLongOrNull()?.div(1024)

        /** The helper's summary line; Samsung's low-memory killer may end it early ("Killed"), which is fine. */
        fun parsePulse(out: String): Pulse? {
            val m = Regex("pulse before=(-?\\d+) min=(-?\\d+) held=(\\d+) reason=(\\w+)").find(out)
                ?: return if (Regex("(^|\\s)Killed").containsMatchIn(out)) Pulse(-1, -1, -1, "killed") else null
            val (b, mn, h, r) = m.destructured
            return Pulse(b.toLong(), mn.toLong(), h.toLong(), r)
        }
    }
}
