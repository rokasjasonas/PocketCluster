package com.rokapps.pocketcluster.core

/**
 * Decides how a model is spread over the pool.
 *
 * Every device, including the coordinator itself, is an RPC device: the coordinator runs a
 * private rpc-server on localhost. That keeps the split uniform — llama.cpp's --tensor-split
 * only weighs offload devices, and with a CPU-only coordinator its own RAM would otherwise go
 * unused (with -ngl 999 every layer lands on RPC devices).
 *
 * rpc-server reports a phone's *total* RAM as free, so llama.cpp's own fitting would overcommit
 * and get workers killed by Android's low-memory killer. The split is therefore computed here
 * from what each phone says is actually available, and passed explicitly.
 */
object Planner {

    /**
     * [limitMb] is a RAM limit in MB (0 = none): the lower of the limit the phone's owner set on
     * the phone itself and the cap the coordinator set for that worker.
     */
    data class Device(
        val label: String,
        val endpoint: String,
        val availMb: Long,
        val isLocal: Boolean,
        val limitMb: Long = 0,
    ) {
        val autoUsableMb: Long get() = Planner.usableMb(availMb, isLocal)
        val usableMb: Long get() = if (limitMb > 0) minOf(autoUsableMb, limitMb) else autoUsableMb
        val limited: Boolean get() = limitMb in 1 until autoUsableMb
    }

    /**
     * [layers] = the repeating layers llama.cpp will put on this device (exact plans only);
     * [loadMb] = what the device is expected to hold: weights, KV cache, compute buffers, and on
     * the coordinator also the input embedding and the draft model (exact plans only).
     */
    data class Share(
        val device: Device,
        val usableMb: Long,
        val fraction: Double,
        val loadMb: Long = 0,
        val layers: IntRange? = null,
        val hasOutput: Boolean = false,
        /** --tensor-split weight. */
        val weight: Long = usableMb,
    ) {
        val overloaded get() = loadMb > usableMb
    }

    data class Plan(
        val shares: List<Share>,
        val modelMb: Long,
        val kvMb: Long,
        val usableMb: Long,
        /** True when built from the GGUF layout: per-device loads are computed, not guessed. */
        val exact: Boolean = false,
        val draftMb: Long = 0,
        /** Repeating layers in the model (exact plans only). */
        val nLayers: Int = 0,
    ) {
        val neededMb get() = if (exact) shares.sumOf { it.loadMb } else modelMb + kvMb + draftMb + OVERHEAD_MB
        val fits get() = shares.isNotEmpty() && if (exact) shares.none { it.overloaded } else usableMb >= neededMb
        val rpcList get() = shares.joinToString(",") { it.device.endpoint }
        /** Integer weights; llama.cpp normalises them. */
        val tensorSplit get() = shares.joinToString(",") { it.weight.coerceAtLeast(if (exact) 0 else 1).toString() }

        /**
         * Exact plans with the coordinator first: its layers (always the first ones) run on its own CPU
         * inside llama-server instead of through a local rpc-server. llama.cpp keeps layers below
         * `i_gpu_start = n_layer + 1 - ngl` on the host CPU, which uses the repacked CPU kernels; going
         * through RPC skipped them and cost a TCP round trip per graph. Measured on a Galaxy S22,
         * Qwen3-1.7B Q4_K_M: prompt 18 → 36 tok/s, generation 5.5 → 11 tok/s.
         */
        val directLocal get() = exact && shares.isNotEmpty() && shares.first().device.isLocal
        val localLayers get() = if (directLocal) shares.first().layers?.count() ?: 0 else 0
        /** Devices llama-server reaches over `--rpc` (no local rpc-server when [directLocal]). */
        val remoteShares get() = if (directLocal) shares.drop(1) else shares
        /** `-ngl`: the remote layers plus the output layer; 0 when this phone holds everything. */
        val gpuLayers get() = when {
            !directLocal -> 999
            remoteShares.isEmpty() -> 0
            else -> nLayers + 1 - localLayers
        }
        val serverRpcList get() = remoteShares.joinToString(",") { it.device.endpoint }
        /**
         * `--tensor-split` over [remoteShares]. With partial offload llama.cpp places layer `il` at
         * `(il - i_gpu_start) / act_gpu_layers`, so the half-layer boundaries are shifted by the local
         * layers (same rounding-proof scheme as [Planner.plan]).
         */
        val serverTensorSplit: String get() {
            if (!directLocal) return tensorSplit
            val start = localLayers
            val span = nLayers + 1 - start
            var prev = 0L
            return remoteShares.mapIndexed { j, s ->
                val boundary = when {
                    j == remoteShares.size - 1 -> 2L * span
                    s.layers == null -> prev // no layers (planner drops such workers; kept for safety)
                    else -> (2L * (s.layers.last + 1 - start) - 1).coerceAtLeast(0)
                }
                (boundary - prev).also { prev = boundary }
            }.joinToString(",")
        }
        fun loadMb(share: Share) = if (exact) share.loadMb else (neededMb * share.fraction).toLong()
        val overloaded get() = shares.filter { it.overloaded }
    }

