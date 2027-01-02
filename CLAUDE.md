# PocketCluster — agent notes

Android app that pools several phones into one llama.cpp cluster: workers lend RAM/CPU over
llama.cpp's RPC backend, one coordinator phone loads the model across all of them and hosts an
OpenAI-compatible server. Kotlin + Jetpack Compose, `:app` module, package
`com.rokapps.pocketcluster`. Sideload-only (no Play constraints assumed). `:host` is the
"host mode" CLI (`pocketcluster-host`, Kotlin/JVM): a Linux computer is the coordinator and USB
phones are workers — see `host/README.md`.

## Layout
- `scripts/build-llama.sh` — cross-compiles llama.cpp (tag pinned in `llama.cpp.version`) with the
  NDK into `app/src/main/jniLibs/<abi>/` (gitignored). Runs automatically as `:app:buildLlama`
  before `preBuild`; re-runs only when the tag, script or patches change. Source + build trees live in
  `~/.cache/pocketcluster/` (shared by all worktrees, ~3 min per ABI cold).
- `scripts/llama-patches/*.patch` — applied to a copy `llama.cpp-<tag>-p<hash>` (the clone stays
  pristine). Today: repack + persistent threadpool inside `ggml-rpc-server` (ported from DistAI):
  workers now use the ARM repack kernels, prompt reading over RPC ×2 (9B, 2 phones: 4.8 → 9.9
  tok/s), generation unchanged. Protocol untouched, so host mode's official x64 build still fits.
  A tag bump must re-port or drop them (see the README there).
- `core/Cluster.kt` — roles (Idle / Worker / Coordinator), process orchestration, peer selection.
- `core/Planner.kt` — memory plan + `--tensor-split` (pure, unit-tested in `PlannerTest` /
  `ExactPlannerTest`). `core/Gguf.kt` reads GGUF headers (metadata + tensor sizes from offsets) into
  `ModelLayout` (per-layer bytes, output/input, KV elements per layer).
