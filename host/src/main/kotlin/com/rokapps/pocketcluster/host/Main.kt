package com.rokapps.pocketcluster.host

import org.json.JSONObject
import java.io.File
import java.net.URL
import kotlin.system.exitProcess

private const val USAGE = """pocketcluster-host — this computer coordinates, USB phones lend their RAM.

  pocketcluster-host setup            download llama.cpp (same build as the phones) for this computer
  pocketcluster-host up [--k v ...]   switch USB phones to Worker, load the model, serve, keep it alive
  pocketcluster-host plan [--k v ...] show what would be loaded where (phones are switched to Worker)
  pocketcluster-host plan --assume 3700,3950,9000 [--model ...]
                                      dry run for phones you don't have (MB available each after a
                                      squeeze); touches no phone
  pocketcluster-host models           models in the models folder, biggest first
  pocketcluster-host status           what the running supervisor is doing
  pocketcluster-host dashboard        only the status web page, for a supervisor already running
                                      (`up` starts it by itself: dashboard=true)

Settings (~/.config/pocketcluster/host.properties, or --key value):
  model=auto|<file or name>  ctx=16384  kv=q8_0|f16|q4_0  split=auto|layer|tensor  port=18080
  listen=127.0.0.1  apiKeyFile=<file>  alias=cluster  hostMb=0  threads=4  modelsDir=...
  outputOnHost=true  (keep the output matrix, ~0.8 GB for a 9B, in this computer's RAM, not a phone's)
  squeeze=true  squeezeFloorMb=400  (before planning: close background apps, compact, one memory pulse)
  guard=true  guardHotC=43  guardResumeC=39  guardLowPct=15  guardWaitS=900  (new requests wait while a phone is hot or flat)
  chargeLimit=true  (switch on the phone's own battery protection where adb can: Samsung)
  dashboard=true  dashboardListen=127.0.0.1  dashboardPort=18090  (0.0.0.0 shows the page to the LAN)
  llamaDir=...  emulators=false  autoGrow=true  warmLookup=true  extraArgs="..."
  prompt=full|slim  (slim: coding-agent requests get a short system prompt and no tools; llama-server
                     then listens on port+1 behind this host)   promptFile=<own system prompt>
"""

fun main(args: Array<String>) {
    // The JVM picks ASCII under a POSIX locale (containers, systemd): "·", "—", "°" became "?".
    System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"))
    val cmd = args.firstOrNull() ?: run { print(USAGE); exitProcess(1) }
    val allFlags = parseFlags(args.drop(1))
    val assume = allFlags["assume"]
    val flags = allFlags - "assume"
    val cfg = runCatching { Config.load(flags) }.getOrElse { System.err.println(it.message); exitProcess(2) }
    val info = BuildInfo.load()
    when (cmd) {
        "setup" -> setup(cfg, info)
        "up" -> Supervisor(cfg, info = info).run()
        "plan" -> plan(cfg, info, assume)
        "models" -> Models.biggestFirst(Models.scan(cfg.modelsDir)).forEach {
            println("%-48s %6.1fB params  %6d MB  %s, %d layers".format(it.name, it.params / 1e9, it.layout.totalBytes / (1 shl 20), it.layout.arch, it.layout.nLayers))
        }
        "status" -> status()
        "dashboard" -> { Dashboard.standalone(cfg); Thread.currentThread().join() }
        "version", "--version" -> println("pocketcluster-host ${info.version} (llama.cpp ${info.llamaTag})")
        else -> { print(USAGE); exitProcess(1) }
    }
}

/** Phones that aren't plugged in, for `plan --assume`: MB available on each (what a squeeze leaves). */
fun assumedPhones(spec: String): List<Phone> = spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }.mapIndexed { i, v ->
    val mb = requireNotNull(v.toLongOrNull()) { "--assume takes MB per phone, like 3700,3950,9000 (got $v)" }
    Phone("assumed-$i", "phone ${i + 1} ($mb MB free)", 0, 30000 + i, mb, 0, "")
}

fun parseFlags(a: List<String>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    var i = 0
    while (i < a.size) {
        val k = a[i]
        require(k.startsWith("--")) { "expected --key value, got $k" }
        if ('=' in k) { out[k.removePrefix("--").substringBefore('=')] = k.substringAfter('='); i++; continue }
        require(i + 1 < a.size) { "missing value for $k" }
        out[k.removePrefix("--")] = a[i + 1]; i += 2
    }
    return out
}

