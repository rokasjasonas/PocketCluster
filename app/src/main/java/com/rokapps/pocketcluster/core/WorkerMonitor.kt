package com.rokapps.pocketcluster.core

import java.io.File

/**
 * What this phone's rpc-server is doing, for the worker screen and the coordinator's peer list.
 *
 * rpc-server runs with GGML_RPC_DEBUG=1, which logs connections, `[alloc_buffer] … size: 604.15 MiB`
 * (the first one after a connect holds the model weights, then KV cache and compute buffers) and
 * `[graph_compute]` (the first one is llama-server's warm-up right after loading). There is no log
 * line per received tensor, so receive progress comes from the process's resident memory growing
 * towards the weight buffer, and "computing" from its CPU time.
 */
data class WorkerActivity(
    val phase: Phase = Phase.Stopped,
    val clients: Int = 0,
    /** Size of the model-weight buffer the coordinator allocated here, 0 before. */
    val weightsMb: Long = 0,
    /** All buffers allocated by the current coordinator (weights + KV + compute). */
    val allocatedMb: Long = 0,
    /** Resident memory of the rpc-server process. */
    val heldMb: Long = 0,
    /** Memory growth rate while receiving, MB/s. */
    val rateMbps: Double = 0.0,
    /** CPU cores busy (1.0 = one core fully). */
    val cores: Double = 0.0,
    /** Tensors written to the local cache this session (first load of a model). */
    val cached: Int = 0,
    /** Graph computations per second (≈ tokens/s while generating). */
    val stepsPerSec: Double = 0.0,
    /** Resident memory just before the weight buffer was allocated (libraries, runtime). */
    val baseMb: Long = 0,
    /** Name and address of the coordinator that said it is using this phone (via /status). */
    val coordinator: String? = null,
    /** When the current phase began. */
    val since: Long = System.currentTimeMillis(),
    /** Last sample with the CPU busy (keeps "computing" through the gaps between tokens). */
    val busyAt: Long = 0,
) {
    enum class Phase { Stopped, Starting, Waiting, Connected, Receiving, Loaded, Computing, Failed }

    /** Receive progress 0..1, null when unknown. */
    val progress: Float? get() = if (phase == Phase.Receiving && weightsMb > 0) (receivedMb.toFloat() / weightsMb).coerceIn(0f, 1f) else null

    /** Weight data that has arrived: memory growth since the buffer was allocated. */
    val receivedMb: Long get() = (heldMb - baseMb).coerceIn(0, weightsMb)

    val headline: String get() = when (phase) {
        Phase.Stopped -> "Not running"
        Phase.Starting -> "Starting…"
        Phase.Waiting -> "Waiting for a coordinator"
        Phase.Connected -> "Coordinator connected · preparing"
        Phase.Receiving -> "Receiving model weights"
        Phase.Loaded -> "Model loaded · idle"
        Phase.Computing -> "Computing · generating"
        Phase.Failed -> "Worker stopped unexpectedly"
    }

    val detail: String get() = when (phase) {
        Phase.Receiving -> "≈ ${mbText(receivedMb)} of ${mbText(weightsMb)}" +
            (if (rateMbps >= 0.5) " · %.0f MB/s".format(java.util.Locale.US, rateMbps) else "") +
            (if (cached > 0) " · saving to tensor cache" else "")
        Phase.Loaded, Phase.Computing ->
            (if (phase == Phase.Computing && stepsPerSec > 0) "≈ %.1f steps/s · ".format(java.util.Locale.US, stepsPerSec) else "") +
            "Holding ${mbText(heldMb)}" +
            (if (weightsMb > 0) " (model ${mbText(weightsMb)} of ${mbText(allocatedMb)} allocated)" else "") +
            (if (cores >= 0.1) " · CPU %.1f cores".format(java.util.Locale.US, cores) else "")
        Phase.Connected -> "The coordinator is deciding how much to place here."
        Phase.Waiting -> "Start the server on another phone and tick this one there."
        else -> ""
    }

    /** One line for other phones (in /status). */
    val summary: String get() = headline + (progress?.let { " ${(it * 100).toInt()}%" } ?: "")

    companion object {
        private fun mbText(mb: Long) = if (mb >= 1024) "%.1f GB".format(java.util.Locale.US, mb / 1024.0) else "$mb MB"

        private val allocRe = Regex("""\[alloc_buffer] .*size: ([\d.]+) (B|KiB|MiB|GiB)""")

        /** MB in an `[alloc_buffer]` line, or null. */
        fun allocMb(line: String): Long? = allocRe.find(line)?.let { m ->
            val v = m.groupValues[1].toDouble()
            when (m.groupValues[2]) {
                "GiB" -> (v * 1024).toLong()
                "MiB" -> v.toLong()
                "KiB" -> (v / 1024).toLong()
                else -> 0L
            }
        }

        /**
         * Next state from the log-derived counters and a resource sample. Pure, unit-tested.
         * [computedOnce]: a `[graph_compute]` arrived since the coordinator connected.
         */
        fun next(
            prev: WorkerActivity, alive: Boolean, exitedWithError: Boolean, clients: Int,
            weightsMb: Long, allocatedMb: Long, computedOnce: Boolean, heldMb: Long, rateMbps: Double, cores: Double,
            cached: Int, coordinator: String?, now: Long = System.currentTimeMillis(),
            /** When rpc-server last logged a graph (re)compute, 0 = never; and the recent rate. */
            lastStepAt: Long = 0, stepsPerSec: Double = 0.0,
        ): WorkerActivity {
            val stepping = lastStepAt > 0 && now - lastStepAt < STEP_HOLD_MS
            val phase = when {
                !alive -> if (exitedWithError) Phase.Failed else Phase.Stopped
                clients == 0 && weightsMb == 0L -> if (prev.phase == Phase.Starting && now - prev.since < 3000) Phase.Starting else Phase.Waiting
                clients == 0 -> Phase.Waiting
                weightsMb == 0L -> Phase.Connected
                !computedOnce -> Phase.Receiving
                stepping || cores >= COMPUTING_CORES -> Phase.Computing
                now - prev.busyAt < BUSY_HOLD_MS -> Phase.Computing
                else -> Phase.Loaded
            }
            return WorkerActivity(
                phase, clients, weightsMb, allocatedMb, heldMb, rateMbps, cores, cached, stepsPerSec,
                baseMb = when {
                    weightsMb == 0L -> 0
                    prev.weightsMb == 0L -> prev.heldMb.takeIf { it > 0 } ?: heldMb // sampled before the buffer filled
                    else -> prev.baseMb
                },
                coordinator = coordinator,
                since = if (phase == prev.phase) prev.since else now,
                busyAt = if (alive && (stepping || cores >= COMPUTING_CORES)) now else prev.busyAt,
            )
        }

        const val COMPUTING_CORES = 0.5
        const val BUSY_HOLD_MS = 3000L
        const val STEP_HOLD_MS = 1500L
    }
}

