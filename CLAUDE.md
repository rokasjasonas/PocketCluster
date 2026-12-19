# PocketCluster — agent notes

Android app that pools several phones into one llama.cpp cluster: workers lend RAM/CPU over
llama.cpp's RPC backend, one coordinator phone loads the model across all of them and hosts an
OpenAI-compatible server. Kotlin + Jetpack Compose, single `:app` module, package
`com.rokapps.pocketcluster`. Sideload-only (no Play constraints assumed).

## Layout
- `scripts/build-llama.sh` — cross-compiles llama.cpp (tag pinned in `llama.cpp.version`) with the
  NDK into `app/src/main/jniLibs/<abi>/` (gitignored). Runs automatically as `:app:buildLlama`
  before `preBuild`; re-runs only when the tag or script changes. Source + build trees live in
  `~/.cache/pocketcluster/` (shared by all worktrees, ~3 min per ABI cold).
- `core/Cluster.kt` — roles (Idle / Worker / Coordinator), process orchestration, peer selection.
- `core/Planner.kt` — memory plan + `--tensor-split` (pure, unit-tested in `PlannerTest`).
- `core/Discovery.kt` — NSD (`_pocketcluster._tcp.`) + manual peers; polls each peer's status.
- `core/StatusServer.kt` — worker's `GET /status` JSON (live free RAM) on port 28051.
- `core/NativeProcess.kt` — runs the executables, PID file to kill strays after a crash.
- `core/ClusterService.kt` — foreground service (specialUse) + wake lock + Wi-Fi low-latency lock.
- `core/Models.kt` — GGUF download (resumable, multi-part) / import into external files `models/`.
- `core/HuggingFace.kt` — Hub search (`/api/models?filter=gguf`) + repo tree → downloadable
  variants; `GgufFiles` handles split naming (`-00001-of-0000N.gguf`).
- `core/RamCleaner.kt` — "Free up RAM": `killBackgroundProcesses` per package on Android ≤13,
  `am kill-all` through Shizuku (reflection on private `Shizuku.newProcess`) on 14+.
- `core/Markdown.kt` — tiny pure Markdown parser (`MarkdownTest`); `ui/MarkdownText.kt` renders it.
- `core/ChatSession.kt` — Chat tab state, app-scoped so leaving the tab keeps the conversation
  and a streaming reply.
- `core/agent/` — the Agent tab: `Agent` (loop, approvals, settings), `AgentClient` (streaming
  OpenAI tool calls, stitched by `index`), `AgentTools` (workspace-confined file tools + shell;
  `AgentToolsTest`), `Web` (SearXNG / Brave / DuckDuckGo-lite + page-to-text; `WebTest`),
  `ApprovalNotifier` (Allow/Deny notification actions).
- `core/phone/` — `PhoneService` (accessibility service, does nothing by itself) and
  `PhoneControl` (numbered screen dump + tap/type/scroll/keys/open_app).
- `ui/` — five tabs: Cluster, Models, Server, Chat, Agent.

## How the cluster works (don't break these)
- Executables ship as `libllama-server.so` / `libggml-rpc-server.so` in jniLibs and are exec'd
  from `nativeLibraryDir` (W^X: apps targeting 29+ cannot exec files they wrote). Requires
  `useLegacyPackaging = true` / `extractNativeLibs`. `LD_LIBRARY_PATH`, `HOME`, `LLAMA_CACHE`
  are set in `NativeBinaries.env` — rpc-server `-c` dies without a writable cache dir.
- CPU backends are `GGML_BACKEND_DL` + `GGML_CPU_ALL_VARIANTS`: ggml dlopens the best
  `libggml-cpu-android_armv*.so` from the executable's directory at runtime.
- The coordinator runs its OWN rpc-server on 127.0.0.1:28053 and lists it first in `--rpc`.
  With a CPU-only host and `-ngl 999`, llama.cpp would otherwise put every layer on remote RPC
  devices and leave the coordinator's RAM unused.
