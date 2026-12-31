#!/usr/bin/env python3
"""Per-device time per generated token, through rpcproxy.py.

Run rpcproxy.py <rpc ports>, start llama-server with --rpc on those ports + 10000 (same split as hostd),
warm it up with one request, then: device_times.py [N]. Busy = from the last host->phone chunk to the
phone's first reply, so it includes one USB round trip. Device names below are this cluster's ports.
"""
import json, os, sys, time, urllib.request

SP = os.environ.get("PC_TRACE_DIR", os.path.dirname(os.path.abspath(__file__)))
FLAG, TRACE = os.path.join(SP, "TRACE_ON"), os.path.join(SP, "trace.jsonl")
NAMES = {29107: "Red Magic 6S Pro", 29103: "Pixel 4", 29105: "Galaxy S22+", 29101: "Galaxy S22"}
N = int(sys.argv[1]) if len(sys.argv) > 1 else 60
key = open(os.path.expanduser("~/.config/opencode/pocketcluster.key")).read().strip()

body = json.dumps({"prompt": "Write a long story about a lighthouse keeper who finds a map.", "n_predict": N + 20,
                   "temperature": 0, "stream": True, "cache_prompt": False}).encode()
req = urllib.request.Request("http://127.0.0.1:18081/completion", body,
                             {"Content-Type": "application/json", "Authorization": "Bearer " + key})
tokens, t_on, t_off = 0, None, None
with urllib.request.urlopen(req, timeout=600) as r:
    for line in r:
        if not line.startswith(b"data: "):
            continue
        tokens += 1
        if tokens == 2 and t_on is None:  # after the first token: prompt reading is over
            open(FLAG, "w").close(); t_on = time.monotonic(); start_tok = tokens
        if t_on and tokens - start_tok == N:
            os.remove(FLAG); t_off = time.monotonic()
            break
for _ in range(20):
    time.sleep(0.5)
    if os.path.exists(TRACE) and os.path.getmtime(TRACE) > time.time() - 30:
        break
time.sleep(1)
ev = [json.loads(l) for l in open(TRACE)]
wall = t_off - t_on
print(f"traced {N} tokens in {wall:.2f} s = {1000 * wall / N:.0f} ms/token, {len(ev)} chunks")

# per port: busy = from the last host->phone chunk of a burst to the phone's first reply
busy = {p: [] for p in NAMES}
pending = {}
for t, port, d, n in ev:
    if d == ">":
        pending[port] = t
    elif port in pending:
        busy[port].append((pending.pop(port), t))
intervals = []
print(f"{'device':18} {'replies/tok':>11} {'busy ms/tok':>11} {'min reply ms':>12} {'median ms':>9} {'max ms':>7}")
for p, iv in busy.items():
    d = sorted(b - a for a, b in iv)
    intervals += iv
    if not d:
        print(f"{NAMES[p]:18} no traffic"); continue
    print(f"{NAMES[p]:18} {len(d) / N:11.1f} {1000 * sum(d) / N:11.1f} {1000 * d[0]:12.2f} {1000 * d[len(d) // 2]:9.2f} {1000 * d[-1]:7.1f}")
# union of busy intervals = time some phone was working (or the wire was carrying its reply)
intervals.sort()
union, cur = 0.0, None
for a, b in intervals:
    if cur and a <= cur[1]:
        cur[1] = max(cur[1], b)
    else:
        if cur: union += cur[1] - cur[0]
        cur = [a, b]
if cur: union += cur[1] - cur[0]
print(f"some phone busy: {1000 * union / N:.0f} ms/token; host + gaps: {1000 * (wall - union) / N:.0f} ms/token")
