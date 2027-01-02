# Results

Newest first. Speed = `speed.py` warm run (≈700-token prompt, 128 tokens at temp 0). Smart =
`smart.py` score with its 95 % interval (see README: ±12 points at 58 questions).

## 2027-01-02 — Qwen4 faster, same quant: MTP drafting + the Red Magic's screen-off clock cap (v0.22.0)

32K q8_0, `--cache-ram 1024`, same split. speed.py, run 2:

| | prompt tok/s | gen tok/s |
|---|---|---|
| before (32K q8_0, cache cap) | 9.10 | 2.51 |
| + `--spec-type draft-mtp` (draft 3), Red Magic capped | 8.62 | 3.02 |
| + Red Magic screen kept on (A78s 1209 → 2419 MHz), draft 3 | 15.47 | **3.94** |
| same, draft 4 | 15.51 | 3.83 |
| same, draft 2 | 15.40 | 3.53 |
| Red Magic awake, no MTP | **16.90** | 3.23 |

MTP acceptance: draft 2 = 83 %, 3 = 71 %, 4 = 65 % (mean 2.65 / 3.10 / 3.53 tokens per step). Kept: draft 3.
Overall **+70 % prompt, +57 % generation** with the same weights.

## 2027-01-02 — Qwen4 at 32K context, q8_0 KV, `--cache-ram 1024` (v0.21.0, config only)

`ctx=32768`, `kv=q8_0` (was 16384 / f16). KV 340 MB vs 320 MB, so the same plan: NAS 0-2 + output,
Red Magic 3-25, Pixel 26-31, S22+ 32-36, S22 37-40. Loaded in 520 s; no phone killed, no "quantized V
cache requires flash_attn" (that 2026-12-30 failure is gone). `/slots` n_ctx 32768.

| speed.py | prompt tok/s | gen tok/s |
|---|---|---|
| v0.21.0, 16K f16 (run 2) | 8.85 | 2.45 |
| 32K q8_0 (run 2) | 8.85 | 2.46 |
| 32K q8_0, right after `smart.py --fast` | **6.49** | **1.90** |
| 32K q8_0 + `--cache-ram 1024` (run 2) | 9.10 | 2.51 |
| 32K q8_0 + `--cache-ram 1024`, right after `smart.py --fast` | 9.12 | 2.50 |

The drop after smart.py was llama-server's prompt cache (default 8192 MiB): it saves a ~200–260 MB state
after each new prompt (~2 s each) as anon RAM inside the 16 GiB `cloudcli` container. After ~30 questions
it had 8 GB, the 11.5 GB engram fell out of the page cache, and the host read it from disk again (IO
pressure "full" 12 %). Not caused by q8_0 or 32K; it would hit 16K f16 the same way after ~30 distinct
prompts. speed.py's two identical prompts never trigger it. Capped at 1024 MiB: anon stayed at ~2.3 GB.

`smart.py --fast`:

| run | questions in 30 min | MMLU-Pro | P(right) | GSM8K | HumanEval | median s/question* |
|---|---|---|---|---|---|---|
| v0.18.1, 16K f16 | 43 (31.3 min) | 10/28 | 0.36 | 7/20 | 2/2 | 30.3 |
| 32K q8_0, cache 8 GB | 37 (31.0 min) | 12/28 | 0.39 | 4/9 | — | — |
| 32K q8_0, `--cache-ram 1024` | 51 (29.0 min) | 12/28 | 0.39 | 7/20 | 3/3 | 28.9 |

\* on the 50 questions both the first and last row asked. Answers: 48 of 50 same as f16/16K, the 2 flips
went wrong → right (MMLU-Pro 5592, 9778); the uncapped and capped 32K runs agree on all 37 shared.
No quality cost from q8_0 KV at these lengths.

## 2027-01-02 — Qwen4 with the dashboard polling (v0.19.0)

Same model, phones and settings as v0.18.1 (`-t 4`). The dashboard does a `/status` GET per phone
every 2 s and an `adb shell` CPU sample per phone every 6 s; it was open in a browser during the run.

| speed.py, run 2 | prompt tok/s | gen tok/s |
|---|---|---|
| v0.18.1, `-t 4` | 9.39 | 2.48 |
| v0.19.0, dashboard on | 9.10 | 2.45 |
| v0.20.0, dashboard with charts (run 2, right after a reload + warm) | 8.93 | 2.47 |
| v0.21.0, request history (run 2) | 8.85 | 2.45 |

Within noise. No `smart.py`: nothing about the model or its math changed. The proxy's `Stats` read
the same 9.10 / 2.45 from llama-server's timings as speed.py did.