    /** Memory settings that change the plan: context, KV cache type, and a draft model on the coordinator. */
    data class Options(
        val ctx: Int,
        val kvType: KvType = KvType.F16,
        val draft: ModelLayout? = null,
    )

    /**
     * What a phone can lend without the system killing it. Android starts killing background
     * work well before availMem reaches zero, and the coordinator also hosts llama-server itself.
     * [SAFETY_FRACTION] of availMem stays free on top of the fixed reserve.
     */
    fun usableMb(availMb: Long, isLocal: Boolean): Long {
        val reserve = if (isLocal) LOCAL_RESERVE_MB else WORKER_RESERVE_MB
        return (availMb * (1 - SAFETY_FRACTION) - reserve).toLong().coerceAtLeast(0)
    }

    /** Smallest positive limit, or 0 when neither side set one. */
    fun combineLimits(vararg limits: Long): Long = limits.filter { it > 0 }.minOrNull() ?: 0

    /** Rough KV-cache size: ~0.1 MB per context token holds for Qwen3 0.6B…30B-A3B at f16. */
    fun kvMb(ctx: Int): Long = (ctx * 0.1).toLong()

    fun plan(devices: List<Device>, modelBytes: Long, ctx: Int): Plan {
        val usable = devices.map { it to it.usableMb }.filter { it.second > 0 }
        val total = usable.sumOf { it.second }
        val shares = usable.map { (d, mb) -> Share(d, mb, if (total > 0) mb.toDouble() / total else 0.0) }
        return Plan(shares, modelBytes / MB, kvMb(ctx), total)
    }

