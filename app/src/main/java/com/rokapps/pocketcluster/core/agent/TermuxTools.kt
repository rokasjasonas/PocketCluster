package com.rokapps.pocketcluster.core.agent

import org.json.JSONObject

/**
 * The agent's file and shell tools, executed inside Termux's filesystem (~/projects/<project>)
 * instead of the app's own storage, so files the agent writes are the files Termux's tools build.
 * Everything goes through [Exec], which on the phone is [TermuxRunner] and in tests a local bash.
 */
class TermuxTools(private val exec: Exec, val projectDir: String) {
    data class ExecResult(val exitCode: Int, val stdout: String, val stderr: String, val error: String? = null)

    fun interface Exec {
        suspend fun exec(command: String, stdin: String?, timeoutSec: Int): ExecResult
    }

    private val cd get() = "mkdir -p ${q(projectDir)} && cd ${q(projectDir)} && "

    /** A path inside the project, relative to it; refuses anything that leaves it. */
    fun rel(path: String): String {
        val name = projectDir.substringAfterLast('/')
        val projects = projectDir.substringBeforeLast('/')                 // …/home/projects
        val home = projects.substringBeforeLast('/')                       // …/home
        var p = path.trim().replace(Regex("^(~|\\\$HOME|\\\$\\{HOME\\})(?=/|\$)"), home)
        // Small models echo the prompt's "~/projects/<project>" or drop the project name: both mean the project.
        p = when {
            p == projectDir || p.startsWith("$projectDir/") -> p.removePrefix(projectDir)
            p == projects || p.startsWith("$projects/") -> p.removePrefix(projects).trimStart('/').let { r ->
                if (r == name || r.startsWith("$name/")) r.removePrefix(name) else r
            }
            p.startsWith("/$name/") || p == "/$name" -> p.removePrefix("/$name")
            p.startsWith("/") || p.startsWith("~") -> error("path '$path' is outside the project")
            else -> p
        }.trimStart('/')
        val parts = ArrayList<String>()
        for (seg in p.split('/')) when (seg) {
            "", "." -> {}
            ".." -> { require(parts.isNotEmpty()) { "path '$path' is outside the project" }; parts.removeAt(parts.lastIndex) }
            else -> parts += seg
        }
        p = parts.joinToString("/")
        return p.ifEmpty { "." }
    }

    private suspend fun sh(cmd: String, stdin: String? = null, timeout: Int = 60): ExecResult {
        val r = exec.exec(cd + cmd, stdin, timeout)
        r.error?.let { error(it) }
        return r
    }

    suspend fun listDir(path: String): String {
        val p = rel(path)
        val r = sh("test -d ${q(p)} || { echo 'not a directory' >&2; exit 2; }; " +
            "find ${q(p)} -mindepth 1 -maxdepth 2 \\( -name .git -o -name build -o -name .gradle -o -name node_modules \\) -prune -o -printf '%y %s %P\\n' | sort -k3 | head -300")
        require(r.exitCode == 0) { "${p}: ${r.stderr.trim().ifEmpty { "cannot list" }}" }
        return r.stdout.lines().filter { it.isNotBlank() }.joinToString("\n") { line ->
            val (type, size, name) = line.split(' ', limit = 3).let { Triple(it[0], it.getOrElse(1) { "0" }, it.getOrElse(2) { "" }) }
            val depth = name.count { it == '/' }
            "  ".repeat(depth) + name.substringAfterLast('/') + if (type == "d") "/" else "  ($size B)"
        }.ifEmpty { "(empty)" }
    }

    suspend fun readFile(path: String, offset: Int, limit: Int): String {
        val p = rel(path)
        val from = offset.coerceAtLeast(1)
        val to = from + limit.coerceIn(1, 2000) - 1
        val r = sh("test -f ${q(p)} || { echo 'does not exist' >&2; exit 2; }; wc -l < ${q(p)}; sed -n '$from,${to}p' ${q(p)}")
        require(r.exitCode == 0) { "$p ${r.stderr.trim()}" }
        val total = r.stdout.substringBefore('\n').trim().toIntOrNull() ?: 0
        val lines = r.stdout.substringAfter('\n').removeSuffix("\n").let { if (it.isEmpty()) emptyList() else it.split('\n') }
        val body = lines.mapIndexed { i, l -> "${from + i}\t$l" }.joinToString("\n")
        val last = from + lines.size - 1
        val more = if (last < total) "\n… ${total - last} more lines (use offset=${last + 1})" else ""
        return AgentTools.truncate(body.ifEmpty { "(empty file)" }) + more
    }

