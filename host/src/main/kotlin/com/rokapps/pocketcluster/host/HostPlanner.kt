package com.rokapps.pocketcluster.host

import com.rokapps.pocketcluster.core.KvType
import com.rokapps.pocketcluster.core.ModelLayout
import com.rokapps.pocketcluster.core.Planner

/** How llama.cpp spreads the model over the phones. */
enum class SplitMode(val flag: String) {
    /**
     * The best mode for the link the phones are on. Over adb/USB that is LAYER: tensor mode syncs
     * the phones ~2× per layer per token, and one adb round trip costs 7–16 ms (measured), so
     * generation fell from 1.73 to 0.38 tok/s on two phones (prompt rose 2.2 → 3.8).
     */
    AUTO("auto"),
    /** Each phone holds whole layers; for every token the phones run one after another. */
    LAYER("layer"),
    /**
     * Every layer is cut across all phones (llama.cpp `-sm tensor`, experimental in b13468): the
     * phones compute each token together, at the cost of a sync per layer. Needs ≥2 phones.
     * Measured with two RPC workers on one PC (Qwen3-0.6B): prompt 59 → 104 tok/s, generation
     * 11.7 → 17.2 tok/s, identical output. Over adb (Pixel 4 + Galaxy S22, Qwen3.5-9B IQ2_M):
     * prompt 2.2 → 3.8 tok/s but generation 1.73 → 0.38 tok/s, so it only pays off for long prompts
     * or a low-latency link. The workers also talk to each other directly (see [commPort]).
     */
    TENSOR("tensor");

    companion object { fun parse(s: String) = entries.first { it.flag == s.lowercase() } }
}

/** One phone as the host sees it: its forwarded endpoints and what its app reports in /status. */
data class Phone(
    val serial: String,
    val name: String,
    val statusPort: Int,
    val rpcPort: Int,
    val availMb: Long,
    val limitMb: Long,
    val version: String,
) {
    val endpoint get() = "127.0.0.1:$rpcPort"
}

data class HostPlan(
    val mode: SplitMode,
    /** Layer mode: the app's exact plan. Tensor mode: a plan whose shares carry estimated loads. */
    val plan: Planner.Plan,
    val args: List<String>,
    /** MB of `output.weight` this computer holds instead of the last phone (see [HostPlanner.outputOnHost]). */
    val hostOutputMb: Long = 0,
) {
    val fits get() = plan.fits
}

/**
 * Plans a model over USB phones with this computer as the coordinator. The computer's own RAM is
 * not used for layers unless [hostLimitMb] > 0 (it always holds the input embedding, the tokenizer
 * and the prompt cache).
 */
object HostPlanner {

    fun devices(phones: List<Phone>, hostAvailMb: Long, hostLimitMb: Long): List<Planner.Device> {
        val host = if (hostLimitMb > 0) listOf(Planner.Device("this computer", "local", hostAvailMb, isLocal = true, limitMb = hostLimitMb)) else emptyList()
        return host + phones.map { Planner.Device(it.name, it.endpoint, it.availMb, isLocal = false, limitMb = it.limitMb) }
    }

    fun plan(
        phones: List<Phone>,
        layout: ModelLayout,
        ctx: Int,
        kv: KvType,
        mode: SplitMode,
        hostAvailMb: Long = 0,
        hostLimitMb: Long = 0,
        outputOnHost: Boolean = false,
    ): HostPlan {
        val devs = devices(phones, hostAvailMb, hostLimitMb)
        val opts = Planner.Options(ctx, kv)
        if (mode != SplitMode.TENSOR || phones.size < 2) {
            val outMb = outputOnHost(layout, hostAvailMb, hostLimitMb, outputOnHost)
            if (outMb > 0) {
                // With a hostMb budget the output matrix comes out of that budget: fewer layers here.
                val planDevs = if (hostLimitMb > 0) devices(phones, hostAvailMb - outMb, hostLimitMb - outMb) else devs
                val p = Planner.plan(planDevs, layout.copy(outputBytes = layout.outputBytes - layout.outputWeightBytes), opts)
                val args = mutableListOf("-ngl", p.gpuLayers.toString(), "--fit", "off", "-ot", OUTPUT_ON_CPU)
                if (p.remoteShares.isNotEmpty()) args += listOf("--rpc", p.serverRpcList, "--tensor-split", p.serverTensorSplit)
                return HostPlan(SplitMode.LAYER, p, args, hostOutputMb = outMb)
            }
        }
        if (mode == SplitMode.TENSOR && phones.size >= 2) {
            val p = tensorPlan(devs.filter { !it.isLocal }, layout, opts)
            return HostPlan(SplitMode.TENSOR, p, listOf("-sm", "tensor", "-ngl", "999", "--fit", "off", "--rpc", p.rpcList, "--tensor-split", p.tensorSplit))
        }
        val p = Planner.plan(devs, layout, opts)
        val args = mutableListOf("-ngl", p.gpuLayers.toString(), "--fit", "off")
        if (p.remoteShares.isNotEmpty()) args += listOf("--rpc", p.serverRpcList, "--tensor-split", p.serverTensorSplit)
        return HostPlan(SplitMode.LAYER, p, args)
    }

