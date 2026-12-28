# 2026-12-28 — Standalone phone cluster as a CloudCLI/opencode provider

## Errors + fixes
- **Phone visible in sysfs, invisible to adb in the container.** The S22 on a USB 3 port enumerated on
  host bus 4; the container only bind-mounts `/dev/bus/usb/003`. The container's device cgroup already
  allows `c 189:*`, so `docker exec -u root cloudcli mknod /dev/bus/usb/004/002 c 189 385` made it
  appear without restarting the container. Durable fix: bind bus 4 too.
- **`server-start` said "no model … have []"** after `adb push` into `Android/data/…/files/models/`:
  the app scans the folder only at startup. Force-stop + relaunch fixes it.
- **"would hold 3481 MB of 1957 MB"**: usable = availMem × 0.85 − 700 MB (local reserve), then capped
  by the owner's limit (2048 MB on the S22). Qwen3-4B Q4 (2.4 GB of weights) can't fit one phone;
  Qwen3-1.7B Q4 at 8K ctx with q8_0 KV can (12K needed 2232 MB).
- **opencode → "request (19076 tokens) exceeds the available context size (8192 tokens)"**: opencode's
  build agent sends ~19K tokens (system prompt + tool schemas + instruction files + MCP tools) on every
  main request. A phone model can't hold that, and at ~11 tok/s prefill it would take ~30 min anyway.

## Measurements (S22, Exynos 2200, Qwen3-1.7B Q4_K_M, all layers via local rpc-server)
- 22-token prompt: 21.6 tok/s prefill, 6.8 tok/s gen.
- 1553-token prompt: 11.4 tok/s prefill, 4.7 tok/s gen. Phone "warm", charging.
- Suspicion (unverified): all-RPC placement means the CPU backend's repacked Q4 kernels aren't used.

## Decisions
- Provider key `pocketcluster/cluster`, not the model name: llama-server serves one model and ignores
  the request's model id, so the CloudCLI entry survives model swaps.
- USB `adb forward` instead of the phone's Wi-Fi IP: no DHCP drift, works with Wi-Fi off.

## 2026-12-29 — Making the coordinator 2.5× faster

### Measurements (S22, ~585-token prompt, 64 generated, q8_0 KV, 4K ctx, binaries run by hand over adb)
| config | prompt t/s | gen t/s |
|---|---|---|
| app path: local rpc-server, `-ngl 999 --rpc 127.0.0.1:x` | 18–21 | 5.5–6 |
| llama-server on CPU, 4 threads | 35.5 | 11.1 |
| CPU, 4 threads pinned to big cores (taskset f0) | 35.7 | 13.2 |
| CPU, 8 threads | 36.6 | 12.7 |
| CPU, big cores, **Q4_0** instead of Q4_K_M | **48.6** | **15.7** |
| new app build, Q4_0, 16K ctx, through USB forward | 44.5 | 14.2 |

### Decision
- Coordinator's own layers run in llama-server's CPU backend: `-ngl` = remote layers + output, split
  over remotes only. Verified llama.cpp b13468 `load_tensors`: `i_gpu_start = n_layer + 1 - ngl`,
  layer position `(il - i_gpu_start)/act_gpu_layers`. Unit test replays that float math.
- Two-device check: S22 layers 0-25 local + emulator worker 26-27 + output (`-ngl 3 --tensor-split 6`);
  temperature-0 answers identical to the S22 alone.

### Gotchas
- Samsung cpusets: top-app 0-7, foreground 0-6, background/system-background 0-2. The app process sat
  in `/moderate` (0-2) while llama-server was in `/foreground`. The first build pinned llama-server
  to `-C 7` (little cores 0-2) when started from the background — fixed: no pinning then.
- A single sampled answer ("capital of Lithuania? Kėdainiai") looked like a broken split; temperature-0
  comparison against the single-phone run proved it was just the 1.7B model.
