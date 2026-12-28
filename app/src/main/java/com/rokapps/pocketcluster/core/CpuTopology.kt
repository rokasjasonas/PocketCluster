package com.rokapps.pocketcluster.core

import java.io.File

/**
 * Which cores llama-server should compute on: the phone's faster clusters, not the little cores.
 * Measured on a Galaxy S22 (4× A510 + 3× A710 + 1× X2), Qwen3-1.7B on the CPU: 4 threads anywhere
 * 11.1 tok/s, the same 4 threads pinned to the big cores 13.2 tok/s.
 */
object CpuTopology {
    /**
     * Cores whose max frequency is above the slowest cluster's, limited to [allowed] (the cpuset this
     * process may use; Samsung's foreground set is 0-6, so the S22's X2 core drops out). Every
     * allowed core when the phone has one cluster. Empty (= don't pin) when fewer than two fast cores
     * are allowed: a backgrounded app gets 0-2 on the S22, and pinning to little cores would be
     * worse than letting the scheduler decide. Pure, unit-tested.
     */
    fun performanceCores(maxFreqKhz: Map<Int, Long>, allowed: Set<Int>): List<Int> {
        val usable = maxFreqKhz.filterKeys { it in allowed }
        if (usable.isEmpty()) return emptyList()
        val lowest = maxFreqKhz.values.min()
        if (maxFreqKhz.values.all { it == lowest }) return usable.keys.sorted()
        val fast = usable.filterValues { it > lowest }.keys.sorted()
        return if (fast.size >= 2) fast else emptyList()
    }

    /** Hex affinity mask for llama.cpp's `--cpu-mask`. */
    fun mask(cores: List<Int>): String = cores.fold(java.math.BigInteger.ZERO) { m, c -> m.setBit(c) }.toString(16)

    /** "0-3,5,7-8" → {0,1,2,3,5,7,8}. */
    fun parseList(s: String): Set<Int> = s.trim().split(',').filter { it.isNotBlank() }.flatMap { part ->
        val (a, b) = part.trim().split('-').let { it[0] to (it.getOrNull(1) ?: it[0]) }
        (a.trim().toInt()..b.trim().toInt()).toList()
    }.toSet()

    private fun read(): List<Int> = runCatching {
        val freqs = (File("/sys/devices/system/cpu").listFiles() ?: emptyArray())
            .mapNotNull { f -> Regex("cpu(\\d+)").matchEntire(f.name)?.groupValues?.get(1)?.toInt()?.let { it to f } }
            .mapNotNull { (i, f) -> File(f, "cpufreq/cpuinfo_max_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull()?.let { i to it } }
            .toMap()
        val allowed = File("/proc/self/status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list:") }
            ?.substringAfter(':')?.let(::parseList) ?: freqs.keys
        performanceCores(freqs, allowed)
    }.getOrDefault(emptyList())

    /** `-t N -C mask` for llama-server; empty when the topology can't be read. */
    fun serverArgs(): List<String> {
        val cores = read()
        if (cores.size < 2) return emptyList()
        return listOf("-t", cores.size.toString(), "-C", mask(cores))
    }
}