    /**
     * MB of `output.weight` to keep on this computer, or 0 to leave it on the last phone.
     *
     * The output matrix (vocab × embedding, ~0.8 GB for Qwen3.5-9B's 248K vocab) is the single
     * biggest tensor, and on the last phone it also sends every token's logits (~1 MB) back over
     * adb, which carries only ~35 MB/s from phone to computer. Here it costs a little of this
     * computer's RAM and CPU instead. Measured on Pixel 4 + S22, Qwen3.5-9B Q4_K_XL: generation
     * 1.92–2.05 → 1.98–2.21 tok/s (NAS busy with an emulator, so within noise) and the S22 held
     * 2871 → 2075 MiB. Ported idea from DistAI ("output layer kept on the coordinator").
     *
     * With [hostLimitMb] > 0 the matrix is charged to that budget, so this computer takes fewer
     * layers and its RAM use stays the same. Qwen4-35B-A3B on 4 phones: on the S22 the output layer
     * plus ~1 MB of logits back over adb cost ~79 ms of each ~385 ms token (3 layers + output).
     *
     * Skipped when the output is tied to the input embedding (nothing separate to move), or when this
     * computer would keep less than [HOST_OUTPUT_RESERVE_MB] of its free RAM or of its budget.
     */
    fun outputOnHost(layout: ModelLayout, hostAvailMb: Long, hostLimitMb: Long, enabled: Boolean): Long {
        if (!enabled || layout.outputWeightBytes <= 0) return 0
        val mb = (layout.outputWeightBytes + MB - 1) / MB
        if (hostLimitMb > 0 && hostLimitMb - mb < HOST_OUTPUT_RESERVE_MB) return 0
        return if (hostAvailMb - mb >= HOST_OUTPUT_RESERVE_MB) mb else 0
    }

    /**
     * Tensor parallelism cuts every weight matrix (and the KV cache, by heads) across the devices in
     * proportion to `--tensor-split`, so each phone holds about its fraction of everything plus a
     * compute buffer. llama.cpp's exact rounding per tensor isn't modelled: a [TENSOR_MARGIN] covers it.
     */
    fun tensorPlan(devs: List<Planner.Device>, layout: ModelLayout, opts: Planner.Options): Planner.Plan {
        val usable = devs.filter { it.usableMb > 0 }
        val n = layout.nLayers
        val kvTotal = (0 until n).sumOf { layout.kvBytes(opts.ctx, it, opts.kvType) }
        val shared = layout.layerBytes.sum() + layout.outputBytes + kvTotal
        val capSum = usable.sumOf { it.usableMb }.toDouble()
        val shares = usable.map { d ->
            val f = if (capSum > 0) d.usableMb / capSum else 0.0
            val load = (shared * f * TENSOR_MARGIN).toLong() / MB + Planner.COMPUTE_MB * 2
            Planner.Share(d, d.usableMb, f, load, 0 until n, hasOutput = true, weight = d.usableMb)
        }
        return Planner.Plan(shares, layout.totalBytes / MB, kvTotal / MB, capSum.toLong(), exact = true, nLayers = n)
    }

    /**
     * Tensor mode's all-reduce goes worker to worker: llama.cpp tells rank 0 (the first `--rpc`
     * endpoint) to listen on its RPC port + 1000 and every other rank to connect to rank 0's
     * *endpoint host* on that port. Through adb that host is 127.0.0.1, which on a phone is the
     * phone itself, so rank 0 waited in accept() forever and the load hung after the weights.
     * The supervisor therefore forwards this port to rank 0 and `adb reverse`s it on the others.
     */
    fun commPort(hp: HostPlan): Int? {
        if (hp.mode != SplitMode.TENSOR) return null
        val ep = hp.plan.shares.firstOrNull()?.device?.endpoint ?: return null
        return ep.substringAfterLast(':').toIntOrNull()?.plus(1000)
    }

    /** Human-readable plan, one line per device. */
    fun describe(hp: HostPlan): String = buildString {
        val p = hp.plan
        appendLine("split: ${hp.mode.flag}   model ${p.modelMb} MB + KV ${p.kvMb} MB   needs ${p.neededMb} MB of ${p.usableMb} MB usable   ${if (p.fits) "FITS" else "DOES NOT FIT"}")
        if (hp.hostOutputMb > 0) appendLine("  ${"this computer".padEnd(22)} ${hp.hostOutputMb.toString().padStart(6)} MB           output.weight")
        for (s in p.shares) {
            val layers = when {
                hp.mode == SplitMode.TENSOR -> "a ${"%.0f".format(s.fraction * 100)}% slice of every layer"
                s.layers != null -> "layers ${s.layers.first}-${s.layers.last}" + if (s.hasOutput) " + output" else ""
                s.hasOutput -> "output"
                else -> "input embedding"
            }
            appendLine("  ${s.device.label.padEnd(22)} ${s.loadMb.toString().padStart(6)} / ${s.usableMb.toString().padStart(6)} MB  $layers${if (s.overloaded) "  OVERLOADED" else ""}")
        }
    }

    private const val MB = 1024L * 1024
    const val TENSOR_MARGIN = 1.10
    /** RAM this computer keeps free after taking `output.weight`. */
    const val HOST_OUTPUT_RESERVE_MB = 1024L
    /** llama.cpp `--override-tensor`: the output matrix in this computer's RAM. */
    const val OUTPUT_ON_CPU = "^output\\.weight$=CPU"
}
