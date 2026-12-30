#!/usr/bin/env python3
"""Smartness check: a fixed set of graded questions sent through the cluster's own API, thinking ON.

Three suites, picked once (seed 20261230) and vendored in data/ so every run asks the same thing:
  gsm8k      20 grade-school math word problems from tinyGSM8k (tinyBenchmarks' 100 that stand in
             for all 1,319). Graded on the final number.
  mmlu_pro   28 MMLU-Pro questions, 2 per category, 10 options each. Graded on the letter.
  humaneval  10 HumanEval functions. Graded by running the official tests (python3 -I, 20 s, 1 GB).
--quick asks 5 + 14 + 3 (one MMLU-Pro per category) for a settings change.

Battery pause (default on): before each question every phone in the host's plan is read; if one is
at --battery-floor % or below, the run waits until it is back at --battery-resume %.
A phone on a weak USB port (NAS USB 2 = 500 mA) drains ~13 %/h while it computes and charges while
idle. The question already running always finishes.

Every answer is appended to <out>.jsonl as it arrives, so a run can be stopped and resumed (rerun
the same command). Python stdlib only.

  smart.py --url http://127.0.0.1:18080 --key-file ~/.config/opencode/pocketcluster.key --label 9b-iq4nl
  smart.py --summary ~/.local/share/pocketcluster/eval/*.jsonl
"""
import argparse, glob, json, math, os, re, resource, subprocess, sys, tempfile, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.expanduser("~/.local/share/pocketcluster/eval")
LETTERS = "ABCDEFGHIJ"


def load(suite):
    with open(os.path.join(HERE, "data", suite + ".jsonl")) as f:
        return [json.loads(l) for l in f if l.strip()]


def pick(suite, items, quick):
    if not quick:
        return items
    if suite == "mmlu_pro":  # first question of each category
        seen, out = set(), []
        for it in items:
            if it["category"] not in seen:
                seen.add(it["category"]); out.append(it)
        return out
    return items[: {"gsm8k": 5, "humaneval": 3}[suite]]


def prompt(suite, it):
    if suite == "gsm8k":
        return it["question"] + "\n\nSolve this step by step. End your reply with one line: Answer: <number>"
    if suite == "mmlu_pro":
        opts = "\n".join(f"{LETTERS[i]}. {o}" for i, o in enumerate(it["options"]))
        return (f"{it['question']}\n\n{opts}\n\nChoose the correct option. "
                "End your reply with one line: Answer: <letter>")
    return ("Complete this Python function. Reply with the whole function (imports included) in one "
            "```python code block.\n\n```python\n" + it["prompt"] + "```")


def grade(suite, it, text):
    if suite == "gsm8k":
        m = re.findall(r"Answer:\s*\$?\s*(-?[\d,]*\.?\d+)", text) or re.findall(r"-?[\d,]*\.?\d+", text)
        got = m[-1].replace(",", "") if m else ""
        try:
            ok = got != "" and abs(float(got) - float(it["answer"])) < 1e-6
        except ValueError:
            ok = False
        return ok, got
    if suite == "mmlu_pro":
        m = re.findall(r"Answer:\s*\**\(?([A-J])\b", text) or re.findall(r"(?:answer is|option)\s*\**\(?([A-J])\b", text, re.I)
        got = m[-1].upper() if m else ""
        return got == it["answer"], got
    blocks = re.findall(r"```(?:python|py)?\s*\n(.*?)```", text, re.S)
    code = max(blocks, key=len) if blocks else text
    if f"def {it['entry_point']}" not in code:
        code = it["prompt"] + code
    return run_tests(code + "\n\n" + it["test"] + f"\n\ncheck({it['entry_point']})\n"), ""


def run_tests(src):
    def limits():
        resource.setrlimit(resource.RLIMIT_AS, (1 << 30, 1 << 30))
        resource.setrlimit(resource.RLIMIT_CPU, (20, 20))
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, "t.py")
        open(p, "w").write(src)
        try:
            r = subprocess.run([sys.executable, "-I", p], cwd=d, capture_output=True, timeout=30, preexec_fn=limits)
            return r.returncode == 0
        except subprocess.TimeoutExpired:
            return False


