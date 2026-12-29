# pocketcluster-host — a computer coordinates, USB phones lend their RAM

`pocketcluster-host` runs llama-server on a Linux x86_64 computer and spreads the model over
every USB-connected phone running PocketCluster. The phones hold the layers (and compute them,
since the weights live there); the computer keeps only the input embedding, tokenizer and API.
Requests go to an OpenAI-compatible endpoint on the computer (`http://127.0.0.1:18080/v1`).

```
opencode / any OpenAI client ──► llama-server on this computer (:18080)
                                   ── adb forward over USB ──► phone 1 … phone N (rpc-server)
```

## Use

```sh
./gradlew :host:installDist                       # or unzip the release's pocketcluster-host zip
pocketcluster-host setup                          # llama.cpp of the same tag as the phones
pocketcluster-host models                         # what's in ~/.cache/pocketcluster/models
pocketcluster-host plan                           # what would go where (switches phones to Worker)
pocketcluster-host up                             # serve and keep serving
pocketcluster-host status                         # from another shell
```

Needs Java 17+, `adb`, phones with USB debugging and the PocketCluster app (same version as the
host: the llama.cpp build, and so the RPC protocol, must match). Settings live in
`~/.config/pocketcluster/host.properties` (see `pocketcluster-host` without arguments), e.g.:

```properties
model=auto          # biggest model in modelsDir that fits the phones plugged in now
ctx=16384
kv=q8_0
split=auto          # = layer over USB (fastest generation); tensor only helps long prompts here
apiKeyFile=~/.config/opencode/pocketcluster.key
hostMb=0            # >0 lets this computer hold layers too (its CPU computes them)
```

## What `up` does

1. Every USB phone with the app is switched to Worker (its own server is stopped).
2. **Cores:** Android leaves a process in the cpuset its app had when the process started. A
   worker started while the app was in the background runs on the little cores only (S22: 0-2,
   over 10 minutes for one 585-token request). `up` checks `/proc/<rpc-server>/status` and, if
   needed, restarts the worker with the app on screen so it is born in `top-app` (0-7). It keeps
   that after Home/screen-off. A phone with a PIN lock must be unlocked for this.
3. Each phone gets fixed forwards (`host-ports.properties`: status 29100+2i, RPC 29101+2i).
4. The app's own `Planner` (compiled into the host unchanged) plans from each phone's `/status`.
5. llama-server starts with `-ngl 999 --fit off --rpc … --tensor-split …` (layer) or
   `-sm tensor …` (tensor); "Failed to connect" in its log is fatal (it would silently load onto
   fewer devices).
   In tensor mode the workers also exchange partial sums directly: rank 0 listens on its RPC
   port + 1000 and the others connect to "127.0.0.1" on that port, which on a phone is itself.
   The host forwards that port to rank 0 and `adb reverse`s it on every other phone; without
   that the load hung forever after the weights (rank 0 waiting in accept()).
6. A worker still busy from an earlier coordinator (rpc-server serves one client at a time) is
   restarted before planning, so a new load can't queue behind it.
7. While serving: a phone that is unplugged or silent for 15 s → stop, re-plan without it,
   reload (the phones' tensor cache makes reloads quick). A newly plugged phone → re-plan once the
   server is idle (`autoGrow`).

## Measured (Galaxy S22 over USB, this computer = TrueNAS container)

| model | split | load | prompt | generation |
|---|---|---|---|---|
| Qwen3.5-9B UD-IQ2_XXS, ctx 16K q8_0 | layer, 1 phone | 78 s | 3.8 tok/s | 2.5 tok/s |
| Qwen3-0.6B Q8_0, 2 RPC workers on one PC | layer | | 59 tok/s | 11.7 tok/s |
| same | tensor | | 104 tok/s | 17.2 tok/s |

| Qwen3.5-9B UD-IQ2_M, ctx 16K q8_0, Pixel 4 + S22 | layer | 99 s | 2.2 tok/s | 1.73 tok/s |
| same | tensor | 73–96 s | 3.8 tok/s | 0.38 tok/s |

Tensor mode loses over adb: it syncs the phones about twice per layer per token, and one adb
round trip costs 7–16 ms (measured connect + tiny HTTP request through `adb forward`). It would
need a lower-latency link (phones talking over Wi-Fi/Ethernet directly, or USB networking).

The phone held 3047 MB for a 2984 MB plan (the qwen35 compute buffer is bigger than
`COMPUTE_MB`); llama-server on the computer used 116 MB.