## 2027-01-01 — Qwen4, output matrix on the NAS (v0.18.1)

`output.weight` (398 MB) charged to `hostMb` 2500: NAS layers 0-2 + output, Red Magic 3-25, Pixel 26-31,
S22+ 32-36, S22 37-40. USB traffic per token ~1.25 MB → ~0.3 MB (the S22 no longer returns ~1 MB of logits).

| | prompt tok/s | gen tok/s |
|---|---|---|
| v0.18.0, output on the S22 | 9.18 | 2.50 |
| v0.18.1, output on the NAS, `-t 4` (S22 got 36-40) | 9.39 | 2.48 |
| v0.18.1, output on the NAS, `-t 6` | 9.18 | 2.51 |

No speed gain: the NAS reads 398 MB per token (Ryzen 5 2600), which costs about what the 1 MB transfer
saved; llama-server sat at 35–90 % of one core during generation, so it's not thread-bound either.

`smart.py --fast` (31.3 min): MMLU-Pro 10/28, P(right) 0.36; GSM8K 7/20; HumanEval 2/2. On the 43
questions both runs asked, 39 same, 4 flipped (3 worse, 1 better); P(right) on the same MMLU questions
0.40 → 0.36. Within noise: greedy answers move whenever layers change backend.

## 2026-12-31 — Qwen4: where each token's time goes (`rpcproxy.py` + `device_times.py`)

A timing TCP proxy sat between llama-server and the four phones' RPC ports. Same split as hostd
(45,12,10,9), engram warm, 60 generated tokens, second run: **385 ms/token** traced (433 untraced through
the proxy; production 400). Busy = last request chunk → first reply, so one USB round trip included.

| device | layers | busy ms/token | ≈ ms/layer |
|---|---|---|---|
| Red Magic 6S Pro | 4-26 (23) | **193 (50 %)** | ~8 |
| Pixel 4 | 27-32 (6) | 39 | ~5 |
| Galaxy S22+ | 33-37 (5) | 38 | ~5.5 |
| Galaxy S22 | 38-40 + output | 79 | output matrix ≈ 50 |
| NAS (0-3, engram, sampling) + transfers | 4 | 35 | — |

The first traced run (engram not yet back in the page cache) had 303 ms of "host + gaps": the cold table
again. Why the Red Magic is the slowest per layer: its gold cluster (cpu4-6, A78) is capped at
1209 of 2419 MHz (`scaling_max_freq`) by Nubia's "normal" thermal profile (the prime core and the A55s run
at full clock). Its worker runs 4 threads (rpc-server default, no `-t`).

What a fifth phone would do: an S22-class phone (~5.5 ms/layer) taking ~7 layers off the Red Magic saves
~7 × 2.5 ≈ 18 ms, minus one more hop (~10–15 ms): ≈ nothing. Lifting the Red Magic's cap to ~5 ms/layer
would save ~75 ms/token (~+25 %), for free.

Also seen: a llama-server started without hostd's prepare + keep-on-screen lost the S22+ worker at warmup
twice (lmkd, `oom_score_adj 200`, low watermark): 2685 of 2800 MB is right at its limit.

## 2026-12-31 — Qwen4, engram warmed after load (v0.18.0)

Same model, phones and settings as below (S22 now 37-40 + output). The host reads the 11.5 GB
`per_layer_token_embd` once after READY (`warmLookup`, 101 s here), then serves from the file cache.

| | prompt tok/s | gen tok/s |
|---|---|---|
| v0.17.3, engram cold | 5.55 | 1.71 |
| manual `dd` warm-up, same server | 8.66 | 2.48 |
| **v0.18.0, automatic warm-up (run 2)** | **9.18** | **2.50** |
| v0.18.0, run 1 (first request after load) | 6.10 | 1.70 |
| 10-token prompt, 200 tokens | 1.32 | 1.99 |

Smart: not re-run. The weights, arguments and math are unchanged; only the disk cache is.

During generation each phone makes ~2 graph steps/s (`/status` stepsPerSec), about one per token:
with "K/V rows" off, the sparse mask comes from `ggml_top_k_mask`, which the phones run themselves,
so attention does not bounce to the host per layer. `-nkvo` would ADD those bounces (KV + attention
on the NAS): not used. Note: an earlier "-nkvo 5.57 / 1.88" was never -nkvo. hostd reads
host.properties only at start, and killing llama-server reloaded the old arguments.

## 2026-12-31 — Qwen4-35B-A3B UD-IQ4_NL, 4 phones + 2.4 GB on the NAS, 16K f16, -ub 128 (v0.17.3)

