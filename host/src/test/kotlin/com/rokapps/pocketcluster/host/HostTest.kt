package com.rokapps.pocketcluster.host

import com.rokapps.pocketcluster.core.KvType
import com.rokapps.pocketcluster.core.ModelLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HostTest {
    private val mb = 1024L * 1024
    /** 32 layers of 80 MB, 300 MB output, 500 MB input embedding, KV on every 4th layer (hybrid). */
    private val layout = ModelLayout(
        List(32) { 80 * mb }, 300 * mb, 500 * mb,
        List(32) { if ((it + 1) % 4 == 0) 2048L else 0L }, arch = "qwen35",
    )
    private fun phone(i: Int, avail: Long) = Phone("S$i", "phone$i", 29100 + 2 * i, 29101 + 2 * i, avail, 0, "0.12.0")

    @Test fun `adb devices -l is parsed with usb and emulator flags`() {
        val d = Adb.parseDevices("""
            List of devices attached
            RFCT71F3YLF            device usb:4-2 product:r0sxeea model:SM_S901B device:r0s transport_id:2
            emulator-5560          device product:sdk_gphone64_x86_64 model:sdk_gphone64_x86_64 device:emu64xa transport_id:1
            ABC                    unauthorized usb:3-1 transport_id:3
        """.trimIndent())
        assertEquals(3, d.size)
        assertTrue(d[0].usb && d[0].ready && !d[0].emulator)
        assertEquals("SM_S901B", d[0].model)
        assertTrue(!d[1].usb && d[1].emulator)
        assertFalse(d[2].ready)
    }

    @Test fun `broadcast reply json is extracted`() {
        val o = Adb.parseBroadcast("Broadcasting: Intent { act=x }\nBroadcast completed: result=0, data=\"{\"role\":\"Worker\",\"server\":\"Off\"}\"\n")!!
        assertEquals("Worker", o.getString("role"))
        assertNull(Adb.parseBroadcast("Broadcast completed: result=0"))
    }

    @Test fun `phones only - every layer goes over rpc and this computer holds none`() {
        val hp = HostPlanner.plan(listOf(phone(0, 4000), phone(1, 4000)), layout, 16384, KvType.Q8_0, SplitMode.LAYER, hostAvailMb = 20000, hostLimitMb = 0)
        assertTrue(hp.fits)
        assertEquals(2, hp.plan.shares.size)
        assertTrue(hp.plan.shares.none { it.device.isLocal })
        val a = hp.args
        assertEquals("999", a[a.indexOf("-ngl") + 1])
        assertEquals("127.0.0.1:29101,127.0.0.1:29103", a[a.indexOf("--rpc") + 1])
        assertEquals(32, hp.plan.shares.sumOf { it.layers?.count() ?: 0 })
        assertTrue(hp.plan.shares.last().hasOutput)
    }

    @Test fun `hostMb lets this computer take the first layers on its own CPU`() {
        val hp = HostPlanner.plan(listOf(phone(0, 2500)), layout, 8192, KvType.Q8_0, SplitMode.LAYER, hostAvailMb = 8000, hostLimitMb = 1500)
        assertTrue(hp.plan.directLocal)
        val local = hp.plan.localLayers
        assertTrue(local in 1..31)
        assertEquals((33 - local).toString(), hp.args[hp.args.indexOf("-ngl") + 1])
        assertEquals("127.0.0.1:29101", hp.args[hp.args.indexOf("--rpc") + 1])
    }

    @Test fun `outputOnHost keeps output weight on this computer and off the last phone`() {
        val withOut = layout.copy(outputWeightBytes = 280 * mb)
        val phones = listOf(phone(0, 4000), phone(1, 4000))
        val on = HostPlanner.plan(phones, withOut, 16384, KvType.Q8_0, SplitMode.LAYER, hostAvailMb = 8000, outputOnHost = true)
        val off = HostPlanner.plan(phones, withOut, 16384, KvType.Q8_0, SplitMode.LAYER, hostAvailMb = 8000, outputOnHost = false)
        assertEquals(280L, on.hostOutputMb)
        assertEquals(0L, off.hostOutputMb)
        assertEquals(HostPlanner.OUTPUT_ON_CPU, on.args[on.args.indexOf("-ot") + 1])
        assertFalse("-ot" in off.args)
        assertEquals(280L, off.plan.neededMb - on.plan.neededMb)
        assertTrue(HostPlanner.describe(on).contains("output.weight"))
    }

    @Test fun `with hostMb the output weight comes out of the budget, not on top of it`() {
        val withOut = layout.copy(outputWeightBytes = 280 * mb)
        val phones = listOf(phone(0, 4000), phone(1, 4000))
        val on = HostPlanner.plan(phones, withOut, 16384, KvType.Q8_0, SplitMode.LAYER, hostAvailMb = 8000, hostLimitMb = 1500, outputOnHost = true)
        val off = HostPlanner.plan(phones, withOut, 16384, KvType.Q8_0, SplitMode.LAYER, hostAvailMb = 8000, hostLimitMb = 1500, outputOnHost = false)
        assertEquals(280L, on.hostOutputMb)
        assertEquals(HostPlanner.OUTPUT_ON_CPU, on.args[on.args.indexOf("-ot") + 1])
        val phonesLoad = { hp: HostPlan -> hp.plan.shares.filter { !it.device.isLocal }.sumOf { it.loadMb } }
        assertEquals(280L, phonesLoad(off) - phonesLoad(on)) // the matrix left the phones
        assertTrue("within the budget", on.plan.shares.first { it.device.isLocal }.loadMb + on.hostOutputMb <= 1500)
        assertEquals(0L, HostPlanner.outputOnHost(withOut, 8000, 1200, true)) // budget left < 1 GB
    }

    @Test fun `outputOnHost is skipped for tied output or a short host`() {
        val phones = listOf(phone(0, 4000), phone(1, 4000))
        assertEquals(0L, HostPlanner.outputOnHost(layout, 8000, 0, true)) // tied: outputWeightBytes = 0
        val withOut = layout.copy(outputWeightBytes = 280 * mb)
        assertEquals(0L, HostPlanner.outputOnHost(withOut, 1200, 0, true)) // would leave < 1 GB
        val tensor = HostPlanner.plan(phones, withOut, 16384, KvType.Q8_0, SplitMode.TENSOR, hostAvailMb = 8000, outputOnHost = true)
        assertEquals(SplitMode.TENSOR, tensor.mode)
        assertEquals(0L, tensor.hostOutputMb)
    }

    @Test fun `one phone that is too small does not fit`() {
        val hp = HostPlanner.plan(listOf(phone(0, 2000)), layout, 16384, KvType.Q8_0, SplitMode.LAYER)
        assertFalse(hp.fits)
    }

    @Test fun `tensor mode slices everything across phones in proportion`() {
        val hp = HostPlanner.plan(listOf(phone(0, 4000), phone(1, 2000)), layout, 8192, KvType.Q8_0, SplitMode.TENSOR)
        assertEquals(SplitMode.TENSOR, hp.mode)
        assertEquals(listOf("-sm", "tensor"), hp.args.take(2))
        val loads = hp.plan.shares.map { it.loadMb }
        assertTrue(loads[0] > loads[1])
        assertTrue(hp.fits)
    }

    @Test fun `tensor mode with one phone falls back to layers`() {
        assertEquals(SplitMode.LAYER, HostPlanner.plan(listOf(phone(0, 4000)), layout, 8192, KvType.Q8_0, SplitMode.TENSOR).mode)
    }

    @Test fun `auto splits by layer over usb, tensor only when asked`() {
        assertEquals(SplitMode.LAYER, HostPlanner.plan(listOf(phone(0, 4000), phone(1, 4000)), layout, 8192, KvType.Q8_0, SplitMode.AUTO).mode)
        assertEquals(SplitMode.TENSOR, HostPlanner.plan(listOf(phone(0, 4000), phone(1, 4000)), layout, 8192, KvType.Q8_0, SplitMode.TENSOR).mode)
    }

    @Test fun `tensor comm port is rank 0's forwarded rpc port plus 1000`() {
        val t = HostPlanner.plan(listOf(phone(1, 3000), phone(0, 4000)), layout, 8192, KvType.Q8_0, SplitMode.TENSOR)
        assertEquals(29103 + 1000, HostPlanner.commPort(t))
        assertEquals(null, HostPlanner.commPort(HostPlanner.plan(listOf(phone(0, 4000), phone(1, 4000)), layout, 8192, KvType.Q8_0, SplitMode.LAYER)))
    }

    @Test fun `size labels become parameter counts`() {
        assertEquals(9e9, Models.paramsOf("9B", 1), 1.0)
        assertEquals(35e9, Models.paramsOf("35B-A3B", 1), 1.0)
        assertEquals(8e8, Models.paramsOf("0.8B", 1), 1.0)
        assertEquals(123.0, Models.paramsOf(null, 123), 0.0)
    }

    @Test fun `flags override the properties file and unknown keys are refused`() {
        val f = File.createTempFile("host", ".properties").apply { writeText("ctx=8192\nsplit=tensor\napiKeyFile=~/k\n"); deleteOnExit() }
        val c = Config.load(parseFlags(listOf("--ctx", "4096", "--model=x.gguf")), f)
        assertEquals(4096, c.ctx)
        assertEquals("x.gguf", c.model)
        assertEquals(SplitMode.TENSOR, c.split)
        assertEquals(File(System.getProperty("user.home"), "k"), c.apiKeyFile)
        assertTrue(runCatching { Config.load(mapOf("bogus" to "1"), f) }.isFailure)
    }
}
