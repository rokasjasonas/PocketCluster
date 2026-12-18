package com.rokapps.pocketcluster.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Read-only Hugging Face Hub client: search GGUF repos and list their downloadable variants. */
object HuggingFace {
    private const val BASE = "https://huggingface.co"

    data class Repo(
        val id: String,
        val downloads: Long,
        val likes: Long,
        /** Parameter count from the repo's GGUF metadata (0 = unknown). */
        val params: Long = 0,
        val architecture: String? = null,
        val gated: Boolean = false,
    ) {
        val isMoe get() = architecture?.contains("moe", ignoreCase = true) == true
        /** Typical download size of the Q4_K_M quantisation (~4.85 bits per weight). */
        val q4Bytes get() = estimateBytes(params, Q4_K_M_BITS)
    }

    /** Rough GGUF size for a parameter count at a given bits-per-weight. */
    fun estimateBytes(params: Long, bitsPerWeight: Double): Long = (params * bitsPerWeight / 8).toLong()

    const val Q4_K_M_BITS = 4.85

    /** "30.5B", "596M". */
    fun formatParams(params: Long): String = when {
        params >= 1_000_000_000 -> "%.1fB".format(java.util.Locale.US, params / 1e9).replace(".0B", "B")
        params >= 1_000_000 -> "%.0fM".format(java.util.Locale.US, params / 1e6)
        else -> params.toString()
    }

    /** One downloadable model: a single .gguf, or every part of a split (-00001-of-0000N) set. */
    data class Variant(val repo: String, val paths: List<String>, val sizeBytes: Long) {
        val name: String get() = GgufFiles.displayName(paths.first().substringAfterLast('/'))
        val urls: List<String> get() = paths.map { "$BASE/$repo/resolve/main/${encodePath(it)}" }
        val parts get() = paths.size
        /** Quantisation tag such as Q4_K_M / IQ4_XS / UD-Q4_K_XL, when the file name has one. */
        val quant: String? get() = QUANT.findAll(name).lastOrNull()?.value
    }

    suspend fun search(query: String, limit: Int = 30): List<Repo> = withContext(Dispatchers.IO) {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        // expand[] adds the GGUF header summary (parameter count, architecture) and the gated flag.
        val expand = listOf("downloads", "likes", "gguf", "gated").joinToString("") { "&expand%5B%5D=$it" }
        val arr = JSONArray(get("$BASE/api/models?search=$q&filter=gguf&sort=downloads&direction=-1&limit=$limit$expand"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val gguf = o.optJSONObject("gguf")
            Repo(
                id = o.getString("id"),
                downloads = o.optLong("downloads"),
                likes = o.optLong("likes"),
                params = gguf?.optLong("total") ?: 0,
                architecture = gguf?.optString("architecture")?.takeIf { it.isNotBlank() },
                // "gated" is false, or a string such as "auto" / "manual" when gated.
                gated = o.opt("gated").let { it != null && it != false && it.toString() != "false" },
            )
        }
    }

    suspend fun variants(repo: String): List<Variant> = withContext(Dispatchers.IO) {
        val arr = JSONArray(get("$BASE/api/models/$repo/tree/main?recursive=true"))
        val files = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("type") == "file" && it.getString("path").endsWith(".gguf") }
            // Not standalone models: vision projectors, imatrix data, MTP/draft heads for speculative decoding.
            .filterNot { isSideFile(it.getString("path")) }
            .map { it.getString("path") to (it.optJSONObject("lfs")?.optLong("size") ?: it.optLong("size")) }
        files.groupBy { (path, _) -> GgufFiles.groupKey(path) }
            .map { (_, group) ->
                val sorted = group.sortedBy { it.first }
                Variant(repo, sorted.map { it.first }, sorted.sumOf { it.second })
            }
            // A split set is only usable if all parts are present.
            .filter { v -> GgufFiles.expectedParts(v.paths.first())?.let { it == v.parts } ?: true }
            .sortedBy { it.sizeBytes }
    }

    fun isSideFile(path: String): Boolean {
        val p = path.lowercase()
        val n = p.substringAfterLast('/')
        return "mmproj" in n || "imatrix" in n || n.startsWith("mtp-") || p.startsWith("mtp/") || "-draft" in n
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.setRequestProperty("Accept", "application/json")
        try {
            if (c.responseCode != 200) error("Hugging Face returned HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    private fun encodePath(p: String) = p.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private val QUANT = Regex("""(?i)(UD-)?(I?Q\d(_[A-Z0-9]+)*|BF16|F16|F32)""")
}

/** llama.cpp split-GGUF naming: name-00001-of-00003.gguf. Loading part 1 loads the rest from the same dir. */
object GgufFiles {
    private val SPLIT = Regex("""-(\d{5})-of-(\d{5})\.gguf$""")

    fun groupKey(path: String): String = SPLIT.replace(path, ".gguf")
    fun displayName(fileName: String): String = SPLIT.replace(fileName, ".gguf")
    fun partIndex(fileName: String): Int? = SPLIT.find(fileName)?.groupValues?.get(1)?.toInt()
    fun expectedParts(fileName: String): Int? = SPLIT.find(fileName)?.groupValues?.get(2)?.toInt()
}
