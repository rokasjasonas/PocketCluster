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
