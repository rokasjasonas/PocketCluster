package com.rokapps.pocketcluster.core.agent

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentToolsTest {
    private val root: File = Files.createTempDirectory("ws").toFile()
    private val tools = AgentTools(root)
    private fun run(name: String, vararg kv: Pair<String, Any>) =
        runBlocking { tools.run(name, JSONObject().apply { kv.forEach { (k, v) -> put(k, v) } }) }

    @Test fun pathsCannotEscapeWorkspace() {
        assertTrue(run("read_file", "path" to "../../etc/passwd").startsWith("error"))
        assertTrue(run("write_file", "path" to "/etc/x", "content" to "x").let { it.startsWith("Wrote") })
        assertTrue(File(root, "etc/x").isFile) // absolute paths are taken relative to the workspace
    }

    @Test fun writeEditRead() {
        run("write_file", "path" to "src/a.txt", "content" to "one\ntwo\nthree")
        assertEquals("Edited src/a.txt", run("edit_file", "path" to "src/a.txt", "old_text" to "two", "new_text" to "2"))
        assertEquals("1\tone\n2\t2\n3\tthree", run("read_file", "path" to "src/a.txt"))
        assertTrue(run("edit_file", "path" to "src/a.txt", "old_text" to "nope", "new_text" to "x").startsWith("error"))
        assertEquals("src/a.txt:3: three", run("search", "pattern" to "thr+ee"))
    }

    @Test fun ambiguousEditIsRefused() {
        run("write_file", "path" to "b.txt", "content" to "x x")
        assertTrue(run("edit_file", "path" to "b.txt", "old_text" to "x", "new_text" to "y").contains("more than once"))
    }

    @Test fun truncateKeepsHeadAndTail() {
        val s = "a".repeat(5000) + "b".repeat(5000)
        val t = AgentTools.truncate(s, 1000)
        assertTrue(t.startsWith("aaa") && t.endsWith("bbb") && t.length < 1100)
    }
}
