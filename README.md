# PocketCluster

Pool several Android phones into one local AI cluster. Every phone lends its RAM to a model
that no single phone could load, and one phone hosts an OpenAI-compatible server for it.
Built on llama.cpp's RPC backend. Sideload-only for now.

## Use
1. Install the APK on every phone; keep them on the same Wi-Fi and plugged in.
2. On each helper phone: **Cluster → Start as worker**. Workers on the same Wi-Fi show up by
   themselves; if the router filters mDNS, **Cluster → Search network** sweeps the subnet.
3. On the coordinator phone: **Models** → search Hugging Face and download a GGUF (each
   quantisation shows its size and whether the current pool can hold it); **Cluster** → tick the workers;
   **Server** → check the memory plan → **Start server**.
4. Use the shown `http://<phone-ip>:8080/v1` + API key from any OpenAI-compatible client,
   or the built-in **Chat** tab.

RAM limits: every phone can cap how much RAM it lends (Cluster → This phone; the slider's far
right / **Max** means "whatever is free at load time"), and the coordinator can cap each worker
further (Cluster → Other phones → Limit). The stricter limit wins.

## Agent
The **Agent** tab is a small coding agent in the spirit of Claude Code. The model works in a
project folder with tools: list/read/write/edit files, search, run shell commands (toybox `sh`,
no root), web search/fetch, and, if you turn it on, **phone control**: reading the screen,
tapping, typing, scrolling and opening apps through an accessibility service. Writes, shell
commands and phone actions ask first (in the app and as a notification) unless auto-approve is on.
A status line shows what the model is doing (reading the prompt, thinking with a live preview,
writing, preparing or running a tool) with token counts and elapsed time; **Clear** starts over.
The header shows how much of the model's context window the session uses; old tool output is
trimmed automatically near the limit. Thinking is off by default (Setup → "Let the model think").
It can use this phone's server or any OpenAI-compatible endpoint (another PocketCluster phone,
LM Studio, …). Use 8–16K context. Tiny models (0.6B) manage single explicit steps; real tasks want
8B+ or a 30B-A3B across the cluster. Building APKs needs a JDK + Android SDK on the phone
(e.g. Termux); that is not wired up yet.

Projects live in app-private storage (`files/workspace/<project>`). Android does not let apps run
files they wrote, so scripts run as `sh script.sh`, not `./script.sh`. The default **Agent
instructions** (Setup; editable, with Reset) teach the model this and the other Android quirks: no
bash/python, `$TMPDIR` instead of /tmp. Failed commands come back with a one-line hint. If a run
goes wrong, **Copy** in the Agent header puts a diagnostics report on the clipboard: versions,
settings, the full transcript with tool output, and the server log tail, with API keys removed.

Phone control on Android 13+: sideloaded apps must first get App info → ⋮ → *Allow restricted
settings* before Settings › Accessibility lets you enable "PocketCluster agent". With a remote
endpoint, what is on screen is sent to that server.

A worker shows what it is doing at the top of its Cluster tab. The states are: waiting for a
coordinator, coordinator connected, receiving model weights (MB and MB/s), model loaded, and
computing (≈ steps/s). It also names the coordinator it lends to. The coordinator sees the same
line per worker. RAM limits apply when a model is loaded: if you change one while the server runs,
the Server tab lists what changed and offers **Restart server to apply**.

Splitting adds capacity, not speed: tokens pass through the phones one after another.
MoE models (e.g. Qwen3-30B-A3B) suit it best. The RPC protocol is unauthenticated — trusted
networks only.

## Build
See `CLAUDE.md`. `./gradlew :app:assembleDebug` cross-compiles llama.cpp on first run.
