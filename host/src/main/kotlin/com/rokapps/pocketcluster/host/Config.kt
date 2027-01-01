package com.rokapps.pocketcluster.host

import com.rokapps.pocketcluster.core.KvType
import java.io.File
import java.util.Properties

/**
 * Settings from `~/.config/pocketcluster/host.properties`, overridden by `--key value` flags.
 * `model=auto` picks the biggest model in [modelsDir] that fits the phones connected right now.
 */
data class Config(
    val model: String = "auto",
    val modelsDir: File = home(".cache/pocketcluster/models"),
    val ctx: Int = 16384,
    val kv: KvType = KvType.Q8_0,
    val split: SplitMode = SplitMode.AUTO,
    val listen: String = "127.0.0.1",
    val port: Int = 18080,
    val apiKeyFile: File? = null,
    val alias: String = "cluster",
    /** MB of this computer's RAM that may hold layers; 0 = phones only. */
    val hostMb: Long = 0,
    /** Keep `output.weight` in this computer's RAM instead of the last phone's (see HostPlanner.outputOnHost). */
    val outputOnHost: Boolean = true,
    /** Before planning, free RAM on each phone: close cached apps, compact idle ones, one pressure pulse ([Squeeze]). */
    val squeeze: Boolean = true,
    /** The pulse never takes a phone below this much available RAM (measured safe on a Pixel 4: 199 MB). */
    val squeezeFloorMb: Long = 400,
    val threads: Int = 4,
    val llamaDir: File? = null,
    /** Use emulators as workers too (testing only: they live in this computer's RAM). */
    val emulators: Boolean = false,
    /** Restart onto a newly plugged phone once the server is idle. */
    val autoGrow: Boolean = true,
    /** Read a model's mmapped lookup tables once after it loads, so tokens don't wait on the disk ([Warm]). */
    val warmLookup: Boolean = true,
    val extraArgs: List<String> = emptyList(),
    /** `slim`: agent-harness requests get a short system prompt and no tools (see [PromptMode]). */
    val prompt: PromptMode = PromptMode.FULL,
    /** Own system prompt for `prompt=slim`; empty = [Slim.DEFAULT_PROMPT]. */
    val promptFile: File? = null,
    /** Hold new requests while a phone is too hot or nearly flat ([Guard]); needs the API proxy. */
    val guard: Boolean = true,
    /** Battery temperature (°C) at which new requests wait, and the one every phone must fall to. */
    val guardHotC: Double = 43.0,
    val guardResumeC: Double = 39.0,
    /** A phone at or below this battery % holds new requests until it is back at +10 (level only: see [Guard]). */
    val guardLowPct: Int = 15,
    /** Longest a request waits for the phones to cool before it gets HTTP 503. */
    val guardWaitS: Int = 900,
    /** Switch on the phone's own charge limit where adb can (Samsung "Protect battery", see [ChargeLimit]). */
    val chargeLimit: Boolean = true,
    /** Read-only status page of the cluster ([Dashboard]); 0.0.0.0 shows it to the LAN. */
    val dashboard: Boolean = true,
    val dashboardListen: String = "127.0.0.1",
    val dashboardPort: Int = 18090,
) {
    /** The host's own proxy sits on [port] when it rewrites prompts or gates requests. */
    val proxied: Boolean get() = prompt == PromptMode.SLIM || guard
    /** Where llama-server listens: [port] itself, or the next port behind the proxy. */
    val serverPort: Int get() = if (proxied) port + 1 else port
    val serverListen: String get() = if (proxied) "127.0.0.1" else listen

    fun llamaDir(tag: String) = llamaDir ?: home(".local/share/pocketcluster/llama-$tag")

    companion object {
        val FILE = home(".config/pocketcluster/host.properties")
        val STATE_DIR = home(".local/state/pocketcluster-host")

        fun home(rel: String) = File(System.getProperty("user.home"), rel)

        private fun path(s: String) = File(if (s.startsWith("~/")) System.getProperty("user.home") + s.substring(1) else s)

        fun load(flags: Map<String, String>, file: File = FILE): Config {
            val props = Properties()
            if (file.isFile) file.reader().use { props.load(it) }
            val all = props.stringPropertyNames().associateWith { props.getProperty(it).trim() } + flags
            val d = Config()
            fun s(k: String) = all[k]?.takeIf { it.isNotEmpty() }
            val unknown = all.keys - KEYS
            require(unknown.isEmpty()) { "unknown setting(s): ${unknown.joinToString()} (known: ${KEYS.joinToString()})" }
            return Config(
                model = s("model") ?: d.model,
                modelsDir = s("modelsDir")?.let(::path) ?: d.modelsDir,
                ctx = s("ctx")?.toInt() ?: d.ctx,
                kv = s("kv")?.let { KvType.valueOf(it.uppercase()) } ?: d.kv,
                split = s("split")?.let(SplitMode::parse) ?: d.split,
                listen = s("listen") ?: d.listen,
                port = s("port")?.toInt() ?: d.port,
                apiKeyFile = s("apiKeyFile")?.let(::path),
                alias = s("alias") ?: d.alias,
                hostMb = s("hostMb")?.toLong() ?: d.hostMb,
                outputOnHost = s("outputOnHost")?.toBoolean() ?: d.outputOnHost,
                squeeze = s("squeeze")?.toBoolean() ?: d.squeeze,
                squeezeFloorMb = s("squeezeFloorMb")?.toLong() ?: d.squeezeFloorMb,
                threads = s("threads")?.toInt() ?: d.threads,
                llamaDir = s("llamaDir")?.let(::path),
                emulators = s("emulators")?.toBoolean() ?: d.emulators,
                autoGrow = s("autoGrow")?.toBoolean() ?: d.autoGrow,
                warmLookup = s("warmLookup")?.toBoolean() ?: d.warmLookup,
                extraArgs = s("extraArgs")?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: d.extraArgs,
                prompt = s("prompt")?.let(PromptMode::parse) ?: d.prompt,
                promptFile = s("promptFile")?.let(::path),
                guard = s("guard")?.toBoolean() ?: d.guard,
                guardHotC = s("guardHotC")?.toDouble() ?: d.guardHotC,
                guardResumeC = s("guardResumeC")?.toDouble() ?: d.guardResumeC,
                guardLowPct = s("guardLowPct")?.toInt() ?: d.guardLowPct,
                guardWaitS = s("guardWaitS")?.toInt() ?: d.guardWaitS,
                chargeLimit = s("chargeLimit")?.toBoolean() ?: d.chargeLimit,
                dashboard = s("dashboard")?.toBoolean() ?: d.dashboard,
                dashboardListen = s("dashboardListen") ?: d.dashboardListen,
                dashboardPort = s("dashboardPort")?.toInt() ?: d.dashboardPort,
            )
        }

        val KEYS = setOf(
            "model", "modelsDir", "ctx", "kv", "split", "listen", "port", "apiKeyFile", "alias",
            "hostMb", "outputOnHost", "squeeze", "squeezeFloorMb", "threads", "llamaDir", "emulators", "autoGrow", "warmLookup", "extraArgs", "prompt", "promptFile",
            "guard", "guardHotC", "guardResumeC", "guardLowPct", "guardWaitS", "chargeLimit",
            "dashboard", "dashboardListen", "dashboardPort",
        )
    }
}
