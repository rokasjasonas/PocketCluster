package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GgufTest {
    /** Minimal GGUF v3 writer: metadata (u32 / string / numeric array / string array) + tensors of given byte sizes. */
    private fun writeGguf(file: File, meta: List<Pair<String, Any>>, tensors: List<Pair<String, Long>>, align: Int = 32, fill: Boolean = false) {
        val out = ByteArrayOutputStream()
        fun le(v: Long, n: Int) { val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array(); out.write(b, 0, n) }
        fun str(s: String) { val b = s.toByteArray(); le(b.size.toLong(), 8); out.write(b) }
        le(0x46554747, 4); le(3, 4); le(tensors.size.toLong(), 8); le(meta.size.toLong(), 8)
        for ((k, v) in meta) {
            str(k)
            when (v) {
                is Int -> { le(4, 4); le(v.toLong(), 4) }
                is String -> { le(8, 4); str(v) }
                is IntArray -> { le(9, 4); le(4, 4); le(v.size.toLong(), 8); v.forEach { le(it.toLong(), 4) } }
                is Array<*> -> { le(9, 4); le(8, 4); le(v.size.toLong(), 8); v.forEach { str(it as String) } }
                else -> error("unsupported $v")
            }
        }
        var offset = 0L
        for ((name, size) in tensors) {
            str(name); le(1, 4); le(size, 8); le(0, 4); le(offset, 8)
            offset += (size + align - 1) / align * align
        }
        while (out.size() % align != 0) out.write(0)
        val data = ByteArray(offset.toInt())
        if (fill) { // tensor i's bytes are all i+1, so a test can see where each one starts and ends
            var o = 0
            tensors.forEachIndexed { i, (_, size) -> data.fill((i + 1).toByte(), o, o + size.toInt()); o += ((size + align - 1) / align * align).toInt() }
        }
        out.write(data)
        file.writeBytes(out.toByteArray())
    }

    private fun tinyModel(file: File, tied: Boolean) {
        val tensors = mutableListOf("token_embd.weight" to 4096L)
        repeat(4) { i -> tensors += "blk.$i.attn_q.weight" to 1024L; tensors += "blk.$i.ffn_up.weight" to 2048L }
        tensors += "output_norm.weight" to 64L
        if (!tied) tensors += "output.weight" to 4096L
        writeGguf(file, listOf(
            "general.architecture" to "qwen3",
            "qwen3.block_count" to 4,
            "qwen3.embedding_length" to 256,
            "qwen3.attention.head_count" to 8,
            "qwen3.attention.head_count_kv" to 2,
            "qwen3.context_length" to 40960,
            "tokenizer.ggml.tokens" to arrayOf("a", "b", "c"),
            "qwen3.some_array" to intArrayOf(1, 2, 3),
        ), tensors)
    }

    @Test fun `reads metadata and tensor sizes from offsets`() {
        val f = File.createTempFile("tiny", ".gguf")
        try {
            tinyModel(f, tied = false)
            val h = Gguf.read(listOf(f))
            assertEquals("qwen3", h.arch)
            assertEquals(4L, h.num("block_count"))
            assertEquals(listOf(1L, 2L, 3L), h.nums("some_array"))
            assertEquals(3L, h.arrayLen("tokenizer.ggml.tokens"))
            assertEquals(1024L, h.tensors["blk.0.attn_q.weight"])
            assertEquals(4096L, h.tensors["output.weight"]) // last tensor: sized from the end of the file
            val l = ModelLayout.from(h)
            assertEquals(List(4) { 3072L }, l.layerBytes)
            assertEquals(4096L, l.inputBytes)
            assertEquals(4096L + 64, l.outputBytes)
            assertEquals(4096L, l.outputWeightBytes)
            // 2 KV heads × (32 + 32) head dims
            assertEquals(List(4) { 128L }, l.kvElemsPerToken)
            assertEquals(128L * 1000 * 2, l.kvBytes(1000, 0, KvType.F16))
        } finally { f.delete() }
    }

    @Test fun `readOne gives where each tensor's data starts in the file`() {
        val f = File.createTempFile("starts", ".gguf")
        try {
            val tensors = listOf("token_embd.weight" to 100L, "per_layer_token_embd.weight" to 300L, "output_norm.weight" to 7L)
            writeGguf(f, listOf("general.architecture" to "qwen4exp", "general.alignment" to 64), tensors, align = 64, fill = true)
            val h = Gguf.readOne(f)
            val bytes = f.readBytes()
            tensors.forEachIndexed { i, (name, size) ->
                val start = h.starts.getValue(name).toInt()
                assertEquals(0, start % 64)
                assertEquals((i + 1).toByte(), bytes[start])
                assertEquals((i + 1).toByte(), bytes[start + size.toInt() - 1])
            }
            assertTrue(Gguf.read(listOf(f)).starts.isEmpty()) // merged parts: offsets would be ambiguous
            assertEquals(setOf("per_layer_token_embd.weight"), ModelLayout.LOOKUP_TENSORS)
        } finally { f.delete() }
    }

    @Test fun `tied output duplicates token_embd onto the output device`() {
        val f = File.createTempFile("tied", ".gguf")
        try {
            tinyModel(f, tied = true)
            val l = ModelLayout.from(Gguf.read(listOf(f)))
            assertEquals(4096L + 64, l.outputBytes)
            assertEquals(0L, l.outputWeightBytes) // nothing separate to move to the host
            assertEquals(4096L, l.inputBytes)
        } finally { f.delete() }
    }

    /** Runs against a real model when GGUF_TEST_FILE points at Qwen3-0.6B (any quant). */
    @Test fun `real Qwen3 0_6B`() {
        val path = System.getenv("GGUF_TEST_FILE")
        assumeTrue(path != null && File(path).exists())
        val f = File(path!!)
        val h = Gguf.read(listOf(f))
        val l = ModelLayout.from(h)
        assertEquals("qwen3", l.arch)
        assertEquals(28, l.nLayers)
        assertEquals(151936L, l.vocabSize)
        assertEquals(List(28) { 8L * (128 + 128) }, l.kvElemsPerToken)
        val tok = h.tensors.getValue("token_embd.weight")
        // Tied output: every byte of the file is counted once, plus the duplicated embedding.
        val data = h.tensors.values.sum()
        assertEquals(data + tok, l.totalBytes)
        assertTrue(data in f.length() - 8_000_000..f.length())
    }

    @Test fun `Qwen4 engram counts as input, not as the last phone's output layer`() {
        val h = Gguf.Header(
            mapOf("general.architecture" to "qwen4exp", "qwen4exp.block_count" to 2L),
            mapOf(
                "token_embd.weight" to 1000L, "per_layer_token_embd.weight" to 11_520_000L,
                "blk.0.attn_q.weight" to 300L, "blk.1.attn_q.weight" to 300L,
                "output.weight" to 900L, "output_norm.weight" to 10L,
            ),
        )
        val l = ModelLayout.from(h)
        assertEquals(1000L + 11_520_000L, l.inputBytes)
        assertEquals(910L, l.outputBytes)
        assertEquals(listOf(300L, 300L), l.layerBytes)
    }

    /** Runs against the real split Qwen4 when QWEN4_TEST_DIR holds both UD-IQ4_NL parts. */
    @Test fun `real Qwen4 35B-A3B split with engram`() {
        val dir = System.getenv("QWEN4_TEST_DIR")
        assumeTrue(dir != null && File(dir).isDirectory)
        val parts = File(dir!!).listFiles { f -> f.name.matches(Regex(".*-0000[12]-of-00002\\.gguf")) }!!.sortedBy { it.name }
        assumeTrue(parts.size == 2)
        val h = Gguf.read(parts)
        val l = ModelLayout.from(h)
        assertEquals("qwen4exp", l.arch)
        assertEquals(41, l.nLayers)
        val engram = h.tensors.getValue("per_layer_token_embd.weight")
        assertTrue(engram > 11_000_000_000L)
        assertTrue(l.inputBytes >= engram)
        assertTrue(l.outputBytes < 2_000_000_000L)
    }
}