Plan: NAS layers 0-3, Red Magic 6S Pro 4-26 (11 GB), Pixel 4 27-32 (cap 3300), S22+ 33-37 (cap 2800),
S22 38-40 + output (cap 2800). Load 10 min. Flash attention is on; only its "K/V rows" variant is off (row picker not on RPC).

Speed (`speed.py`, 708-token prompt, 1 run): **prompt 5.55 tok/s, generation 1.71 tok/s.** Short
prompts (~200 tokens) read at only 1.7–7 tok/s: every 128-token batch is a round trip through 4 phones.

`smart.py --fast` (30.3 min, budget hit: 28 MMLU-Pro + 15 of 20 GSM8K asked, no code / thinking part):

| part | Qwen4 | 9B, same questions |
|---|---|---|
| mmlu_pro, no thinking | 11/28 = 39 % (24–58 %), **P(right) 0.40** | 15/28, P(right) 0.49 |
| gsm8k, no thinking | 8/15 | 6/15 |

With thinking off, Qwen4 is NOT measurably smarter than the 9B: the intervals overlap. 6 of its 28
MMLU-Pro replies started explaining instead of giving a letter (cut off at 8 tokens). Its thinking-on
quality is not measured yet; at 1.7 tok/s that is an overnight run.

## 2026-12-31 — 30-minute check (`smart.py --fast`), same model and phones (v0.17.1)

First `--fast` baseline: 27.9 min with the first code prompt; ~25 min since the code questions
ask for the function without its docstring (3 code questions 5.4 → 2.3 min, all still passing).

| part | score | 95 % CI | note |
|---|---|---|---|
| mmlu_pro, no thinking | 15/28 = 54 % | 36–70 % | **P(right) 0.49** — the number to compare |
| gsm8k, no thinking | 6/20 = 30 % | 15–52 % | mental arithmetic, final number only |
| humaneval, no thinking | 3/3 | 44–100 % | |
| gsm8k-21, thinking on | 1/1 | | 1170 tokens, 9 min |

The no-think MMLU-Pro score is below the thinking one (57 % on 14, `--quick`), as expected; compare
`--fast` runs only with `--fast` runs.

## 2026-12-30 — Qwen3.5-9B IQ4_NL, Pixel 4 + Galaxy S22 + Galaxy S22+, 32K q8_0 (v0.17.1)

Usable RAM after squeeze, 8 % reserve: 11,852 MB. Plan: Pixel layers 0-9, S22+ 10-20, S22 21-31,
output.weight on the NAS.

Speed (`speed.py`, 708-token prompt, warm), release build: **prompt 13.80 tok/s, generation 3.25 tok/s**
(dev build of the same code: 13.86 / 3.29). Before the Android 16 fix, with the S22+ worker on
CPUs 0-2: prompt 4.89 tok/s, generation ~0.2 tok/s (run never finished).

Smart: the quick baseline below covers the model; the planner change does not touch the weights.

## 2026-12-30 — Qwen3.5-9B IQ4_NL, Pixel 4 + Galaxy S22, output.weight on the NAS, 32K q8_0 (v0.16.0)

Usable RAM after squeeze, 8 % reserve: 7653 MB (Pixel 3698 of 6144 = 60 %, S22 3955 of 8192 = 48 %).

Speed (`speed.py`, 708-token prompt, warm): **prompt 14.09 tok/s, generation 2.93 tok/s**.

Smart (`smart.py --quick --max-tokens 6144`, finished 2026-12-31 02:41 on 3 phones, 10.1 h of generation):

| suite | score | 95 % CI | cut off at 6144 | avg tokens | gen tok/s |
|---|---|---|---|---|---|
| gsm8k | 4/5 = 80 % | 38–96 % | 1 | 2145 | 2.51 |
| mmlu_pro | 8/14 = 57 % | 33–79 % | 6 | 4535 | 2.25 |
| humaneval | 3/3 = 100 % | 44–100 % | 0 | 920 | 2.19 |
| **all** | **15/22 = 68 %** | 47–84 % | 7 | 3499 | 2.30 |

All 7 wrong answers were cut off by the 6144-token budget; every answer that finished was right.
This score measures the budget as much as the model, hence the 16384 default for the full run.

Heat (2000 tokens of thinking-on generation, 11.3 min, room temperature, both phones on USB):
3.01 tok/s from start to end; battery temperature S22 21.1 → 31.7 °C, Pixel 22.8 → 30.0 °C;
PowerManager thermal status 0 throughout. No throttling in this setup.
