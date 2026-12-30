#!/usr/bin/env python3
"""Speed check: prompt reading and generation tok/s through the cluster's API.

A fixed ~700-token prompt (prompt reading is what agent turns wait on) and 128 new tokens at temp 0,
no prompt cache, run twice; the second (warm) run is the one to compare. Results are appended to
~/.local/share/pocketcluster/eval/speed.jsonl.

  speed.py --label 9b-iq4nl [--url http://127.0.0.1:18080] [--key-file ...]
"""
import argparse, json, os, time, urllib.request

NOTE = (
    "Modern processors are far faster than the main memory they read from, so they rely on a "
    "hierarchy of caches. The smallest and fastest cache sits next to each core, a larger shared "
    "cache follows, and main memory is the slowest level that still holds the whole working set. "
    "When data is not in any cache the core waits for hundreds of cycles. Storage devices such as "
    "flash are slower still: a random read from flash takes tens of microseconds, which is "
    "thousands of times longer than a read from main memory. Programs that stream through large "
    "arrays are therefore limited by memory bandwidth rather than by arithmetic. Language models "
    "are such programs: generating one token reads every active weight once.\n\n"
)
PROMPT = ("The following are notes about memory hierarchies in computers.\n\n" + NOTE * 5 +
          "Question: Why does a language model generate text faster when its weights fit in RAM?\nAnswer:")


def call(url, key):
    body = json.dumps({"prompt": PROMPT, "n_predict": 128, "temperature": 0, "cache_prompt": False,
                       "ignore_eos": True}).encode()
    req = urllib.request.Request(url + "/completion", data=body, headers={"Content-Type": "application/json"})
    if key:
        req.add_header("Authorization", "Bearer " + key)
    t = time.time()
    r = json.load(urllib.request.urlopen(req, timeout=7200))
    tm = r["timings"]
    return {"prompt_n": tm["prompt_n"], "prompt_tps": round(tm["prompt_per_second"], 2),
            "gen_n": tm["predicted_n"], "gen_tps": round(tm["predicted_per_second"], 2), "wall_s": round(time.time() - t, 1)}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default="http://127.0.0.1:18080")
    ap.add_argument("--key-file", default=os.path.expanduser("~/.config/opencode/pocketcluster.key"))
    ap.add_argument("--label", required=True)
    ap.add_argument("--runs", type=int, default=2)
    a = ap.parse_args()
    key = open(a.key_file).read().strip() if a.key_file and os.path.isfile(a.key_file) else ""
    out = os.path.expanduser("~/.local/share/pocketcluster/eval/speed.jsonl")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    for i in range(a.runs):
        row = {"label": a.label, "run": i + 1, **call(a.url.rstrip("/"), key), "at": time.strftime("%Y-%m-%dT%H:%M:%S")}
        print(json.dumps(row), flush=True)
        open(out, "a").write(json.dumps(row) + "\n")


if __name__ == "__main__":
    main()
