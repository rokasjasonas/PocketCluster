package com.rokapps.pocketcluster.core

/**
 * Which models to suggest for the current pool. Pure, so it is unit-tested (RecommendTest).
 *
 * MoE models come first: on phones every generated token reads the *active* weights only, so a
 * 30B-A3B model generates about as fast as a 3B dense one while knowing much more. Then bigger
 * before smaller: the largest model that fits is usually the most capable.
 */
object Recommend {
    /** Bits per weight of the smallest quant worth suggesting by model size (low-bit small models babble). */
    fun minBits(params: Long): Double = when {
        params >= 20_000_000_000 -> 2.6   // big MoE models survive Q2_K / IQ3
        params >= 6_000_000_000 -> 3.4    // Q3_K_M
        else -> 4.3                        // Q4 and up
    }

    data class Pick(val repo: HuggingFace.Repo, val estBytes: Long, val bits: Double)

    /** Architectures llama-server can load but that are not chat models (speech, embeddings, vision encoders…). */
    private val NOT_CHAT_ARCH = setOf("whisper", "clip", "bert", "nomic-bert", "nomic-bert-moe", "jina-bert-v2", "t5", "t5encoder",
        "wavtokenizer-dec", "outetts", "neo-bert", "modern-bert", "eurobert")
    private val NOT_CHAT_NAME = Regex("""(?i)whisper|embed|rerank|[-_]tts|ocr|clip|vision-encoder|mmproj|bge-|e5-""")

    fun isChatModel(r: HuggingFace.Repo) =
        r.architecture?.lowercase() !in NOT_CHAT_ARCH && !NOT_CHAT_NAME.containsMatchIn(r.id)

    /** Repos whose model fits in [roomBytes] at a sensible quant, best first, one per base model. */
    fun repos(candidates: List<HuggingFace.Repo>, roomBytes: Long, max: Int = 6): List<Pick> {
        val seen = HashSet<String>()
        return candidates
            .filter { it.params > 0 && !it.gated && isChatModel(it) }
            .mapNotNull { r ->
                // Prefer Q4_K_M; drop to the model's minimum when Q4 does not fit.
                listOf(HuggingFace.Q4_K_M_BITS, minBits(r.params)).distinct()
                    .firstOrNull { HuggingFace.estimateBytes(r.params, it) <= roomBytes }
                    ?.let { Pick(r, HuggingFace.estimateBytes(r.params, it), it) }
            }
            .sortedWith(compareByDescending<Pick> { it.repo.isMoe }.thenByDescending { it.repo.params }.thenByDescending { it.repo.downloads })
            .filter { seen.add(baseName(it.repo.id)) }
            .take(max)
    }

    /** "unsloth/Qwen3-30B-A3B-GGUF" and "bartowski/Qwen_Qwen3-30B-A3B-GGUF" → the same key. */
    fun baseName(id: String): String {
        val owner = id.substringBefore('/').lowercase()
        var n = id.substringAfter('/').lowercase().replace("-gguf", "").replace("_gguf", "")
        // bartowski-style "Org_Model": drop the org prefix.
        if ('_' in n && n.substringBefore('_').let { it.length in 2..20 && '-' !in it }) n = n.substringAfter('_')
        if (n.startsWith("$owner-")) n = n.removePrefix("$owner-")
        return n.replace(Regex("[^a-z0-9]"), "")
    }

    /** The largest variant that fits [roomBytes] and is not below the model's sensible quant. */
    fun bestVariant(variants: List<HuggingFace.Variant>, roomBytes: Long, params: Long): HuggingFace.Variant? {
        val floor = if (params > 0) HuggingFace.estimateBytes(params, minBits(params)) else 0
        return variants
            .filter { it.sizeBytes <= roomBytes && it.sizeBytes >= floor * 0.97 }
            // Full-precision files are rarely what a phone pool wants when a Q8 fits.
            .filterNot { it.quant?.uppercase()?.let { q -> q.startsWith("F") || q.startsWith("BF") } == true }
            .maxByOrNull { it.sizeBytes }
    }
}