- rpc-server reports TOTAL RAM as free, so `--fit off` and an explicit `--tensor-split` from
  Planner (based on each phone's `availMem`) are mandatory.
- llama-server does NOT abort if an `--rpc` endpoint is unreachable; it logs
  "Failed to connect" and silently loads onto fewer devices. Cluster treats that line as fatal.
- RAM limits: each phone's owner sets "Max RAM this phone lends" (`Cluster.ownLimitMb`, reported
  as `limitMb` in `/status`); the coordinator can further cap each worker (`Cluster.setPeerCap`).
  `Planner.combineLimits` takes the stricter. Enforcement is via the plan/`--tensor-split` only —
  rpc-server itself has no memory flag, so a non-PocketCluster coordinator could ignore it.
- Limits only take effect at load time (llama.cpp fixes the split). `Cluster.activePlan` keeps the plan
  the server was started with; `pendingChanges()` diffs it against current limits, ticks and context
  (and flags a worker that reports phase Waiting while the server is Ready: it restarted and lost its
  part). The Server tab shows that diff with "Restart server to apply" (`restartServer()`).
- Limit sliders span usable *total* RAM, not free RAM. Free RAM falls once a model is loaded; with a
  free-RAM range the slider shrank under a saved limit and reset itself mid-drag every 3 s.
- Worker status (`WorkerMonitor.kt`): rpc-server runs with `GGML_RPC_DEBUG=1`. That logs connects,
  `[alloc_buffer] … size: 604.15 MiB` (the first after a connect = weights, then KV + compute) and one
  `[graph_compute]`/`[graph_recompute]` line per step. These lines are parsed but hidden from the log.
  Receive progress = process RSS growth since the weights buffer was allocated (there's no per-tensor
  line); RSS starts at ~100 MB of libraries. Computing = a step line in the last 1.5 s (CPU alone was
  0.5 cores for a 23% share: too close to call). `/status` carries `activity` + `activityPhase`;
  coordinators poll with `?from=<name>&using=1`, so a worker can say who it lends to.
- Split GGUFs: all parts are downloaded flat into `models/`; llama-server gets part 1 and finds the
  rest by name. `LocalModel` groups parts; incomplete sets are flagged.
