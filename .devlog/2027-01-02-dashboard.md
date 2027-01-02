# 2027-01-02 — a phones dashboard, and whether wired LAN would help

Asked for: "copy the phones dashboard" from one of the projects I'd looked at,
The-Geek-Freaks/smartphone-llm-cluster (MIT): a dark page with a "rack" of phone silhouettes, CPU %,
role, temperature, battery, per-core bars and a throttle badge.

**Decision: borrow the idea, not the code.** Their `dashboard/` is 1.8 MB: a 235 KB Python backend
and a 254 KB single HTML file, German UI, wired to DistAI over wireless adb. Nothing in it reads
PocketCluster's data. So the host got its own page (`Dashboard.kt` + one `dashboard.html`, no
dependencies) with credit in the footer, the README and the code.

What it reads, all of which the host already had:
- `state.json` from the Supervisor, which now also writes a structured `shares` array (device,
  layers, MB planned) instead of only the text plan;
- each phone's `/status` through its adb forward, **timed**: that request's round trip is the USB
  latency, for free, every 2 s;
- one `adb shell` per phone every 6 s: `/proc/stat` core lines (busy % from the delta) and each
  core's `scaling_cur_freq` / `scaling_max_freq` / `cpuinfo_max_freq`;
- llama-server `/slots` → `n_decoded` growth = live tok/s; and the API proxy now scans the last 4 KB
  of every reply for llama-server's `"timings"` object (last prompt / generation speed).

```kotlin
data class Freq(val cur: Long, val max: Long, val hw: Long) {
    val capped get() = max > 0 && max * 10 < hw * 9
}
```

**Gotcha: "capped" needs a threshold.** First version flagged any core with policy max < hardware
max. Both Samsungs lit up: their little cores sit at 1728 of 1824 MHz permanently. Under 90 % is
the rule now, and then exactly one phone shows amber: the Red Magic's three A78s at 1209 of 2419,
running at 41 % load during generation. That's the 193 ms-per-token phone from the timing proxy, now
visible at a glance.

**Gotcha: the Red Magic's false "thermal 3" again.** `/status` reports Android's thermal status,
which is the worst of ALL HAL sensors, and the Red Magic flags battery voltage (`vbat`) as severe
at 22 °C. The host guard already ignores it; the page only shows a thermal badge when the phone is
also ≥ 38 °C.

**Tip: a `dashboard` subcommand.** `pocketcluster-host dashboard --dashboardPort 18091` runs only
the page against the supervisor already serving, so I could check it on the live cluster (Qwen4,
4 phones) without a reload: USB round trips 7–29 ms, live 1.94 tok/s mid-reply.

![first render](assets/2027-01-02-dashboard-first.png)

## Would wired LAN help? (the other half of the question)

The Geek-Freaks setup had two phones over LAN. Mine are on USB with adb forwards. What the numbers say:
- Per token each phone gets ~38 KB and sends ~32 KB back. Bandwidth is irrelevant.
- What costs is the round trip through adb's relay: 5–29 ms per hop here, 4 hops per token, in a
  385 ms token.
- Their README: Wi-Fi costs 30–270 ms per hop with power save, still 8–11 ms with a keepalive,
  so Wi-Fi is no upgrade over USB. DistAI's README claims ~2 ms over USB tethering/Ethernet.

My first estimate: a USB-C hub with Ethernet + PD per phone into a switch saves ~10 ms × 4 hops
≈ 40 ms, +10 %. **Wrong, and I'd measured why on 2026-12-29** (see 2026-12-29-host-mode.md, USB
tethering experiment): the dashboard's 7–29 ms is a fresh connection + an HTTP request to the status
server. On llama.cpp's persistent RPC socket the round trip is 1.5 ms (Pixel, adb), 4.5 ms (S22,
adb), 4.0 ms (S22, RNDIS tethering), 5.4 ms (S22, Wi-Fi). Ethernet at ~1 ms per hop would save
5–10 ms of ~400 ms per token: 1–3 %. Cheap hubs with 100 Mbit Ethernet would even move the 38 KB
slower than USB does. Verdict given: no hubs; the Red Magic's clock cap (193 of 385 ms) is the lever.

