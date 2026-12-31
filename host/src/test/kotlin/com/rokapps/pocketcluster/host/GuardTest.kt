package com.rokapps.pocketcluster.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GuardTest {
    private fun r(name: String, t: Double, pct: Int = 100, charging: Boolean = true, thermal: Int = 0) =
        Guard.Reading(name, pct, charging, t, thermal)

    @Test fun holdsAtHotAndReleasesOnlyBelowResume() {
        val g = Guard(hotC = 43.0, resumeC = 39.0)
        assertNull(g.update(listOf(r("S22", 40.0), r("Pixel", 30.0))))
        assertNull(g.holding)
        val c = g.update(listOf(r("S22", 43.2), r("Pixel", 30.0)))!!
        assertTrue(c.hold)
        assertEquals("S22 43.2°C", g.holding)
        // Between resume and hot: still holding (hysteresis), no change reported.
        assertNull(g.update(listOf(r("S22", 41.0), r("Pixel", 30.0))))
        assertNotNull(g.holding)
        val back = g.update(listOf(r("S22", 39.0), r("Pixel", 30.0)))!!
        assertTrue(!back.hold)
        assertNull(g.holding)
    }

    @Test fun severeThermalStatusHoldsEvenWhenBatteryIsCool() {
        val g = Guard()
        g.update(listOf(r("S22", 35.0, thermal = 3)))
        assertEquals("S22 35.0°C, thermal status 3", g.holding)
        // Moderate (2) keeps holding; only below moderate and under resume releases.
        g.update(listOf(r("S22", 35.0, thermal = 2)))
        assertNotNull(g.holding)
        g.update(listOf(r("S22", 35.0, thermal = 1)))
        assertNull(g.holding)
    }

    @Test fun lowBatteryGoesByLevelBecauseTheChargingFlagFlickers() {
        val g = Guard(lowPct = 15, resumePct = 25)
        g.update(listOf(r("Pixel", 30.0, pct = 16, charging = false)))
        assertNull(g.holding)
        g.update(listOf(r("Pixel", 30.0, pct = 12, charging = true)))
        assertEquals("Pixel battery 12%", g.holding)
        // A "charging" blip doesn't release it; only the level does.
        g.update(listOf(r("Pixel", 30.0, pct = 20, charging = true)))
        assertNotNull(g.holding)
        g.update(listOf(r("Pixel", 30.0, pct = 25, charging = false)))
        assertNull(g.holding)
    }

    @Test fun missingReadingsAreIgnoredAndUnplannedPhonesForgotten() {
        val g = Guard()
        g.update(listOf(Guard.Reading.of("Old", JSONObject())))
        assertNull(g.holding)
        g.update(listOf(r("Gone", 50.0)))
        assertNotNull(g.holding)
        g.update(listOf(r("Other", 30.0)))
        assertNull(g.holding)
        val s = Guard.Reading.of("S22", JSONObject("""{"batteryPct":80,"charging":false,"tempC":41.5,"thermal":1}"""))
        assertEquals(Guard.Reading("S22", 80, false, 41.5, 1), s)
    }

    @Test fun chargeLimitOnlyTouchesPhonesThatHaveTheSetting() {
        var put = 0
        assertEquals(ChargeLimit.Result.ENABLED, ChargeLimit.decide("0") { put++ })
        assertEquals(ChargeLimit.Result.ALREADY_ON, ChargeLimit.decide("1") { put++ })
        assertEquals(ChargeLimit.Result.UNSUPPORTED, ChargeLimit.decide("null") { put++ })
        // One UI 8: 3 = "basic" (100 %, recharge at 95) is the default mode; it becomes 1 (80 %).
        assertEquals(ChargeLimit.Result.ENABLED, ChargeLimit.decide("3") { put++ })
        assertEquals(2, put)
    }

    @Test fun assumedPhonesForDryRunPlans() {
        val p = assumedPhones("3700, 9000")
        assertEquals(listOf(3700L, 9000L), p.map { it.availMb })
        assertEquals(2, p.map { it.endpoint }.toSet().size)
        assertTrue(runCatching { assumedPhones("3700,lots") }.isFailure)
    }

    @Test fun configDefaultsAndProxyPort() {
        val none = File.createTempFile("host", ".properties").apply { deleteOnExit() }
        val d = Config.load(emptyMap(), none)
        assertTrue(d.guard && d.chargeLimit && d.proxied)
        assertEquals(43.0, d.guardHotC, 0.0)
        assertEquals(d.port + 1, d.serverPort)
        val off = Config.load(mapOf("guard" to "false", "guardHotC" to "45"), none)
        assertEquals(off.port, off.serverPort)
        assertEquals(45.0, off.guardHotC, 0.0)
    }

    @Test fun redMagicVoltageSensorIsNotHeat() {
        // Real dump: PowerManager said status 3 at 22 °C because vbat (type 6) is flagged status 3.
        val dump = javaClass.getResource("/thermalservice-redmagic6spro.txt")!!.readText()
        val sensors = ThermalDump.parse(dump)
        assertTrue(sensors.any { it.name == "vbat" && it.type == 6 && it.status == 3 })
        assertTrue(sensors.any { it.name == "CPU7" && it.type == 0 })
        assertEquals(0, ThermalDump.heatStatus(sensors))
        assertTrue(ThermalDump.others(sensors, 3).startsWith("vbat "))
    }

    @Test fun hotSkinSensorStillCounts() {
        val dump = """
            Current temperatures from HAL:
            	Temperature{mValue=4.185, mType=6, mName=vbat, mStatus=3}
            	Temperature{mValue=47.5, mType=3, mName=skin, mStatus=2}
            Current cooling devices from HAL:
        """.trimIndent()
        assertEquals(2, ThermalDump.heatStatus(ThermalDump.parse(dump)))
        assertNull(ThermalDump.heatStatus(ThermalDump.parse("no HAL here")))
    }
}
