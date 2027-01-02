# pocketcluster-host — a computer coordinates, USB phones lend their RAM

`pocketcluster-host` runs llama-server on a Linux x86_64 computer and spreads the model over
every USB-connected phone running PocketCluster. The phones hold the layers (and compute them,
since the weights live there); the computer keeps only the input embedding, tokenizer and API.
Requests go to an OpenAI-compatible endpoint on the computer (`http://127.0.0.1:18080/v1`).

```
opencode / any OpenAI client ──► [prompt=slim proxy :18080 ──►] llama-server on this computer
                                   ── adb forward over USB ──► phone 1 … phone N (rpc-server)
```

## Use

```sh
./gradlew :host:installDist                       # or unzip the release's pocketcluster-host zip
pocketcluster-host setup                          # llama.cpp of the same tag as the phones
pocketcluster-host models                         # what's in ~/.cache/pocketcluster/models
pocketcluster-host plan                           # what would go where (switches phones to Worker)
pocketcluster-host up                             # serve and keep serving
pocketcluster-host status                         # from another shell
pocketcluster-host dashboard                      # only the status page (up already starts it)
```

Needs Java 17+, `adb`, phones with USB debugging and the PocketCluster app (same version as the
host: the llama.cpp build, and so the RPC protocol, must match). Settings live in
`~/.config/pocketcluster/host.properties` (see `pocketcluster-host` without arguments), e.g.:

```properties
model=auto          # biggest model in modelsDir that fits the phones plugged in now
ctx=16384
kv=q8_0
split=auto          # = layer over USB (fastest generation); tensor only helps long prompts here
apiKeyFile=~/.config/opencode/pocketcluster.key
hostMb=0            # >0 lets this computer hold layers too (its CPU computes them)
outputOnHost=true   # output.weight (~0.8 GB for a 9B) in this computer's RAM, not the last phone's
squeeze=true        # free RAM on each phone before planning (closes background apps, see below)
squeezeFloorMb=400  # the memory pulse never takes a phone below this much available RAM
prompt=slim         # coding agents: short system prompt, no tools (see below); default full
guard=true          # new requests wait while a phone is hot or nearly flat (see "While serving")
guardHotC=43        # battery °C that holds new requests; all phones must fall to guardResumeC=39
guardLowPct=15      # a phone at this battery % holds until it is back at +10 (level only)
guardWaitS=900      # a held request gets HTTP 503 after this long
chargeLimit=true    # switch on the phone's own battery protection where adb can (Samsung)
dashboard=true      # status page at http://dashboardListen:dashboardPort/ (see below)
dashboardListen=127.0.0.1   # 0.0.0.0 = anyone on the LAN can see it (read-only, no API key shown)
dashboardPort=18090
```

## Dashboard