    /**
     * Exact plan from the model's GGUF layout, mirroring how llama.cpp b13468 places tensors
     * (src/llama-model.cpp, load_tensors) with `-ngl 999` and every device an RPC device:
     * - split points are the cumulative, normalised --tensor-split weights;
     * - repeating layer `il` goes to the first device whose split point is > il / (n_layer + 1);
     * - the output layer is "layer n_layer", which lands on the last device;
     * - the input embedding stays on the host CPU, i.e. in the coordinator's llama-server.
     *
     * Layers are handed out in order so that every device ends up about equally full relative to
     * what it can lend; the weights are then chosen so llama.cpp reproduces exactly that
     * assignment (each boundary sits half a layer away from the nearest layer's position, so float
     * rounding can't move a layer).
     */
    fun plan(devices: List<Device>, layout: ModelLayout, opts: Options): Plan {
        val usable = devices.filter { it.usableMb > 0 }
        val n = layout.nLayers
        val draftBytes = opts.draft?.let { d -> d.totalBytes + (0 until d.nLayers).sumOf { d.kvBytes(opts.ctx, it, opts.kvType) } } ?: 0L
        val layerCost = LongArray(n) { layout.layerBytes[it] + layout.kvBytes(opts.ctx, it, opts.kvType) }
        val kvTotal = (0 until n).sumOf { layout.kvBytes(opts.ctx, it, opts.kvType) }
        fun basePlan(shares: List<Share>, total: Long) =
            Plan(shares, layout.totalBytes / MB, kvTotal / MB, total, exact = true, draftMb = draftBytes / MB, nLayers = n)
        if (usable.isEmpty() || n == 0) return basePlan(emptyList(), 0)

        // Fixed costs per device (bytes): compute buffers everywhere, input + draft + host buffers on
        // the coordinator, the output layer on the last device.
        fun fixed(d: Device, last: Boolean): Long {
            var b = COMPUTE_MB * MB
            // The mmapped lookup table (Qwen4's 11.5 GB engram) is read a few rows per token: page
            // cache, not RAM. Charging it made any hostMb > 0 "OVERLOADED" for Qwen4.
            if (d.isLocal) b += layout.inputBytes - layout.lookupBytes + draftBytes + HOST_COMPUTE_MB * MB
            if (last) b += layout.outputBytes
            return b
        }

        fun assign(devs: List<Device>, balanced: Boolean): IntArray {
            val cap = devs.map { it.usableMb * MB }
            val fixedB = devs.mapIndexed { i, d -> fixed(d, i == devs.size - 1) }
            val total = layerCost.sum() + fixedB.sum()
            val capSum = cap.sum().toDouble()
            val counts = IntArray(devs.size)
            var next = 0
            for (i in devs.indices) {
                if (i == devs.size - 1) { counts[i] = n - next; break }
                val target = if (balanced) total * (cap[i] / capSum) else cap[i].toDouble()
                var load = fixedB[i].toDouble()
                while (next < n) {
                    val after = load + layerCost[next]
                    if (after > cap[i]) break
                    // Take the layer when that lands closer to the target than stopping short.
                    if (after > target && after - target > target - load) break
                    load = after; counts[i]++; next++
                }
            }
            return counts
        }

        fun build(devs: List<Device>, counts: IntArray): Plan {
            // Boundaries in half-layer units: device j's last layer is a(j+1) - 1.
            var start = 0
            val shares = ArrayList<Share>()
            var prevBoundary = 0L
            devs.forEachIndexed { j, d ->
                val end = start + counts[j]
                val last = j == devs.size - 1
                val boundary = if (last) 2L * (n + 1) else (2L * end - 1).coerceAtLeast(0)
                val weight = boundary - prevBoundary
                prevBoundary = boundary
                val load = fixed(d, last) + (start until end).sumOf { layerCost[it] }
                shares += Share(d, d.usableMb, 0.0, ceilMb(load), if (end > start) start until end else null, last, weight)
                start = end
            }
            val total = shares.sumOf { it.usableMb }
            val loadSum = shares.sumOf { it.loadMb }.toDouble()
            return basePlan(shares.map { it.copy(fraction = if (loadSum > 0) it.loadMb / loadSum else 0.0) }, total)
        }

        // Devices that end up with no layers are dropped (the last one always keeps the output layer),
        // then the split is redone without them.
        var best: Plan? = null
        for (balanced in listOf(true, false)) {
            var devs = usable
            while (true) {
                val counts = assign(devs, balanced)
                // The coordinator stays even without layers: it holds the input embedding anyway.
                val idle = devs.indices.filter { counts[it] == 0 && it != devs.size - 1 && !devs[it].isLocal }
                if (idle.isEmpty()) {
                    val p = build(devs, counts)
                    if (p.fits) return p
                    if (best == null) best = p
                    break
                }
                devs = devs.filterIndexed { i, _ -> i !in idle }
            }
        }
        return best!!
    }

    private fun ceilMb(bytes: Long) = (bytes + MB - 1) / MB

    /**
     * Was 0.15 until v0.13.1, then 10% on the user's request once the phones ran only the worker;
     * 8% since v0.16.0 (user's request; +~175 MB over a Pixel 4 + S22). The fixed
     * [WORKER_RESERVE_MB] stays: it is what keeps an overcommitted Pixel from a kernel panic.
     */
    const val SAFETY_FRACTION = 0.08
    const val LOCAL_RESERVE_MB = 700L
    const val WORKER_RESERVE_MB = 300L
    const val OVERHEAD_MB = 300L
    /** Per-device compute buffer (observed 23–60 MiB on Qwen3 0.6B…8B with flash attention). */
    const val COMPUTE_MB = 96L
    /** llama-server's own host-side buffers on the coordinator (logits, batch, CPU compute). */
    const val HOST_COMPUTE_MB = 128L
    private const val MB = 1024L * 1024
}
