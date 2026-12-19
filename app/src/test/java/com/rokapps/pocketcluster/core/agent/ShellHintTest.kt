package com.rokapps.pocketcluster.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Outputs below are what Android 13's mksh/toybox actually print on a Pixel 4. */
class ShellHintTest {
    private fun hint(cmd: String, out: String) = AgentTools.shellHint(cmd, out)

    @Test fun dotSlashScriptSuggestsSh() {
        val h = hint("chmod +x hello.sh && ./hello.sh", "/system/bin/sh: ./hello.sh: can't execute: Permission denied")!!
        assertTrue(h, "`sh hello.sh`" in h)
        val missing = hint("./count.sh", "/system/bin/sh: ./count.sh: inaccessible or not found")!!
        assertTrue(missing, "`sh count.sh`" in missing && "ls" in missing)
        assertTrue("`sh scripts/build.sh`" in hint("./scripts/build.sh arg", "Permission denied")!!)
        // Seen on the Pixel: the quote used to end up in the suggestion ("sh greet.sh'").
        assertTrue("`sh greet.sh`" in hint("sh -c 'echo Hello; chmod +x greet.sh; ./greet.sh'", "sh: ./greet.sh: inaccessible or not found")!!)
    }

    @Test fun missingInterpreters() {
        assertTrue("bash is not installed" in hint("bash run.sh", "/system/bin/sh: bash: inaccessible or not found")!!)
        assertTrue("python3 is not installed" in hint("python3 -c 'print(1)'", "/system/bin/sh: python3: not found")!!)
        assertTrue("no root" in hint("sudo ls", "/system/bin/sh: sudo: inaccessible or not found")!!)
    }

    @Test fun scriptLineThatIsNotACommand() {
        // Qwen3-0.6B wrote "Hello from PocketCluster" without echo (Pixel 4 transcript).
        val h = hint("sh greet.sh", "greet.sh[3]: Hello: inaccessible or not found")!!
        assertTrue(h, "Line 3 of greet.sh" in h && "echo" in h)
        assertTrue("bash is not installed" in hint("sh run.sh", "run.sh[2]: bash: inaccessible or not found")!!)
    }

    @Test fun pathsOutsideTheWorkspace() {
        assertTrue("TMPDIR" in hint("echo hi > /tmp/x", "/system/bin/sh: can't create /tmp/x: No such file or directory")!!)
        assertTrue("project folder" in hint("touch /sdcard/x", "touch: '/sdcard/x': Permission denied")!!)
        assertTrue("project folder" in hint("mkdir /x", "mkdir: '/x': Read-only file system")!!)
    }

    @Test fun ordinaryFailuresGetNoHint() {
        assertNull(hint("grep foo a.txt", ""))
        assertNull(hint("ls nope", "ls: nope: No such file or directory"))
        assertNull(hint("sh count.sh", "count.sh[3]: syntax error: 'fi' unexpected"))
    }

    @Test fun redactsSecrets() {
        val log = "$ libllama-server.so --api-key sk-abcdef123456 --port 8080"
        assertEquals("$ libllama-server.so --api-key [redacted] --port 8080", Agent.redact(log, listOf("sk-abcdef123456", "")))
    }

    @Test fun defaultInstructionsCoverTheAndroidTraps() {
        val d = Agent.DEFAULT_INSTRUCTIONS
        for (needle in listOf("sh script.sh", "chmod", "bash", "python", "\$TMPDIR", "write_file")) assertTrue(needle, needle in d)
        assertFalse(d.contains("  ")) // trimIndent left no stray indentation
    }
}
