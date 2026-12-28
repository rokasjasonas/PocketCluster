package com.rokapps.pocketcluster.host

import com.rokapps.pocketcluster.core.Gguf
import com.rokapps.pocketcluster.core.ModelLayout
import java.io.File

/** A GGUF on this computer (split models: the first part, with every part listed). */
data class LocalModel(val file: File, val parts: List<File>, val layout: ModelLayout, val params: Double) {
    val name get() = file.name.removeSuffix(".gguf").replace(Regex("-00001-of-\\d{5}$"), "")
}

object Models {
    private val part = Regex("^(.*)-(\\d{5})-of-(\\d{5})\\.gguf$")

    /** Every complete model in [dir]; vision projectors (mmproj) are skipped. */
    fun scan(dir: File): List<LocalModel> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf") && !f.name.startsWith("mmproj") }?.toList() ?: return emptyList()
        val singles = files.filter { part.matchEntire(it.name) == null }.map { listOf(it) }
        val splits = files.mapNotNull { f -> part.matchEntire(f.name)?.let { m -> m.groupValues[1] to f } }
            .groupBy({ it.first }, { it.second })
            .values.map { it.sortedBy(File::getName) }
            .filter { parts -> part.matchEntire(parts.first().name)!!.groupValues[3].toInt() == parts.size }
        return (singles + splits).mapNotNull { load(it) }
    }

    fun load(parts: List<File>): LocalModel? = runCatching {
        val h = Gguf.read(parts)
        LocalModel(parts.first(), parts, ModelLayout.from(h), paramsOf(h.meta["general.size_label"] as? String, ModelLayout.from(h).totalBytes))
    }.getOrNull()

    fun resolve(name: String, dir: File): LocalModel? {
        val f = File(name).takeIf { it.isFile } ?: File(dir, name).takeIf { it.isFile } ?: File(dir, "$name.gguf").takeIf { it.isFile }
        return if (f != null) {
            val m = part.matchEntire(f.name)
            if (m != null) scan(f.parentFile).firstOrNull { it.file.name.startsWith(m.groupValues[1]) } else load(listOf(f))
        } else scan(dir).firstOrNull { it.name == name.removeSuffix(".gguf") }
    }

    /** "9B" → 9e9, "35B-A3B" → 35e9, "0.8B" → 8e8; without a label, bytes stand in. */
    fun paramsOf(label: String?, bytes: Long): Double {
        val m = label?.let { Regex("^([0-9.]+)([KMBT])").find(it.trim()) } ?: return bytes.toDouble()
        val scale = when (m.groupValues[2]) { "K" -> 1e3; "M" -> 1e6; "B" -> 1e9; else -> 1e12 }
        return (m.groupValues[1].toDoubleOrNull() ?: return bytes.toDouble()) * scale
    }

    /** Biggest model first: most parameters, then the larger (higher-quality) file. */
    fun biggestFirst(models: List<LocalModel>) = models.sortedWith(compareByDescending<LocalModel> { it.params }.thenByDescending { it.layout.totalBytes })
}
