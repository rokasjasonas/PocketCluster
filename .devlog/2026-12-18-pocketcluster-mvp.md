# 2026-12-18 — PocketCluster MVP: pooling phones into one llama.cpp cluster

## 23:00 — Shipping llama-server inside an APK without Termux

**Tags:** android, llama.cpp, ndk, w^x

The goal was an Android app where several phones pool their RAM to run a model none could load
alone, with one phone hosting an OpenAI-compatible server. llama.cpp's RPC backend already does
the distributed part (`ggml-rpc-server` on helpers, `llama-server --rpc a:p,b:p` on the main
host). The hard part is running those executables from a normal app.

### Problem
Since Android 10 (targetSdk 29+), apps cannot `exec()` files they downloaded or wrote into
their data directory (W^X). Termux works around this by targeting SDK 28, which also locks it
out of the Play Store.

### Solution
Ship the executables as fake shared libraries. Files in `nativeLibraryDir` are installed by
the system and are executable:

```sh
cp "$BUILD/bin/llama-server"    "$OUT/libllama-server.so"
cp "$BUILD/bin/ggml-rpc-server" "$OUT/libggml-rpc-server.so"
```
```kotlin
// app/build.gradle.kts
packaging { jniLibs { useLegacyPackaging = true } }   // extract .so files to disk
```
At runtime: `ProcessBuilder(nativeLibraryDir + "/libllama-server.so", ...)` with
`LD_LIBRARY_PATH=nativeLibraryDir`.

CPU builds use `-DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON`. ggml then builds
`libggml-cpu-android_armv8.0_1.so` … `armv9.2_2.so` and dlopens the best one *from the
executable's directory*. Because those files are already named `lib*.so`, they work in jniLibs as-is.
On a Pixel 4 (Snapdragon 855):
```
load_backend: loaded CPU backend from /data/local/tmp/pc/libggml-cpu-android_armv8.2_2.so
```

### Tips & gotchas
- `rpc-server -c` (tensor cache) exits immediately if `$HOME` is unset, and it is unset for
  app processes:
  `Failed to create cache directory: /.cache/llama.cpp/rpc`. Set `HOME` and `LLAMA_CACHE`.
- Stripped arm64 payload: 17 files, 28 MB. x86_64 (for the emulator): 43 MB. The APK with
  both ABIs is 62 MB.
- The machine's default `java` was a JRE without `javac`. Gradle's provisioned
  `~/.gradle/jdks/eclipse_adoptium-17-*` works as `JAVA_HOME`.

### Blog angle
"Running llama.cpp's server on Android without Termux: the lib*.so trick."

## 23:10 — Three llama.cpp RPC behaviours that would have bitten silently

**Tags:** llama.cpp, rpc, distributed-inference

### Problem / findings
1. **An unreachable RPC worker is not an error.** With the worker down, llama-server logged
   `E Failed to connect to 127.0.0.1:50052` and then happily served the model from the local
   CPU alone. The app now treats that log line as fatal. It also TCP-probes every worker before launch.
2. **rpc-server reports total RAM as free:** `CPU: CPU (5465 MiB, 5465 MiB free)` on a phone
   with 2.7 GB actually available. llama.cpp's default `--fit on` would overcommit, and Android's
   low-memory killer would take out the worker mid-load. The app asks each phone for live
   `ActivityManager.MemoryInfo.availMem` over a tiny HTTP `/status` endpoint, computes
   `--tensor-split` itself and passes `--fit off`.
3. **With a CPU-only host, `-ngl 999` puts every layer on RPC devices**, so the coordinator's
   own RAM goes unused (`--tensor-split` only weighs offload devices). Fix: the coordinator also
   runs a private `rpc-server` on `127.0.0.1` and lists itself first in `--rpc`. Every device
   is then an RPC device and the split stays uniform.

Final coordinator command (`core/Cluster.kt`):
```
libllama-server.so -m model.gguf --host 0.0.0.0 --port 8080 --api-key <key> -c 4096 -np 1
  -ngl 999 --fit off --rpc 127.0.0.1:28053,<worker>:28052 --tensor-split 1598,3105
```

### Blog angle
"Distributed llama.cpp fails open: what to check before trusting a split."

## 23:25 — Port 50052 was already taken on a stock Pixel

**Tags:** android, networking, gotcha

The adb reverse tunnel for the two-node test failed with `cannot bind listener: Address
already in use`. `netstat -ltn` on the Pixel 4 showed listeners on almost every port
**50012–50059**, including 50051 (gRPC's default) and 50052 (llama.cpp's rpc default), plus
dozens more in 38000–48000. All of these sit inside Linux's ephemeral range (32768–60999).
The fixed ports moved below it: status 28051, worker RPC 28052, local RPC 28053. A worker that
can't bind now falls back to Idle instead of advertising itself.

### Blog angle
"Don't pick fixed ports in the ephemeral range, even on a phone."

## 23:30 — Milestone: two-node inference works end to end

**Tags:** milestone, testing

