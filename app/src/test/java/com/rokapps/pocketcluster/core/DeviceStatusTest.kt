package com.rokapps.pocketcluster.core

import com.rokapps.pocketcluster.core.DeviceStatus.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStatusTest {
    private val share = Planner.Share(Planner.Device("Galaxy", "192.168.0.155:28052", 4000, false), 2000, 0.5, loadMb = 900, layers = 10..20, hasOutput = true)
    private val localShare = Planner.Share(Planner.Device("Pixel (this phone)", "127.0.0.1:28053", 2000, true), 1500, 0.5, loadMb = 1100, layers = 0..9, hasOutput = false)

    private fun peer(phase: WorkerActivity.Phase?, online: Boolean = true, role: String = "worker", work: PeerWork? = null) = Peer(
        "nsd:Galaxy", "Galaxy", "192.168.0.155", 28051, 28052, availMb = 3900, totalMb = 7200, role = role,
        activity = phase?.let { WorkerActivity(it).summary }, activityPhase = phase?.name, work = work,
        heldMb = 400, cpuCores = 8, seenAt = 1_000, online = online, version = "0.11.0",
    )

    private val computing = PeerWork("≈ 9.0 steps/s · Holding 400 MB", cores = 3.0, stepsPerSec = 9.0, weightsMb = 300,
        allocatedMb = 380, connections = 1, progress = null, phaseForMs = 4000)

    @Test fun computingWorkerIsWorkingWithItsNumbers() {
        val d = DeviceStatus.fromPeer(share, peer(WorkerActivity.Phase.Computing, work = computing), serving = true, plannedMb = 900, now = 3_000)
        assertEquals(State.Working, d.state)
        assertEquals(9.0, d.stepsPerSec, 0.0)
        assertEquals(0.375f, d.cpuLoad!!, 0.001f)
        assertEquals(380, d.allocatedMb)
        assertEquals(7200 - 3900 - 400L, d.otherMb)
        assertEquals(2_000L, d.seenAgoMs)
        assertEquals("model weights 300 MB + cache & buffers 80 MB", d.detail)
    }

    @Test fun waitingWhileServingMeansLostItsPart() {
        assertEquals(State.Lost, DeviceStatus.fromPeer(share, peer(WorkerActivity.Phase.Waiting), serving = true, plannedMb = 900).state)
        assertEquals(State.Waiting, DeviceStatus.fromPeer(share, peer(WorkerActivity.Phase.Waiting), serving = false, plannedMb = 900).state)
    }

    @Test fun offlineAndMissingPeers() {
        assertEquals(State.Offline, DeviceStatus.fromPeer(share, peer(WorkerActivity.Phase.Loaded, online = false), true, 900).state)
        val gone = DeviceStatus.fromPeer(share, null, true, 900)
        assertEquals(State.Offline, gone.state)
        assertEquals("Galaxy", gone.name)
        assertNull(gone.seenAgoMs)
    }

    @Test fun notAWorkerIsAProblem() {
        val d = DeviceStatus.fromPeer(share, peer(null, role = "coordinator"), true, 900)
        assertEquals(State.Problem, d.state)
        assertTrue(d.headline.contains("coordinator"))
    }

    @Test fun olderPeerWithoutWorkNumbersStillMaps() {
        val d = DeviceStatus.fromPeer(share, peer(WorkerActivity.Phase.Loaded).copy(cpuCores = 0), true, 900)
        assertEquals(State.Ready, d.state)
        assertNull(d.cpuLoad)
        assertEquals(0L, d.allocatedMb)
    }

    @Test fun localIsWorkingWhenLlamaServerAloneIsBusy() {
        val usage = Cluster.LocalUsage(WorkerActivity(WorkerActivity.Phase.Loaded, heldMb = 700, cores = 0.1), serverMb = 300, serverCores = 2.0)
        val d = DeviceStatus.fromLocal(localShare, usage, serving = true, plannedMb = 1100, totalMb = 5300, freeMb = 2600,
            cpuCores = 8, version = "0.11.0", soc = "SM8150", health = DeviceInfo.Health(), now = 10_000)
        assertEquals(State.Working, d.state)
        assertEquals(1000L, d.appMb)
        assertEquals(2.1, d.cores, 0.001)
        assertTrue(d.detail, d.detail.contains("llama-server 300 MB"))
        assertEquals("Pixel", d.name)
    }

    @Test fun localBeforeServerStartsIsIdle() {
        val d = DeviceStatus.fromLocal(localShare, Cluster.LocalUsage(), serving = false, plannedMb = 1100, totalMb = 5300,
            freeMb = 2600, cpuCores = 8, version = "0.11.0", soc = "SM8150", health = DeviceInfo.Health())
        assertEquals(State.Idle, d.state)
        assertEquals(0L, d.stateForMs)
    }
}