`up` serves a read-only page (`dashboard=true`, port 18090). At the top, what the cluster is doing
(preparing phones, loading with the share of weights sent, warming the lookup table, idle, reading a
prompt with progress, generating with live tok/s, holding requests, failed). Then RAM per device now
(held by PocketCluster, other apps, free) and over the last hour, and the context window now (prompt
from cache, prompt read, generated, free) and over the last hour. At the end, every answered request
(kept in `~/.local/state/pocketcluster-host/requests.jsonl` across restarts, metadata only): when, which
client, total time, prompt tokens read and how fast, tokens generated and how fast, cached tokens, guard
wait, and how it ended (finished, hit max tokens, client left, refused, error). Below that, every device in token order with its
layers and RAM, per-core CPU load and clock (amber = the phone holds the core under 90 % of its top
clock: the Red Magic 6S Pro runs its A78s at 1209 of 2419 MHz), temperature, battery, USB round trip
(one `/status` GET through the adb tunnel), live tok/s from llama-server's `/slots`, the last reply's
prompt/generation speed and the supervisor log. CPU is one `adb shell` per phone every ~6 s. The
phone-rack layout is borrowed from the dashboard of
[The-Geek-Freaks/smartphone-llm-cluster](https://github.com/The-Geek-Freaks/smartphone-llm-cluster)
(MIT); the page itself is new and reads only PocketCluster's data.

## `prompt=slim`: coding agents without the preamble

Coding agents send their whole harness with every request. OpenCode's build agent sent ~19,100
tokens for "hello" (51-skill list 9.5K, 10 tool definitions 5.1K, rules + base prompt the rest);
phones read a prompt at ~2 tok/s, so the first word came after 2.6 h. CloudCLI can't pick a
slimmer OpenCode agent (it only sends `plan` or nothing), so the host does it:

- With `prompt=slim` the host itself listens on `port` and llama-server moves to `127.0.0.1:port+1`.
  Everything is passed through and streamed (SSE included); a client that disconnects closes the
  upstream connection, so llama-server cancels the task as it would for a direct client.
- A `/chat/completions` request that carries `tools`, or a system prompt over 6,000 chars, is an
  agent harness: its tools and system messages are dropped, and one short system prompt (built in,
  or `promptFile=`) plus today's date goes first. Earlier tool traffic is reduced to what was said.
  Everything else (max_tokens, reasoning/thinking, sampling) is untouched. Plain chats pass as-is.
- Measured with OpenCode 1.18.31 (build agent, the same path CloudCLI uses): 54 KB system prompt
  + 10 tools → 181 chars, 75 prompt tokens instead of ~19,000; thinking still on.
- The model can no longer run tools through such a client: it answers in text. At phone speed that
  is the honest use anyway; `prompt=full` restores the old behaviour.

## What `up` does

1. Every USB phone with the app is switched to Worker (its own server is stopped).
2. **Cores:** Android leaves a process in the cpuset its app had when the process started. A
   worker started while the app was in the background runs on the little cores only (S22: 0-2,
   over 10 minutes for one 585-token request). `up` checks `/proc/<rpc-server>/status` and, if
   needed, restarts the worker with the app on screen so it is born in `top-app` (0-7). It keeps
   that after Home/screen-off. A phone with a PIN lock must be unlocked for this.
3. Each phone gets fixed forwards (`host-ports.properties`: status 29100+2i, RPC 29101+2i).
4. The app's own `Planner` (compiled into the host unchanged) plans from each phone's `/status`.
5. llama-server starts with `-ngl 999 --fit off --rpc … --tensor-split …` (layer) or
   `-sm tensor …` (tensor); "Failed to connect" in its log is fatal (it would silently load onto
   fewer devices).
   In tensor mode the workers also exchange partial sums directly: rank 0 listens on its RPC
   port + 1000 and the others connect to "127.0.0.1" on that port, which on a phone is itself.
   The host forwards that port to rank 0 and `adb reverse`s it on every other phone; without
   that the load hung forever after the weights (rank 0 waiting in accept()).
6. A worker still busy from an earlier coordinator (rpc-server serves one client at a time) is
   restarted before planning, so a new load can't queue behind it.
   **Squeeze** (`squeeze=true`): then, on each phone, `am kill-all`, `am compact … full` on every app
   process over 15 MB (compaction is switched on and its throttles off with `device_config`; Android
   13 takes `compact <name> <uid> full`, 14+ `compact full <pid>` plus `compact system`), and one
   pressure pulse with the app's `libpcsqueeze.so`: fill RAM to `squeezeFloorMb`, let go. Android
   closes cached apps and moves idle memory into zram on the way down, and that stays free.
   Pixel 4 after a reboot: MemAvailable 2966 → 4176 MB. It closes the phone's background apps:
   meant for phones that are cluster nodes, not someone's daily phone (`squeeze=false`).
   The floor matters: with none, the Pixel's kernel panicked at ~0 MB available, because the
   low-memory killer did not kill the adj-200 process first. Samsung's lmkd ends the pulse early
   ("Killed"), which is harmless — but it may also kill the app and its worker, so the squeeze runs
   first and the worker is (re)started after it.
   **Charge limit** (`chargeLimit=true`): cluster phones sit on USB at 100 % for weeks, warm, which
   wears lithium cells fastest. Samsung's "Protect battery" is writable from adb
   (`settings put global protect_battery 1`; a full S22 went from "full" to "not charging" on USB
   power; on One UI 8 the setting is a mode, default 3 = "basic" 100 %/95 %, and 1 still holds at
   80 %, so any other mode is set to 1). Other phones are reported once ("no charge limit adb can switch on"): Pixels keep theirs
   in root-only sysfs; set it in the phone's battery settings if it has one.
7. While serving: a phone that is unplugged or silent for 15 s → stop, re-plan without it,
   reload (the phones' tensor cache makes reloads quick). A newly plugged phone → re-plan once the
   server is idle (`autoGrow`).
   **Guard** (`guard=true`): every 3 s the host reads each phone's battery %, charging, battery
   temperature and Android's thermal status from its `/status`. While a phone is at `guardHotC` or
   thermal status 3 (severe), or at `guardLowPct` battery (level only: under load on a 500 mA port
   the charging flag flickers while the level falls), NEW generation requests wait at the
   host's proxy (`/health`, `/slots`, `/models` never wait); the running one finishes. They go on
   when every phone is at `guardResumeC` and below thermal status 2, and with battery to spare, or
   get HTTP 503 after `guardWaitS`. The proxy therefore runs whenever `guard=true`, also with
   `prompt=full`. Measured 2026-12-30: 2000 generated tokens (11 min) took both phones from ~22 to
   ~31 °C at thermal status 0 and 3.01 tok/s start to end, so in a cool room the guard is a safety
   net, not a brake. `pocketcluster-host status` shows each phone's battery, temperature and thermal status.

## Android 16 phones stay awake

On Android 16 (seen on a Galaxy S22+ with One UI 8) the worker moves between CPU groups together
with the app: once the app leaves the screen it drops to the three little cores and the whole cluster
slows to ~0.2 tok/s. While serving, the host checks every worker's cores every 30 s; when bringing
the app back to the front restores them, that phone keeps the app on screen for as long as it is on
USB (screen on at minimum brightness, swipe lock off). A PIN lock prevents that: use no lock on
cluster phones.

## Will a model fit phones I don't have yet?

`pocketcluster-host plan --assume 4079,5096,5302,13000 --model <file>` plans for phones with that
much RAM available (MB each, what a squeeze leaves; roughly 0.6 × total RAM for a stripped phone)
without touching any phone. Qwen4-35B-A3B UD-IQ4_NL: phones need 20.6 GB (its 11.5 GB engram stays
on this computer, see below); Pixel 4 + S22 + S22+ give 12.4 GB; adding a 16 GB Red Magic gives 24.1.

Qwen4 models are two files: the trunk and the "engram" (`per_layer_token_embd`, a per-layer n-gram
lookup table, 11.5 GB at IQ4_NL). llama.cpp treats it as an input-layer tensor (GET_ROWS), so it stays
with the token embedding on this computer (mmapped: only the rows a token touches are read), and the
planner counts it as input, never against a phone.

## Measuring a change

`scripts/eval/` (see its README): `speed.py` for tok/s, `smart.py` for a fixed graded question set
(GSM8K, MMLU-Pro, HumanEval) through the cluster with thinking on, `kld.sh` for quant damage
(KL divergence vs a reference). Run them on every model or setting change; log in `RESULTS.md`.

## Measured (Galaxy S22 over USB, this computer = TrueNAS container)

| model | split | load | prompt | generation |
|---|---|---|---|---|
| Qwen3.5-9B UD-IQ2_XXS, ctx 16K q8_0 | layer, 1 phone | 78 s | 3.8 tok/s | 2.5 tok/s |
| Qwen3-0.6B Q8_0, 2 RPC workers on one PC | layer | | 59 tok/s | 11.7 tok/s |
| same | tensor | | 104 tok/s | 17.2 tok/s |

| Qwen3.5-9B UD-IQ2_M, ctx 16K q8_0, Pixel 4 + S22 | layer | 99 s | 2.2 tok/s | 1.73 tok/s |
| same | tensor | 73–96 s | 3.8 tok/s | 0.38 tok/s |

Tensor mode loses over adb: it syncs the phones about twice per layer per token, and one adb
round trip costs 7–16 ms (measured connect + tiny HTTP request through `adb forward`). It would
need a lower-latency link (phones talking over Wi-Fi/Ethernet directly, or USB networking).

The phone held 3047 MB for a 2984 MB plan (the qwen35 compute buffer is bigger than
`COMPUTE_MB`); llama-server on the computer used 116 MB.
