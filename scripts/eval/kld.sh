#!/bin/bash
# Quant damage check on this computer: KL divergence + same-top-token vs a reference model.
#
#   kld.sh base <reference.gguf> <name>   save the reference's token probabilities once
#   kld.sh test <model.gguf> <name> [extra llama-perplexity args, e.g. -ctk q8_0 -ctv q8_0]
#
# Runs llama.cpp's own llama-perplexity (the official x64 build host setup installed) on the
# wikitext-2 test text, 20 chunks of 512 tokens. KLD measures how far the quant's next-token
# distribution drifts from the reference: it moves when perplexity barely does, and it is what
# llama.cpp and Unsloth use to compare quants of ONE model. Perplexity is printed too, but only
# compare it between quants of the same model.
#
# A model is only as testable as this computer's RAM allows (it is mmapped; a model bigger than
# free RAM pages from disk and gets slow, but finishes). For models too big for that, use the
# publisher's KLD table (Unsloth's for Qwen4) and smart.py through the cluster.
set -euo pipefail
mode=${1:?base|test}; model=${2:?model.gguf}; name=${3:?name}; shift 3
BIN=${LLAMA_DIR:-$HOME/.local/share/pocketcluster/llama-$(cat "$(dirname "$0")/../../llama.cpp.version" 2>/dev/null || echo b13468)}
TEXT=${KLD_TEXT:-$HOME/.cache/pocketcluster/ppl/wikitext-2-raw/wiki.test.raw}
DIR=$HOME/.local/share/pocketcluster/eval/kld; mkdir -p "$DIR"
[ -f "$TEXT" ] || { echo "no $TEXT (unzip wikitext-2-raw-v1.zip there)"; exit 1; }
common=(-m "$model" -f "$TEXT" -c 512 --chunks "${KLD_CHUNKS:-20}" -t "${KLD_THREADS:-8}")
export LD_LIBRARY_PATH=$BIN
case $mode in
  base) "$BIN/llama-perplexity" "${common[@]}" --kl-divergence-base "$DIR/$name.kld" "$@" 2>&1 | tee "$DIR/$name.base.log" | grep -E "Final estimate|PPL =" ;;
  test)
    base=${KLD_BASE:?set KLD_BASE=<name given to kld.sh base>}
    "$BIN/llama-perplexity" "${common[@]}" --kl-divergence-base "$DIR/$base.kld" --kl-divergence "$@" 2>&1 | tee "$DIR/$name.vs-$base.log" |
      grep -E "^(Mean +PPL|Mean +KLD|Maximum KLD|99.0% +KLD|Same top p|RMS Δp)" ;;
  *) echo "mode must be base or test"; exit 1 ;;
esac