Lesson: the dashboard's "USB RTT" is a health check of the adb tunnel + status server, not the
latency RPC pays. Don't quote it as link latency.

## Later: charts and a status line (v0.20.0)

Asked for: charts of RAM available + used by PocketCluster, context available + used, and the
current status (idle, loading, generating, …).

- **Status is one pure function**, `Activity.of(state, note, elapsed, slot, weights, warm, held)`,
  so each case is a unit test. Sources: the supervisor state (now also writes `preparing` while it
  squeezes and starts workers), llama-server `/slots`, each phone's receive progress weighted by its
  planned MB, a new `WarmProgress` counter fed by `Warm.read(onRead = …)`, and the guard. Order
  matters: a running request beats "holding" and "warming" (both only gate *new* work).
- **`/slots` has everything for context**: `n_ctx`, `n_prompt_tokens`, `n_prompt_tokens_cache`,
  `n_prompt_tokens_processed`, `next_token[0].n_decoded`. Used = prompt + decoded; after a request the
  numbers stay, which is honestly what the KV cache still holds. `n_decoded == 0` while processing =
  reading the prompt, progress = (cache + processed) / prompt.
- **History lives in the host's memory**: one point every 10 s, 360 points = an hour, gone on restart.
  Good enough for "what happened during that request"; not a metrics database.