private fun plan(cfg: Config, info: BuildInfo, assume: String? = null) {
    val phones = if (assume != null) assumedPhones(assume) else {
        val s = Supervisor(cfg, info = info)
        s.candidates().mapNotNull(s::prepare)
    }
    if (phones.isEmpty()) { println("No USB phone with PocketCluster found (adb devices)."); return }
    phones.forEach { println("phone ${it.name}: ${it.availMb} MB available, app ${it.version}, rpc ${it.endpoint}") }
    val models = if (cfg.model == "auto") Models.biggestFirst(Models.scan(cfg.modelsDir))
    else listOfNotNull(Models.resolve(cfg.model, cfg.modelsDir))
    for (m in models) {
        val hp = HostPlanner.plan(phones, m.layout, cfg.ctx, cfg.kv, cfg.split, Supervisor.memAvailableMb(), cfg.hostMb, cfg.outputOnHost)
        println("\n${m.name} (${"%.1f".format(m.params / 1e9)}B):")
        print(HostPlanner.describe(hp))
        if (cfg.model == "auto" && hp.fits) { println("\n→ model=auto picks ${m.name}"); return }
    }
}

private fun status() {
    val f = File(Config.STATE_DIR, "state.json")
    if (!f.isFile) { println("Not running (no ${f.path})."); return }
    val o = JSONObject(f.readText())
    val ago = (System.currentTimeMillis() - o.optLong("since")) / 1000
    println("${o.optString("state").uppercase()}: ${o.optString("note")} (${ago}s ago)")
    println("model ${o.optString("model")}  ctx ${o.optInt("ctx")}  kv ${o.optString("kv")}  split ${o.optString("split")}")
    println("serving ${o.optString("url")} as \"${o.optString("alias")}\"  prompt ${o.optString("prompt", "full")}")
    print(o.optString("plan"))
    val phones = o.optJSONArray("phones") ?: return
    for (i in 0 until phones.length()) {
        val p = phones.getJSONObject(i)
        val s = runCatching { JSONObject(URL("http://127.0.0.1:${p.optInt("statusPort")}/status").readText()) }.getOrNull()
        if (s == null) { println("  ${p.optString("name")}: unreachable"); continue }
        println("  ${p.optString("name")}: ${s.optString("activity")} · ${s.optLong("availMb")} MB free · ${s.optInt("batteryPct")}%" +
            (if (s.optBoolean("charging")) " charging" else "") + (s.optDouble("tempC").takeIf { !it.isNaN() }?.let { " · %.0f°C".format(it) } ?: "") +
            (s.optInt("thermal", -1).takeIf { it >= 1 }?.let { " · thermal status $it" } ?: ""))
    }
}

/**
 * Downloads llama.cpp's own Linux x64 build of the tag the phones run (RPC must match). The official
 * build links libgomp; on systems without it (e.g. a slim Debian container) a copy is fetched from
 * Debian's archive into the same folder.
 */
private fun setup(cfg: Config, info: BuildInfo) {
    val dir = cfg.llamaDir(info.llamaTag)
    val bin = File(dir, "llama-server")
    if (!bin.canExecute()) {
        val tag = info.llamaTag
        val url = "https://github.com/ggml-org/llama.cpp/releases/download/$tag/llama-$tag-bin-ubuntu-x64.tar.gz"
        val tmp = File(dir.parentFile, "llama-$tag.tar.gz").apply { parentFile.mkdirs() }
        println("downloading $url")
        sh("curl", "-fsSL", "--retry", "3", "-o", tmp.path, url)
        val x = File(dir.parentFile, "llama-$tag-extract").apply { deleteRecursively(); mkdirs() }
        sh("tar", "-xzf", tmp.path, "-C", x.path)
        val inner = x.listFiles()!!.singleOrNull { it.isDirectory } ?: x
        dir.deleteRecursively(); check(inner.renameTo(dir)) { "could not move $inner to $dir" }
        x.deleteRecursively(); tmp.delete()
    }
    var out = version(dir)
    if ("libgomp.so.1" in out) {
        println("libgomp missing: fetching Debian's libgomp1 into $dir")
        val deb = File(dir, "libgomp1.deb")
        sh("curl", "-fsSL", "-o", deb.path, "https://deb.debian.org/debian/pool/main/g/gcc-12/libgomp1_12.2.0-14+deb12u1_amd64.deb")
        val x = File(dir, "deb").apply { mkdirs() }
        sh("dpkg-deb", "-x", deb.path, x.path)
        x.walk().filter { it.name.startsWith("libgomp.so.1") }.forEach { it.copyTo(File(dir, it.name), overwrite = true) }
        x.deleteRecursively(); deb.delete()
        out = version(dir)
    }
    println(out.trim())
    check("build ${info.llamaTag.removePrefix("b")}" in out) { "llama-server in $dir does not run or is not ${info.llamaTag}" }
    println("ready: $dir")
}

private fun version(dir: File): String {
    val pb = ProcessBuilder(File(dir, "llama-server").path, "--version").redirectErrorStream(true)
    pb.environment()["LD_LIBRARY_PATH"] = dir.path
    val p = pb.start()
    return p.inputStream.bufferedReader().readText().also { p.waitFor() }
}

private fun sh(vararg cmd: String) {
    val code = ProcessBuilder(*cmd).inheritIO().start().waitFor()
    check(code == 0) { "${cmd.first()} failed ($code)" }
}
