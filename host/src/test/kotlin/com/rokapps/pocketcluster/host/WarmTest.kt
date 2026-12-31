package com.rokapps.pocketcluster.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WarmTest {
    /** GGUF v3 with one string key and 1-D tensors of the given sizes (32-byte aligned, zero data). */
    private fun gguf(file: File, tensors: List<Pair<String, Long>>) {
        val out = ByteArrayOutputStream()
        fun le(v: Long, n: Int) { out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array(), 0, n) }
        fun str(s: String) { val b = s.toByteArray(); le(b.size.toLong(), 8); out.write(b) }
        le(0x46554747, 4); le(3, 4); le(tensors.size.toLong(), 8); le(1, 8)
        str("general.architecture"); le(8, 4); str("qwen4exp")
        var offset = 0L
        for ((name, size) in tensors) { str(name); le(1, 4); le(size, 8); le(0, 4); le(offset, 8); offset += (size + 31) / 32 * 32 }
        while (out.size() % 32 != 0) out.write(0)
        out.write(ByteArray(offset.toInt()))
        file.writeBytes(out.toByteArray())
    }

    @Test fun `only the lookup table of a split model is warmed, and all of it`() {
        val dir = kotlin.io.path.createTempDirectory("warm").toFile()
        try {
            val p1 = File(dir, "m-00001-of-00002.gguf").also { gguf(it, listOf("token_embd.weight" to 640L, "blk.0.ffn_up.weight" to 4096L)) }
            val p2 = File(dir, "m-00002-of-00002.gguf").also { gguf(it, listOf("per_layer_token_embd.weight" to 50_016L)) }
            val ranges = Warm.lookupRanges(listOf(p1, p2))
            assertEquals(1, ranges.size)
            val r = ranges.single()
            assertEquals(p2, r.file)
            assertEquals(50_016L, r.length)
            assertEquals(p2.length(), r.start + r.length) // last tensor ends at the end of the file
            assertEquals(50_016L, Warm.read(r, ByteArray(4096))) // buffer smaller than the table
        } finally { dir.deleteRecursively() }
    }

    @Test fun `a model without a lookup table has nothing to warm`() {
        val f = File.createTempFile("plain", ".gguf")
        try {
            gguf(f, listOf("token_embd.weight" to 640L, "blk.0.ffn_up.weight" to 4096L))
            assertTrue(Warm.lookupRanges(listOf(f)).isEmpty())
        } finally { f.delete() }
    }
}