/** Samples a process's resident memory and CPU time from /proc (same uid, so readable). */
class ProcSampler(private val pid: Int) {
    private var lastTicks = -1L
    private var lastAt = 0L
    private var lastRss = -1L

    data class Sample(val rssMb: Long, val cores: Double, val rateMbps: Double)

    fun sample(now: Long = System.currentTimeMillis()): Sample? = runCatching {
        val rssKb = File("/proc/$pid/status").readLines().first { it.startsWith("VmRSS:") }
            .split(Regex("\\s+"))[1].toLong()
        // Fields after the ")" of the command name: state is field 3, utime 14, stime 15 (1-based).
        val stat = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')
        val ticks = stat[11].toLong() + stat[12].toLong()
        val dt = (now - lastAt) / 1000.0
        val rssMb = rssKb / 1024
        val cores = if (lastTicks >= 0 && dt > 0) (ticks - lastTicks) / CLK_TCK / dt else 0.0
        val rate = if (lastRss >= 0 && dt > 0) ((rssMb - lastRss) / dt).coerceAtLeast(0.0) else 0.0
        lastTicks = ticks; lastAt = now; lastRss = rssMb
        Sample(rssMb, cores, rate)
    }.getOrNull()

    companion object { private const val CLK_TCK = 100.0 }
}
