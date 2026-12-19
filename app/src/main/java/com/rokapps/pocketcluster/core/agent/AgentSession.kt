package com.rokapps.pocketcluster.core.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saves an agent conversation (the model's message history + the transcript shown on screen) per
 * project, so closing the app or switching projects doesn't lose it. Pure JSON, unit-tested.
 */
object AgentSession {
    data class Saved(val history: JSONArray, val events: List<Agent.Event>, val nextId: Int)

    fun encode(history: JSONArray, events: List<Agent.Event>, nextId: Int): String = JSONObject().apply {
        put("version", 1)
        put("nextId", nextId)
        put("history", history)
        put("events", JSONArray(events.map { e ->
            JSONObject().put("id", e.id).apply {
                when (e) {
                    is Agent.Event.User -> put("type", "user").put("text", e.text)
                    is Agent.Event.Assistant -> put("type", "assistant").put("text", e.text).put("thinking", e.thinking)
                        .put("meta", e.meta).put("done", true)
                    is Agent.Event.Tool -> put("type", "tool").put("name", e.name).put("args", e.args)
                        // A tool still running/awaiting approval when saved did not finish.
                        .put("status", (if (e.status == Agent.Status.Done) e.status else Agent.Status.Denied).name)
                        .put("result", e.result)
                    is Agent.Event.Info -> put("type", "info").put("text", e.text).put("error", e.error)
                }
            }
        }))
    }.toString()

    fun decode(text: String): Saved? = runCatching {
        val o = JSONObject(text)
        val evs = o.getJSONArray("events")
        val events = (0 until evs.length()).mapNotNull { i ->
            val e = evs.getJSONObject(i)
            val id = e.getInt("id")
            when (e.optString("type")) {
                "user" -> Agent.Event.User(id, e.getString("text"))
                "assistant" -> Agent.Event.Assistant(id, e.optString("text"), e.optString("thinking"), e.optString("meta"), done = true)
                "tool" -> Agent.Event.Tool(id, e.getString("name"), e.optString("args"),
                    runCatching { Agent.Status.valueOf(e.getString("status")) }.getOrDefault(Agent.Status.Done), e.optString("result"))
                "info" -> Agent.Event.Info(id, e.optString("text"), e.optBoolean("error"))
                else -> null
            }
        }
        Saved(o.getJSONArray("history"), events, o.optInt("nextId", (events.maxOfOrNull { it.id } ?: -1) + 1))
    }.getOrNull()

    fun file(dir: File, project: String) = File(dir, "$project.json")

    fun save(dir: File, project: String, history: JSONArray, events: List<Agent.Event>, nextId: Int) {
        dir.mkdirs()
        val f = file(dir, project)
        if (events.isEmpty() && history.length() == 0) { f.delete(); return }
        val tmp = File(dir, "$project.json.tmp")
        tmp.writeText(encode(history, events, nextId))
        tmp.renameTo(f)
    }

    fun load(dir: File, project: String): Saved? = file(dir, project).takeIf { it.isFile }?.let { decode(it.readText()) }
}
