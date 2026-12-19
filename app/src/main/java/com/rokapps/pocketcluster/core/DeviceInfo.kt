package com.rokapps.pocketcluster.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.net.Inet4Address
import java.net.NetworkInterface

object DeviceInfo {
    data class Memory(val availMb: Long, val totalMb: Long)
    data class Address(val iface: String, val ip: String) {
        val label get() = when {
            ip.startsWith("100.") && (iface.startsWith("tun") || iface.startsWith("ts")) -> "Tailscale"
            iface.startsWith("wlan") -> "Wi-Fi"
            iface.startsWith("rndis") || iface.startsWith("usb") -> "USB"
            else -> iface
        }
    }

    /**
     * Battery and heat. [thermal] is PowerManager's status (0 none … 6 shutdown; -1 unknown):
     * from 2 ("moderate") phones start cutting CPU clocks, which slows the whole pool.
     */
    data class Health(
        val batteryPct: Int = -1,
        val charging: Boolean = false,
        val tempC: Double? = null,
        val thermal: Int = -1,
    ) {
        val hot get() = thermal >= THERMAL_MODERATE || (tempC ?: 0.0) >= HOT_C
        val label: String get() = buildList {
            if (batteryPct >= 0) add("$batteryPct%" + if (charging) " charging" else "")
            tempC?.let { add("%.0f°C".format(java.util.Locale.US, it)) }
            thermalName(thermal)?.let { add(it) }
        }.joinToString(" · ")
    }

    const val THERMAL_MODERATE = 2
    const val HOT_C = 42.0

    fun thermalName(status: Int): String? = when (status) {
        1 -> "warm"
        2 -> "throttling"
        3 -> "throttling hard"
        4 -> "critical heat"
        5, 6 -> "overheating"
        else -> null
    }

    fun health(ctx: Context): Health {
        val b = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val thermal = if (Build.VERSION.SDK_INT >= 29)
            runCatching { ctx.getSystemService(PowerManager::class.java).currentThermalStatus }.getOrDefault(-1) else -1
        return Health(
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            tempC = if (temp != Int.MIN_VALUE && temp > 0) temp / 10.0 else null,
            thermal = thermal,
        )
    }

    fun memory(ctx: Context): Memory {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return Memory(mi.availMem / MB, mi.totalMem / MB)
    }

    fun model(): String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        .let { if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else it }

    /** This app's versionName ("0.10.0", or "0.10.0-dev" for a build between tags); shown as "v0.10.0". */
    fun appVersion(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull() ?: "?"

    fun abi(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: "?"

    fun soc(): String = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE

    /** IPv4 addresses other devices can reach this phone on (Wi-Fi, Tailscale, USB tethering). */
    fun addresses(): List<Address> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nif ->
                nif.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .map { Address(nif.name, it.hostAddress!!) }
            }
            // Mobile-data interfaces are useless for a LAN cluster.
            .filterNot { it.iface.startsWith("rmnet") || it.iface.startsWith("ccmni") }
            .sortedBy { if (it.iface.startsWith("wlan")) 0 else 1 }
    }.getOrDefault(emptyList())

    private const val MB = 1024L * 1024L
}
