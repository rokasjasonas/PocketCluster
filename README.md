# PocketCluster

Pool several Android phones into one local AI cluster. Every phone lends its RAM to a model
that no single phone could load, and one phone hosts an OpenAI-compatible server for it.
Built on llama.cpp's RPC backend. Sideload-only for now.

## Use
1. Install the APK on every phone; keep them on the same Wi-Fi and plugged in.
2. On each helper phone: **Cluster → Start as worker**.
3. On the coordinator phone: **Models** → download a GGUF; **Cluster** → tick the workers;
   **Server** → check the memory plan → **Start server**.
4. Use the shown `http://<phone-ip>:8080/v1` + API key from any OpenAI-compatible client,
   or the built-in **Chat** tab.

Splitting adds capacity, not speed: tokens pass through the phones one after another.
MoE models (e.g. Qwen3-30B-A3B) suit it best. The RPC protocol is unauthenticated — trusted
networks only.

## Build
See `CLAUDE.md`. `./gradlew :app:assembleDebug` cross-compiles llama.cpp on first run.
