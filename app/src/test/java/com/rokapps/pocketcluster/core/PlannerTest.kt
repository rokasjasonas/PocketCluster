package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    private val gb = 1024L * 1024 * 1024
    private fun local(avail: Long) = Planner.Device("me", "127.0.0.1:50053", avail, isLocal = true)
    private fun worker(n: Int, avail: Long) = Planner.Device("w$n", "10.0.0.$n:50052", avail, isLocal = false)

    @Test fun `tiny model fits on one phone`() {
        val plan = Planner.plan(listOf(local(3000)), 640L * 1024 * 1024, ctx = 4096)
        assertTrue(plan.fits)
        assertEquals("127.0.0.1:50053", plan.rpcList)
    }

    @Test fun `30B-A3B needs about four 8 GB phones`() {
        val model = 18_556_685_824L
        val three = Planner.plan(listOf(local(6000), worker(1, 6000), worker(2, 6000)), model, 4096)
        assertFalse(three.fits)
        val four = Planner.plan(listOf(local(6000), worker(1, 6000), worker(2, 6000), worker(3, 6000)), model, 4096)
        assertTrue(four.fits)
    }

    @Test fun `split is proportional to what each phone can lend, coordinator first`() {
        val plan = Planner.plan(listOf(local(4000), worker(1, 8000)), 2 * gb, 2048)
        assertEquals("127.0.0.1:50053,10.0.0.1:50052", plan.rpcList)
        val (me, w) = plan.shares
        assertEquals(Planner.usableMb(4000, true), me.usableMb)
        assertEquals(Planner.usableMb(8000, false), w.usableMb)
        assertEquals("${me.usableMb},${w.usableMb}", plan.tensorSplit)
        assertEquals(1.0, plan.shares.sumOf { it.fraction }, 1e-9)
    }

    @Test fun `phones with nothing to lend are left out`() {
        val plan = Planner.plan(listOf(local(4000), worker(1, 200)), gb, 2048)
        assertEquals(1, plan.shares.size)
    }

    @Test fun `a RAM limit caps a phone's share`() {
        val capped = Planner.Device("w1", "10.0.0.1:28052", 8000, isLocal = false, limitMb = 1000)
        val plan = Planner.plan(listOf(local(4000), capped), gb, 2048)
        assertEquals(1000, plan.shares[1].usableMb)
        assertTrue(capped.limited)
    }

    @Test fun `a limit above what the phone can lend changes nothing`() {
        val d = Planner.Device("w1", "x", 4000, isLocal = false, limitMb = 100_000)
        assertEquals(Planner.usableMb(4000, false), d.usableMb)
        assertFalse(d.limited)
    }

    @Test fun `the stricter of owner limit and coordinator cap wins`() {
        assertEquals(1500, Planner.combineLimits(2000, 1500))
        assertEquals(2000, Planner.combineLimits(2000, 0))
        assertEquals(0, Planner.combineLimits(0, 0))
    }
}

class ExactPlannerTest {
    private val mb = 1024L * 1024

    /** 28 equal layers of 20 MB, 2 KV heads... roughly Qwen3 0.6B Q8 shaped. */
    private fun layout(n: Int = 28, layerMb: Long = 15, outMb: Long = 155, inMb: Long = 155) = ModelLayout(
        layerBytes = List(n) { layerMb * mb }, outputBytes = outMb * mb, inputBytes = inMb * mb,
        kvElemsPerToken = List(n) { 2048L }, vocabSize = 151936, arch = "qwen3",
    )

    private fun local(avail: Long, limit: Long = 0) = Planner.Device("me", "127.0.0.1:28053", avail, true, limit)
    private fun worker(i: Int, avail: Long, limit: Long = 0) = Planner.Device("w$i", "10.0.0.$i:28052", avail, false, limit)

