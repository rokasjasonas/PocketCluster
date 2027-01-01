# PocketCluster

Pool several Android phones into one local AI cluster. Every phone lends its RAM to a model
that no single phone could load, and one phone hosts an OpenAI-compatible server for it.
Built on llama.cpp's RPC backend. Sideload-only for now.

## Host mode: a computer coordinates, USB phones lend RAM
Plug the phones into a Linux computer and run `pocketcluster-host up` (release zip, or
`./gradlew :host:installDist`). It switches every USB phone to Worker, picks the biggest model
that fits, serves it at `http://127.0.0.1:18080/v1` and re-plans when a phone is added or lost.
Layers are split across the phones (each token passes through them in turn). A status page at
`http://127.0.0.1:18090/` shows every phone in token order: its layers, RAM, per-core CPU load and
clock caps, temperature, battery, USB round trip and live tok/s (the phone-rack idea comes from
[The-Geek-Freaks/smartphone-llm-cluster](https://github.com/The-Geek-Freaks/smartphone-llm-cluster),
MIT). See [host/README.md](host/README.md).

## Use (phones only)
1. Install the APK on every phone; keep them on the same Wi-Fi and plugged in.
2. On each helper phone: **Cluster → Start as worker**. Workers on the same Wi-Fi show up by
   themselves; if the router filters mDNS, **Cluster → Search network** sweeps the subnet.
3. On the coordinator phone: **Models** → *Recommended for your pool* lists the best models that
   fit the phones you ticked (MoE first, largest sensible quant), or search Hugging Face yourself;
   **Cluster** → tick the workers; **Server** → check the memory plan → **Start server**.
4. Use the shown `http://<phone-ip>:8080/v1` + API key from any OpenAI-compatible client,
   or the built-in **Chat** tab.

The memory plan is read from the model file itself (GGUF header): it shows which layers each phone
gets, the output layer, the KV cache and buffers per phone, exactly as llama.cpp will place them,
and flags a phone that would be overfilled. **Server → Memory & speed**:
- **KV cache** f16 / q8_0 (half the context memory, almost no quality loss) / q4_0;
- **Flash attention** auto / on / off (forced on for a quantized KV cache);
- **Draft model** for speculative decoding: a small model of the same family that runs on the
  coordinator's CPU. It only helps when the main model is much bigger and the draft is decent
  (Q4+); a bad draft makes generation *slower*, so compare with the speed test;
- **Auto-recover**: when a worker drops out or restarts, or llama-server crashes, the server reloads
  with the phones that are left (at most 3 times in 10 minutes).
**Speed test** (Server tab) runs a fixed prompt and keeps a history of prompt and generation tok/s
with the configuration each ran on. Phones show battery, temperature and throttling (Cluster tab,
and in red when hot: a throttling phone slows the whole pool). The notification shows live status.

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
LM Studio, …), plus a **fallback model** (Setup) that takes over for the rest of a task when the
main one loops, keeps stopping without finishing, or fails 4 tool calls in a row. Use 8–16K context.
Tiny models (0.6B) manage single explicit steps; real tasks want 8B+ or a 30B-A3B across the cluster.

**Termux** (Setup → Shell → Use Termux) gives the agent a real Linux userland: bash, git, python,
`pkg install openjdk-17 gradle aapt2 …` for building APKs. Install Termux from F-Droid or GitHub,
allow PocketCluster to run Termux commands, and run once in Termux:
`mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings`.
The project then lives in Termux at `~/projects/<project>`.

Conversations are saved per project and come back after a restart. **Files** (Agent header) browses
the project: view, edit, save, delete, and share it as a zip (Termux projects: zip to Downloads).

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
Releases are signed with one fixed key (Gradle property `pocketcluster.keystore`), so a new APK
installs over the old one and keeps models and settings.

`scripts/e2e.sh --coordinator <usb-serial> --model <gguf on the phone> [--apk …]` runs the
end-to-end test: the x86_64 emulator as worker over adb tunnels, model load, worker phases,
generation, speed test, an agent task, and auto-recovery.
