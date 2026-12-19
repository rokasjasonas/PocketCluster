package com.rokapps.pocketcluster.core.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** TermuxTools against a real local bash: the same commands Termux would run. */
class TermuxToolsTest {
    private val home = File(System.getProperty("java.io.tmpdir"), "termux-tools-test").apply { deleteRecursively(); mkdirs() }
    private val bash = TermuxTools.Exec { command, stdin, timeout ->
        val p = ProcessBuilder("bash", "-c", command).directory(home).start()
        p.outputStream.use { o -> stdin?.let { o.write(it.toByteArray()) } }
        p.waitFor(timeout.toLong(), TimeUnit.SECONDS)
        TermuxTools.ExecResult(p.exitValue(), p.inputStream.bufferedReader().readText(), p.errorStream.bufferedReader().readText())
    }
    private val tools = TermuxTools(bash, File(home, "projects/demo").path)

    @Test fun `write, read, edit, list, search and shell in the project folder`() = runBlocking {
        assertEquals("Wrote 2 lines to src/it's.txt", tools.writeFile("src/it's.txt", "hello 'world'\nsecond"))
        assertEquals("1\thello 'world'\n2\tsecond", tools.readFile("src/it's.txt", 1, 400))
        assertEquals("Edited src/it's.txt", tools.editFile("src/it's.txt", "second", "2nd"))
        assertEquals("2\t2nd", tools.readFile("src/it's.txt", 2, 1))
        val list = tools.listDir(".")
        assertTrue(list, list.startsWith("src/\n  it's.txt  ("))
        assertTrue(tools.search("2n[d]", ".").contains("src/it's.txt:2:2nd"))
        assertEquals("exit 3\nhi\n", tools.shell("echo hi; exit 3", 10))
        assertTrue(File(home, "projects/demo/src/it's.txt").isFile)
        home.deleteRecursively(); Unit
    }

    @Test fun `paths cannot leave the project`() {
        assertEquals("a/b", tools.rel("./a/x/../b"))
        assertTrue(runCatching { tools.rel("/") }.isFailure)
        assertTrue(runCatching { tools.rel("../etc/passwd") }.isFailure)
        assertTrue(runCatching { tools.rel("/etc/passwd") }.isFailure)
        assertTrue(runCatching { tools.rel("~/x") }.isFailure)
        // Forms small models produce from the prompt's "~/projects/demo": all mean the project.
        val home = File(home, "projects/demo").path.substringBeforeLast("/projects/")
        assertEquals("greet.sh", tools.rel("~/projects/demo/greet.sh"))
        assertEquals("greet.sh", tools.rel("~/projects/greet.sh"))
        assertEquals("src/a.kt", tools.rel("\$HOME/projects/demo/src/a.kt"))
        assertEquals("greet.sh", tools.rel("/demo/greet.sh"))
        assertEquals(".", tools.rel("~/projects/demo"))
        assertEquals("x", tools.rel("$home/projects/demo/x"))
    }
}
