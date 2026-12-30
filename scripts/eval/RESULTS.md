# Results

Newest first. Speed = `speed.py` warm run (≈700-token prompt, 128 tokens at temp 0). Smart =
`smart.py` score with its 95 % interval (see README: ±12 points at 58 questions).

## 2026-12-30 — Qwen3.5-9B IQ4_NL, Pixel 4 + Galaxy S22, output.weight on the NAS, 32K q8_0 (v0.16.0)

Usable RAM after squeeze, 8 % reserve: 7653 MB (Pixel 3698 of 6144 = 60 %, S22 3955 of 8192 = 48 %).

Speed (`speed.py`, 708-token prompt, warm): **prompt 14.09 tok/s, generation 2.93 tok/s**.

Smart (`smart.py --quick`): running.

Heat (2000 tokens of thinking-on generation, 11.3 min, room temperature, both phones on USB):
3.01 tok/s from start to end; battery temperature S22 21.1 → 31.7 °C, Pixel 22.8 → 30.0 °C;
PowerManager thermal status 0 throughout. No throttling in this setup.
