package com.rokapps.pocketcluster.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class AgentSessionTest {
    @Test fun `round trip keeps history and transcript, unfinished tools become denied`() {
        val history = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        val events = listOf(
            Agent.Event.User(0, "make greet.sh"),
            Agent.Event.Assistant(1, "Sure", thinking = "hmm", meta = "9 tok/s"),
            Agent.Event.Tool(2, "write_file", "greet.sh (1 lines)", Agent.Status.Done, "Wrote 1 lines"),
            Agent.Event.Tool(3, "run_shell", "sh greet.sh", Agent.Status.WaitingApproval),
            Agent.Event.Info(4, "Stopped.", error = true),
        )
        val dir = File(System.getProperty("java.io.tmpdir"), "agent-session-test").apply { deleteRecursively() }
        AgentSession.save(dir, "scratch", history, events, 5)
        val s = AgentSession.load(dir, "scratch")!!
        assertEquals("hi", s.history.getJSONObject(0).getString("content"))
        assertEquals(5, s.nextId)
        assertEquals(events[0], s.events[0])
        assertEquals(Agent.Event.Assistant(1, "Sure", thinking = "hmm", meta = "9 tok/s", done = true), s.events[1])
        assertEquals(events[2], s.events[2])
        assertEquals(Agent.Status.Denied, (s.events[3] as Agent.Event.Tool).status)
        assertEquals(Agent.Event.Info(4, "Stopped.", true), s.events[4])
        // An empty session removes the file.
        AgentSession.save(dir, "scratch", JSONArray(), emptyList(), 0)
        assertNull(AgentSession.load(dir, "scratch"))
        dir.deleteRecursively()
    }

    @Test fun `garbage is ignored`() {
        assertNull(AgentSession.decode("not json"))
    }
}

class ProjectZipTest {
    @Test fun `zip skips build output and keeps the project folder name`() {
        val root = File(System.getProperty("java.io.tmpdir"), "zipdemo").apply { deleteRecursively(); mkdirs() }
        File(root, "src").mkdirs(); File(root, "src/a.txt").writeText("a")
        File(root, "build").mkdirs(); File(root, "build/out.bin").writeText("x")
        val out = File(root.parentFile, "zipdemo.zip")
        assertEquals(1, ProjectStore.zip(root, out))
        val names = java.util.zip.ZipFile(out).use { z -> z.entries().toList().map { it.name } }
        assertEquals(listOf("zipdemo/src/a.txt"), names)
        root.deleteRecursively(); out.delete()
    }
}