def ask(url, key, text, a):
    body = {"messages": [{"role": "user", "content": text}], "max_tokens": a.max_tokens,
            "temperature": a.temp, "top_p": a.top_p, "top_k": a.top_k, "seed": 1, "cache_prompt": False}
    req = urllib.request.Request(url + "/v1/chat/completions", data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    if key:
        req.add_header("Authorization", "Bearer " + key)
    t = time.time()
    r = json.load(urllib.request.urlopen(req, timeout=4 * 3600))
    ch = r["choices"][0]
    tm = r.get("timings", {})
    return {"content": ch["message"].get("content") or "", "finish": ch.get("finish_reason"),
            "thinking_chars": len(ch["message"].get("reasoning_content") or ""),
            "tokens": tm.get("predicted_n") or r.get("usage", {}).get("completion_tokens"),
            "gen_tps": round(tm.get("predicted_per_second", 0), 2), "wall_s": round(time.time() - t, 1)}


STATE = os.path.expanduser("~/.local/state/pocketcluster-host/state.json")


def batteries():
    """(name, pct, charging) for every phone in the host's current plan; [] if the host isn't up."""
    try:
        phones = json.load(open(STATE)).get("phones", [])
    except (OSError, ValueError):
        return []
    out = []
    for p in phones:
        try:
            s = json.load(urllib.request.urlopen(f"http://127.0.0.1:{p['statusPort']}/status", timeout=5))
            out.append((p.get("name", "?"), int(s.get("batteryPct", -1)), bool(s.get("charging"))))
        except Exception:
            pass
    return out


def low(readings, floor):
    # Level only: on a 500 mA port under load the app's "charging" flag flickers (status CHARGING and
    # NOT_CHARGING alternate) while the level keeps falling, so it can't tell draining from charging.
    return [(n, pct) for n, pct, _ in readings if 0 <= pct <= floor]


def wait_for_battery(floor, resume, poll_s=60, read=batteries, sleep=time.sleep):
    """Blocks while a phone is at or below [floor] %, until every such phone is back at [resume] %."""
    flat = low(read(), floor)
    if not flat:
        return 0
    names = {n for n, _ in flat}
    print(f"paused: {', '.join(f'{n} {p}%' for n, p in flat)} — waiting for {resume}%", flush=True)
    waited = 0
    while True:
        sleep(poll_s); waited += poll_s
        now = {n: pct for n, pct, _ in read()}
        if all(now.get(n, -1) >= resume or now.get(n, -1) < 0 for n in names):
            print(f"resumed after {waited // 60} min: " + ", ".join(f"{n} {now.get(n)}%" for n in names), flush=True)
            return waited


def wilson(k, n, z=1.96):
    if n == 0:
        return 0, 0
    p = k / n; d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d; h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return max(0, c - h), min(1, c + h)


def summary(paths):
    print("| run | suite | score | 95% CI | cut off | avg tokens | gen tok/s | hours |")
    print("|---|---|---|---|---|---|---|---|")
    for p in paths:
        rows = [json.loads(l) for l in open(p) if l.strip()]
        label = os.path.basename(p).rsplit(".", 1)[0]
        for suite in ["gsm8k", "mmlu_pro", "humaneval", "all"]:
            rs = [r for r in rows if suite == "all" or r["suite"] == suite]
            if not rs:
                continue
            k = sum(r["correct"] for r in rs); n = len(rs); lo, hi = wilson(k, n)
            cut = sum(r["finish"] == "length" for r in rs)
            toks = sum(r.get("tokens") or 0 for r in rs) / n
            tps = sum(r.get("gen_tps") or 0 for r in rs) / n
            hrs = sum(r.get("wall_s") or 0 for r in rs) / 3600
            print(f"| {label} | {suite} | {k}/{n} = {100*k/n:.0f}% | {100*lo:.0f}–{100*hi:.0f}% | {cut} | {toks:.0f} | {tps:.2f} | {hrs:.1f} |")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default="http://127.0.0.1:18080")
    ap.add_argument("--key-file", default=os.path.expanduser("~/.config/opencode/pocketcluster.key"))
    ap.add_argument("--label", help="run name: results go to %s/<label>.jsonl" % OUT_DIR)
    ap.add_argument("--suites", default="gsm8k,mmlu_pro,humaneval")
    ap.add_argument("--quick", action="store_true")
    # Qwen's recommended thinking-mode sampling; a fixed seed so reruns are comparable.
    ap.add_argument("--temp", type=float, default=0.6)
    ap.add_argument("--top-p", type=float, default=0.95)
    ap.add_argument("--top-k", type=int, default=20)
    # 6144 until v0.17.0: 9B IQ4_NL hit it on 5 of its first 12 questions (every wrong answer was a
    # cut-off, every finished one right), so it measured the budget, not the model.
    ap.add_argument("--max-tokens", type=int, default=16384, help="thinking + answer; cut-off answers count as wrong")
    ap.add_argument("--battery-floor", type=int, default=30, help="pause when a phone is at this %% (0 = off)")
    ap.add_argument("--battery-resume", type=int, default=80, help="continue once it is back at this %%")
    ap.add_argument("--summary", nargs="*", help="print the score table of these result files and exit")
    a = ap.parse_args()
    if a.summary is not None:
        summary(a.summary or sorted(glob.glob(OUT_DIR + "/*.jsonl"))); return
    if not a.label:
        ap.error("--label is required")
    key = open(a.key_file).read().strip() if a.key_file and os.path.isfile(a.key_file) else ""
    os.makedirs(OUT_DIR, exist_ok=True)
    out = os.path.join(OUT_DIR, a.label + ".jsonl")
    done = {json.loads(l)["id"] for l in open(out)} if os.path.isfile(out) else set()
    todo = [(s, it) for s in a.suites.split(",") for it in pick(s, load(s), a.quick) if it["id"] not in done]
    print(f"{a.label}: {len(todo)} question(s) to ask, {len(done)} already answered → {out}", flush=True)
    for i, (suite, it) in enumerate(todo, 1):
        if a.battery_floor > 0:
            wait_for_battery(a.battery_floor, a.battery_resume)
        try:
            r = ask(a.url.rstrip("/"), key, prompt(suite, it), a)
        except Exception as e:  # server restarted, phone lost, guard refused: stop, rerun resumes
            print(f"stopped at {it['id']}: {e}", flush=True); sys.exit(1)
        ok, got = grade(suite, it, r["content"])
        row = {"id": it["id"], "suite": suite, "correct": bool(ok), "got": got,
               "gold": it.get("answer", ""), **{k: v for k, v in r.items() if k != "content"},
               "answer_tail": r["content"][-300:], "at": time.strftime("%Y-%m-%dT%H:%M:%S")}
        open(out, "a").write(json.dumps(row) + "\n")
        print(f"[{i}/{len(todo)}] {it['id']}: {'OK ' if ok else 'BAD'} got={got!r} gold={it.get('answer','')!r} "
              f"{r['tokens']} tok {r['gen_tps']} tok/s {r['wall_s']}s {r['finish']}", flush=True)
    summary([out])


if __name__ == "__main__":
    main()
