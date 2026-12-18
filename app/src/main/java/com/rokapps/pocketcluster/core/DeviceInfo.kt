package com.rokapps.pocketcluster.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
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

    fun memory(ctx: Context): Memory {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return Memory(mi.availMem / MB, mi.totalMem / MB)
    }

    fun model(): String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        .let { if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else it }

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
