package com.rokapps.pocketcluster.host

import com.rokapps.pocketcluster.core.Gguf
import com.rokapps.pocketcluster.core.ModelLayout
import java.io.File
import java.io.RandomAccessFile

/**
 * Reads a model's memory-mapped lookup tables once, front to back, so the next reads come from the
 * file cache (`warmLookup=true`).
 *
 * Qwen4-35B-A3B's 11.5 GB `per_layer_token_embd` stays in the mmapped file on the coordinator and
 * llama.cpp gathers a few rows of it for every token. Cold, each of those rows is a random read
 * from disk: on the NAS (ZFS, HDD pool) llama-server spent 10 % of its time in iowait and the
 * cluster made 5.55 prompt / 1.71 generated tokens per second. After one sequential read of the
 * table (109 s cold; 12 s again from the ZFS ARC) it made 8.66 / 2.48 with the same phones.
 */
object Warm {
    data class Range(val file: File, val start: Long, val length: Long)

    /** Where the lookup tables are in [parts], or nothing for a model without one. */
    fun lookupRanges(parts: List<File>): List<Range> = parts.flatMap { f ->
        val h = Gguf.readOne(f)
        h.tensors.filterKeys { it in ModelLayout.LOOKUP_TENSORS }
            .mapNotNull { (name, size) -> h.starts[name]?.let { Range(f, it, size) } }
    }

    /** Reads [r] sequentially and throws the bytes away; returns how many were read. */
    fun read(r: Range, buf: ByteArray = ByteArray(16 shl 20), onRead: (Int) -> Unit = {}): Long = RandomAccessFile(r.file, "r").use { raf ->
        raf.seek(r.start)
        var left = r.length
        var total = 0L
        while (left > 0) {
            val n = raf.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n <= 0) break
            left -= n; total += n
            onRead(n)
        }
        total
    }
}

/** How far the background warm-up is, for the dashboard (one warm-up at a time). */
object WarmProgress {
    @Volatile var total = 0L
    @Volatile var done = 0L
    @Volatile var running = false

    fun start(bytes: Long) { total = bytes; done = 0; running = true }
    fun add(n: Int) { done += n }
    fun finish() { running = false }
}
