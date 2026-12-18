package com.rokapps.pocketcluster.core.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.rokapps.pocketcluster.core.phone.PhoneControl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The agent's tools: file access confined to [root] plus a shell whose working directory is
 * [root]. File paths are resolved and refused if they escape the workspace; the shell is
 * NOT sandboxed beyond what Android gives the app (its own uid, no root), which is why shell
 * commands and writes need approval unless the user turns on auto-approve.
 */
class AgentTools(
    val root: File,
    private val shellEnv: Map<String, String> = emptyMap(),
    private val web: Web? = null,
    private val phone: PhoneControl? = null,
) {

    data class Spec(val name: String, val description: String, val params: JSONObject, val mutates: Boolean)

    val specs: List<Spec> = listOf(
        Spec("list_dir", "List files and folders (recursively up to depth 2) under a workspace path.",
            schema("path" to str("Directory relative to the workspace root, '.' for the root")), false),
        Spec("read_file", "Read a text file. Returns numbered lines. Use offset/limit for big files.",
            schema("path" to str("File path relative to the workspace root"),
                "offset" to int("First line, 1-based (optional)"), "limit" to int("Max lines (optional, default 400)"),
                required = listOf("path")), false),
        Spec("write_file", "Create or overwrite a file with the given full content. Creates parent folders.",
            schema("path" to str("File path relative to the workspace root"), "content" to str("Complete new file content")), true),
        Spec("edit_file", "Replace one exact occurrence of old_text with new_text in a file. old_text must match exactly once; include surrounding lines to make it unique.",
            schema("path" to str("File path"), "old_text" to str("Exact text to replace"), "new_text" to str("Replacement text")), true),
        Spec("search", "Search file contents with a regular expression. Returns path:line: text matches.",
            schema("pattern" to str("Regular expression"), "path" to str("Directory or file to search, default '.'"),
                required = listOf("pattern")), false),
        Spec("run_shell", "Run a shell command (Android toybox /system/bin/sh) in the workspace root. Returns exit code and combined output. No root, no package managers unless installed.",
            schema("command" to str("The command line"), "timeout_seconds" to int("Default 60, max 600"),
                required = listOf("command")), true),
    ) + (if (web == null) emptyList() else listOf(
        Spec("web_search", "Search the web. Returns titles, URLs and snippets.",
            schema("query" to str("Search query")), false),
        Spec("web_fetch", "Download a web page or text file and return it as plain text.",
            schema("url" to str("http(s) URL"), "max_chars" to int("Default 8000"), required = listOf("url")), false),
    )) + (if (phone == null) emptyList() else listOf(
        Spec("phone", "Operate this Android phone like a user: read the screen, tap, type, scroll, press keys, open apps. " +
            "Start with action=screen. Every action returns the updated screen.", PhoneControl.schema, true),
    ))

    fun openAiTools(): JSONArray = JSONArray(specs.map {
        JSONObject().put("type", "function").put("function",
            JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.params))
    })

    fun mutates(name: String, args: JSONObject = JSONObject()) =
        if (name == "phone") phone?.mutates(args.optString("action")) ?: true
        else specs.firstOrNull { it.name == name }?.mutates ?: true

    /** Runs a tool. Never throws for tool-level failures: errors are returned as text for the model. */
    suspend fun run(name: String, args: JSONObject): String = withContext(Dispatchers.IO) {
        try {
            when (name) {
                "web_search" -> web?.search(args.getString("query")) ?: "error: web access is off"
                "web_fetch" -> web?.fetch(args.getString("url"), args.optInt("max_chars", MAX_RESULT)) ?: "error: web access is off"
                "phone" -> phone?.run(args) ?: "error: phone control is off"
                "list_dir" -> listDir(resolve(args.optString("path", ".")))
                "read_file" -> readFile(resolve(args.getString("path")), args.optInt("offset", 1), args.optInt("limit", 400))
                "write_file" -> {
                    val f = resolve(args.getString("path"))
                    f.parentFile?.mkdirs()
                    val content = args.getString("content")
                    f.writeText(content)
                    "Wrote ${content.lines().size} lines to ${rel(f)}"
                }
                "edit_file" -> editFile(resolve(args.getString("path")), args.getString("old_text"), args.getString("new_text"))
                "search" -> search(Regex(args.getString("pattern")), resolve(args.optString("path", ".").ifEmpty { "." }))
                "run_shell" -> shell(args.getString("command"), args.optInt("timeout_seconds", 60).coerceIn(1, 600))
                else -> "error: unknown tool $name"
            }
        } catch (e: Exception) {
            "error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun resolve(path: String): File {
        val p = path.trim().removePrefix(root.path).trimStart('/').ifEmpty { "." }
        val f = File(root, p).canonicalFile
        val r = root.canonicalFile
        require(f == r || f.path.startsWith(r.path + File.separator)) { "path '$path' is outside the workspace" }
        return f
    }

    private fun rel(f: File) = f.canonicalFile.relativeTo(root.canonicalFile).path.ifEmpty { "." }

    private fun listDir(dir: File): String {
        require(dir.isDirectory) { "${rel(dir)} is not a directory" }
        val sb = StringBuilder()
        var count = 0
        fun walk(d: File, depth: Int, indent: String) {
            val kids = d.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name })) ?: return
            for (k in kids) {
                if (count++ > 300) { sb.append("$indent…\n"); return }
                if (k.isDirectory) {
                    sb.append("$indent${k.name}/\n")
                    if (depth < 2 && k.name !in SKIP_DIRS) walk(k, depth + 1, "$indent  ")
                } else sb.append("$indent${k.name}  (${k.length()} B)\n")
            }
        }
        walk(dir, 1, "")
        return sb.toString().ifEmpty { "(empty)" }
    }

    private fun readFile(f: File, offset: Int, limit: Int): String {
        require(f.isFile) { "${rel(f)} does not exist" }
        require(f.length() < 5_000_000) { "${rel(f)} is ${f.length()} bytes; too big" }
        val lines = f.readLines()
        val from = (offset - 1).coerceIn(0, lines.size)
        val to = (from + limit.coerceIn(1, 2000)).coerceAtMost(lines.size)
        val body = (from until to).joinToString("\n") { "${it + 1}\t${lines[it]}" }
        val more = if (to < lines.size) "\n… ${lines.size - to} more lines (use offset=${to + 1})" else ""
        return truncate(body.ifEmpty { "(empty file)" }) + more
    }

    private fun editFile(f: File, old: String, new: String): String {
        require(f.isFile) { "${rel(f)} does not exist" }
        require(old.isNotEmpty()) { "old_text is empty" }
        val text = f.readText()
        val first = text.indexOf(old)
        require(first >= 0) { "old_text not found in ${rel(f)}; read the file and copy the text exactly" }
        require(text.indexOf(old, first + 1) < 0) { "old_text occurs more than once in ${rel(f)}; include more context" }
        f.writeText(text.substring(0, first) + new + text.substring(first + old.length))
        return "Edited ${rel(f)}"
    }

    private fun search(re: Regex, start: File): String {
        val hits = mutableListOf<String>()
        val files = if (start.isFile) sequenceOf(start)
        else start.walkTopDown().onEnter { it.name !in SKIP_DIRS }.filter { it.isFile && it.length() < 2_000_000 }
        for (f in files) {
            runCatching {
                f.useLines { ls -> ls.forEachIndexed { i, l -> if (re.containsMatchIn(l)) hits += "${rel(f)}:${i + 1}: ${l.take(200)}" } }
            }
            if (hits.size >= 100) { hits += "… (stopped at 100 matches)"; break }
        }
        return hits.joinToString("\n").ifEmpty { "no matches" }
    }

    private fun shell(command: String, timeoutSec: Int): String {
        val pb = ProcessBuilder("/system/bin/sh", "-c", command).directory(root).redirectErrorStream(true)
        pb.environment().putAll(shellEnv)
        val p = pb.start()
        p.outputStream.close()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { synchronized(out) { if (out.length < 200_000) out.append(it).append('\n') } }
            }
        }.apply { isDaemon = true; start() }
        val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
        if (!finished) p.destroyForcibly()
        reader.join(2000)
        val text = synchronized(out) { out.toString() }
        val status = if (finished) "exit ${p.exitValue()}" else "killed after ${timeoutSec}s timeout"
        return "$status\n" + truncate(text.ifEmpty { "(no output)" })
    }

    companion object {
        const val MAX_RESULT = 8000
        private val SKIP_DIRS = setOf(".git", "build", ".gradle", "node_modules")

        /** Keeps head and tail; the model mostly needs the start and the error at the end. */
        fun truncate(s: String, max: Int = MAX_RESULT): String =
            if (s.length <= max) s
            else s.take(max / 2) + "\n… [${s.length - max} chars cut] …\n" + s.takeLast(max / 2)

        private fun str(d: String) = JSONObject().put("type", "string").put("description", d)
        private fun int(d: String) = JSONObject().put("type", "integer").put("description", d)
        private fun schema(vararg props: Pair<String, JSONObject>, required: List<String>? = null) =
            JSONObject().put("type", "object")
                .put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
                .put("required", JSONArray(required ?: props.map { it.first }))
    }
}
