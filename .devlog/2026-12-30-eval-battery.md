# 2026-12-30 — the first long benchmark ran the Pixel's battery down

The first `smart.py --quick` run (9B IQ4_NL, thinking on, 6144-token budget) took ~25 min per
question at 2.4–3.0 tok/s; 7 questions in 2 h 50 min, 5 right, both wrong ones cut off at 6144
tokens after ~43 min of thinking (never answered).

**Gotcha: USB 2 can't feed a working phone.** The Pixel 4 sits on the NAS's USB 2 bus:
`dumpsys battery` → `Max charging current: 500000` (500 mA, 2.5 W), `status: 4` (not charging).
Computing, it drew more than that: 100 → 59 % in ~3 h (~13 %/h). The app's `charging` flag
flickered (CHARGING / NOT_CHARGING alternate) while the level kept falling, so "not charging" is
useless as a signal under load: the benchmark pause goes by level only. The host guard's low-battery
rule still uses `!charging` and will flap the same way: fix in the next host release.

**Samsung's battery protection holds at 80 %, not 85 %.** After `settings put global protect_battery 1`
the S22 drained from 100 to 80 % and stayed there on USB power (`status: 4`, `Max charging current: 0`).

Fix asked for: pause the benchmark when a phone drops to 30 %, let it charge, continue.
`smart.py` now checks every planned phone's `/status` before each question (`--battery-floor 30
--battery-resume 80`); the running question always finishes. The live run was swapped to the new
script between two questions (a watcher waited for the results file to grow, then restarted it with
the same label; resume skips answered questions), so no answer was lost.

## Later that evening: a third phone, a NAS reboot, and the Qwen4 planner fix (v0.17.0)

- **Galaxy S22+ (SM-S906B, One UI 8 / Android 16) joined at 20:02.** A watcher script installed the
  app as soon as adb saw it; the host grew to 3 phones on its own at the next idle moment (the
  benchmark's charging pause): squeeze 4582 → 5302 MB, 9B re-planned to 1414/1595/1595 MB per phone,
  **11,674 MB usable** (2 phones: 7,653).
- **Then the NAS rebooted (~20:48)** — new USB buses 5 and 6 appeared, so new ports/card. Everything
  in the container died (hostd, the benchmark, the watcher), and `adb devices` was empty: the
  container's `/dev/bus/usb` only had bus 003. All three phones needed `mknod` (bus 1 dev 4 → minor 3,
  bus 5 dev 2 → 513, bus 6 dev 2 → 641) + `adb kill-server`. Restarted hostd by hand.
- **One UI 8 changed `protect_battery` into a mode.** The S22+ read `3` (with
  `battery_protection_threshold=80`, `battery_protection_recharge_level=95`): "basic" = charge to 100,
  recharge at 95. `ChargeLimit` only knew 0/1 and reported "unsupported". `settings put global
  protect_battery 1` → "not charging" at 100 %, same as the S22. Now any integer ≠ 1 becomes 1.
- **Qwen4 planner bug, confirmed against the real files.** `per_layer_token_embd.weight` (11.5 GB,
  alone in the second split file) fell into the planner's "else → output" branch and would have
  been put on the last phone. In llama.cpp it is `LLM_TENSOR_LAYER_INPUT` + `GET_ROWS`, i.e. it stays
  with `token_embd` on the coordinator CPU automatically: only the accounting was wrong. Now input.
  A unit test reads the real split pair: 41 layers (40 + the MTP block), output < 2 GB.
- **`plan --assume MB,MB,…`**: dry-run plans for phones I don't have. Qwen4 UD-IQ4_NL needs 20.6 GB
  on the phones: today's three give 12.4; + Red Magic 16 GB → 24.1 (fits); + only a 12 GB Red Magic
  (20.4) or only the Pixel 6 Pro (19.9) → just short.
- **Guard low battery goes by level only** (the flickering charging flag), and `smart.py`'s default
  budget is now 16384 tokens: 5 of the first 12 answers were cut off at 6144, all of them the wrong
  ones — the score was measuring the budget.

## 21:20 — three phones ran at 0.2 tok/s: Android 16 drags the worker along with the app (v0.17.1)

After v0.17.0 the speed check never finished: llama-server logged prompt processing at 4.89 tok/s
(was 14) and 99 tokens decoded in ~8 min. Per phone `/proc/<worker>/status` + `/proc/<pid>/cgroup`:
Pixel 4 and S22 workers in `cpuset:/top-app`, CPUs 0-7; the **S22+ worker in `cpuset:/moderate`,
`cpu:/background`, CPUs 0-2**, at 313 % CPU on the little cores. Every token goes through it.

Two causes, stacked:
1. The S22+ had a swipe lock: `dumpsys window` focus = `NotificationShade`, so the app never became
   the top app and `wm dismiss-keyguard` did nothing. `locksettings get-disabled` → false;
   `dumpsys trust` → `deviceLocked=0` (no PIN). `locksettings set-disabled true` fixed that part.
2. On Android 16 the worker **follows the app**: app to front → worker `top-app` 0-7; screen off →
   both back to `moderate`; Home → `moderate`. On Android 13/15 a child keeps the cgroup it was born
   in (the whole trick `ensureFastCores` relies on). So the restart-with-app-on-screen worked, and
   seconds later the host's own Home + sleep undid it.

Manual check: `svc power stayon usb`, brightness 1, app in front → 3 phones 14.07 / 3.26 tok/s.
First fix attempt re-checked 6 s after the restart: too early, the demotion came later. The fix that
works checks every planned worker every 30 s while serving; if bringing the app back restores the
cores, that phone is kept awake from then on (log: `worker had dropped to CPUs 0-2 with its app
(Android 16 moves it along) — keeping the app on screen`, 10 s after READY). Result: **13.86 / 3.29
tok/s on 3 phones** (2 phones: 14.09 / 2.93).

## 2026-12-31 — a 30-minute smartness check (`smart.py --fast`)

The full 58-question run started at 07:15 with a 16384-token budget: 5 GSM8K answers in 1 h 45 min
(997–5689 tokens each, 8–46 min), so ~30 h for the set. User: "make this test shorter, faster, up to 30mins".

Arithmetic first: at ~2.3 tok/s, 30 min buys ~4,000 generated tokens *in total* — less than one
long thinking answer. So the fast check asks everything with thinking OFF and pays mostly for prompt
reading (~14 tok/s): `chat_template_kwargs: {"enable_thinking": false}`, `temperature: 0`,
`max_tokens: 8`, `logprobs: true, top_logprobs: 10`. Measured prompt sizes with llama-server's
`/tokenize`: the 28 MMLU-Pro prompts are 7,305 tokens (avg 260, max 949) → ~9 min; GSM8K 20 = 1,575.

The one-question probe: 15 s, reply `J`, top logprobs `J -0.03, A -5.03, C -5.56…` → P(right) = 0.97.
P(right) is the point: a continuous score that drops when a quant or split degrades the model,
before the argmax letter flips. One thinking-on question (gsm8k-21, ~1000 tokens) closes the run
with whatever budget is left, so a broken thinking template still shows.

**Gotcha found on the way:** killing the old `smart.py` didn't stop the cluster — `/slots` showed the
abandoned answer still decoding (949 tokens in). The host proxy uses `HttpExchange`; for a
non-streaming request it sits in `c.responseCode` waiting for llama-server's headers, which only come
when the whole answer is done, and has no way to see the client's socket close. Streaming requests
are fine (the next chunk write fails → `c.disconnect()` → llama-server cancels). Fix: smart.py now
streams; freeing the phones meant `pkill -f 'llama-server .*--port 18081'` (host reloaded in 79 s).

## 2026-12-31 11:13 — fourth phone: Red Magic 6S Pro 16 GB, and a "severe" thermal status at 22 °C (v0.17.2)

**It flapped first.** dmesg on the NAS: `usb 3-1.4: new high-speed USB device number 32 … Device not
responding to setup address … device not accepting address 32, error -71`, 82 disconnects, 15 in 30 s.
It was on a USB 2.0 hub (bus 3, port 1.4). Replugged straight into the NAS (bus 1 port 2) → stable.
A watcher script waited for a stable nubia (19d2) device, mknod'ed its node into the container and
waited for adb. First version ran `adb kill-server` in the loop — caught before it fired: that would
have dropped every adb forward the running cluster uses. adb polls /dev/bus/usb by itself.

**The phone:** NX669J, firmware NX669S_ENCommon_V4.15, Android 11, MemTotal 15.2 GB (12.3 GB free
idle, **13.2 GB after the squeeze**), 225 GB free storage, CPU max 2.995 GHz (SD888+), adb serial
`0123456789ABCDEF` (placeholder), charging at 900 mA on USB 2. The host grew to 4 phones by itself
(`grow: new phone 0123456789ABCDEF`): **23,645 MB usable** (3 phones: 11,852). The Red Magic alone
lends 11.5 GB.

**Qwen4-35B-A3B fits now** (dry run on the real post-squeeze numbers, `plan --assume 13204,4192,5243,4752`):
needs 20,627 MB of 23,997 MB usable at 32K context, Red Magic layers 0-20 (10 GB), then 6/7/7 layers on
the others. Gotcha: `--assume` takes *available* MB, not budgets — passing the plan's budget numbers
subtracted the 8 % + 300 MB twice and said "DOES NOT FIT" by 76 MB.

**Then the guard held everything:** `guard: new requests wait — Nubia NX669J (CDEF) 22.0°C, thermal
status 3`. `dumpsys thermalservice`: `Thermal Status: 3`, but every CPU/GPU/battery/skin sensor had
`mStatus=0`; the one at 3 was `Temperature{mValue=4.185, mType=6, mName=vbat, mStatus=3}` — type 6 is
a BCL (battery current limit) *voltage* sensor, and 4.19 V is a normal, charging battery. PowerManager
reports the worst status of all HAL sensors, so a mis-tuned voltage threshold looks like overheating.
Fix: when a phone reports ≥ 2, the host re-reads `dumpsys thermalservice` over adb (at most once a
minute) and takes the worst status of temperature types only (0 CPU, 1 GPU, 2 battery, 3 skin, 9 NPU).
Test fixture = the real dump.

## 2026-12-31 11:30–12:40 — Qwen4-35B-A3B on 4 phones: three crashes at warmup (v0.17.3)

Moved the Qwen4 UD-IQ4_NL pair into models/ so `model=auto` picks it. Plan: Red Magic layers 0-20
(10 GB), Pixel 21-26, S22+ 27-33, S22 34-40 + output, 20.6 of 23.6 GB.

**Attempt 1 (32K, q8_0):** load took 14 min (31 GB, USB 2), then 45 s after `init: llama threadpool
init`: `recv returned 0 (peer closed?)` / `ggml-rpc.cpp:875: Remote RPC server crashed or returned
malformed response`, exit 134. Before that: `resolve_fused_ops: layer 3 is assigned to device RPC0 but
Flash Attention over K/V rows is assigned to device CPU (usually due to missing support)` → `Flash
Attention over K/V rows not supported, set to disabled`. GGUF metadata explains it: head_count 16,
head_count_kv 2, key/value_length 256, full_attention_interval 4, `attention.indexer.top_k = 2048` —
sparse attention whose op the RPC backend doesn't have. S22+ logcat: `lmkd: Reclaim
'com.rokapps.pocketcluster' (18133) … oom_score_adj 200 … reason: low watermark is breached and swap is
low (5422152kB < 4781504kB)`, then `PhantomProcessRecord … libggml-rpc-server.so … died`.
FA-off scratch ≈ ctx × ubatch × 16 × 4 B = 32768 × 512 × 64 ≈ 1 GB (+ indexer) per phone.

Tried to measure buffers on the NAS CPU-only with `--no-warmup`: it starts repacking the whole 31 GB
into RAM; killed it after 2 min before it squeezed the NAS.

**Attempt 2 (ctx 16384, kv f16 — q8_0 V needs FA: "quantized V cache requires flash_attn" —,
`extraArgs=-ub 128`):** load 5.5 min (page cache), same crash, S22+ again (`swap is low
(4249672kB < 4781504kB)`).

**Attempt 3:** S22+ capped with the app's own RAM limit (`shared_prefs/cluster.xml` → `limitMb 2800`
via `run-as`). The S22 then "did not come up": **its storage was full**, 36 KB free — the worker's
tensor cache (`files/cache`) had grown to 21 GB over the Qwen4 splits (Pixel 20 GB, 7.2 GB free).
Cleared both. Host regrew to 4 phones by itself; this time the **S22** died at warmup: `min watermark
is breached and swap is low (2076244kB < 62914…)` — SwapTotal 4 GB, so on Samsung "swap is low" is
simply always true and the watermark is the real limit.

**Fix:** your earlier rule — the NAS may lend "a very small amount". But `hostMb=2500` planned as
`this computer 11484 / 2500 MB input embedding OVERLOADED`: the planner charged the mmapped 11.5 GB
engram to the host's RAM. New `ModelLayout.lookupBytes` (part of input) is not charged to the
coordinator. Dry run: NAS layers 0-3 (2.4 GB), Red Magic 4-26 (11.0 GB), Pixel 27-32, S22+ 33-37,
S22 38-40 + output — fits with headroom everywhere.

## 2026-12-31 12:53 — Qwen4-35B-A3B serves (attempt 4), and what it's worth

Attempt 4 (v0.17.3, `hostMb=2500`, caps S22/S22+ 2800 and Pixel 3300 via the app's limitMb): READY
after 603 s. Before that I aborted one load: the uncapped Pixel was planned 3737 / 3805 MB, and it has
kernel-panicked near 3.9 GB before. First answer: "Vilnius" with thinking `The user asks: capital of
Lithuania, one word. Answer: Vilnius.` — prompt 32 tok at 0.82 tok/s, gen 1.29 tok/s.
`speed.py`: **prompt 5.55, gen 1.71 tok/s** (9B on 3 phones: 13.8 / 3.25).

`smart.py --fast` first said P(right) = 0 on right answers: Qwen4 with thinking off answers `**J**`,
and P(right) read the first token (`**`). Now it reads the first token that is an option letter after
stripping markdown; the 9B's bare letters score as before. Killing the run mid-prompt freed the phones
only when the prompt finished (`srv stop: cancel task` then `release`): streaming cancels at the next
chunk, and there are no chunks while a prompt is read.

Result (30.3 min): MMLU-Pro 11/28, P(right) 0.40 vs the 9B's 15/28, 0.49; GSM8K mental math 8/15 vs
6/15. Overlapping intervals: with thinking off, the 35B MoE is not measurably smarter than the 9B, at
half the speed. 6 of its 28 replies began explaining instead of answering. The open question is
thinking-on quality.

## 2026-12-31 14:47 — Qwen4 speed: the disk was the bottleneck (v0.18.0)

Task: "Qwen4, try to improve speed." Baseline 5.55 prompt / 1.71 gen tok/s on 4 phones.

**What the box was doing during generation:** phones mostly idle (Red Magic rpc-server ~112 % CPU, the
others 25–50 %). The NAS's llama-server was at 15–31 % CPU with **10.7 % iowait**, reading ~1 MB/s.
That was mmap page faults: Qwen4's 11.5 GB engram (`per_layer_token_embd`) stays in the mmapped file on
the host, and llama.cpp gathers a few rows of it for every token. Cold, every row is a random read
from a ZFS pool on HDDs.

**Fix, first by hand:** one sequential read so ZFS's ARC holds the file:

```sh
dd if=Qwen4-35B-A3B-UD-IQ4_NL-00002-of-00002.gguf of=/dev/null bs=16M   # 109 s cold, 12 s the second time
```

→ 8.66 / 2.48 tok/s. Then as code (v0.18.0): `Gguf.readOne` now returns each tensor's data offset,
and `Warm.lookupRanges` picks the byte ranges of the lookup tensors (so a single-file model with the
table inside would work too). After READY, a background thread reads those ranges in 16 MB chunks.
Log: `warmed the 11.5 GB lookup table in 101s`. `speed.py` run 2: **9.18 / 2.50**. Run 1, the first
request after load, was still 6.1 / 1.7.

**A mistake worth writing down:** I "tested" `-nkvo` by adding it to host.properties and killing
llama-server, and measured 5.57 / 1.88. `pgrep -af llama-server` later showed no `-nkvo`. hostd reads
its config once at start, so the restart reused the old arguments. The "gain" was just the page
cache. Check the real command line before you believe a number.

**The rabbit hole that wasn't:** llama-server logs `Flash Attention over K/V rows not supported, set
to disabled`. In b13468 Qwen4's sparse-attention row picker is a `GGML_OP_CUSTOM` op whose op params
carry a pointer to its id string ("ggml_internal_top_k_rows"). The RPC server refuses every custom op,
because those pointers mean nothing on another machine. I expected that to cost a host round trip on
every attention layer and planned an RPC patch (map the id to an index). Then I measured: every phone
does ~2 graph steps/s at ~2–2.5 tok/s, about one per token. With K/V rows off, llama.cpp builds the
mask with `ggml_top_k_mask`, an ordinary op the phones run. No bounce, so the patch would only save
attention compute at long contexts. And `-nkvo` (KV + attention on the NAS) would have *added* the
round trips I was trying to remove.

What's left: ~400 ms per token over 5 devices in a chain over adb.

## 2026-12-31 16:45 — "Would one more device help?" — measured per phone

There's no strace and no ptrace in this container, and the RPC client's `done in X ms` debug lines
don't say which endpoint they're for. So I put a ~70-line asyncio TCP proxy (`scripts/eval/rpcproxy.py`)
between llama-server and the adb-forwarded RPC ports (listen on port + 10000). It logs (time, port,
direction, bytes) while a flag file exists. `device_times.py` streams a reply, turns tracing on after the
first token, traces 60 tokens, and counts each phone's "busy" time: last request chunk to first reply.

Getting a manual server up took three tries. Without hostd, the S22+ worker was killed at warmup
twice: `Reclaim 'com.rokapps.pocketcluster' … oom_score_adj 200 … low watermark is breached`. The
first time there was no squeeze. The second time there was a squeeze (via `pocketcluster-host plan`),
but the app was behind the lock screen. The third time I used `wm dismiss-keyguard` + `am start`, and the
worker had adj 0 and CPUs 0-7. 2685 of 2800 MB planned is right at the edge.

Result (warm): 385 ms/token. Red Magic **193** (23 layers), Pixel 39 (6), S22+ 38 (5), S22 79 (3 +
output), NAS + all transfers 35. The first run had 303 ms of "host": the table had dropped out of the
page cache again.

The surprise: the newest SoC is the slowest per layer (~8 ms vs the Pixel 4's ~5).

```
cpu4 cur 710400 max 1209600 hw 2419200     # A78 gold cluster, capped at half
cpu7 cur 844800 max 2995200 hw 2995200     # X1 prime, full
```

Nubia ships `thermal-mode-0X-0Y.conf` profiles per "scene" (NORMAL / PERF / game). The cap isn't the ZTE
power-saving profile: flipping `zte_Powersaving_Profile_isactive` to 0 changed nothing, so I set it
back. Without root, `scaling_max_freq` can't be written.

So the answer to "would one more device help" is: barely. A phone at ~5.5 ms/layer that takes ~7
layers off the Red Magic saves ~18 ms and adds a hop of ~10–15 ms. Uncapping the Red Magic would be worth ~+25 %.

## 2027-01-01 23:00 — Output matrix on the NAS: less USB traffic, same speed (v0.18.1)

Question: "How much data goes over USB each cycle? Could we use Wi-Fi, BT and USB together?"
From the trace, per token: ~38 KB down to each phone, ~32 KB back from each, and **~990 KB** back from
the S22, because it computed the output layer and returned logits for all 248K words. That's ≈1.25 MB per token, ~3
MB/s, nowhere near what USB 2 carries. Round trips through the adb tunnels (a tiny `/status` GET):
Pixel 5–7 ms, Red Magic 12, S22+ 10–15, S22 19–23. So it's latency, not bandwidth, and bonding links
(or Bluetooth at 1–2 Mbit/s, where 1 MB would take seconds) can't help a chain of tiny sequential messages.

The idea: keep `output.weight` on the NAS so the logits never cross USB. The host already had that
(`outputOnHost`, `-ot ^output\.weight$=CPU`), but it was switched off whenever `hostMb` was set. Now the
398 MB comes out of the host's 2500 MB budget (3 layers instead of 4). The dry run looked right, and the
test checks that the phones' total load drops by exactly the matrix.

Measured: 9.18/2.50 → 9.39/2.48 tok/s, and with `threads=6` 9.18/2.51. **No gain.** My estimate assumed
the S22's 79 ms was mostly the output layer plus the 1 MB transfer. But the NAS (Ryzen 5 2600) now reads
398 MB every token instead, which costs about the same, and the S22's slow round trip is still there.
smart.py --fast: 39 of 43 shared questions unchanged, 3 worse / 1 better, within noise. I kept it
anyway: a quarter of the USB traffic and a lighter last phone, at the same speed.