Test rig: one Pixel 4 over USB, plus an x86_64 emulator (`pocketcluster-worker` AVD) running the
same APK as a worker. The emulator is NATed, so the ports go through adb tunnels:
```sh
adb -s emulator-5560 forward tcp:28051 tcp:28051 && adb -s emulator-5560 forward tcp:28052 tcp:28052
adb -s <pixel> reverse tcp:28051 tcp:28051 && adb -s <pixel> reverse tcp:28052 tcp:28052
# then on the Pixel: Cluster → Add by IP → 127.0.0.1:28051
```
Results with Qwen3-0.6B Q8_0, ctx 4096:
| setup | generation | prompt |
|---|---|---|
| Pixel 4 alone | ~21 tok/s | ~73 tok/s |
| Pixel (34%) + emulator (65%) via USB tunnel | ~10 tok/s | ~35 tok/s |

The worker held its share: its free RAM dropped by ~650 MB, 158 MB of tensors were cached, and
its status showed `clients: 1`. Stopping the server killed both processes and released the
worker's RAM. A request from another machine on the LAN worked with the API key; without it the
server returned HTTP 401.

Not yet verified: NSD auto-discovery between two real phones (the emulator can't see the LAN),
Exynos devices, and any model large enough to *need* the split.

### Media & examples
- `assets/2026-12-18-cluster-tab-peer.png`: Cluster tab with the emulator worker found (3.9 GB free).
- `assets/2026-12-18-server-two-node-plan.png`: memory plan split 34% / 65%, serving.
- `assets/2026-12-18-chat-two-node.png`: in-app chat streamed across both nodes, 8.6 tok/s.

### Blog angle
"Testing a phone cluster with one phone and an emulator."

## 23:45 — RAM limits per worker + Hugging Face model browser (v0.2.0)

**Tags:** android, llama.cpp, huggingface, ux

Two requested features. **RAM limiter**: every phone sets "Max RAM this phone lends" and
reports it in `/status` as `limitMb`. The coordinator can additionally cap each worker. The
planner uses `min(auto-usable, owner limit, coordinator cap)` to compute `--tensor-split`.
**Model downloader**: search the Hugging Face Hub for GGUF repos, expand a repo to see each
quantisation with its size, a "fits / needs more phones" badge against the live pool, and Get.

### Solution
- Hub API used (no auth):
  `GET /api/models?search=<q>&filter=gguf&sort=downloads&direction=-1&limit=30` and
  `GET /api/models/<repo>/tree/main?recursive=true`. Size is under `lfs.size` (fallback `size`).
  Download URL: `https://huggingface.co/<repo>/resolve/main/<path>` (307 redirect to the CDN).
- Split GGUFs (`name-00001-of-00003.gguf`, often in per-quant subfolders) are grouped into one
  variant and downloaded part by part into one flat folder. llama-server is given part 1 and finds
  the rest by name.

### Verification (Pixel 4 coordinator + emulator worker over adb tunnels)
- Worker limit 1.0 GB → the worker's share dropped from 65% to 37% of Qwen3-0.6B. With the
  coordinator cap at 512 MB as well, the plan used 512 MB (the stricter limit). The worker's free
  RAM then fell by **290 MB against a planned 312 MB**.
- Split loading: `llama-gguf-split --split --split-max-size 350M` (the arm64 build from the
  llama.cpp build tree, run on the phone) produced 2 parts. The app listed them as one 609 MB
  model, served it across both nodes and answered at 10.9 tok/s.
- HF browser: searched `Qwen3-0.6B`, expanded `unsloth/Qwen3-0.6B-GGUF`, downloaded
  `UD-IQ1_S` (204 MB) with live progress.

### What didn't work / gotchas
- The first variant list for `unsloth/Qwen3.8-27B-GGUF` showed a "Q4_0 · 1.3 GB" entry. It was
  `MTP/mtp-Qwen3.8-27B-Q4_0.gguf`, a multi-token-prediction draft head, not a model. Filter out
  `mmproj*`, `imatrix*`, `mtp-*` / `MTP/` and `*-draft*`. Labels now show the filename under the quant tag.
- A stray automation tap deleted a model instantly. Delete now asks first (and says how much it frees).
- The IME stayed open after Search, so the results were hidden behind the keyboard. Search now hides it.
- Downloads completing called `ClusterService.sync()` from *inside* the coroutine, while the
  job was still active, so the foreground service never stopped. Fixed with
  `job.invokeOnCompletion { onDone() }`.
- Kotlin: a `Device.usableMb` property next to `Planner.usableMb()` made the type checker
  recurse ("Type checking has run into a recursive problem"). Fixed with explicit types and
  `Planner.usableMb(...)`.

### Media & examples
- `assets/2026-12-18-ram-limit-worker-cap.png`: worker row shows "owner limit 1.0 GB · your cap 512 MB" with the cap slider.
- `assets/2026-12-18-hf-browser-variants.png`: quantisation list with sizes and fit badges (from before the MTP filter).
- `assets/2026-12-18-hf-download-progress.png`: download in progress with Pause.

### Blog angle
"A model store for a phone cluster: what 'will it fit?' means when the RAM is spread over five devices."

## 2026-12-19 00:05 — "Free up RAM" across Android versions, model sizes in search (v0.3.0)

**Tags:** android, shizuku, memory, huggingface

**Free up RAM** closes other apps' background processes so a phone has more to lend. The
problem: Android 14 changed `ActivityManager.killBackgroundProcesses(pkg)` so that it only
affects the *caller's own* processes. On 14+ an ordinary app can no longer close other apps at all.

### Solution
- Android ≤13: `KILL_BACKGROUND_PROCESSES` (normal permission) + `QUERY_ALL_PACKAGES`
  (fine for sideload), then `killBackgroundProcesses` for every installed package.
- Android 14+: run the shell's `am kill-all` through **Shizuku**, which runs a server with shell
  (uid 2000) privileges after a one-time start over wireless debugging. Shizuku API 13 made
  `newProcess` private (the official route is a bound UserService). For one command, reflection is enough:
```kotlin
val m = Shizuku::class.java.getDeclaredMethod("newProcess",
    Array<String>::class.java, Array<String>::class.java, String::class.java).apply { isAccessible = true }
(m.invoke(null, arrayOf("am", "kill-all"), null, null) as ShizukuRemoteProcess).waitFor()
```
- Manifest needs `rikka.shizuku.ShizukuProvider` (authority `${applicationId}.shizuku`,
  permission `INTERACT_ACROSS_USERS_FULL`) for the permission handshake.
- `availMem` rises asynchronously after kills, so the result samples it 6× over 3 s and keeps the max.

### Results
| device | path | cached processes | free RAM |
|---|---|---|---|
| Pixel 4, Android 13 | direct | 68 → 9 | 1.9 → 2.9 GB (+966 MB) |
| emulator, API 36 | Shizuku | 129 → 9 | 3.8 → 4.2 GB (+456 MB) |

**Model sizes in search**: the Hub search accepts `expand[]=gguf`, which returns the GGUF header
summary per repo, including `total` (parameter count) and `architecture`. The estimate
`params × 4.85 bits / 8` lands within 3% of real Q4_K_M files (Qwen3-30B-A3B: estimate 18.5 GB,
file 18.56 GB). Each search result now shows the parameter count, an estimated Q4_K_M size and a
fits badge without fetching 30 file trees. `expand[]=gated` flags login-only repos.

### Tips & gotchas
- `expand[]` replaces the default fields, so `downloads`/`likes` must be requested explicitly too.
  Unknown names fail loudly with the list of valid ones.
- Format numbers with `Locale.US` when post-processing strings: in a Lithuanian locale
  `"%.1f".format(8.0)` is `8,0`, and the `".0B"` trim silently stops working.

### Media & examples
- `assets/2026-12-19-free-ram-android13.png`: "Freed 966 MB · 1.9 GB → 2.9 GB free".
- `assets/2026-12-19-shizuku-permission.png`: Shizuku's "Allow PocketCluster…" prompt.
- `assets/2026-12-19-hf-list-sizes.png`: search results with params, Q4 size and fit badges.

### Blog angle
"Android 14 took away 'close other apps': getting it back with Shizuku."

## 2026-12-19 — v0.4.0: agent tab, phone control, markdown, network search

### What changed
- **Agent tab** (Claude Code-style loop): streaming OpenAI tool calls against llama-server, with tools for
  files, shell, web, and phone. Approvals appear in-app and as a heads-up notification with
  Allow / Deny / Allow all.
- **Phone control** through an AccessibilityService: a numbered screen dump (`[10] FrameLayout "Alarm" (tap) @108,2232`)
  plus tap/type/scroll/keys/open_app. Every action returns the new screen.
- **Markdown** in chat, from our own 150-line parser. `multiplatform-markdown-renderer` 0.46 needs
  Kotlin stdlib 2.4.x and the project is on 2.3.21.
- **Chat keeps its state** across tabs (`ChatSession` held by the Application).
- **Search network**: a /24 sweep for workers when mDNS is filtered.
- **RAM slider**: the far right / **Max** button means "max available". It used to be the far
  left, which read as zero.

### Errors & fixes
- `ForegroundServiceDidNotStartInTimeException` (crash + ANR on the Pixel). `ClusterService.sync()`
  called `stopService()` right after `startForegroundService()` when a download or server failed
  fast, so `startForeground` never ran. Fix: callers only start the service, `onStartCommand`
  always calls `startForeground`, and the service `stopSelf()`s when `needsForeground` is false.
- Chat prompt field floated one navigation-bar height above the keyboard. `imePadding()` inside a
  Scaffold whose padding already counted the nav bar. Fix: `padding(pad).consumeWindowInsets(pad).imePadding()`
  on the content, and hide the bottom bar while the IME is visible.
- The context field could not be retyped: it clamped on every keystroke (`""` was ignored and
  `8` jumped to 512), and adb typing produced 131072. Fix: keep the raw text, apply only valid
  values, and add 4K/8K/16K/32K presets.
- Network search missed a worker on the first try. The bare TCP probe stalled the
  single-threaded test server, so the follow-up GET timed out. Fix: one GET per address.
- **Stale index tap**: the model tapped `#10` ("Alarm" in Clock) after the screen had changed to
  PocketCluster. The tap hit our Cluster tab at the same coordinates. Fix: refuse index actions when
  the foreground package changed or the node no longer refreshes, and return the fresh screen.

### Decisions
- Accessibility service over Shizuku for phone control. It works on every Android version without
  re-arming after reboot, and accessibility services are exempt from background-activity-start
  limits, so `open_app` works while the agent runs in the background. Off by default, plus a separate in-app toggle.
- Read-only phone actions (`screen`, `list_apps`) skip approval once the user enabled phone control;
  anything that taps or types asks.
- Web search: DuckDuckGo html/lite and Mojeek both served bot checks to a scripted client. So
  search uses a user-configured SearXNG URL or Brave API key, with DDG lite as best effort.
  `web_fetch` always works.

### Results
- Pixel 4, Qwen3-0.6B Q8, 8K ctx: chat ~18 tok/s; the agent made a proper `write_file` call, approved
  in-app (notification id 7 posted), and wrote the file. With the 6-tool prompt, 0.6B sometimes
  *describes* calls instead of making them. The system prompt now says "Act by calling the tools".
- Emulator agent → Pixel's server as remote endpoint: `open_app Clock` then `tap #10` opened the
  Alarm tab.

### Media & examples
- `assets/v0.4-chat-keyboard.png`: prompt field sitting on the keyboard, tab bar hidden.
- `assets/v0.4-chat-markdown.png`: bullets, bold and a Kotlin code block.
- `assets/v0.4-agent-write-file.png`: tool card, approval, result.
- `assets/v0.4-agent-phone-control.png`: emulator agent driving the Clock app.

### Blog angle
"A Claude Code-style agent on a 6 GB phone, and why an index-based tap needs a staleness check."

## 2026-12-19 — v0.4.1: "Stop server opens Chat tab" was a crash

The user reported that Stop server "opens the chat tab". Reproduced on the Pixel: after Stop, the
phone was on the launcher. The app had died, and Android restored it on some other screen.

```
FATAL EXCEPTION: DefaultDispatcher-worker-4
java.io.InterruptedIOException: read interrupted by close() on another thread
  at java.io.BufferedReader.readLine(...)
  at com.rokapps.pocketcluster.core.NativeProcess$start$4.invokeSuspend(NativeProcess.kt:131)
```
- Cause: `stop()` destroys the child, which closes its stdout pipe under the log reader's blocking
  `readLine()`. That is end-of-output, but it surfaces as an IOException. Uncaught in a
  `Cluster.scope` coroutine, it kills the process. This was the "unexplained Dispatchers.IO crash" in
  the v0.3.0 crash buffer.
- Fix: catch `IOException` around the reader. Added a `CoroutineExceptionHandler` on `Cluster.scope`
  so a stray background failure is logged instead of killing the app and every llama.cpp child.
- Lesson: a symptom described as a UI navigation bug ("opens another tab") can be a process
  death plus state restore. Check `logcat -b crash` first.

## 2026-12-19 — v0.5.0: "Agent mode does one line and stops" + context meter

### What "one line and stops" actually was (Pixel 4, Qwen3-0.6B, 4K ctx)
Reproduced three distinct ways, all ending the loop because a turn came back without a tool call:
1. Thinking on: ~8,000 chars (~2K tokens) of `<think>` at 6 tok/s (≈5 min), then `write_file`, then
   "Please run the script to see the actual count." → stop. Peak context 3.1K/4.1K.
2. Thinking off: a numbered plan and no tool call at all → stop.
3. `run_shell sh count.sh` before writing it → `exit 127` → "Please ensure that the file exists" → stop.

### Fixes
- **Context meter** (Agent + Chat headers): `Context 1.3K / 4.1K · 32%`, amber >75%, red >90%.
  Numbers come from llama-server's final SSE chunk (`timings.cache_n + prompt_n + predicted_n`),
  limit from `GET /props`. Each agent reply's meta also shows its context.
- **Context full is explained, not silent**: `finish_reason: length` and the server's
  `exceed_context_size_error` (HTTP 400, carries `n_prompt_tokens`/`n_ctx`) become a red message with
  what to do; before that, `compact()` blanks old tool results and old write bodies (at 75% and on
  overflow, then retries).
- **Thinking off by default** for the agent via `chat_template_kwargs: {enable_thinking: false}`
  (checked with curl: 0 reasoning chars, 37 tokens for "17*3"). Toggle in Setup.
- **Nudges** (≤2 per task): plan-only first reply; last tool failed; reply that announces a step
  or hands it back to the user ("please run…", "you can…", "I'll…").

### Honest result
Scenario 3 after the fix: the nudge fired ("The last tool call failed…"), and 0.6B answered
"I created the file count.sh … run successfully" — no tool call, file does not exist. Loop
mechanics are right; a 0.6B model can't do multi-step agent work. Needs ≥1.7B (4B+ better).

### Media
- `assets/v0.5-agent-context-meter.png` — meter, failed-tool nudge, and the hallucinated summary.

## 2026-12-19 — v0.6.0: thinking progress, Clear, and "switched model and it broke"

### "Loaded a new model, it broke, couldn't send new messages"
Reproduced: switched Q8_0 → UD-IQ1_S and sent "List the files in demo". The screen showed nothing for
minutes while `/slots` said `n_decoded: 910… 1021`. Three things stacked:
1. **The model**: 1-bit quant of a 0.6B model emits gibberish
   (`(4, power and is Presentation- 4,4"12 4: target. 是1:4…`) until the context fills.
2. **Nothing visible**: with `tools` in the request llama-server holds back streamed text that might
   still become a tool call, so no deltas arrived.
3. **Stop didn't stop**: cancelling the coroutine can't interrupt a blocking `readLine()`; with no
   lines arriving `ensureActive()` was never reached, so the run stayed "running" and the input
   stayed disabled — the "couldn't send new messages".

### Fixes
- Watchdog child coroutine `disconnect()`s on cancel → read throws → CancellationException. Verified:
  Stop at "Writing · 218 tokens · 56s" → "Stopped." + Run enabled within 2 s, and `/slots`
  `is_processing: false` (llama-server aborts when the client goes away).
- Live status line: "Reading the prompt · x / 1.1K tokens", "Thinking · N tokens", "Writing · N tokens",
  "Generating · N tokens (shown when complete)" from `/slots` polling, "Preparing write_file · N chars",
  "Running run_shell", each with elapsed seconds.
- Live thinking tail (last ~260 chars) in the reply bubble; collapses to "Thought for N chars" when done.
- **Clear** button in the Agent header.
- `max_tokens: 4096` per turn.
- Server tab warns on IQ1_*/IQ2_*/Q2_K files.

### Verified after the fixes (Pixel 4)
Q8 → IQ1_S → Q8 model switches; after each, a new agent message works. Q8 with thinking:
live tail → `list_dir demo` → "There are 3 files in the demo directory".

### Media
- `assets/v0.6-agent-thinking-progress.png`
- `assets/v0.6-iq1s-gibberish-status-line.png`

## 2026-12-19 — v0.7.0: Copy diagnostics, Android instructions, workspace moved off /sdcard

User report: "Agent fails with basic tasks… Main problem is android. Fix problem with file permissions."

### Why file permissions failed
The workspace was `getExternalFilesDir()/workspace` = `/sdcard/Android/data/<pkg>/files/…`, a **FUSE**
mount: files show as `-rw-rw---- u0_a304 sdcard_rw`, and chmod, exec bits and symlinks do not exist there.
Moved to `filesDir/workspace` (ext4/f2fs). Migration copies the old projects once
(pref `workspaceMigrated`) and deletes the external copy.

Gotcha: even on internal storage, an app targeting API 29+ **cannot exec files it wrote** (SELinux
W^X for `untrusted_app`). `./greet.sh` fails with "Permission denied" whatever chmod says. The fix is
`sh greet.sh`. Testing this with `adb shell run-as <pkg>` misleads you: run-as runs in a different
SELinux domain, where `chmod +x x.sh && ./x.sh` *does* work.

### What "fails with basic tasks" actually was (found via the new diagnostics)
Task: "Create greet.sh that prints Hello from PocketCluster, make it executable and run it with ./greet.sh"
(Qwen3-0.6B Q8_0, ctx 4096):
1. v0.6.0: two plan-only replies, **zero tool calls**, then "The file greet.sh was created … successfully
   executed". The nudge fired once, and the second fake claim slipped through.
2. With the Android instructions: it now used tools and `sh`, but wrote `/scratch/greet.sh`, taking the
   project name ("scratch") as a root folder. write_file put it in `scratch/scratch/`; `sh /scratch/greet.sh`
   → exit 127. Then it looped ("…Lazarus! 💪. ✅. 🎉. 🧠.") until the 4096-token cap.

### Fixes
- **Copy diagnostics** (Agent header "Copy" + Setup button) puts a plain-text report on the clipboard:
  app/device/Android/SoC, model + ctx, settings, workspace path, context use, the full transcript with
  tool args and results, and the last 80 llama-server log lines. Every known key (server API key,
  endpoint key, Brave key) is replaced with `[redacted]`. The first log line is the full command line
  with `--api-key`.
- **Agent instructions** (Setup): Android rules appended to the system prompt. They cover `sh script.sh`,
  no chmod, the mksh/toybox command list, no bash/python/git/curl, `$TMPDIR` instead of /tmp,
  write_file instead of heredocs, checking exit codes, and never claiming results it did not see.
  Editable, with "Reset to default". The pref is stored only when it differs from the default, so
  improved defaults reach everyone who never edited them.
- **run_shell hints** (`AgentTools.shellHint`) on a non-zero exit cover: ./script with "Permission denied" or
  "inaccessible or not found", missing bash/python/…, sudo/su, /tmp, read-only or outside paths, chmod
  EPERM, and `/<project>/` absolute paths.
- `/<project>/x` and `<project>/x` paths resolve to the project root (unless a sub-folder really has
  that name). The prompt now states the absolute workspace path and says to use relative paths.
- **Fake "done"** (the reply claims a result before any tool ran, `claimsDone`) is now a nudge reason.
  Any nudge whose reply looks like work (plan, code block, tool names, a claimed result) gets a
  **forced tool turn**.
- **Gotcha: `tool_choice: "required"` is not enforced** by llama-server b13468 with the Qwen3
  template. My first curl "verified" it, but `auto` returned a tool call for that prompt too. The
  control test ("Say hello in one word" + `required`) returned plain text, and on the phone the forced
  turn did as well. What does work is to **pre-fill the assistant turn with `<tool_call>\n`**. The
  server parses prefill + continuation as a normal tool call, streamed as `tool_calls` deltas. Even
  "Say hello in one word" then produced `write_file`. This is used only when `/props` `chat_template`
  contains `<tool_call>` and thinking is off; other servers get `tool_choice: required`.
- **Repetition cut-off**: while streaming, if any sentence of 25+ chars occurs 4+ times in the last
  3000 chars, the client stops reading (llama-server stops generating) and the task ends with
  "The model started repeating itself…". Only the first 400 chars stay in history.

### Iterating on the Pixel with the diagnostics report (same task each time)
| build | what happened |
|---|---|
| v0.6.0 | plan, nudge, "created and successfully executed": 0 tool calls |
| + instructions | `write_file /scratch/greet.sh` (nested), `sh /scratch/greet.sh` exit 127, then the "Lazarus! 💪 ✅" loop to 4096 tokens |
| + forced turn via `required` | plan, nudge, more text (not enforced), then the repetition cut-off fired correctly |
| + prefill, abs path in prompt | `write_file /data/user/0/…/workspace/greet.sh` (the model copied the absolute path from the prompt, minus the project) |
| + no abs path, workspace-relative mapping | `write_file greet.sh` → `sh greet.sh` → `greet.sh[3]: Hello: not found`: file content lacked `echo` |
| + `/<project>/` → `./` rewrite in run_shell, forced turn after failures, "we can" = announce | `write_file greet.sh` → nudge (forced) → `sh greet.sh` → **exit 0, "Hello"** → truthful summary |

Lesson: every absolute path you show a small model gets copied back, mangled. Give it relative ones
only and map whatever comes back. The last failure is the 0.6B model itself (no `echo`), so
`shellHint` now names the line: "Line 3 of greet.sh runs `Hello` as a command…".

### Testing tip: reading the clipboard on a phone without root
Android 13 has no `cmd clipboard`. Here is what worked: tap Copy, tap the input field,
`adb shell input keyevent 279` (KEYCODE_PASTE), then Run and Stop at once. The pasted text becomes a user
bubble, and the uiautomator dump holds the whole text. Watch out: a text containing `"` is dumped
as a **single-quoted** attribute (`text='…'`), so a `text="…"` regex misses it.

The model still shortened "Hello from PocketCluster" to "Hello"; that is the model's quality, and the loop was correct.
Also verified: instructions edit → pref stored + "Customized"; Reset → pref removed, "Default".

### Media
- `assets/v0.7-agent-sh-greet-success.png`: the run that finally worked.
- `assets/v0.7-agent-instructions-setup.png`: Setup → Agent instructions.

## 2026-12-19 — v0.8.0: limits that visibly apply, and a worker that says what it's doing

User: "Changing limits on cluster screen a lot of times doesnt represent on server tab. On worker
phone, show more statuses, like downloading model etc"

### Why limits "didn't show"
- With the server stopped they did: a cap set on the Pixel for the S22 showed on the Server tab at once
  (checked: 2.0 GB owner limit → 1.0 GB cap → "lends 1.0 GB (RAM limit)").
- With the server running, the Server tab shows `Ready.plan`, the plan the model was loaded with, and
  llama.cpp can't change a split without reloading. Nothing said so. Now a banner lists what changed
  ("sdk_gphone64: limit 512 MB → 1.3 GB", "context 4096 → 8192", "added/unticked") and offers
  **Restart server to apply**.
- The slider range was *free* RAM. On a worker that has loaded a model, free RAM drops (the S22 went
  from 2.8 to 2.1 GB), so a saved 2.0 GB limit showed clamped, and the range (and so the remembered
  position) changed every 3 s while dragging. It now spans usable total RAM.
- Bonus found while testing: reinstalling or restarting a worker leaves the coordinator "Serving" with
  a hole in the model. The worker now reports `activityPhase` in /status, so the banner also says
  "worker restarted and lost its part of the model".

### Worker statuses: what rpc-server can tell you
rpc-server b13468 has `GGML_RPC_DEBUG` (0–3). I captured level-1 output on the Pixel from adb shell
(run-as can't read the model on /sdcard):
```
[alloc_buffer] device: 0, size: 604.15 MiB -> remote_ptr: 0xb4…, remote_size: 604.15 MiB   ← weights
[set_tensor] saved to '/data/local/tmp/cache-test/rpc/af5cacc7cff12411'
[alloc_buffer] device: 0, size: 112.00 MiB …   ← KV cache
[alloc_buffer] device: 0, size: 23.01 MiB …    ← compute
[graph_compute] device: 0, uid: 24, n_nodes: 985, n_tensors: 1357   ← warm-up
```
There is no line per received tensor, so receive progress comes from the process's RSS
(`/proc/<pid>/status`, same uid). Progress must count growth since the weights buffer was allocated:
the first version said "≈ 358 MB of 253 MB", because the process already holds ~100 MB of libraries.

"Computing" was first based on CPU time. A worker holding 23% of a 0.6B model used ~0.5 cores while
generating, right at the threshold, so it showed "idle" mid-generation. The source shows
`[graph_recompute]` logged at level 1 once per step. Counting those gives "≈ 8.7 steps/s", which
matches the server's 9.4 tok/s.

Verified on the Pixel (coordinator) + emulator (worker over adb tunnels), with the worker cache cleared:
Waiting → Receiving "≈ 158 MB of 253 MB · 36 MB/s · saving to tensor cache" → Computing (warm-up) →
Model loaded · idle → Computing "≈ 8.7 steps/s" during a 150-token request → idle. The coordinator's
Cluster and Server tabs show the same line per worker, and the worker shows "Lending to Google
Pixel 4 (127.0.0.1)" (via the tunnel, so localhost).

### Media
- `assets/v0.8-worker-status-card.png`
- `assets/v0.8-server-limits-changed-banner.png`

## 2026-12-19 — v0.9.0: "implement everything except security"

### Exact memory plan from the GGUF header
The old planner guessed: file size + 0.1 MB per context token + 300 MB, split proportionally to free
RAM. Now `Gguf.kt` reads the header (metadata + tensor infos; sizes from the gaps between data
offsets, so no ggml type-size table and new quant types just work), and `Planner` mirrors
llama.cpp b13468 `load_tensors` (src/llama-model.cpp ~L1938):
```cpp
splits[i] = cumsum(tensor_split)[i] / sum;          // normalised split points
layer_gpu = upper_bound(splits, float(il - i_gpu_start) / act_gpu_layers);   // act = n_layer + 1
dev_output = get_layer_buft_list(n_layer);          // output = "layer n_layer" → last device
dev_input  = cpu;                                   // token_embd stays on the host
```
Decision: hand out layers in order so every phone ends up equally full relative to what it lends,
then pick `--tensor-split` weights that make llama.cpp reproduce that assignment. Boundaries sit
half a layer away from any layer position (weights `2a−1`, last `2(n+1)`), so float rounding can't
move a layer. `ExactPlannerTest` replays the float math for 7 layer counts × 3 device mixes.
Gotcha: Qwen3 ties the output to `token_embd` — llama.cpp duplicates it onto the output device, so
the "model" is 761 MB of weights for a 610 MB file. The UI now says "weights".

Checked against reality on the emulator worker (7 layers + output, q8_0 KV, 4K ctx): planned 425 MB,
rpc-server allocated 374 MB (weights 269, KV ~62, compute ~43). Weights and KV are exact; the 96 MB
compute allowance is the conservative part. Tip: b13468's llama-server only logs buffer sizes at
debug level; the worker's own `[alloc_buffer]` lines are the better source.

### Draft models: plumbing works, this pairing doesn't pay
`-md <draft> -devd none --spec-type draft-simple`. Without `--spec-type` a plain GGUF draft gets no
speculative type (b13468 infers one only for MTP/DFlash GGUFs). Measured with Qwen3-0.6B Q8 + an IQ1_S
0.6B draft: `draft_n 271, draft_n_accepted 28`, generation 9.0 → 1.0 tok/s. Decision: never offer
1–2-bit drafts, require the draft ≤ ¼ of the model, and tell users to check "accepted" in the speed
test. The case it is meant for (30B-A3B + 0.6B Q8) is untested — no big model on this rig.

### Termux RUN_COMMAND: three traps
1. Termux refusing a command (no `allow-external-apps=true`) only posts *its own* notification
   ("Termux Plugin Execution Command Error") — the caller's PendingIntent is never answered. Fix: a
   12-second probe before real commands, so a 30-minute Gradle build fails in 12 s with a clear message.
2. A dynamically registered result receiver never saw the reply; a mutable PendingIntent to an
   explicit, manifest-declared receiver is what Termux documents and what I switched to.
3. The real culprit of (2) was my test harness: a `goAsync()` broadcast receiver (TestControl) waiting
   for Termux's reply. Android delivers broadcasts to one app one at a time, so the reply sat in the
   queue until my receiver gave up — it arrived exactly 30.003 s after sending, i.e. the moment my
   wait ended. Fire-and-poll fixed the harness.
Small-model gotcha: the prompt says "~/projects/termuxdemo"; Qwen3-0.6B wrote `~/projects/greet.sh`
and the confinement refused it. `TermuxTools.rel` now maps those forms to the project.
Verified on the emulator with Termux v0.118.3 (GitHub build): exit codes/stdout/stderr come back
(`hi from x86_64 bash 5.2.37`, exit 3); the agent wrote and ran `greet.sh` via Termux; the Files
panel listed, opened and saved it through Termux.

### Remote control for e2e without UI scraping
`TestControl` is an exported receiver guarded by `android.permission.DUMP` — the adb shell holds it,
no installed app can get it — so `scripts/e2e.sh` drives the app with
`am broadcast … --es cmd state|worker-start|server-start|agent-send|…` and reads the JSON result.
First run: 16/16 (exact plan Pixel 0–23 / emulator 24–27 + output, worker phases, 9.6 tok/s,
speed test pp 69 / tg 8.2 tok/s, agent wrote hello.txt, auto-recover after a worker restart:
"Recovered after: Google sdk_gphone64_x86_64 restarted and lost its part").
Error + fix: the script's `nohup emulator … &` died silently without a tty; `setsid … </dev/null` + a log.

### Other bits
- Fixed signing key: the debug key that signed v0.1–v0.8 copied to `~/.config/pocketcluster/`,
  referenced by a Gradle property — never committed. Same SHA-256 (cf09bed3…), so updates still install.
- Watchdog bug caught before running: the watchdog calling `fail()` → `stopProcesses()` →
  `watchdog.cancel()` would cancel itself mid-stop. It now skips cancelling the current job.
- Recommendations first showed a Whisper speech model and "no file fits" rows; now non-chat
  architectures/names are filtered and rows without a fitting file are hidden.

### Media
- `assets/v0.9-server-tuning-exact-plan.png` — KV / flash / draft / auto-recover + per-layer plan
- `assets/v0.9-recommended-for-pool.png`
- `assets/v0.9-agent-termux-run.png`, `assets/v0.9-files-panel-termux.png`
- `assets/v0.9-termux-allow-external-apps.png`

## v0.10.0: show worker app versions (2026-12-19)

The user asked to "write worker version". Each phone's `/status` now includes `version` (its versionName), and the UI shows it:
- in "This phone" ("PocketCluster v0.10.0 · SM8150 · …");
- in each peer row of "Other phones";
- in the Server tab plan rows, only when there's a mismatch.

Why a mismatch is red: when the app version changes, llama.cpp may change too. A coordinator on one build and a worker on another can disagree on the RPC protocol. The planner would place layers on the worker, and the model would then fail to load with an unhelpful error. Seeing "older than v0.10.0 — this phone has v0.10.0. Update both…" on the peer row is quicker than reading the server log.

Gotchas:
- versionName has no "v" ("0.9.0"; the build strips it from the tag), so the labels add it.
- A worktree build of uncommitted changes on the tag commit is "0.9.0", not "-dev". `onTag` only looks at HEAD, so the dev label isn't a reliable "unreleased build" marker.
- Peers on v0.9.0 and older don't send a version at all. They're labelled "older than v0.10.0" and count as a mismatch.

Verified: the Pixel (dev build) showed the S22 (v0.9.0 worker over Wi-Fi) in red before the release.

## v0.11.0: live device cards on the Server tab (2026-12-19)

The user asked: "In server tab. I want to see as much info about worker as possible. Which one is doing work now. Ram situation. Status".

Each device in the plan now gets a card showing:
- a state chip: WORKING NOW (pulsing green dot), LOADED · IDLE, LOADING, WAITING, LOST ITS PART, OFFLINE or PROBLEM;
- the headline and how long it has been in that state;
- what it holds (weights vs cache & buffers);
- a CPU bar (cores busy of the device's total) with steps/s;
- a stacked RAM bar (PocketCluster | other apps | free, over total RAM);
- planned vs lends vs actually allocated;
- battery/temperature, address, SoC, version, connections, and "updated Ns ago".

Above the cards, a "Working now: A, B · ≈ 8.3 tokens/s" line.

![idle → generating → worker stopped](assets/v0.11-server-devices-live.png)

Decisions:
- **"Which one is working" is honest about pipelining.** llama.cpp RPC runs each device's layers in turn for every token, so during generation every device logs a `[graph_compute]` per token and all of them are "working". The card says so and lets the CPU bar show who carries more. Measured: the Pixel ran 1.4 of 8 cores, the emulator 0.4 of 4.
- **This phone needed its own monitoring.** Its local rpc-server ran without `GGML_RPC_DEBUG`, so the coordinator knew nothing about its own share. It now runs with the same flag and the same line parser as a worker (extracted into `rpcLineHandler`), sampled together with llama-server's RSS and CPU. llama-server alone can be busy (prompt processing, sampling) while the rpc-server idles, so ≥ 0.5 cores there also counts as working.
- **1 s polling only while the tab is visible** (`DisposableEffect` toggles `Discovery.fastPoll`). Polls now run in parallel, so an offline phone's connect timeout no longer delays the others.
- The worker's own detail sentence repeated what the bars showed, so peer cards build the detail from the structured fields instead.

Gotchas:
- A one-line `Text` with `maxLines = 1` and no overflow cut "Google sdk_gphone64_x86_64" to "Google" at the word break. Names now get 2 lines with an ellipsis.
- The API key lookup for the curl test must read `shared_prefs/cluster.xml`; `agent.xml` holds other keys.

Verified (Pixel 4 coordinator + emulator worker, Qwen3-0.6B Q8_0):
- Idle: both cards LOADED · IDLE.
- Generating: both cards WORKING NOW at ≈ 8.3 steps/s.
- Stopping the emulator worker: its card turned OFFLINE within 5 s, then auto-recover reloaded without it ("Recovered after: … went offline").