- Forms, from the dataviz rules: RAM now = a meter list (one segmented bar per device, the PocketCluster
  part in that device's colour, then other + free); over time = one line per device with a
  Free / Used-by-PocketCluster toggle (one axis, never two); context now = one segmented bar on a
  single blue ramp (cached → read → generated → free); context over time = a line with a dashed
  reference line at the window. Device colours are the validated categorical slots in token order
  (validator: all checks pass on the #151b23 panel).
- Gotchas while drawing: axis steps picked in MB gave 2.4 / 4.9 GB gridlines (step in display units
  now), a fixed top (the window) got rounded up to 20K (fixed tops stay exact), phone width collided
  the time ticks, and an in-bar label "1,6…" got cut: labels are measured against the block's pixel
  width and left to the tooltip when they don't fit.

![charts](assets/2027-01-02-dashboard-charts.png)

Deployed and watched live (03:46 → 03:59): Preparing phones 2 min → Loading 0 % for ~4 min (llama-server
reads the 31 GB file before sending anything), then 23 → 48 → 72 % → "weights sent, warming up" →
Warming cache 4 → 92 % (102 s) → Idle. speed.py run 2: 8.93 / 2.47 (v0.19.0: 9.10 / 2.45).

**Known limits, for the next release:**
- "Reading prompt" stays at 0 %: `/slots` `n_prompt_tokens_processed` was 0 throughout a 576-token
  prompt. Needs another progress source (e.g. `return_progress` on the proxied request), or elapsed time
  instead of a bar.
- Loading's first ~4 min read 0 %: say "reading the model file" while no phone has received anything.

**Gotcha (screenshot scrubbing):** replacing every serial with the same word made the history keys
collide, so only one phone's line survived in the blog screenshot. Scrub to distinct placeholders.

## Later still: request history, and two questions (v0.21.0)

Asked: (1) do we give more work to faster devices? (2) did we need f16 KV? (3) keep every answered
prompt on the page: time taken, tokens read, written, …

**(1) No, and here it wouldn't help.** The planner balances RAM (every device about equally full of what
it lends). In a layer pipeline a token's time is the *sum* of layers × ms/layer, so the speed-optimal
rule is "fill the fastest devices to their limit first". From the 2026-12-31 trace: Red Magic 8.4
ms/layer, S22+ 7.6, Pixel 6.5. The Pixel and S22+ are already at their caps; only the S22 has ~0.5 GB
(about one layer) spare. Moving that one layer off the Red Magic saves ~2 ms of ~400. The Red Magic gets
23 layers because it's the only phone with RAM left, and it's only ~25 % slower per layer than the
Pixel. The lever is still its clock cap.

**(2) No, f16 wasn't needed for RAM.** Dry-run plans (`plan --assume`): KV at 16K is 320 MB in f16,
170 MB in q8_0; 32K q8_0 = 340 MB. f16 was picked on 2026-12-30 because the q8_0 start failed with
"quantized V cache requires flash_attn". q8_0 would free ~150 MB (a third of a layer), or double the
context for the same RAM. Not tested since; offered.

**(3) Request history.** `ApiProxy` now appends one JSON line per generation request to
`requests.jsonl` (metadata only, never text: the page is on the LAN): start/end, client (first token of
the User-Agent), kind (agent = slim rewrote it), guard wait, status, llama-server's `timings`
(prompt_n, cache_n, prompt_ms, predicted_n, predicted_ms) and `finish_reason` from the reply tail.
"Client left" is told apart from an upstream error by whether the *write* to the client threw.
Streamed `data: {` events are counted, so a cancelled reply still shows ≈ tokens.

Also fixed the two known limits: "Reading prompt" progress is now an estimate from the last request's
prompt speed (labelled as one), and loading says "reading the model file" until a phone receives
anything.

Deployed 04:14 → idle 04:26 ("reading the model file" shown for the first minutes now). Live check:
speed.py 6.94/2.31 then 8.85/2.47 recorded exactly as speed.py measured; a curl killed at 40 s →
"client left", ≈2 chunks (the proxy notices only when the first token is written: nothing is written
while the prompt is read); max_tokens 8 → "hit max tokens".

**/slots during prompt reading, polled every 4 s** (476-token prompt):
`4s 428/0/0` (previous request's numbers!) → `8–44s 344/13/0` → `48s 472/13/331` → `64s 477/13/463, decoded 2`.
llama-server reads the prompt in two parts; processed moves only between them. So the real ratio is
only right in part 2, and wrong early ("13 of 294" at 19 s). Next: progress = max(real, estimate).
`/completion` (native endpoint) has no `finish_reason` (it reports `stop_type`): those rows say "done".

## 05:00–06:45 — 32K context in q8_0, and the prompt cache that ate the engram

**Ask:** "Do q8 32k context." Config only: `ctx=16384 → 32768`, `kv=f16 → q8_0` (backup
`host.properties.bak-pre-q8-32k`). KV 340 MB vs 320 MB, so the plan didn't move. Loaded in 520 s, no
phone killed, and no "quantized V cache requires flash_attn": the 2026-12-30 reason for f16 is gone
(llama-server still logs "Flash Attention over K/V rows not supported, set to disabled", the fused op
only). speed.py run 2: **8.85 / 2.46**, identical to 16K f16.

**Then smart.py --fast looked slow.** Same answers as the f16 run (35 of 37, 2 flips both to right),
but the median question took 43.5 s vs 34.8 s, and only 37 questions fit into 30 min (43 before). The last
ones were crawling (gen 0.78 tok/s). speed.py straight after: **6.49 / 1.90**. So the cluster itself had
degraded over 30 minutes.

Phones: cool, RAM to spare. The NAS: `/proc/pressure/io` full avg60=12.7, buff/cache 2.3 GB,
llama-server `RssAnon: 8931464 kB`. Anon, not file. And in llama-server.log:

```
W srv  alloc:  - making room for prompt cache entry, removing oldest entry (size = 258.717 MiB)
```

llama-server's prompt cache (`--cache-ram`, default **8192 MiB**) keeps a ~200–260 MB state copy of every
new prompt. smart.py sends ~30 different prompts, so it hit the 8 GB cap. The `cloudcli` container has a
16 GiB cgroup limit (`docker stats`: `9.809GiB / 16GiB`), and page cache counts against it, so 8 GB of
saved states pushed the 11.5 GB engram out of RAM, and every token was random disk reads again (the same
thing the Warm step fixed in v0.18.0). The requests.jsonl timings also showed ~2 s per request outside
prompt+gen time: the state being pulled from the phones over USB.

This isn't q8_0's fault. 16K f16 would do the same after ~30 distinct prompts; speed.py sends the same
prompt twice, so it never showed. **Lesson: speed.py before AND after smart.py.**

**Fix:** `extraArgs=-ub 128 --cache-ram 1024` (~4 states: a chat plus OpenCode's title/summary side
requests). Budget: 17.2 GB cap − 11.5 engram − 2.3 host layers − ~1.6 processes ≈ 1.8 GB spare.

| | prompt | gen |
|---|---|---|
| 32K q8_0 + cache-ram 1024, run 2 | 9.10 | 2.51 |
| same, after smart.py --fast | 9.12 | 2.50 |

smart.py --fast now got through 51 questions in 29.0 min (MMLU-Pro 12/28 P 0.39, GSM8K 7/20, HumanEval 3/3).
On 50 shared questions it agreed with the f16/16K run on 48; both flips went wrong → right.
Median 28.9 s/question (f16/16K: 30.3). anon stayed ~2.3 GB. OpenCode's `limit.context` → 32768.

## 19:40–20:30 — "Try to improve speeds. Don't change model quantization"

Starting point: 32K q8_0, `--cache-ram 1024`: **9.10 / 2.51** tok/s. The four new phones aren't connected yet.

**1. MTP speculative decoding.** The load log always had
`model has unused tensor blk.40.nextn.eh_proj.weight -- ignoring`: Qwen4 ships a multi-token-prediction
(NextN) block as layer 40, which sits on the S22. This llama.cpp build has `--spec-type draft-mtp`, and
libllama has `llama_model_qwen4exp::graph_mtp` (found by grepping the .so for "mtp", no `strings` here).
`extraArgs=... --spec-type draft-mtp` →
```
common_speculative_init_result: creating MTP draft context against the target model '...Qwen4-35B-A3B-UD-IQ4_NL-00001-of-00002.gguf'
slot print_timing: ... draft acceptance = 0.71074 (   86 accepted /   121 generated), mean len =  3.10
```
speed.py: **8.62 / 3.02** (gen +20 %). Output is the same: the full model verifies every drafted token.
Per-request `"speculative.n_max"` is ignored by this build (same draft counts for 1/2/3), so the draft
length needs a reload. Cost math: 3.1 tokens per step but a step costs ~2.6 single tokens (batch-4 MoE
verify + 3 sequential draft passes through the S22 and the 398 MB output matrix on the NAS).

**2. The Red Magic's clock cap is the screen.** The 2026-12-31 finding was "Nubia caps the A78s at
1209 of 2419 MHz, can't lift without root". Opened Qualcomm's `com.qualcomm.qti.performancemode`
activity (needed `wm dismiss-keyguard` + a swipe; the phone was in AOD) and tapped "TURN ON NOW": the
A78s read 2419200. Then screen off → 1209600 again. Screen on → 2419200. So it's the screen state.
(Performance Mode was tapped too; not verified whether it is needed. The button still says "TURN ON NOW".)
Samsungs and the Pixel don't cap with the screen off (S22 dozing: 2515000/2515000 on the A710s).

`svc power stayon usb`, brightness 1, keyguard dismissed (what the host already does for the Android 16
S22+) → speed.py **15.47 / 3.94**. Prompt +80 %, gen +30 % on top of MTP. It holds 23 of 41 layers.

**Host change:** `liftClockCaps()` runs with the 30 s worker recheck: phones with a core whose
`scaling_max_freq` < 90 % of `cpuinfo_max_freq` (the dashboard's existing `Freq.capped`) get
`keepAppOnScreen`; if the cap lifts, they stay kept awake, otherwise the screen setting is undone and
the phone isn't tried again. `CpuProbe.capped()` + test (49 host tests).

**Draft length + a false positive.** With the Red Magic awake: draft 2 → 15.40 / 3.53 (acceptance 83 %,
2.65/step), 3 → 15.47 / 3.94 (71 %, 3.10), 4 → 15.51 / 3.83 (65 %, 3.53). Without MTP: **16.90 / 3.23**, so
MTP = gen +22 %, prompt −8 %. Kept draft 3.
The first version of `liftClockCaps` also fired on the S22: `CPUs [5] were clock-capped with the screen
off — keeping the app on screen` (one A710, under load, thermal) and then kept its screen on for
nothing. Now a cap must be seen with the screen OFF (`dumpsys power` mWakefulness) on two checks
30 s apart. Rerun: only the Red Magic, 21 s after READY.