    /** What llama.cpp b13468 does with --tensor-split (float math, upper_bound), per layer, plus the output layer. */
    private fun llamaAssign(weights: List<Long>, nLayer: Int): List<Int> {
        val splits = FloatArray(weights.size)
        var sum = 0f
        weights.forEachIndexed { i, w -> sum += w.toFloat(); splits[i] = sum }
        for (i in splits.indices) splits[i] = splits[i] / sum
        val act = nLayer + 1
        return (0..nLayer).map { il ->
            val v = il.toFloat() / act
            splits.indexOfFirst { it > v }.let { if (it < 0) splits.size else it }
        }
    }

    private fun assertMatchesLlama(plan: Planner.Plan, n: Int) {
        val dev = llamaAssign(plan.shares.map { it.weight }, n)
        plan.shares.forEachIndexed { j, s ->
            val mine = (0 until n).filter { dev[it] == j }
            assertEquals("device $j layers", s.layers?.toList() ?: emptyList<Int>(), mine)
        }
        assertEquals("output on last device", plan.shares.size - 1, dev[n])
    }

    @Test fun `weights reproduce the planned layer assignment in llama_cpp`() {
        for (n in listOf(1, 2, 7, 28, 48, 61, 94)) {
            for (avails in listOf(listOf(3000L, 3000L), listOf(2500L, 6000L, 1200L), listOf(8000L, 900L, 900L, 5000L))) {
                val devices = avails.mapIndexed { i, a -> if (i == 0) local(a) else worker(i, a) }
                val plan = Planner.plan(devices, layout(n, layerMb = 4000L / n), Planner.Options(4096))
                assertMatchesLlama(plan, n)
            }
        }
    }

    /** llama.cpp b13468 with partial offload: layers below i_gpu_start stay on the host CPU (-1). */
    private fun llamaAssignPartial(weights: List<Long>, nLayer: Int, ngl: Int): List<Int> {
        val start = maxOf(nLayer + 1 - ngl, 0)
        val act = minOf(ngl, nLayer + 1)
        val splits = FloatArray(weights.size)
        var sum = 0f
        weights.forEachIndexed { i, w -> sum += w.toFloat(); splits[i] = sum }
        for (i in splits.indices) splits[i] = if (sum != 0f) splits[i] / sum else (i + 1f) / splits.size
        return (0..nLayer).map { il ->
            if (il < start || il - start >= act) -1
            else ((il - start).toFloat() / act)
                .let { v -> splits.indexOfFirst { it > v }.let { if (it < 0) splits.size else it } }
        }
    }

    @Test fun `coordinator layers stay on its CPU and the rest reproduce the plan`() {
        for (n in listOf(1, 2, 7, 28, 48, 61, 94)) {
            for (avails in listOf(listOf(3000L, 3000L), listOf(2500L, 6000L, 1200L), listOf(8000L, 900L, 900L, 5000L), listOf(4000L))) {
                val devices = avails.mapIndexed { i, a -> if (i == 0) local(a) else worker(i, a) }
                val plan = Planner.plan(devices, layout(n, layerMb = 4000L / n), Planner.Options(4096))
                assertTrue(plan.directLocal)
                val remote = plan.remoteShares
                if (remote.isEmpty()) {
                    assertEquals(0, plan.gpuLayers)
                    continue
                }
                val weights = plan.serverTensorSplit.split(',').map { it.toLong() }
                assertEquals(remote.size, weights.size)
                val dev = llamaAssignPartial(weights, n, plan.gpuLayers)
                assertEquals("local layers on host CPU", (0 until plan.localLayers).toList(), (0 until n).filter { dev[it] == -1 })
                remote.forEachIndexed { j, s ->
                    assertEquals("n=$n avails=$avails remote $j layers", s.layers?.toList() ?: emptyList<Int>(), (0 until n).filter { dev[it] == j })
                }
                assertEquals("output on last remote device", remote.size - 1, dev[n])
                assertEquals(plan.shares.drop(1).joinToString(",") { it.device.endpoint }, plan.serverRpcList)
            }
        }
    }

    @Test fun `one phone runs everything on its CPU without rpc`() {
        val plan = Planner.plan(listOf(local(4000)), layout(), Planner.Options(4096))
        assertTrue(plan.fits && plan.directLocal)
        assertEquals(28, plan.localLayers)
        assertEquals(0, plan.gpuLayers)
        assertTrue(plan.remoteShares.isEmpty())
    }

