#!/usr/bin/env python3
"""Smartness check: a fixed set of graded questions sent through the cluster's own API, thinking ON.

Three suites, picked once (seed 20261230) and vendored in data/ so every run asks the same thing:
  gsm8k      20 grade-school math word problems from tinyGSM8k (tinyBenchmarks' 100 that stand in
             for all 1,319). Graded on the final number.
  mmlu_pro   28 MMLU-Pro questions, 2 per category, 10 options each. Graded on the letter.
  humaneval  10 HumanEval functions. Graded by running the official tests (python3 -I, 20 s, 1 GB).
--quick asks 5 + 14 + 3 (one MMLU-Pro per category) for a settings change.

--fast fits in --budget-min (30) minutes. At ~2.3 tok/s thinking answers cost 4-45 min each, so
everything but one question is asked with thinking OFF and answered in a few tokens; the cost is
then mostly reading the prompts (~14 tok/s):
  mmlu_pro   all 28, letter only. Also records P(right letter) from the logprobs where the reply
             first writes a letter (after any markdown such as `**`): a
             continuous score that moves before accuracy does (a damaged quant or a broken split
             shows as lower confidence even when the argmax letter is still right).
  gsm8k      all 20, final number only (mental arithmetic: low score, but stable between runs).
  humaneval  the first 3, code without thinking.
  gsm8k-21   ONE thinking-on question, budget = what is left of the 30 min (≤ 3000 tokens), so a
             broken thinking template or reasoning parser still shows. Skipped if < 700 tokens fit.
It catches a broken model, quant or split; thinking quality itself needs --quick / the full set.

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
FAST_THINK_ID = "gsm8k-21"  # shortest thinking answer in the baselines (939-1170 tokens)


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


def prompt(suite, it, think=True):
    if not think and suite == "gsm8k":
        return it["question"] + "\n\nReply with only the final number, nothing else."
    if not think and suite == "mmlu_pro":
        opts = "\n".join(f"{LETTERS[i]}. {o}" for i, o in enumerate(it["options"]))
        return f"{it['question']}\n\n{opts}\n\nReply with only the letter of the correct option."
    if not think and suite == "humaneval":  # echoing the docstring cost 40-70 % of the tokens
        return ("Complete this Python function. Reply with the whole function (imports included) in one "
                "```python code block, without its docstring and without any explanation.\n\n```python\n"
                + it["prompt"] + "```")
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
        first = re.match(r"\W*([A-J])\b", text)  # a no-think reply is just the letter
        if first:
            return first.group(1) == it["answer"], first.group(1)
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


def ask(url, key, text, a, think=True, max_tokens=None, logprobs=False):
    """Streams the reply. Streaming matters: if this script is killed mid-answer, the host proxy only
    notices (and frees the phones) when it fails to forward a chunk; a non-streaming request kept
    generating on the cluster for up to max_tokens after its client was gone."""
    body = {"messages": [{"role": "user", "content": text}], "max_tokens": max_tokens or a.max_tokens,
            "temperature": a.temp, "top_p": a.top_p, "top_k": a.top_k, "seed": 1, "cache_prompt": False,
            "stream": True}
    if not think:  # greedy, no reasoning block: the reply is the answer itself
        body.update(temperature=0, chat_template_kwargs={"enable_thinking": False})
    if logprobs:
        body.update(logprobs=True, top_logprobs=10)
    req = urllib.request.Request(url + "/v1/chat/completions", data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    if key:
        req.add_header("Authorization", "Bearer " + key)
    t = time.time()
    content, thinking, tops, finish, tm = [], 0, [], None, {}
    with urllib.request.urlopen(req, timeout=4 * 3600) as r:
        for raw in r:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data:") or line.endswith("[DONE]"):
                continue
            d = json.loads(line[5:])
            tm = d.get("timings") or tm
            for ch in d.get("choices") or []:
                delta = ch.get("delta") or {}
                content.append(delta.get("content") or "")
                thinking += len(delta.get("reasoning_content") or "")
                finish = ch.get("finish_reason") or finish
                for lp in (ch.get("logprobs") or {}).get("content") or []:
                    tops.append((lp.get("token", ""), lp.get("top_logprobs") or []))
    return {"content": "".join(content), "finish": finish, "thinking_chars": thinking,
            "tokens": tm.get("predicted_n"), "gen_tps": round(tm.get("predicted_per_second", 0), 2),
            "tops": tops if logprobs else None, "wall_s": round(time.time() - t, 1)}


def _letter(tok):
    t = re.sub(r"[^A-Za-z]", "", tok)
    return t.upper() if len(t) == 1 and t.upper() in LETTERS else None


def p_right(tops, gold):
    """Probability the model put on the right letter where it first wrote a letter (0 if not in the top 10).

    Not simply the first token: Qwen4 answers `**J**` with thinking off, whose first token is `**`.
    The answer position is the first generated token that is one option letter once markdown and
    punctuation are stripped; top-10 alternatives there are normalised the same way. For a model that
    replies with the bare letter (Qwen3.5-9B) this is the first token, as before."""
    for tok, top in tops or []:
        if _letter(tok):
            return round(sum(math.exp(x["logprob"]) for x in top if _letter(x.get("token", "")) == gold), 4)
    return 0.0


def fast_plan():
    """(suite, item, think, max_tokens) in the order --fast asks them; the thinking one goes last."""
    plan = [("mmlu_pro", it, False, 8) for it in load("mmlu_pro")]
    plan += [("gsm8k", it, False, 16) for it in load("gsm8k")]
    plan += [("humaneval", it, False, 512) for it in load("humaneval")[:3]]
    plan += [("gsm8k", it, True, None) for it in load("gsm8k") if it["id"] == FAST_THINK_ID]
    return plan


def think_budget(left_s, tps, cap=3000, floor=700):
    """Tokens the closing thinking question may use in [left_s] seconds; None = not enough time."""
    n = min(cap, int(max(0, left_s - 20) * tps))
    return n if n >= floor else None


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
        groups = [(s, t) for s in ["gsm8k", "mmlu_pro", "humaneval"] for t in (True, False)] + [("all", None)]
        for suite, think in groups:
            rs = [r for r in rows if suite == "all" or (r["suite"] == suite and r.get("think", True) == think)]
            if not rs:
                continue
            name = suite if think in (True, None) else suite + " (no think)"
            k = sum(r["correct"] for r in rs); n = len(rs); lo, hi = wilson(k, n)
            ps = [r["p_right"] for r in rs if "p_right" in r]
            if ps:
                name += f", P(right) {sum(ps) / len(ps):.2f}"
            cut = sum(r["finish"] == "length" and r.get("think", True) for r in rs)
            toks = sum(r.get("tokens") or 0 for r in rs) / n
            tps = sum(r.get("gen_tps") or 0 for r in rs) / n
            hrs = sum(r.get("wall_s") or 0 for r in rs) / 3600
            print(f"| {label} | {name} | {k}/{n} = {100*k/n:.0f}% | {100*lo:.0f}–{100*hi:.0f}% | {cut} | {toks:.0f} | {tps:.2f} | {hrs:.1f} |")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default="http://127.0.0.1:18080")
    ap.add_argument("--key-file", default=os.path.expanduser("~/.config/opencode/pocketcluster.key"))
    ap.add_argument("--label", help="run name: results go to %s/<label>.jsonl" % OUT_DIR)
    ap.add_argument("--suites", default="gsm8k,mmlu_pro,humaneval")
    ap.add_argument("--quick", action="store_true")
    ap.add_argument("--fast", action="store_true", help="thinking-off check that fits in --budget-min")
    ap.add_argument("--budget-min", type=float, default=30)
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
    qid = lambda it, think: it["id"] + ("" if think else "/nothink")
    if a.fast:
        plan = fast_plan()
    else:
        plan = [(s, it, True, None) for s in a.suites.split(",") for it in pick(s, load(s), a.quick)]
    todo = [p for p in plan if qid(p[1], p[2]) not in done]
    print(f"{a.label}: {len(todo)} question(s) to ask, {len(done)} already answered → {out}", flush=True)
    start, paused = time.time(), 0
    for i, (suite, it, think, max_tokens) in enumerate(todo, 1):
        if a.battery_floor > 0:
            paused += wait_for_battery(a.battery_floor, a.battery_resume)
        if a.fast:
            left = a.budget_min * 60 - (time.time() - start - paused)
            if think:
                tps = [x["gen_tps"] for x in map(json.loads, open(out)) if x.get("suite") == "humaneval" and x["gen_tps"]] if os.path.isfile(out) else []
                max_tokens = think_budget(left, sum(tps) / len(tps) if tps else 2.0)
                if max_tokens is None:
                    print(f"skipped the thinking question: {left / 60:.1f} min left", flush=True); break
            elif left <= 0:
                print(f"budget of {a.budget_min:g} min used up, {len(todo) - i + 1} question(s) not asked", flush=True); break
        try:
            r = ask(a.url.rstrip("/"), key, prompt(suite, it, think), a, think=think, max_tokens=max_tokens,
                    logprobs=suite == "mmlu_pro" and not think)
        except Exception as e:  # server restarted, phone lost, guard refused: stop, rerun resumes
            print(f"stopped at {it['id']}: {e}", flush=True); sys.exit(1)
        ok, got = grade(suite, it, r["content"])
        row = {"id": qid(it, think), "suite": suite, "think": think, "correct": bool(ok), "got": got,
               "gold": it.get("answer", ""), **{k: v for k, v in r.items() if k not in ("content", "tops")},
               "answer_tail": r["content"][-300:], "at": time.strftime("%Y-%m-%dT%H:%M:%S")}
        if r["tops"] is not None and suite == "mmlu_pro":
            row["p_right"] = p_right(r["tops"], it["answer"])
        open(out, "a").write(json.dumps(row) + "\n")
        print(f"[{i}/{len(todo)}] {row['id']}: {'OK ' if ok else 'BAD'} got={got!r} gold={it.get('answer','')!r} "
              f"{r['tokens']} tok {r['gen_tps']} tok/s {r['wall_s']}s {r['finish']}"
              + (f" P(right)={row['p_right']}" if "p_right" in row else ""), flush=True)
    if a.fast:
        print(f"fast check took {(time.time() - start - paused) / 60:.1f} min (+{paused // 60} min battery pause)", flush=True)
    summary([out])


if __name__ == "__main__":
    main()
