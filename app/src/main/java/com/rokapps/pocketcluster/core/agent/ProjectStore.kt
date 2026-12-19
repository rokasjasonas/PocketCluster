package com.rokapps.pocketcluster.core.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The Files screen's view of the agent's project: app storage or Termux. */
interface ProjectStore {
    data class Entry(val path: String, val isDir: Boolean, val size: Long) {
        val name get() = path.substringAfterLast('/')
        val depth get() = path.count { it == '/' }
    }

    val location: String
    suspend fun list(): List<Entry>
    suspend fun read(path: String): String
    suspend fun write(path: String, text: String)
    suspend fun delete(path: String)

    class Local(private val root: File) : ProjectStore {
        private val tools = AgentTools(root)
        override val location: String get() = root.path

        override suspend fun list(): List<Entry> = withContext(Dispatchers.IO) {
            root.walkTopDown().onEnter { it == root || it.name !in SKIP }.filter { it != root }.take(3000)
                .map { Entry(it.relativeTo(root).path, it.isDirectory, if (it.isFile) it.length() else 0) }
                .sortedBy { it.path }.toList()
        }

        override suspend fun read(path: String): String = withContext(Dispatchers.IO) {
            val f = tools.resolve(path)
            require(f.length() <= MAX_EDIT) { "${f.name} is ${f.length() / 1024} KB: too big to edit here" }
            f.readText()
        }

        override suspend fun write(path: String, text: String) = withContext(Dispatchers.IO) {
            val f = tools.resolve(path); f.parentFile?.mkdirs(); f.writeText(text)
        }

        override suspend fun delete(path: String) = withContext(Dispatchers.IO) {
            val f = tools.resolve(path)
            require(f.canonicalFile != root.canonicalFile) { "refusing to delete the project folder" }
            f.deleteRecursively(); Unit
        }
    }

    class Termux(private val tools: TermuxTools) : ProjectStore {
        override val location: String get() = "Termux: " + tools.projectDir.replace(TermuxRunner.HOME, "~")
        override suspend fun list() = tools.entries()
        override suspend fun read(path: String): String = tools.cat(path).also { require(it.length <= MAX_EDIT) { "too big to edit here" } }
        override suspend fun write(path: String, text: String) { tools.writeFile(path, text) }
        override suspend fun delete(path: String) = tools.remove(path)
    }

    companion object {
        const val MAX_EDIT = 512 * 1024
        private val SKIP = setOf(".git", "build", ".gradle", "node_modules")

        /** Zips [root] (without build output) into [out]; returns the number of files. */
        fun zip(root: File, out: File): Int {
            out.parentFile?.mkdirs()
            var n = 0
            ZipOutputStream(out.outputStream().buffered()).use { z ->
                root.walkTopDown().onEnter { it == root || it.name !in SKIP }.filter { it.isFile }.forEach { f ->
                    z.putNextEntry(ZipEntry(root.name + "/" + f.relativeTo(root).path))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry(); n++
                }
            }
            return n
        }
    }
}
