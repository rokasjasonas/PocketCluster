package com.rokapps.pocketcluster.core

import com.rokapps.pocketcluster.core.WorkerActivity.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Log lines are verbatim rpc-server b13468 output with GGML_RPC_DEBUG=1 (Pixel 4). */
class WorkerActivityTest {
    @Test fun allocSizes() {
        assertEquals(604L, WorkerActivity.allocMb("[alloc_buffer] device: 0, size: 604.15 MiB -> remote_ptr: 0xb400007ce660f010, remote_size: 604.15 MiB"))
        assertEquals(23L, WorkerActivity.allocMb("[alloc_buffer] device: 0, size: 23.01 MiB -> remote_ptr: 0xb400007ce66102a0, remote_size: 23.01 MiB"))
        assertEquals(2048L, WorkerActivity.allocMb("[alloc_buffer] device: 0, size: 2.00 GiB -> remote_ptr: 0x1, remote_size: 2.00 GiB"))
        assertNull(WorkerActivity.allocMb("[graph_compute] device: 0, uid: 24, n_nodes: 985, n_tensors: 1357"))
    }

    private fun step(
        prev: WorkerActivity, clients: Int = 1, weights: Long = 0, computed: Boolean = false,
        held: Long = 5, cores: Double = 0.0, now: Long = 10_000, coordinator: String? = null,
    ) = WorkerActivity.next(prev, alive = true, exitedWithError = false, clients = clients, weightsMb = weights,
        allocatedMb = if (weights > 0) weights + 135 else 0, computedOnce = computed, heldMb = held,
        rateMbps = 10.0, cores = cores, cached = 0, coordinator = coordinator, now = now)

    @Test fun phasesOfALoad() {
        var a = WorkerActivity(Phase.Starting, since = 0)
        a = step(a, clients = 0, now = 5_000)
        assertEquals(Phase.Waiting, a.phase)
        a = step(a, clients = 1, held = 105, now = 6_000) // libraries already resident
        assertEquals(Phase.Connected, a.phase)
        a = step(a, weights = 604, held = 407, now = 7_000, coordinator = "Galaxy S9 (192.168.0.154)")
        assertEquals(Phase.Receiving, a.phase)
        assertEquals(105L, a.baseMb)
        assertEquals(0.5f, a.progress!!, 0.01f)
        assertTrue(a.summary, a.summary == "Receiving model weights 50%")
        assertTrue(a.detail, a.detail.startsWith("≈ 302 MB of 604 MB · 10 MB/s"))
        a = step(a, weights = 604, held = 743, computed = true, cores = 3.2, now = 8_000)
        assertEquals(Phase.Computing, a.phase)
        // Gap between tokens: still "computing" for a moment, then idle.
        a = step(a, weights = 604, held = 743, computed = true, cores = 0.0, now = 9_000)
        assertEquals(Phase.Computing, a.phase)
        a = step(a, weights = 604, held = 743, computed = true, cores = 0.0, now = 12_000)
        assertEquals(Phase.Loaded, a.phase)
        assertEquals(12_000L, a.since)
        // Coordinator stopped its server: buffers freed, back to waiting.
        a = step(a, clients = 0, weights = 0, held = 6, now = 13_000)
        assertEquals(Phase.Waiting, a.phase)
    }

    @Test fun computeLinesMeanComputingEvenWithLowCpu() {
        val loaded = WorkerActivity(Phase.Loaded, weightsMb = 237, since = 0)
        val a = WorkerActivity.next(loaded, alive = true, exitedWithError = false, clients = 1, weightsMb = 237, allocatedMb = 363,
            computedOnce = true, heldMb = 330, rateMbps = 0.0, cores = 0.2, cached = 0, coordinator = null,
            now = 20_000, lastStepAt = 19_500, stepsPerSec = 9.3)
        assertEquals(Phase.Computing, a.phase)
        assertTrue(a.detail, a.detail.startsWith("≈ 9.3 steps/s · Holding 330 MB (model 237 MB of 363 MB allocated)"))
    }

    @Test fun crashedProcess() {
        val a = WorkerActivity.next(WorkerActivity(Phase.Loaded), alive = false, exitedWithError = true, clients = 0,
            weightsMb = 0, allocatedMb = 0, computedOnce = false, heldMb = 0, rateMbps = 0.0, cores = 0.0, cached = 0, coordinator = null)
        assertEquals(Phase.Failed, a.phase)
    }
}
