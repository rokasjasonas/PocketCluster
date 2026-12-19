package com.rokapps.pocketcluster.core

import java.util.Locale

/**
 * Everything the Server tab shows about one device in the plan: this phone (its own rpc-server plus
 * llama-server) or a worker (from its /status). Pure, so the mapping is unit-tested in DeviceStatusTest.
 */
data class DeviceStatus(
    val name: String,
    val endpoint: String,
    val isLocal: Boolean,
    val state: State,
    val headline: String,
    val detail: String = "",
    /** Receive progress 0..1 while weights arrive. */
    val progress: Float? = null,
    /** CPU cores busy right now, and how many the device has (0 = unknown). */
    val cores: Double = 0.0,
    val cpuCores: Int = 0,
    /** Graph computations per second ≈ tokens/s while generating. */
    val stepsPerSec: Double = 0.0,
    val totalMb: Long = 0,
    val freeMb: Long = 0,
    /** Resident memory of PocketCluster's processes on that device. */
    val appMb: Long = 0,
    /** Buffers the coordinator allocated there (weights + KV + compute), from the rpc-server log. */
    val allocatedMb: Long = 0,
    /** What the plan puts there, and the most it may lend. */
    val plannedMb: Long = 0,
    val lendsMb: Long = 0,
    val version: String? = null,
    val soc: String? = null,
    val health: DeviceInfo.Health? = null,
    val connections: Int = 0,
    /** How long it has been in this state, and since its last status answer (null = this phone). */
    val stateForMs: Long = 0,
    val seenAgoMs: Long? = null,
) {
    enum class State {
        /** Running its layers right now (a step in the last ~1.5 s, or the CPU busy). */
        Working,
        /** Connecting, being sent weights. */
        Loading,
        /** Holding its part of the model, idle between requests. */
        Ready,
        /** Running as a worker, nothing loaded (server not started yet). */
        Waiting,
        /** This phone before the server starts. */
        Idle,
        /** Was in the running plan but restarted and dropped its part. */
        Lost,
        Offline,
        Problem,
    }

    /** RAM used by everything else on the device. */
    val otherMb: Long get() = (totalMb - freeMb - appMb).coerceAtLeast(0)

    /** Busy share of the CPU 0..1, null when the core count is unknown. */
    val cpuLoad: Float? get() = if (cpuCores > 0) (cores / cpuCores).toFloat().coerceIn(0f, 1f) else null

    companion object {
        private fun phaseOf(name: String?) = WorkerActivity.Phase.entries.firstOrNull { it.name == name }

        private fun stateOf(phase: WorkerActivity.Phase?, serving: Boolean, local: Boolean): State = when (phase) {
            WorkerActivity.Phase.Computing -> State.Working
            WorkerActivity.Phase.Starting, WorkerActivity.Phase.Connected, WorkerActivity.Phase.Receiving -> State.Loading
            WorkerActivity.Phase.Loaded -> State.Ready
            WorkerActivity.Phase.Waiting -> if (serving && !local) State.Lost else State.Waiting
            WorkerActivity.Phase.Failed -> State.Problem
            WorkerActivity.Phase.Stopped, null -> if (local) State.Idle else State.Problem
        }

        /**
         * A worker in the plan. [peer] null = not in the peer list any more. [serving]: the server runs
         * with this plan, so a worker that says "Waiting" has lost its part.
         */
        fun fromPeer(
            share: Planner.Share, peer: Peer?, serving: Boolean, plannedMb: Long,
            now: Long = System.currentTimeMillis(), autoRecover: Boolean = true,
        ): DeviceStatus {
            val base = DeviceStatus(
                name = peer?.name ?: share.device.label, endpoint = share.device.endpoint, isLocal = false,
                state = State.Offline, headline = "Offline",
                plannedMb = plannedMb, lendsMb = share.usableMb,
                version = peer?.version, soc = peer?.soc?.takeIf { it.isNotBlank() },
                seenAgoMs = peer?.seenAt?.takeIf { it > 0 }?.let { now - it },
            )
            if (peer == null || !peer.online) return base.copy(
                detail = when {
                    !serving -> "Not answering on ${peer?.host ?: share.device.endpoint}."
                    autoRecover -> "Not answering. Auto-recover reloads without it after 15 s."
                    else -> "Not answering. Auto-recover is off: restart the server without it."
                },
            )
            val w = peer.work
            val phase = phaseOf(peer.activityPhase)
            val state = if (!peer.isWorker) State.Problem else stateOf(phase, serving, local = false)
            return base.copy(
                state = state,
                headline = when {
                    !peer.isWorker -> "Not running as a worker (${peer.role ?: "?"})"
                    state == State.Lost -> "Restarted and lost its part of the model"
                    else -> peer.activity ?: phase?.let { WorkerActivity(it).headline } ?: "Worker"
                },
                detail = when {
                    state == State.Lost -> if (autoRecover) "Auto-recover reloads the model across the phones that are left."
                        else "Auto-recover is off: restart the server to load its part again."
                    w == null -> ""
                    phase == WorkerActivity.Phase.Receiving -> w.detail
                    w.weightsMb > 0 -> "model weights ${mbText(w.weightsMb)} + cache & buffers ${mbText((w.allocatedMb - w.weightsMb).coerceAtLeast(0))}"
                    else -> w.detail
                },
                progress = w?.progress,
                cores = w?.cores ?: 0.0, cpuCores = peer.cpuCores, stepsPerSec = w?.stepsPerSec ?: 0.0,
                totalMb = peer.totalMb ?: 0, freeMb = peer.availMb ?: 0, appMb = peer.heldMb,
                allocatedMb = w?.allocatedMb ?: 0,
                health = peer.health, connections = w?.connections ?: 0, stateForMs = w?.phaseForMs ?: 0,
            )
        }

        /** This phone: its rpc-server's share plus llama-server (input embedding, sampling, draft). */
        fun fromLocal(
            share: Planner.Share, usage: Cluster.LocalUsage, serving: Boolean, plannedMb: Long,
            totalMb: Long, freeMb: Long, cpuCores: Int, version: String, soc: String, health: DeviceInfo.Health,
            now: Long = System.currentTimeMillis(),
        ): DeviceStatus {
            val a = usage.activity
            // llama-server alone can be busy (prompt on the host, sampling) while rpc-server idles.
            val working = a.phase == WorkerActivity.Phase.Computing || (serving && usage.serverCores >= WorkerActivity.COMPUTING_CORES)
            val state = if (working) State.Working else stateOf(a.phase, serving, local = true)
            return DeviceStatus(
                name = share.device.label.removeSuffix(" (this phone)"), endpoint = "this phone · coordinator · API :8080", isLocal = true,
                state = state,
                headline = when (state) {
                    State.Idle -> "Runs its part when the server starts"
                    State.Working -> "Computing · generating"
                    State.Waiting -> "Starting"
                    else -> a.headline
                },
                detail = buildList {
                    if (a.phase == WorkerActivity.Phase.Receiving) add(a.detail)
                    if (a.weightsMb > 0) add("model weights ${mbText(a.weightsMb)} + cache & buffers ${mbText((a.allocatedMb - a.weightsMb).coerceAtLeast(0))}")
                    if (usage.serverMb > 0) add("llama-server ${mbText(usage.serverMb)} (input layer, sampling)")
                }.joinToString(" · "),
                progress = a.progress,
                cores = usage.cores, cpuCores = cpuCores, stepsPerSec = a.stepsPerSec,
                totalMb = totalMb, freeMb = freeMb, appMb = usage.heldMb, allocatedMb = a.allocatedMb,
                plannedMb = plannedMb, lendsMb = share.usableMb,
                version = version, soc = soc, health = health, connections = a.clients,
                stateForMs = if (a.phase == WorkerActivity.Phase.Stopped) 0 else now - a.since,
            )
        }

        fun mbText(mb: Long) = if (mb >= 1024) "%.1f GB".format(Locale.US, mb / 1024.0) else "$mb MB"
    }
}
