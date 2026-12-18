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

    data class Share(val device: Device, val usableMb: Long, val fraction: Double)

    data class Plan(
        val shares: List<Share>,
        val modelMb: Long,
        val kvMb: Long,
        val usableMb: Long,
    ) {
        val neededMb get() = modelMb + kvMb + OVERHEAD_MB
        val fits get() = shares.isNotEmpty() && usableMb >= neededMb
        val rpcList get() = shares.joinToString(",") { it.device.endpoint }
        /** Integer weights; llama.cpp normalises them. */
        val tensorSplit get() = shares.joinToString(",") { it.usableMb.coerceAtLeast(1).toString() }
        fun loadMb(share: Share) = (neededMb * share.fraction).toLong()
    }

    /**
     * What a phone can lend without the system killing it. Android starts killing background
     * work well before availMem reaches zero, and the coordinator also hosts llama-server itself.
     */
    fun usableMb(availMb: Long, isLocal: Boolean): Long {
        val reserve = if (isLocal) LOCAL_RESERVE_MB else WORKER_RESERVE_MB
        return (availMb * 0.85 - reserve).toLong().coerceAtLeast(0)
    }

    /** Smallest positive limit, or 0 when neither side set one. */
    fun combineLimits(vararg limits: Long): Long = limits.filter { it > 0 }.minOrNull() ?: 0

    /** Rough KV-cache size: ~0.1 MB per context token holds for Qwen3 0.6B…30B-A3B at f16. */
    fun kvMb(ctx: Int): Long = (ctx * 0.1).toLong()

    fun plan(devices: List<Device>, modelBytes: Long, ctx: Int): Plan {
        val usable = devices.map { it to it.usableMb }.filter { it.second > 0 }
        val total = usable.sumOf { it.second }
        val shares = usable.map { (d, mb) -> Share(d, mb, if (total > 0) mb.toDouble() / total else 0.0) }
        return Plan(shares, modelBytes / (1024 * 1024), kvMb(ctx), total)
    }

    const val LOCAL_RESERVE_MB = 700L
    const val WORKER_RESERVE_MB = 300L
    const val OVERHEAD_MB = 300L
}
