# Results

Newest first. Speed = `speed.py` warm run (≈700-token prompt, 128 tokens at temp 0). Smart =
`smart.py` score with its 95 % interval (see README: ±12 points at 58 questions).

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
