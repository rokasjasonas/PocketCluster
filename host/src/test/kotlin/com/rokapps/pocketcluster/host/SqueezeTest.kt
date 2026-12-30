package com.rokapps.pocketcluster.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SqueezeTest {
    @Test fun compactTargetsKeepsBigAppProcessesOnly() {
        val ps = """
            PID   UID      RSS NAME
            1885  1000  325634 system_server
            2752 10136  441947 com.google.android.gms
            2402 10071  109110 com.android.systemui
            3001 10200   90000 com.rokapps.pocketcluster
            3002 10200   88000 com.rokapps.pocketcluster:svc
            4000 10300    9000 com.example.tiny
            1074  1047  114215 android.hardware.camera.provider@2.7-service-google
            5000 10301   20000 com.evil;reboot
            715   1000   43907 surfaceflinger
        """.trimIndent()
        val t = Squeeze.compactTargets(ps)
        assertEquals(listOf("com.google.android.gms", "com.android.systemui"), t.map { it.name })
        assertEquals(10136, t[0].uid)
        assertEquals(2752, t[0].pid)
    }

    @Test fun compactSyntaxFollowsTheAndroidVersion() {
        val p = Squeeze.Proc(2752, 10136, 441947, "com.google.android.gms")
        // Android 15 (Galaxy S22)
        assertTrue(Squeeze.modernCompactSyntax("  compact {some|full} <PROCESS>"))
        assertEquals("am compact full 2752", Squeeze.compactCommand(p, true))
        // Android 13 (Pixel 4)
        assertFalse(Squeeze.modernCompactSyntax("  compact <process_name> <Package UID> [some|full]"))
        assertEquals("am compact com.google.android.gms 10136 full", Squeeze.compactCommand(p, false))
    }

    @Test fun parsesPulseAndMeminfo() {
        assertEquals(Squeeze.Pulse(3612, 398, 3200, "floor"), Squeeze.parsePulse("pulse before=3612 min=398 held=3200 reason=floor\n"))
        assertNull(Squeeze.parsePulse("/system/bin/sh: libpcsqueeze.so: not found"))
        assertEquals("killed", Squeeze.parsePulse("Killed \n")?.reason)
        assertEquals(4078L, Squeeze.parseMemAvailableMb("MemAvailable:    4176364 kB\n"))
        assertNull(Squeeze.parseMemAvailableMb("grep: /proc/meminfo: Permission denied"))
    }

    @Test fun squeezeIsOnByDefaultWithAFloor() {
        val c = Config.load(emptyMap(), java.io.File("/nonexistent/host.properties"))
        assertTrue(c.squeeze)
        assertEquals(400L, c.squeezeFloorMb)
        val off = Config.load(mapOf("squeeze" to "false", "squeezeFloorMb" to "600"), java.io.File("/nonexistent/host.properties"))
        assertFalse(off.squeeze)
        assertEquals(600L, off.squeezeFloorMb)
    }
}
