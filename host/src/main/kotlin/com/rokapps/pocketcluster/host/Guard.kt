package com.rokapps.pocketcluster.host

import org.json.JSONObject

/**
 * Battery and heat guard for phones that work plugged in for days.
 *
 * A phone that is too hot or nearly flat makes the whole pool slow (throttled cores) or kills the
 * running request (a worker that dies mid-token). The host can't cool a phone, but it can stop
 * giving it new work: while any planned phone is past a limit, new requests wait at the API proxy
 * ([ApiProxy]) until every phone is back under the resume limit. A request already running is
 * left to finish: cutting it would waste the minutes the phones already spent on its prompt.
 *
 * Limits use hysteresis (hold at [hotC], release at [resumeC]) so a phone hovering at the limit
 * doesn't flip the gate every poll.
 */
class Guard(
    val hotC: Double = 43.0,
    val resumeC: Double = 39.0,
    val lowPct: Int = 15,
    val resumePct: Int = 25,
) {
    /** One phone's reading from the app's /status (missing values are -1 / NaN and are ignored). */
    data class Reading(val name: String, val pct: Int, val charging: Boolean, val tempC: Double, val thermal: Int) {
        companion object {
            fun of(name: String, s: JSONObject) = Reading(
                name, s.optInt("batteryPct", -1), s.optBoolean("charging"), s.optDouble("tempC"), s.optInt("thermal", -1),
            )
        }
    }

    private val hot = HashSet<String>()
    private val flat = HashSet<String>()
    @Volatile private var reason: String? = null

    /** Why new requests must wait now, or null. Read by the proxy thread. */
    val holding: String? get() = reason

    /**
     * Feeds the latest readings; returns the new hold reason when it changed (for the log), else
     * null. Pure apart from the hysteresis state, see GuardTest.
     */
    fun update(readings: List<Reading>): Change? {
        for (r in readings) {
            val t = r.tempC
            // PowerManager thermal status 3 = severe: the phone is already cutting clocks hard.
            val overheated = (!t.isNaN() && t >= hotC) || r.thermal >= THERMAL_SEVERE
            val cooled = (t.isNaN() || t <= resumeC) && r.thermal < THERMAL_MODERATE
            if (overheated) hot += r.name else if (cooled) hot -= r.name

            // Level only: on a 500 mA USB 2 port under load the charging flag flickers (CHARGING and
            // NOT_CHARGING alternate) while the level falls, so it can't tell a draining phone apart.
            val low = r.pct in 0..lowPct
            val recovered = r.pct < 0 || r.pct >= resumePct
            if (low) flat += r.name else if (recovered) flat -= r.name
        }
        val names = readings.map { it.name }.toSet()
        hot.retainAll(names); flat.retainAll(names)
        val byName = readings.associateBy { it.name }
        val parts = hot.sorted().map { n -> byName[n]?.let { "${n} ${label(it)}" } ?: n } +
            flat.sorted().map { n -> byName[n]?.let { "${n} battery ${it.pct}%" } ?: n }
        val next = parts.takeIf { it.isNotEmpty() }?.joinToString("; ")
        val wasHolding = reason != null
        reason = next
        return when {
            next != null && !wasHolding -> Change(true, next)
            next == null && wasHolding -> Change(false, "all phones back under ${resumeC.fmt()}°C with battery to spare")
            else -> null
        }
    }

    /** Forgets every phone (the plan changed). */
    fun reset() { hot.clear(); flat.clear(); reason = null }

    data class Change(val hold: Boolean, val message: String)

    private fun label(r: Reading) = buildList {
        if (!r.tempC.isNaN()) add("${r.tempC.fmt()}°C")
        if (r.thermal >= THERMAL_MODERATE) add("thermal status ${r.thermal}")
    }.joinToString(", ").ifEmpty { "hot" }

    companion object {
        const val THERMAL_MODERATE = 2
        const val THERMAL_SEVERE = 3
        private fun Double.fmt() = "%.1f".format(java.util.Locale.US, this)
    }
}

/**
 * Stops charging at a level that spares the battery, on phones whose own setting adb may switch.
 *
 * Phones in a cluster sit on USB at 100 % for weeks, warm: the worst case for a lithium cell.
 * Samsung's "Protect battery" (`settings global protect_battery`) is writable from adb: mode 1 holds
 * at 80 % (`battery_protection_threshold`); a full S22 (One UI 7) and S22+ (One UI 8) both went from
 * "full" to "not charging" while staying on USB power. Pixels
 * (Android 13) keep their charge limit in root-only sysfs, so they are only reported.
 */
object ChargeLimit {
    enum class Result { ENABLED, ALREADY_ON, UNSUPPORTED }

    fun apply(adb: Adb, serial: String): Result {
        val cur = adb.shell(serial, "settings get global protect_battery").trim()
        return decide(cur) { adb.shell(serial, "settings put global protect_battery 1") }
    }

    /**
     * [current] is the setting as `settings get` prints it ("null" when the phone has no such setting).
     * One UI 7 (Android 15) has 0 = off / 1 = on (holds at 80 %); One UI 8 (Android 16) made it a mode
     * where 3 = "basic" (charge to 100 %, recharge at 95 %) is the default and 1 still holds at 80 %:
     * a Galaxy S22+ at 100 % on mode 3 went to "not charging" after `put 1`. Any other mode → 1.
     */
    fun decide(current: String, enable: () -> Unit): Result = when {
        current == "1" -> Result.ALREADY_ON
        current.toIntOrNull() != null -> { enable(); Result.ENABLED }
        else -> Result.UNSUPPORTED
    }
}

/**
 * Which sensor raised a phone's thermal status, from `dumpsys thermalservice`.
 *
 * PowerManager's status is the worst status of ANY thermal-HAL sensor, and not all of them are
 * temperatures. A Red Magic 6S Pro (Android 11) reported status 3 "severe" at 22 °C: the culprit was
 * `vbat` (type 6, battery-current-limit voltage) at a normal 4.19 V flagged status 3, while every CPU,
 * GPU, battery and skin sensor was at status 0. The guard would hold the whole cluster forever. So when
 * a phone reports status ≥ 2, the host reads the HAL sensors and goes by the temperature ones.
 */
object ThermalDump {
    data class Sensor(val name: String, val type: Int, val value: Double, val status: Int)

    /** android.os.Temperature types that are temperatures (CPU, GPU, battery, skin, NPU). */
    private val HEAT_TYPES = setOf(0, 1, 2, 3, 9)
    private val LINE = Regex("""Temperature\{mValue=(-?[\d.]+), mType=(\d+), mName=([^,]+), mStatus=(\d+)\}""")

    /** Sensors under "Current temperatures from HAL" (live values; the cached list above can be stale). */
    fun parse(dump: String): List<Sensor> {
        val live = dump.substringAfter("Current temperatures from HAL", "").substringBefore("Current cooling devices")
        return LINE.findAll(live).map { m ->
            val (v, t, n, s) = m.destructured
            Sensor(n.trim(), t.toInt(), v.toDouble(), s.toInt())
        }.toList()
    }

    /** Worst status among temperature sensors, or null when the dump has none (keep the phone's own). */
    fun heatStatus(sensors: List<Sensor>): Int? = sensors.filter { it.type in HEAT_TYPES }.maxOfOrNull { it.status }

    /** Non-temperature sensors at or above [min], e.g. "vbat 4.185 (status 3)". */
    fun others(sensors: List<Sensor>, min: Int) =
        sensors.filter { it.type !in HEAT_TYPES && it.status >= min }.joinToString { "${it.name} ${it.value} (status ${it.status})" }
}