    suspend fun writeFile(path: String, content: String): String {
        val p = rel(path)
        val r = sh("mkdir -p \"$(dirname ${q(p)})\" && cat > ${q(p)}", stdin = content)
        require(r.exitCode == 0) { "writing $p: ${r.stderr.trim()}" }
        return "Wrote ${content.lines().size} lines to $p"
    }

    suspend fun editFile(path: String, old: String, new: String): String {
        val p = rel(path)
        require(old.isNotEmpty()) { "old_text is empty" }
        val r = sh("test -f ${q(p)} || { echo 'does not exist' >&2; exit 2; }; cat ${q(p)}")
        require(r.exitCode == 0) { "$p ${r.stderr.trim()}" }
        val text = r.stdout
        val first = text.indexOf(old)
        require(first >= 0) { "old_text not found in $p; read the file and copy the text exactly" }
        require(text.indexOf(old, first + 1) < 0) { "old_text occurs more than once in $p; include more context" }
        writeFile(p, text.substring(0, first) + new + text.substring(first + old.length))
        return "Edited $p"
    }

    suspend fun search(pattern: String, path: String): String {
        val p = rel(path)
        val r = sh("grep -rnE --exclude-dir=.git --exclude-dir=build --exclude-dir=.gradle -e ${q(pattern)} -- ${q(p)} | head -100 | cut -c1-300")
        return r.stdout.trim().ifEmpty { if (r.stderr.isNotBlank()) "error: ${r.stderr.trim()}" else "no matches" }
    }

    suspend fun shell(command: String, timeoutSec: Int): String {
        val r = exec.exec(cd + command, null, timeoutSec)
        r.error?.let { return "error: $it" }
        val out = (r.stdout + (if (r.stderr.isNotEmpty()) (if (r.stdout.isNotEmpty() && !r.stdout.endsWith("\n")) "\n" else "") + r.stderr else ""))
        val status = if (r.exitCode == 124) "killed after ${timeoutSec}s timeout" else "exit ${r.exitCode}"
        return "$status\n" + AgentTools.truncate(out.ifEmpty { "(no output)" })
    }

    /** Every file and folder in the project (build output and .git skipped), for the Files screen. */
    suspend fun entries(): List<ProjectStore.Entry> {
        val r = sh("find . -mindepth 1 \\( -name .git -o -name build -o -name .gradle -o -name node_modules \\) -prune -o -printf '%y %s %P\\n' | head -3000")
        return r.stdout.lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split(' ', limit = 3)
            if (parts.size < 3) null else ProjectStore.Entry(parts[2], parts[0] == "d", parts[1].toLongOrNull() ?: 0)
        }.sortedBy { it.path }
    }

    suspend fun cat(path: String): String {
        val p = rel(path)
        val r = sh("test -f ${q(p)} || { echo 'does not exist' >&2; exit 2; }; cat ${q(p)}")
        require(r.exitCode == 0) { "$p ${r.stderr.trim()}" }
        return r.stdout
    }

    suspend fun remove(path: String) {
        val p = rel(path)
        require(p != ".") { "refusing to delete the project folder" }
        sh("rm -rf -- ${q(p)}")
    }

    /** Raw command in the project folder (Files screen export). */
    suspend fun command(cmd: String, timeoutSec: Int = 120) = sh(cmd, timeout = timeoutSec)

    suspend fun run(name: String, args: JSONObject): String? = when (name) {
        "list_dir" -> listDir(args.optString("path", "."))
        "read_file" -> readFile(args.getString("path"), args.optInt("offset", 1), args.optInt("limit", 400))
        "write_file" -> writeFile(args.getString("path"), args.getString("content"))
        "edit_file" -> editFile(args.getString("path"), args.getString("old_text"), args.getString("new_text"))
        "search" -> search(args.getString("pattern"), args.optString("path", ".").ifEmpty { "." })
        "run_shell" -> shell(args.getString("command"), args.optInt("timeout_seconds", 120).coerceIn(1, 3600))
        else -> null
    }

    companion object {
        /** Single-quotes a string for bash. */
        fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
    }
}
