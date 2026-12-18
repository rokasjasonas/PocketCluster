# 2026-12-18 — PocketCluster MVP: pooling phones into one llama.cpp cluster

## 23:00 — Shipping llama-server inside an APK without Termux

**Tags:** android, llama.cpp, ndk, w^x

The goal was an Android app where several phones pool their RAM to run a model none could load
alone, with one phone hosting an OpenAI-compatible server. llama.cpp's RPC backend already does
the distributed part (`ggml-rpc-server` on helpers, `llama-server --rpc a:p,b:p` on the main
host). The hard part is running those executables from a normal app.

### Problem
Since Android 10 (targetSdk 29+), apps cannot `exec()` files they downloaded or wrote into
their data directory (W^X). Termux works around this by targeting SDK 28, which also locks it
out of the Play Store.

### Solution
Ship the executables as fake shared libraries. Files in `nativeLibraryDir` are installed by
the system and are executable:

```sh
cp "$BUILD/bin/llama-server"    "$OUT/libllama-server.so"
cp "$BUILD/bin/ggml-rpc-server" "$OUT/libggml-rpc-server.so"
```
```kotlin
// app/build.gradle.kts
packaging { jniLibs { useLegacyPackaging = true } }   // extract .so files to disk
```
At runtime: `ProcessBuilder(nativeLibraryDir + "/libllama-server.so", ...)` with
`LD_LIBRARY_PATH=nativeLibraryDir`.

CPU builds use `-DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON`. ggml then builds
`libggml-cpu-android_armv8.0_1.so` … `armv9.2_2.so` and dlopens the best one *from the
executable's directory*. Because those files are already named `lib*.so`, they work in jniLibs as-is.
On a Pixel 4 (Snapdragon 855):
```
load_backend: loaded CPU backend from /data/local/tmp/pc/libggml-cpu-android_armv8.2_2.so
```

### Tips & gotchas
- `rpc-server -c` (tensor cache) exits immediately if `$HOME` is unset, and it is unset for
  app processes:
  `Failed to create cache directory: /.cache/llama.cpp/rpc`. Set `HOME` and `LLAMA_CACHE`.
- Stripped arm64 payload: 17 files, 28 MB. x86_64 (for the emulator): 43 MB. The APK with
  both ABIs is 62 MB.
- The machine's default `java` was a JRE without `javac`. Gradle's provisioned
  `~/.gradle/jdks/eclipse_adoptium-17-*` works as `JAVA_HOME`.

### Blog angle
"Running llama.cpp's server on Android without Termux: the lib*.so trick."

## 23:10 — Three llama.cpp RPC behaviours that would have bitten silently

**Tags:** llama.cpp, rpc, distributed-inference

### Problem / findings
1. **An unreachable RPC worker is not an error.** With the worker down, llama-server logged
   `E Failed to connect to 127.0.0.1:50052` and then happily served the model from the local
   CPU alone. The app now treats that log line as fatal. It also TCP-probes every worker before launch.
2. **rpc-server reports total RAM as free:** `CPU: CPU (5465 MiB, 5465 MiB free)` on a phone
   with 2.7 GB actually available. llama.cpp's default `--fit on` would overcommit, and Android's
   low-memory killer would take out the worker mid-load. The app asks each phone for live
   `ActivityManager.MemoryInfo.availMem` over a tiny HTTP `/status` endpoint, computes
   `--tensor-split` itself and passes `--fit off`.
3. **With a CPU-only host, `-ngl 999` puts every layer on RPC devices**, so the coordinator's
   own RAM goes unused (`--tensor-split` only weighs offload devices). Fix: the coordinator also
   runs a private `rpc-server` on `127.0.0.1` and lists itself first in `--rpc`. Every device
   is then an RPC device and the split stays uniform.

Final coordinator command (`core/Cluster.kt`):
```
libllama-server.so -m model.gguf --host 0.0.0.0 --port 8080 --api-key <key> -c 4096 -np 1
  -ngl 999 --fit off --rpc 127.0.0.1:28053,<worker>:28052 --tensor-split 1598,3105
```

### Blog angle
"Distributed llama.cpp fails open: what to check before trusting a split."

## 23:25 — Port 50052 was already taken on a stock Pixel

**Tags:** android, networking, gotcha

The adb reverse tunnel for the two-node test failed with `cannot bind listener: Address
already in use`. `netstat -ltn` on the Pixel 4 showed listeners on almost every port
**50012–50059**, including 50051 (gRPC's default) and 50052 (llama.cpp's rpc default), plus
dozens more in 38000–48000. All of these sit inside Linux's ephemeral range (32768–60999).
The fixed ports moved below it: status 28051, worker RPC 28052, local RPC 28053. A worker that
can't bind now falls back to Idle instead of advertising itself.

### Blog angle
"Don't pick fixed ports in the ephemeral range, even on a phone."

## 23:30 — Milestone: two-node inference works end to end

**Tags:** milestone, testing

Test rig: one Pixel 4 over USB, plus an x86_64 emulator (`pocketcluster-worker` AVD) running the
same APK as a worker. The emulator is NATed, so the ports go through adb tunnels:
```sh
adb -s emulator-5560 forward tcp:28051 tcp:28051 && adb -s emulator-5560 forward tcp:28052 tcp:28052
adb -s <pixel> reverse tcp:28051 tcp:28051 && adb -s <pixel> reverse tcp:28052 tcp:28052
# then on the Pixel: Cluster → Add by IP → 127.0.0.1:28051
```
Results with Qwen3-0.6B Q8_0, ctx 4096:
| setup | generation | prompt |
|---|---|---|
| Pixel 4 alone | ~21 tok/s | ~73 tok/s |
| Pixel (34%) + emulator (65%) via USB tunnel | ~10 tok/s | ~35 tok/s |

The worker held its share: its free RAM dropped by ~650 MB, 158 MB of tensors were cached, and
its status showed `clients: 1`. Stopping the server killed both processes and released the
worker's RAM. A request from another machine on the LAN worked with the API key; without it the
server returned HTTP 401.

Not yet verified: NSD auto-discovery between two real phones (the emulator can't see the LAN),
Exynos devices, and any model large enough to *need* the split.

### Media & examples
- `assets/2026-12-18-cluster-tab-peer.png`: Cluster tab with the emulator worker found (3.9 GB free).
- `assets/2026-12-18-server-two-node-plan.png`: memory plan split 34% / 65%, serving.
- `assets/2026-12-18-chat-two-node.png`: in-app chat streamed across both nodes, 8.6 tok/s.

### Blog angle
"Testing a phone cluster with one phone and an emulator."