    @Test fun `loads add up and fit`() {
        val plan = Planner.plan(listOf(local(3000), worker(1, 3000)), layout(), Planner.Options(4096))
        assertTrue(plan.exact)
        assertTrue(plan.fits)
        assertEquals(28, plan.shares.sumOf { it.layers?.count() ?: 0 })
        val (me, w) = plan.shares
        assertTrue(w.hasOutput && !me.hasOutput)
        // KV: 2048 elems × 2 bytes × 4096 tokens = 16 MiB per layer.
        val expectedMe = 155 + Planner.HOST_COMPUTE_MB + Planner.COMPUTE_MB + me.layers!!.count() * (15 + 16)
        assertEquals(expectedMe, me.loadMb)
        val expectedW = 155 + Planner.COMPUTE_MB + w.layers!!.count() * (15 + 16)
        assertEquals(expectedW, w.loadMb)
    }

    @Test fun `quantized KV shrinks the plan`() {
        val devices = listOf(local(3000), worker(1, 3000))
        val f16 = Planner.plan(devices, layout(), Planner.Options(32768))
        val q8 = Planner.plan(devices, layout(), Planner.Options(32768, KvType.Q8_0))
        assertTrue(q8.neededMb < f16.neededMb)
        assertEquals(f16.kvMb / 2.0, q8.kvMb.toDouble(), f16.kvMb * 0.07)
    }

    @Test fun `a capped worker gets fewer layers and never more than its cap`() {
        val plan = Planner.plan(listOf(local(4000), worker(1, 4000, limit = 400)), layout(), Planner.Options(4096))
        assertTrue(plan.fits)
        val w = plan.shares[1]
        assertTrue(w.loadMb <= 400)
        assertMatchesLlama(plan, 28)
    }

    @Test fun `too big for the pool reports the overloaded device`() {
        val plan = Planner.plan(listOf(local(1500), worker(1, 1000)), layout(layerMb = 100), Planner.Options(4096))
        assertTrue(!plan.fits)
        assertTrue(plan.overloaded.isNotEmpty())
    }

    @Test fun `a worker with no room for a layer is dropped from the split`() {
        val plan = Planner.plan(listOf(local(4000), worker(1, 500, limit = 100), worker(2, 4000)), layout(), Planner.Options(4096))
        assertEquals(listOf("me", "w2"), plan.shares.map { it.device.label })
        assertMatchesLlama(plan, 28)
    }

    @Test fun `draft model sits on the coordinator`() {
        val draft = layout(n = 28, layerMb = 10, outMb = 50, inMb = 50)
        val devices = listOf(local(4000), worker(1, 4000))
        val without = Planner.plan(devices, layout(), Planner.Options(4096))
        val with = Planner.plan(devices, layout(), Planner.Options(4096, draft = draft))
        assertTrue(with.draftMb > 0)
        assertTrue((with.shares[0].layers?.count() ?: 0) < without.shares[0].layers!!.count())
        assertMatchesLlama(with, 28)
    }

    @Test fun `phones keep 8 percent of available RAM plus a fixed reserve`() {
        assertEquals(4000L * 92 / 100 - Planner.WORKER_RESERVE_MB, Planner.usableMb(4000, false))
        assertEquals(4000L * 92 / 100 - Planner.LOCAL_RESERVE_MB, Planner.usableMb(4000, true))
        assertEquals(0L, Planner.usableMb(200, false))
    }

    @Test fun `an mmapped lookup table is not charged to the coordinator`() {
        val mb = 1024L * 1024
        // 4 layers of 500 MB, a 50 MB token_embd and an 11.5 GB engram (lookupBytes) on the host.
        val layout = ModelLayout(List(4) { 500 * mb }, 10 * mb, 50 * mb + 11_500 * mb, List(4) { 0L }, lookupBytes = 11_500 * mb)
        val plan = Planner.plan(listOf(local(2500), worker(1, 2500)), layout, Planner.Options(ctx = 4096))
        assertTrue(plan.fits)
        assertTrue(plan.shares.none { it.overloaded })
    }
}
