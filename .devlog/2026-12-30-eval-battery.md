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