- `core/Recommend.kt` — which Hub models to suggest for the pool (pure, `RecommendTest`).
- `core/SpeedTest.kt` — fixed-prompt `/completion` benchmark + history.
- `core/TestControl.kt` — adb-only remote control used by `scripts/e2e.sh` (guarded by DUMP).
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
- `core/agent/` — `AgentSession` (per-project transcript + history JSON in `filesDir/agent-sessions`),
  `ProjectStore` (Files panel: local or Termux; zip export via FileProvider), `TermuxRunner` /
  `TermuxTools` (RUN_COMMAND transport / file tools over it, `TermuxToolsTest` runs them on host bash).
  The Agent tab: `Agent` (loop, approvals, settings), `AgentClient` (streaming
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
- Exact plans (`Plan.directLocal`): the coordinator computes ITS layers (always the first ones) on its
  own CPU inside llama-server, with `-ngl` = remote layers + output (`Plan.gpuLayers`; 0 = one phone,
  no `--rpc` at all) and `--tensor-split` over the remote devices only (`Plan.serverTensorSplit`,
  boundaries shifted: llama.cpp places layer il at (il − i_gpu_start)/act_gpu_layers, see
  `ExactPlannerTest`). Layers below i_gpu_start use the CPU backend's repacked kernels; through a
  local rpc-server they didn't, plus a TCP hop per graph. Measured S22, Qwen3-1.7B Q4_K_M: prompt
  18 → 36 tok/s, generation 5.5 → 11; Q4_0 (ARM repack-friendly) 49 / 15.7. Never `-ngl 999` with a
  CPU-only host: every layer would go to remote RPC devices and leave the coordinator's RAM unused.
- Non-exact plans (no GGUF layout) still run the coordinator's own rpc-server on 127.0.0.1:28053,
  listed first in `--rpc`, with `-ngl 999`. In direct mode `Cluster.monitorLocal` reports
  llama-server itself as the local worker.
- CPU threads (`CpuTopology.serverArgs`): `-t N -C mask` over the non-little cores this process may
  use (`Cpus_allowed_list`). Samsung's cpusets: top-app 0-7, foreground 0-6, background 0-2; the app
  itself sat in "moderate" 0-2 while its foreground service ran. When only little cores are allowed
  it doesn't pin (pinning to 0-2 is worse than the scheduler). S22: 4 threads anywhere 11.1 tok/s,
  pinned to big cores 13.2.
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
- `/status` carries `version` (the app's versionName, no "v"; absent before v0.10.0). The UI shows
  each peer's version, red when it differs from this phone's (`-dev` ignored), because a version
  change can mean a different llama.cpp build and RPC protocol.
- Server tab "Devices" cards (`core/DeviceStatus.kt`, pure + `DeviceStatusTest`; `ui/DeviceCards.kt`):
  one per plan share, live while the server runs (then the section moves to the top). Workers send
  `cpuCores`, `cores`, `stepsPerSec`, `weightsMb`, `allocatedMb`, `connections`, `progress`,
  `phaseForMs`, `activityDetail` in `/status` (v0.11+; older ones map without them). This phone's
  local rpc-server now also runs with `GGML_RPC_DEBUG=1` and the same parser (`rpcLineHandler`),
  sampled with llama-server into `Cluster.localUsage`. Peers are polled every 1 s (in parallel)
  while the Server tab is open (`Discovery.fastPoll`), 5 s otherwise. During generation every
  device shows "working": layers run in sequence for each token, so only the CPU bars tell who
  carries more.
- Split GGUFs: all parts are downloaded flat into `models/`; llama-server gets part 1 and finds the
  rest by name. `LocalModel` groups parts; incomplete sets are flagged.
- Ports are deliberately below 32768 (status 28051, worker RPC 28052, local RPC 28053, API 8080):
  a real Pixel 4 had 50012–50059 (incl. llama.cpp's default 50052) already bound.

## Host mode (`:host`, don't break these)
- `host/` compiles `core/Planner.kt` + `core/Gguf.kt` from the app unchanged (Sync task
  `sharedCore`): keep both free of Android imports. `HostTest` covers adb parsing, plans, config.
- Phones are driven only through adb: TestControl (`state`, `server-stop`, `worker-start`), forwards
  29100+2i (status) / 29101+2i (RPC) per serial in `~/.config/pocketcluster/host-ports.properties`.
  `adb forward --remove` needs `-s` when several devices are attached.
- Android cpusets: a child process stays in the cpuset its app had when it was SPAWNED. A worker
  started over adb with the screen off got cpuset `background` (S22: CPUs 0-2) and a 585-token
  request took >10 min. adb (shell uid) can't write `/dev/cpuset/*/cgroup.procs`, so
  `Supervisor.ensureFastCores` restarts the worker with MainActivity on screen (born in `top-app`
  0-7, kept after Home + screen-off). Applies to app workers started from the background too.
- llama.cpp for the computer = the official `llama-<tag>-bin-ubuntu-x64` release of the SAME tag as
  `llama.cpp.version` (`pocketcluster-host setup`); slim Debian lacks libgomp, setup fetches it.
- `-sm tensor` (b13468, "experimental") works with RPC devices: identical output, 2 PC-local
  workers prompt 59 → 104 tok/s, generation 11.7 → 17.2. Over adb (Pixel 4 + S22, 9B IQ2_M) it
  LOSES: prompt 2.2 → 3.8 but generation 1.73 → 0.38 tok/s (≈2 syncs per layer per token, adb
  round trip 7–16 ms). So `split=auto` = LAYER; tensor only when asked. Memory per phone in tensor
  mode is an estimate (`HostPlanner.tensorPlan`, +10%), not an exact replay.
- Tensor mode's workers talk to each other: rank 0 (first `--rpc` endpoint) listens on its RPC port
  + 1000, the others connect to rank 0's endpoint HOST on that port — 127.0.0.1 through adb, i.e.
  themselves. Rank 0 then blocks in accept() forever and llama-server hangs after "weights 100%"
  with every process idle. Fix (`HostPlanner.commPort` + Supervisor): `adb forward` that port to
  rank 0, `adb reverse` it on the other phones. Workers then log "pairwise communicator, rank N".
- Squeeze before planning (`Squeeze.kt`, `SqueezeTest`; `squeeze=true`, `squeezeFloorMb=400`):
  `am kill-all`, `am compact` (Android 13: `compact <name> <uid> full`; 14+: `compact full <pid>` +
  `compact system`; needs `device_config put activity_manager use_compaction true` and throttles 0,
  else "Performed: 0"), then `libpcsqueeze.so` (scripts/native/pcsqueeze.c, built by build-llama.sh,
  libc only, so adb runs it straight from the app's lib dir) fills RAM to the floor and exits.
  NEVER pulse without a floor: an adj-200 process is not killed by lmkd and the Pixel 4 kernel-panicked
  at ~0 MB available. Samsung's lmkd kills the pulse early ("Killed") and can kill the app + worker
  too, so `prepare()` squeezes BEFORE the worker start (v0.15.0 squeezed after it and lost the S22).
- Performance boost: app workers are born in top-app (cpu cgroup with schedtune/uclamp boost); an
  rpc-server started from `adb shell` lands in the root/system group and generated 2.0 instead of
  3.0 tok/s (9B, 2 phones). Benchmark workers through the app, never adb-launched ones. Screen on +
  app in front: no gain (2.9). `cmd power set-fixed-performance-mode-enabled true`: worse (2.8).
- Guard (`Guard.kt`, `GuardTest`; `guard=true`): the serve loop feeds each phone's `/status`
  (batteryPct, charging, tempC, thermal) to `Guard.update`; while it holds, `ApiProxy` makes new
  generation requests wait (503 after `guardWaitS`). `Config.proxied` = slim OR guard, so with the
  default config llama-server is on port+1. `ChargeLimit`: Samsung `protect_battery` 0 → 1 from
  adb; Pixels can't (root-only sysfs). 2000-token run: phones 22 → 31 °C, thermal 0, no slowdown.
- Qwen4 (`qwen4exp`): every quant = trunk + 11.5 GB engram `per_layer_token_embd` (second split
  file). It is LLM_TENSOR_LAYER_INPUT, so `ModelLayout.from` counts it as input (host CPU, mmapped);
  before v0.17.0 it fell into "output" and landed on the last phone. `plan --assume <MB,…>` dry-runs
  plans without touching phones. Phones need 20.6 GB for UD-IQ4_NL (block 40 = the MTP layer, a full
  MoE block, counted like any layer).
- Android 16 (One UI 8, Galaxy S22+) moves the app's child processes WITH the app between cgroups:
  the worker had all cores right after the restart, then CPUs 0-2 (cpuset moderate / cpu background)
  some seconds after Home + screen off, and the whole cluster generated ~0.2 tok/s (prompt 4.9). A
  swipe lock covering the app had the same effect (focus = NotificationShade). `Supervisor.recheckWorkers`
  (every 30 s while serving) brings the app back; if the worker follows it, the phone is kept awake
  (`Adb.keepAppOnScreen`: `svc power stayon usb`, brightness 1, swipe lock off). 3 phones: 13.9 / 3.29 tok/s.
- PowerManager's thermal status is the worst of ALL thermal-HAL sensors, not only temperatures. Red Magic
  6S Pro (Android 11, NX669J): status 3 "severe" at 22 °C from `vbat` (type 6, a battery-voltage BCL
  sensor) at 4.19 V flagged status 3 → the guard held the cluster. The host now re-reads
  `dumpsys thermalservice` (live "Current temperatures from HAL" list) when a phone reports ≥ 2 and
  uses only types 0/1/2/3/9 (CPU, GPU, battery, skin, NPU): `ThermalDump`.
- The Red Magic's adb serial is the generic `0123456789ABCDEF` (shown as "(CDEF)"); a second phone with
  the same placeholder serial would collide in adb.
- Samsung lmkd kills by watermark long before MemAvailable runs out: its "swap is low" test is
  always true (S22: SwapTotal 4 GB, threshold read 6.2 GB), so `Reclaim 'com.rokapps.pocketcluster'
  … low/min watermark is breached and swap is low` hits the app (adj 200) and its phantom child, the
  worker, as soon as free RAM touches the watermark. Qwen4 at warmup: S22+ died at 3.7 GB planned,
  S22 at 3.3 GB. Cap Samsungs with the app's own limitMb (shared_prefs/cluster.xml, `run-as`) — 2.8 GB
  held. MemAvailable-based budgets are fine for the 9B (≤ 2.3 GB per phone).
- The worker's tensor cache (`files/cache`, rpc-server `-c`) never evicts: after a few Qwen4 splits the
  S22 had 21 GB of it and 36 KB free, and its worker "did not come up". Check `df /data` and clear
  `run-as com.rokapps.pocketcluster rm -rf files/cache/*` when a worker won't start. No size cap yet.
- Qwen4 over RPC: its sparse-attention row picker (`qsa_top_k_rows`) is a GGML_OP_CUSTOM op, internal
  id "ggml_internal_top_k_rows". Its op params hold a client pointer (the id string), so the RPC server
  refuses every CUSTOM op by design (`rpc_op_has_client_pointers`). The picker runs on the host, the
  layer's device differs, and `resolve_fused_ops` disables "Flash Attention over K/V rows". Then
  `sel_group` = 0 and the mask comes from `ggml_top_k_mask`, a normal op the phones run: no host round
  trip per layer (≈1 graph step per phone per token), but each attention layer covers the whole cache.
  Plain FA stays on. Enabling K/V rows would only save attention compute past ~2K cells, and it needs
  an RPC patch on BOTH sides (host = official x64 build), so it is not done. Never `-nkvo`: KV and
  attention on the host would add those round trips. Run Qwen4 with ctx 32768, kv q8_0,
  `extraArgs=-ub 128 --cache-ram 1024 --spec-type draft-mtp` (since 2027-01-02; was 16384/f16. The 2026-12-30 32K/q8_0 S22+
  kill at warmup was before the app caps and `-ub 128`; it loads fine now).
- The engram is read per token from the mmapped file on the host. Cold on ZFS/HDD that is random disk
  reads: 5.55 / 1.71 tok/s. After one sequential read of the table (`Warm`, `warmLookup=true`, runs
  in the background after READY, 101–109 s cold / 12 s from the ARC) it is 9.18 / 2.50 (v0.18.0).
- `outputOnHost` (default true) now also applies with `hostMb` > 0: `output.weight` (Qwen4: 398 MB) comes out
  of the host budget (one layer fewer here), `-ot ^output\.weight$=CPU`. Before v0.18.1 it was skipped
  with hostMb and the S22 computed the output layer and sent ~1 MB of logits per token back over adb.
  Measured: NO speed gain (9.18/2.50 → 9.39/2.48, 6 threads 9.18/2.51): the NAS reading 398 MB per
  token costs about what the transfer saved. Kept for less USB traffic and a lighter last phone.
  `threads=6` did nothing either. USB round trips (tiny /status GET): Pixel 5–7 ms, Red Magic 12,
  S22+ 10–15, S22 19–23 (USB 3, yet the slowest). That is connect + HTTP to the status server, NOT
  what RPC pays: on the persistent RPC socket adb forward is 1.5 ms (Pixel) / 4.5 ms (S22), RNDIS
  tethering 4.0, Wi-Fi 5.4 (2026-12-29). Ethernet per phone would save ~1–3 % — not worth it.
- Dashboard (`Dashboard.kt`, `resources/dashboard.html`, `DashboardTest`; `dashboard=true`, port 18090):
  reads state.json (Supervisor writes a structured `shares` array + `nLayers`/`hostOutputMb` for it),
  polls each phone's `/status` every 2 s (timed = "USB RTT": connect + HTTP, a health check, not RPC latency), one `adb shell` `CpuProbe.CMD` per phone
  every 6 s (/proc/stat deltas + cpufreq), `/slots` with the API key, and `Stats` (ApiProxy scans the
  last 4 KB of each 200 reply for `"timings"`). "Capped" = scaling_max < 90 % of cpuinfo_max: Samsung
  trims little cores to 1728/1824 permanently. The Red Magic hides its little cores' scaling_max (0 =
  unknown). Page hides "thermal N" unless the phone is ≥ 38 °C (vbat false alarm). `pocketcluster-host
  dashboard` runs the page alone against a running supervisor. v0.20.0: status line = pure `Activity.of`
  (state.json state incl. new "preparing" + `/slots` + phones' receive progress weighted by planned MB +
  `WarmProgress` + guard), RAM now (per device: held by PocketCluster / other / free; host = llama-server
  RSS, which counts touched engram pages) and a 1-hour history (10 s points, in memory: restarts with
  the host), context bar + history from `/slots` (used = n_prompt_tokens + n_decoded; stays after a
  request = what the KV cache holds). v0.21.0: request history (`Requests.kt`, `RequestsTest`): ApiProxy
  appends one metadata line per generation request to `requests.jsonl` in the state dir (timings,
  finish reason, client from User-Agent, guard wait, "client left" = write to the client failed; never
  prompt/reply text), trimmed to 2000 lines at start; the page lists the last 100. `/slots`
  `n_prompt_tokens_processed` stays 0 until the prompt is read, so "Reading prompt" progress is an
  ESTIMATE from the last request's prompt speed (≥ 64 tokens). In the NAS container, LAN access needs
  `dashboardListen=0.0.0.0` + a published port (container `pc-dash`, socat on `cloudcli_default`).
- The planner balances by RAM, not speed (every device about equally full of what it lends). In a layer
  pipeline per-token time = Σ layers × ms/layer, so the speed-optimal rule is "fill the fastest per-layer
  devices first". Measured 2026-12-31 (Qwen4): Red Magic 8.4 ms/layer (clock-capped), S22+ 7.6, Pixel 6.5.
  The fast phones are at their RAM caps already, so the Red Magic gets 23 layers because only it has RAM;
  a speed-aware planner would move ~1 layer (into the S22's ~0.5 GB headroom) ≈ <1 %. Worth building only
  for a fast phone with spare RAM. Uncapping the Red Magic's A78s is the real lever — done 2027-01-02, see below.
- Red Magic 6S Pro: the A78 cap (1209 of 2419 MHz) is the SCREEN, not the thermal profile: screen off →
  capped, screen on → full. Host `liftClockCaps()` (30 s recheck) keeps a phone's app on screen at minimum
  brightness when a cap is seen twice with the screen off and lifting it works (else undone, not retried).
  A cap with the screen on is thermal (S22: one A710 briefly) and ignored. 9.10 / 2.51 → 16.9 / 3.23.
  Qualcomm Performance Mode (`com.qualcomm.qti.performancemode`) was also tapped once; not known if needed.
- MTP speculative decoding: Qwen4 carries a NextN block (blk.40, on the last phone); this llama.cpp has
  `--spec-type draft-mtp` (qwen4exp graph_mtp). Draft length (`--spec-draft-n-max`, server-wide, the
  per-request field is ignored): 2 → 3.53, 3 (default) → 3.94, 4 → 3.83 gen tok/s. Prompt −8 % (the draft
  context reads it too), gen +22 %. Acceptance ~71 %, 3.1 tokens per step. Same output (verified).
- Qwen4 KV at 16K: f16 320 MB, q8_0 170 MB (32K q8_0 340 MB). f16 was chosen on 2026-12-30 because the
  start with q8_0 failed with "quantized V cache requires flash_attn". On 2027-01-02 32K q8_0 loaded with
  no such error (plain FA stays on; only the fused K/V-rows op is off) at the same speed: 8.85 / 2.46.
- llama-server's prompt cache (`--cache-ram`, default 8192 MiB) saves a ~200–260 MB state after each
  distinct prompt (~2 s each, pulled from the phones). It is anon RAM in the `cloudcli` container, whose
  cgroup cap is 16 GiB: after ~30 prompts (one `smart.py --fast`) it pushed the 11.5 GB engram out of the
  page cache and speed fell to 6.49 / 1.90. speed.py's two identical prompts never show this: check after
  smart.py. Capped with `--cache-ram 1024` (~4 states, enough for a chat plus OpenCode's side requests).
- The host reads host.properties ONCE at start: killing llama-server makes hostd restart it with the
  OLD args. Restart hostd itself after a config change.
- Samsung `protect_battery`: One UI 7 = 0/1; One UI 8 = mode (3 basic default); 1 = hold at 80 %.
- USB in the container: after a NAS reboot or a replug onto another bus, `/dev/bus/usb/<bus>/<dev>`
  must be created inside cloudcli (`mknod -m 0666 … c 189 <(bus-1)*128+dev-1>`), then `adb kill-server`.
  2026-12-30 the NAS rebooted with new buses 5/6; nothing in the container (hostd, evals) survives it.
- EVERY model / quant / math-setting change: `scripts/eval/speed.py` + `smart.py` (`--quick` for
  settings, full for models), log in `scripts/eval/RESULTS.md`. Don't re-pick `data/*.jsonl`.
- rpc-server serves ONE client at a time: a worker left busy by a dead coordinator makes the next
  load queue forever. `Supervisor.resetIfBusy` restarts any worker not "Waiting" before planning.
- `prompt=slim` (`ApiProxy.kt`, pure rewrite in `Slim`, `SlimTest`): the host listens on `port`,
  llama-server on 127.0.0.1:`port+1` (`Config.serverPort`; every Supervisor health/slots call must
  use it). Harness = `tools` present or system text > 6000 chars → tools + system messages dropped,
  short prompt + date first, `tool` messages dropped and `tool_calls` stripped (templates can't render
  them without tool definitions). Responses are streamed chunk by chunk with a flush; the upstream
  `disconnect()` in `finally` is what cancels the llama-server task when the client leaves.
- Qwen3.5-9B IQ2_XXS on one S22 (layer, 16K q8_0): planned 2984 MB, rpc-server allocated 3047 (KV +
  compute 436: the 248K-vocab compute buffer exceeds `COMPUTE_MB`). Prompt 3.8 tok/s, gen 2.5.

## Exact plan, KV, draft, recovery (don't break these)
- `Planner.plan(devices, layout, opts)` mirrors b13468 `load_tensors`: cumulative normalised split
  points, layer `il` → first device with split > il/(n_layer+1), output = "layer n_layer" on the
  last device, input embedding on the host CPU (coordinator's llama-server). Tied output (no
  `output.weight`) duplicates token_embd onto the output device. Weights are chosen in half-layer
  units (boundary 2·a−1, last = 2·(n+1)) so float rounding can't move a layer; `ExactPlannerTest`
  replays llama.cpp's float math over many shapes. Devices with no layers are dropped (not the coordinator).
- Measured on the emulator worker (Qwen3-0.6B, 7 layers + output, q8_0 KV, 4K): planned 425 MB,
  rpc-server allocated 374 (weights 269 + KV ~62 + compute ~43). `COMPUTE_MB` 96 is deliberately high.
- llama-server b13468 logs per-device buffer sizes only at debug level; check plans against the
  worker's parsed `[alloc_buffer]` totals instead (TestControl `state` → `workerAllocatedMb`).
- KV: `-ctk/-ctv`; quantized V needs flash attention, so `effectiveFlashAttn` forces `-fa on`.
- Draft: `-md <file> -devd none --spec-type draft-simple` (+ `-ctkd/-ctvd`): `-devd none` keeps the
  draft on the coordinator CPU (over RPC every drafted token would be a round trip). Without
  `--spec-type`, a plain GGUF draft gets no type. Measured: an IQ1_S 0.6B draft for the Q8 0.6B
  accepted 28/271 and cut generation 9 → 1 tok/s, hence: no 1–2-bit drafts, draft ≤ ¼ of the model.
- Auto-recover watchdog (Cluster.startWatchdog): plan worker offline / not a worker / phase Waiting
  for 15 s, or llama-server dead → stop, `launchServer(model, reason)` which skips unreachable
  workers instead of failing. `stopProcesses` must not cancel the watchdog's own coroutine.

## Termux (don't break these)
- RUN_COMMAND results come back through a mutable PendingIntent to the *manifest* receiver
  `TermuxRunner$TermuxResultReceiver`. Android delivers broadcasts to an app one at a time: while a
  receiver holds one open (`goAsync`), Termux's reply waits behind it — TestControl's `termux-exec`
  therefore fires and is polled with `termux-last`.
- When Termux refuses a command (allow-external-apps unset) it posts its own notification and never
  replies; `TermuxRunner.probe()` (12 s, cached 5 min) turns that into a quick error.
- Termux on the emulator: GitHub `termux-app_v0.118.3+github-debug_x86_64.apk`; `pm grant
  com.rokapps.pocketcluster com.termux.permission.RUN_COMMAND`; type the allow-external-apps line
  with `adb shell input text` (spaces as `%s`).
- `TermuxTools.rel` maps `~/projects/<p>/x`, `~/projects/x`, `$HOME/…`, `/<p>/x` to the project
  (0.6B echoes the prompt's `~/projects/<p>`); anything else absolute is refused.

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

## E2E
`scripts/e2e.sh --coordinator <serial> --model <gguf> [--apk <apk>] [--keep-emulator]` — refuses
the serials in `E2E_REFUSE` (default the S22 at 192.168.0.155, which is in use for other testing).
Commands: `adb shell am broadcast -a com.rokapps.pocketcluster.TEST -n com.rokapps.pocketcluster/.core.TestControl --es cmd state`
(see TestControl for the list). If the script's own emulator launch fails, boot it by hand first.

## Building (Linux)
```sh
export JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-17-amd64-linux.2   # system java is a JRE (no javac)
./gradlew :app:testDebugUnitTest :app:assembleDebug
./gradlew :host:test :host:distZip        # host/build/distributions/pocketcluster-host-<v>.zip
```
`local.properties` (gitignored) must contain `sdk.dir=/home/rokas/Android/Sdk`; copy it into a
fresh worktree. Signing: `pocketcluster.keystore` in `~/.gradle/gradle.properties` points at
`~/.config/pocketcluster/signing.keystore` (copy of the debug key that signed v0.1–v0.8, SHA-256
cf09bed3…); without it the machine's own debug key is used and updates won't install over old builds.
Versions come from git tags (`vX.Y.Z`; `-dev` suffix off-tag): tag before a
release build. Release artifacts: debug-signed APK `PocketCluster-<tag>-debug.apk` (arm64-v8a +
x86_64; x86_64 exists for emulator testing) and `PocketCluster-<tag>-host.zip` (`:host:distZip`).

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