- Ports are deliberately below 32768 (status 28051, worker RPC 28052, local RPC 28053, API 8080):
  a real Pixel 4 had 50012–50059 (incl. llama.cpp's default 50052) already bound.

## Agent / phone control (don't break these)
- llama-server b13468 has jinja on by default, so OpenAI `tools` work with Qwen3 templates. Verified
  with a direct curl returning `finish_reason: tool_calls`.
- Context use comes from llama-server's final SSE chunk: `timings.cache_n + prompt_n + predicted_n`
  (or `usage.total_tokens` with `stream_options.include_usage`); the window from `GET /props`
  (`default_generation_settings.n_ctx`). Over-long requests fail with HTTP 400
  `exceed_context_size_error` (`n_prompt_tokens`, `n_ctx`) → `ContextFullException` → `Agent.compact()`
  blanks old tool results / write bodies and retries; past 75% it compacts proactively.
- Live status: `return_progress: true` gives `prompt_progress {total, cache, processed}` chunks;
  `/slots` `next_token[0].n_decoded` (polled 1 Hz) counts tokens even while llama-server holds back
  text it may still parse as a tool call — without it the screen sat silent for minutes.
  llama-server extras (`return_progress`, `chat_template_kwargs`) are only sent when `/props`
  answers (or it is the local server).
- Stop must `disconnect()` the HttpURLConnection (watchdog child coroutine): coroutine cancellation
  alone can't interrupt a blocked `readLine()`, so Stop did nothing and the UI stayed locked.
  llama-server then frees the slot (`is_processing: false`) because its client went away.
- `max_tokens` 4096 per agent turn: a broken model (IQ1_S 0.6B) rambles until the window is full.
- Thinking is off by default for the agent (`chat_template_kwargs.enable_thinking=false`): Qwen3-0.6B
  thought ~2K tokens per step (minutes at 6 tok/s) and still ended the task with one line.
- Nudges (max 3 per task): plan-only first reply (no tool used yet), a failed last tool (`exit N`,
  `error: …`), text that announces a step / hands it back to the user (`Agent.announcesAction`), or
  a claimed result before any tool ran (`Agent.claimsDone`); work-like replies get a forced tool turn.
  0.6B still hallucinates "I created the file" after a nudge — that is the model, not the loop.
- Tool results are truncated head+tail to 8 KB; the system message is rebuilt on every send so
  toggling web/phone takes effect mid-session.
- Workspace = `filesDir/workspace/<project>` (internal). It used to be on /sdcard/Android/data (FUSE:
  no chmod, exec bits or symlinks); `Agent.migrateWorkspace` copies the old one once. Apps targeting
  29+ still can't exec files they wrote (`./x.sh` → Permission denied), so the agent must use
  `sh x.sh`. `adb shell run-as` is a different SELinux domain where `./x.sh` works: don't test exec there.
- `Agent.DEFAULT_INSTRUCTIONS` (editable in Setup, stored only when changed) teach those Android
  rules; `AgentTools.shellHint` appends a `hint:` line to failed run_shell results.
- Forcing a tool call: llama-server b13468 accepts `tool_choice: "required"` but does NOT enforce it
  for Qwen3 (plain text came back). With a `<tool_call>` chat template (from `/props`) the nudge turn
  pre-fills the assistant message with `<tool_call>\n` instead; the server parses prefill + output as
  a normal (streamed) tool call. Other servers get `tool_choice: required`.
- `/<project>/x` paths map to the project root (0.6B wrote `/scratch/greet.sh`).
- `AgentClient.repeating` cuts a reply whose sentences loop (4× in the last 3000 chars).
- `Agent.diagnostics()` = the "Copy" report; it redacts every known key. The llama-server log's first
  line is the command line with `--api-key`.
- `PhoneControl` refuses an index-based tap/type if the foreground package changed since the last
  screen dump or the node no longer refreshes. Without that, a stale index tapped the old
  coordinates in whatever app was in front.
- `ClusterService` stops ITSELF when idle (`idleWatch`); callers only start it. `onStartCommand`
  calls `startForeground` every time. Stopping it from outside raced `startForegroundService` and
  crashed with `ForegroundServiceDidNotStartInTimeException`.
- Network search (`Discovery.scanSubnets`) does one HTTP `/status` GET per address (500 ms connect).
  A separate bare TCP probe stalled single-threaded status servers. Tailscale's 100.x/10 is skipped.

Testing phone control on the emulator: enable the service with
`adb shell settings put secure enabled_accessibility_services com.rokapps.pocketcluster/com.rokapps.pocketcluster.core.phone.PhoneService`
(adb-installed apps are not "restricted"). The emulator can use the Pixel's server as a remote
endpoint (`http://<pixel-wifi-ip>:8080` + its API key). Network search can be tested on the
emulator against a fake `/status` server on the host at 10.0.2.2:28051.

## Building (Linux)
```sh
export JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-17-amd64-linux.2   # system java is a JRE (no javac)
./gradlew :app:testDebugUnitTest :app:assembleDebug
```
`local.properties` (gitignored) must contain `sdk.dir=/home/rokas/Android/Sdk`; copy it into a
fresh worktree. Versions come from git tags (`vX.Y.Z`; `-dev` suffix off-tag): tag before a
release build. Release artifact: debug-signed APK `PocketCluster-<tag>-debug.apk` (arm64-v8a +
x86_64; x86_64 exists for emulator testing).

## Testing "Free up RAM"
Pixel 4 (Android 13) exercises the direct path. The API 36 emulator exercises Shizuku: install the
official Shizuku APK (GitHub RikkaApps/Shizuku releases, signer CN=Rikka), start it with
`adb shell $(pm path moe.shizuku.privileged.api | sed 's/package://;s/base.apk/lib\/x86_64\/libshizuku.so/')`,
then tap the button and "Allow all the time". Count `cch` lines in `dumpsys activity processes`
before/after to see the effect.

## Testing two nodes with one phone
An x86_64 emulator (AVD `pocketcluster-worker`) can be a worker. Boot it with BOTH
`ANDROID_SDK_ROOT=~/Android/Sdk ANDROID_HOME=~/Android/Sdk` (the env's ANDROID_HOME points at
/opt/android-sdk, which has no system images): `emulator -avd pocketcluster-worker -no-window
-no-audio -no-snapshot -gpu swiftshader_indirect -port 5560`. Tunnel it to the USB phone:
`adb -s emulator-5560 forward tcp:28051 tcp:28051` (+28052), then
`adb -s <phone> reverse tcp:28051 tcp:28051` (+28052), and add peer `127.0.0.1:28051` on the phone.
NSD auto-discovery can't be tested this way (emulator is NATed) — needs two real phones on Wi-Fi.
