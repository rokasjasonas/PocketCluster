# Measuring a change: speed + smartness

Run these whenever the model, the quant, or a setting that touches the math changes (KV cache
type, context, experts per token, llama.cpp tag, patches). Write the numbers into
[RESULTS.md](RESULTS.md) with the date and what changed.

| What changed | Run |
|---|---|
| anything | `speed.py --label <run>` (≈2 min) |
| a setting (KV type, experts, threads, split, llama.cpp bump) | `speed.py` + `smart.py --quick --label <run>` (22 questions, ≈2–3 h on 2 phones) |
| the model or quant | `speed.py` + `smart.py --label <run>` (58 questions, overnight) + the publisher's KLD table or `kld.sh` |

`smart.py` resumes: a `--quick` run can be completed into a full one by rerunning it with the same
label and no `--quick` (only the missing questions are asked).

## Why these three

- **Through the cluster, with thinking on.** Quality depends on the file and the settings, but a
  broken RPC split, a bad patch or a too-small KV type only shows when the cluster computes it. So the
  questions go through the same API OpenCode uses, at Qwen's thinking-mode sampling
  (temp 0.6, top-p 0.95, top-k 20, seed 1), with 16384 tokens for thinking + answer (6144 before
  v0.17.0: the 9B ran out on 5 of its first 12 questions, so the score measured the budget). A reply cut off
  by that limit counts as wrong and is listed ("cut off"): that is a real failure for a user too.
- **Few, fixed, graded questions.** At 3 tok/s a thinking answer takes 3–10 minutes, so a big
  benchmark is out. tinyBenchmarks (Polo et al. 2024, arXiv 2402.14992) showed that ~100 well-chosen
  questions estimate a full benchmark within ~2 %; ours are smaller still, so every score comes with a
  95 % Wilson interval. **Treat two runs as different only when their intervals don't overlap.** With 58 questions
  the interval is about ±12 points: this catches a broken model or a bad quant, not a 2 % change.
  - `gsm8k` (20): multi-step arithmetic reasoning, from tinyGSM8k. Graded on the final number.
  - `mmlu_pro` (28): knowledge + reasoning over 14 fields, 10 options (guessing = 10 %), 2 per
    category. Harder than MMLU, so it doesn't saturate on 9B–35B models.
  - `humaneval` (10): write a Python function; graded by running the official tests
    (`python3 -I`, 20 s CPU, 1 GB).
- **KLD for quant choices.** For "which quant of the same model", KL divergence against a reference
  is far more sensitive than any question set (llama.cpp's perplexity README, Unsloth's quant
  tables): it compares the whole next-token distribution on ~10k tokens in minutes. `kld.sh` runs it
  on this computer for models that fit its RAM; for Qwen4-35B-A3B use Unsloth's published table
  (mean KLD over 11 eval sets vs BF16). Perplexity is only comparable between quants of one model.

Data: `data/*.jsonl`, picked once with seed 20261230 from tinyBenchmarks/tinyGSM8k (MIT),
TIGER-Lab/MMLU-Pro (MIT) and openai/openai_humaneval (MIT). Don't re-pick: scores are only
comparable on the same questions.

## Commands

```sh
cd scripts/eval
./speed.py --label 9b-iq4nl-v0.16
./smart.py --quick --label 9b-iq4nl-v0.16       # results: ~/.local/share/pocketcluster/eval/<label>.jsonl
./smart.py --summary                             # table of every run so far
KLD_BASE=9b-q8 ./kld.sh test ~/.cache/pocketcluster/models/Qwen3.5-9B-IQ4_NL.gguf 9b-iq4nl   # after: ./kld.sh base <Q8_0.gguf> 9b-q8
```

Battery: `smart.py` pauses before the next question while any phone is at 30 % or below and waits
until it is back at 80 % (`--battery-floor`, `--battery-resume`; 0 = off). The Pixel 4 on the NAS's
USB 2 port gets 500 mA and drained 100 → 59 % in 3 h of benchmark; idle, it charges.

The guard holds requests while a phone is hot (`guard=true`): a long eval run waits instead of
failing; after `guardWaitS` it stops with HTTP 503 and the rerun resumes.
