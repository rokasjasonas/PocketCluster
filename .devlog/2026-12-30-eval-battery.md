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
