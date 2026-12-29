# llama.cpp patches

`scripts/build-llama.sh` applies every `*.patch` here, in name order, to a copy of the pinned tag
(`llama.cpp.version`), in `~/.cache/pocketcluster/llama.cpp-<tag>-p<hash>`. A patch that no longer
applies after a tag bump fails the build loudly; port it or delete it.

They only change what `ggml-rpc-server` does inside a phone. The RPC protocol is unchanged, so
host mode's official x64 llama-server still talks to patched workers.

## rpc-repack-threadpool.patch

Ported to b13468 from DistAI (MIT, https://github.com/alex8819/DistAi, `native/patches/`).

- **Repack in the RPC worker.** llama.cpp uses the CPU repack kernels (`CPU_REPACK` extra buffer:
  Q4_0, Q4_K, Q5_K, Q6_K, Q8_0, IQ4_NL… with dotprod/i8mm on ARM) only for weights it loads
  itself. An rpc-server keeps weights in plain CPU buffers, so it ran every matmul on the generic
  kernels. The patch repacks each weight in place the first time it is the `src0` of a matmul and
  points the graph tensor at a `CPU_REPACK` buffer. Weights also read by another op (tied
  embeddings' `GET_ROWS`) are left alone. `GGML_RPC_REPACK=0` disables it.
- **Persistent threadpool** for the worker's CPU backend (no thread create/join per graph).
  `GGML_RPC_POLL` (0–100, default 50), `GGML_RPC_CPUMASK` (hex core mask, strict pinning),
  `GGML_RPC_NO_THREADPOOL` to opt out.
