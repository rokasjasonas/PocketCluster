package com.rokapps.pocketcluster.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Reads what the planner needs from GGUF headers: architecture numbers (layers, KV heads, head
 * sizes) and every tensor's size, without touching the weights. Handles split models (each part
 * has its own header and tensors).
 *
 * Tensor sizes come from the gaps between data offsets (plus the data size of the file for the
 * last one), so no table of ggml type sizes is needed and new quant types just work.
 */
object Gguf {
    class Header(
        val meta: Map<String, Any>,
        /** Tensor name → bytes. */
        val tensors: Map<String, Long>,
        /** Tensor name → where its data starts in its file (only from [readOne]; [read] merges parts). */
        val starts: Map<String, Long> = emptyMap(),
    ) {
        val arch: String get() = meta["general.architecture"] as? String ?: ""
        fun num(key: String): Long? = (meta["$arch.$key"] as? Number)?.toLong()
        fun nums(key: String): List<Long>? = (meta["$arch.$key"] as? List<*>)?.mapNotNull { (it as? Number)?.toLong() }
        /** Length of an array value we skipped (e.g. tokenizer.ggml.tokens). */
        fun arrayLen(key: String): Long? = (meta[key] as? ArrayInfo)?.length
    }

    /** Arrays are not kept except numeric ones up to [MAX_KEPT_ARRAY] items (per-layer head counts). */
    class ArrayInfo(val type: Int, val length: Long)

    private const val MAX_KEPT_ARRAY = 1024

    fun read(files: List<File>): Header {
        val meta = LinkedHashMap<String, Any>()
        val tensors = LinkedHashMap<String, Long>()
        for (f in files) {
            val h = readOne(f)
            if (meta.isEmpty()) meta.putAll(h.meta) // part 1 carries the model metadata
            tensors.putAll(h.tensors)
        }
        return Header(meta, tensors)
    }

    fun readOne(file: File): Header = FileInputStream(file).use { fis ->
        val counting = CountingInput(BufferedInputStream(fis, 1 shl 16))
        val r = LeReader(counting)
        require(r.u32() == 0x46554747L) { "${file.name} is not a GGUF file" } // "GGUF" little-endian
        val version = r.u32()
        require(version >= 2) { "GGUF v$version is too old" }
        val nTensors = r.u64()
        val nKv = r.u64()
        val meta = LinkedHashMap<String, Any>()
        repeat(nKv.toInt()) {
            val key = r.str()
            meta[key] = r.value(r.u32().toInt())
        }
        val names = ArrayList<String>(nTensors.toInt())
        val offsets = ArrayList<Long>(nTensors.toInt())
        repeat(nTensors.toInt()) {
            names += r.str()
            val dims = r.u32().toInt()
            repeat(dims) { r.u64() }
            r.u32() // ggml type
            offsets += r.u64()
        }
        val align = (meta["general.alignment"] as? Number)?.toLong() ?: 32L
        val dataStart = (counting.count + align - 1) / align * align
        val dataSize = file.length() - dataStart
        val order = offsets.indices.sortedBy { offsets[it] }
        val sizes = LinkedHashMap<String, Long>()
        val starts = LinkedHashMap<String, Long>()
        order.forEachIndexed { k, i ->
            val end = if (k + 1 < order.size) offsets[order[k + 1]] else dataSize
            sizes[names[i]] = (end - offsets[i]).coerceAtLeast(0)
            starts[names[i]] = dataStart + offsets[i]
        }
        Header(meta, sizes, starts)
    }

    private class CountingInput(private val inner: InputStream) : InputStream() {
        var count = 0L
        override fun read(): Int = inner.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) count += it }
        override fun skip(n: Long): Long = inner.skip(n).also { count += it }
    }

    private class LeReader(input: InputStream) {
        private val d = DataInputStream(input)
        private val buf = ByteArray(8)
        private fun fill(n: Int) = d.readFully(buf, 0, n)
        private fun le(n: Int): Long { fill(n); var v = 0L; for (i in n - 1 downTo 0) v = (v shl 8) or (buf[i].toLong() and 0xff); return v }
        fun u32() = le(4)
        fun u64() = le(8)
        fun str(): String {
            val n = u64().toInt()
            val b = ByteArray(n); d.readFully(b); return String(b, Charsets.UTF_8)
        }
        private fun skipFully(n: Long) { var left = n; while (left > 0) { val s = d.skip(left); if (s <= 0) { if (d.read() < 0) throw EOFException(); left-- } else left -= s } }

        fun value(type: Int): Any = when (type) {
            0 -> le(1); 1 -> le(1).toByte().toLong(); 2 -> le(2); 3 -> le(2).toShort().toLong()
            4 -> u32(); 5 -> u32().toInt().toLong()
            6 -> java.lang.Float.intBitsToFloat(u32().toInt())
            7 -> le(1) != 0L
            8 -> str()
            9 -> {
                val itemType = u32().toInt(); val n = u64()
                if (itemType in NUMERIC && n <= MAX_KEPT_ARRAY) List(n.toInt()) { value(itemType) }
                else {
                    when (itemType) {
                        8 -> repeat(n.toInt()) { skipFully(u64()) }
                        9 -> repeat(n.toInt()) { value(9) }
                        else -> skipFully(n * SIZES.getValue(itemType))
                    }
                    ArrayInfo(itemType, n)
                }
            }
            10 -> u64(); 11 -> u64(); 12 -> java.lang.Double.longBitsToDouble(u64())
            else -> error("unknown GGUF value type $type")
        }

        companion object {
            val NUMERIC = setOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 12)
            val SIZES = mapOf(0 to 1L, 1 to 1L, 2 to 2L, 3 to 2L, 4 to 4L, 5 to 4L, 6 to 4L, 7 to 1L, 10 to 8L, 11 to 8L, 12 to 8L)
        }
    }
}

