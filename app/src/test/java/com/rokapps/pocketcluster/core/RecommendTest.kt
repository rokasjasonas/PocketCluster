package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendTest {
    private val gb = 1024L * 1024 * 1024
    private fun repo(id: String, params: Long, arch: String = "qwen3", dl: Long = 0) = HuggingFace.Repo(id, dl, 0, params, arch)

    @Test fun `MoE first, then bigger, one per base model`() {
        val repos = listOf(
            repo("unsloth/Qwen3-8B-GGUF", 8_200_000_000),
            repo("unsloth/Qwen3-30B-A3B-GGUF", 30_500_000_000, "qwen3moe", dl = 10),
            repo("bartowski/Qwen_Qwen3-30B-A3B-GGUF", 30_500_000_000, "qwen3moe", dl = 5),
            repo("unsloth/Qwen3-0.6B-GGUF", 600_000_000),
            repo("x/Huge-235B-A22B-GGUF", 235_000_000_000, "qwen3moe"),
        )
        val picks = Recommend.repos(repos, 20 * gb)
        assertEquals(listOf("unsloth/Qwen3-30B-A3B-GGUF", "unsloth/Qwen3-8B-GGUF", "unsloth/Qwen3-0.6B-GGUF"), picks.map { it.repo.id })
        assertEquals(HuggingFace.Q4_K_M_BITS, picks[0].bits, 0.0)
    }

    @Test fun `big models drop to a lower quant, small ones do not`() {
        val repos = listOf(repo("a/Big-30B-A3B", 30_500_000_000, "qwen3moe"), repo("a/Small-4B", 4_000_000_000))
        val picks = Recommend.repos(repos, 12 * gb)
        assertEquals("a/Big-30B-A3B", picks[0].repo.id)
        assertTrue(picks[0].bits < 3.5)
        // 4B at Q4 = 2.3 GB fits; at 1 GB nothing sensible does.
        assertTrue(Recommend.repos(listOf(repo("a/Small-4B", 4_000_000_000)), 1 * gb).isEmpty())
    }

    @Test fun `speech and embedding models are not suggested`() {
        val repos = listOf(repo("handy-computer/whisper-large-v3-gguf", 1_500_000_000, "whisper"),
            repo("nomic-ai/nomic-embed-text-v1.5-GGUF", 137_000_000, "nomic-bert"),
            repo("x/Some-Embedding-0.6B-GGUF", 600_000_000, "qwen3"),
            repo("unsloth/Qwen3-0.6B-GGUF", 600_000_000))
        assertEquals(listOf("unsloth/Qwen3-0.6B-GGUF"), Recommend.repos(repos, 2 * gb).map { it.repo.id })
    }

    @Test fun `base names match across uploaders`() {
        assertEquals(Recommend.baseName("unsloth/Qwen3-30B-A3B-GGUF"), Recommend.baseName("bartowski/Qwen_Qwen3-30B-A3B-GGUF"))
        assertEquals(Recommend.baseName("Qwen/Qwen3-8B-GGUF"), Recommend.baseName("unsloth/Qwen3-8B-GGUF"))
    }

    @Test fun `best variant is the largest that fits, never full precision or babbling low-bit`() {
        val params = 600_000_000L
        fun v(name: String, mb: Long) = HuggingFace.Variant("r", listOf(name), mb * 1024 * 1024)
        val vs = listOf(v("m-IQ1_S.gguf", 200), v("m-Q4_K_M.gguf", 380), v("m-Q8_0.gguf", 610), v("m-BF16.gguf", 1150))
        assertEquals("m-Q8_0.gguf", Recommend.bestVariant(vs, 2 * gb, params)?.name)
        assertEquals("m-Q4_K_M.gguf", Recommend.bestVariant(vs, 500L * 1024 * 1024, params)?.name)
        assertNull(Recommend.bestVariant(vs, 250L * 1024 * 1024, params))
    }
}