/**
 * Where a model's bytes go, in llama.cpp's terms: repeating layers (blk.N.*), the output layer
 * (on the last device; a copy of token_embd when the output is tied), and the input embedding
 * (always on the coordinator's own CPU, inside llama-server). Plus KV-cache bytes per token per layer.
 */
data class ModelLayout(
    val layerBytes: List<Long>,
    val outputBytes: Long,
    val inputBytes: Long,
    /** K+V elements per token for each layer (0 for layers without attention KV). */
    val kvElemsPerToken: List<Long>,
    val maxContext: Long = 0,
    val experts: Long = 0,
    val vocabSize: Long = 0,
    val arch: String = "",
    /** Bytes of `output.weight` alone (part of [outputBytes]); 0 when the output is tied to token_embd. */
    val outputWeightBytes: Long = 0,
    /**
     * Bytes of memory-mapped lookup tables (part of [inputBytes]): Qwen4's `per_layer_token_embd`.
     * llama.cpp reads a few rows of it per token straight from the mmapped file, so it costs the
     * coordinator page cache, not RAM, and is not charged to its budget ([Planner]).
     */
    val lookupBytes: Long = 0,
) {
    val nLayers get() = layerBytes.size
    val totalBytes get() = layerBytes.sum() + outputBytes + inputBytes

    fun kvBytes(ctx: Int, layer: Int, type: KvType): Long = (kvElemsPerToken.getOrElse(layer) { 0 } * ctx * type.bytesPerElem).toLong()

    companion object {
        /** Input tables llama.cpp reads a few rows of per token from the mmapped file (see [lookupBytes]). */
        val LOOKUP_TENSORS = setOf("per_layer_token_embd.weight")

        private val blk = Regex("""^blk\.(\d+)\.""")

        fun from(h: Gguf.Header): ModelLayout {
            val n = (h.num("block_count") ?: 0).toInt()
            val layers = LongArray(n)
            var output = 0L
            var input = 0L
            var lookup = 0L
            var tiedOutput = true
            var outputWeight = 0L
            for ((name, size) in h.tensors) {
                val m = blk.find(name)
                when {
                    m != null -> m.groupValues[1].toInt().let { if (it < n) layers[it] += size else output += size }
                    // Qwen4's 11.5 GB "engram" (per-layer n-gram table) is an input-layer lookup
                    // (LLM_TENSOR_LAYER_INPUT, GET_ROWS): llama.cpp keeps it with token_embd on the
                    // coordinator's CPU, so it must not count against any worker.
                    name == "token_embd.weight" -> input += size
                    name in LOOKUP_TENSORS -> { input += size; lookup += size }
                    name.startsWith("output.") -> { output += size; if (name == "output.weight") { tiedOutput = false; outputWeight = size } }
                    else -> output += size // output_norm and other small globals go with the output layer
                }
            }
            if (tiedOutput) output += h.tensors["token_embd.weight"] ?: 0 // llama.cpp duplicates it onto the output device

            val heads = h.num("attention.head_count") ?: 1
            val embd = h.num("embedding_length") ?: 0
            val headDim = if (heads > 0) embd / heads else 0
            val kLen = h.num("attention.key_length") ?: headDim
            val vLen = h.num("attention.value_length") ?: headDim
            val kvHeads = h.nums("attention.head_count_kv") ?: List(n) { h.num("attention.head_count_kv") ?: heads }
            // Hybrid models (linear attention + every Nth full attention layer) only cache KV on the full ones.
            val interval = h.num("full_attention_interval")
            val kv = List(n) { i ->
                val hasKv = interval == null || interval <= 1 || (i + 1) % interval == 0L
                if (hasKv) kvHeads.getOrElse(i) { kvHeads.lastOrNull() ?: 0 } * (kLen + vLen) else 0L
            }
            return ModelLayout(
                layers.toList(), output, input, kv,
                maxContext = h.num("context_length") ?: 0,
                experts = h.num("expert_count") ?: 0,
                vocabSize = h.arrayLen("tokenizer.ggml.tokens") ?: 0,
                arch = h.arch,
                outputWeightBytes = outputWeight,
                lookupBytes = lookup,
            )
        }
    }
}

/** llama.cpp KV cache types offered in the app (`-ctk/-ctv`). Quantized V needs flash attention. */
enum class KvType(val flag: String, val bytesPerElem: Double, val label: String) {
    F16("f16", 2.0, "f16 (default)"),
    Q8_0("q8_0", 34.0 / 32, "q8_0 (½ memory)"),
    Q4_0("q4_0", 18.0 / 32, "q4_0 (¼ memory, lower quality)"),
}
