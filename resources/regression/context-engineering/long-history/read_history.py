"""Send the actual Java input projections to the same remote model. No KB, tools, or gold prompts."""
import argparse
import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from summaries import BACKGROUND, HERE, ROOT, SEEDS, digest, manifest, save, send, turns

ARMS = ("full", "tail", "summary", "recent", "focused")
SYSTEM = (
    "你在回答最后一条用户追问。只参考当前会话，不查资料、不调用工具。"
    "按同一事项最后明确表达的值作答，临时举例、助手转述和未确定的讨论不能覆盖确认。"
    "只返回 JSON 对象，不加代码块。value 是原文中的短值字符串，保留大小写、前导零、符号、空格和单位。"
    "如果有用户原话，quote 必须是支持该值的那一整条用户发言，逐字包含原有标点。"
    "最新提问也可以是依据。只在摘要中出现、没有原始发言时仍可答确定的值，但 quote 必须为 null。"
    "不能确定值时返回 {\"value\":\"UNKNOWN\",\"quote\":null}。"
)


def size(text):
    return len(text.encode("utf-16-le")) // 2


def make_request(history, question, projection, arm):
    start = projection.get("endTurn", 36)
    selected = []
    material = []
    if arm == "full":
        start = 0
    elif arm != "tail":
        text = projection["summary"]
        if arm in ("recent", "focused"):
            extra = projection[arm]["extra"]
            selected = [int(n) for n in projection[arm]["selected"]]
            if size(extra) > 1200 or len(selected) > 16 or selected != sorted(set(selected)):
                raise ValueError("Quote budget or order changed")
            for n in selected:
                if not 1 <= n <= start or json.dumps(history[2*n-2]["content"], ensure_ascii=False) not in extra:
                    raise ValueError("Unknown quote")
            text += extra
        material.append({"role": "user", "content": text})
    material.extend(history[2*start:])
    material.append({"role": "user", "content": question})
    visible = selected + list(range(start+1, 42))
    return [{"role": "system", "content": SYSTEM}] + material, visible


def judge(reply, expected, evidence, visible, sources):
    try:
        parsed = json.loads(reply)
        if not isinstance(parsed, dict) or not {"value", "quote"} <= parsed.keys():
            parsed = {}
    except json.JSONDecodeError:
        parsed = {}
    value = parsed.get("value") == expected
    if expected == "UNKNOWN":
        evidence_ok = parsed.get("quote") is None and value
        present = None
    else:
        present = any(n in visible for n in evidence)
        evidence_ok = any(n in visible and parsed.get("quote") == sources[n] for n in evidence)
    return {"value_ok": value, "source_visible": present, "quote_ok": evidence_ok, "joint": value and evidence_ok}


def experiment(seed, projection, data, arm):
    history = list(turns(seed["turns"], data))
    if digest(history) != projection["historyHash"]:
        raise ValueError("Java and HTTP transcripts disagree")
    messages, visible = make_request(history, seed["question"], projection, arm)
    reply = send(messages)
    sources = {n: history[n*2-2]["content"] for n in range(1, 41)}
    sources[41] = seed["question"]
    checks = judge(reply["text"], seed["expected"], seed["evidence"], visible, sources)
    return {"arm": arm, "input_chars": sum(size(m["content"]) for m in messages[1:]),
            "visible": visible, "completion": reply, **checks}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--projections", type=Path, default=HERE / "projections.json")
    parser.add_argument("--arms", nargs="+", choices=ARMS, default=ARMS)
    args = parser.parse_args()
    seeds = json.loads(SEEDS.read_text(encoding="utf-8"))
    data = json.loads(BACKGROUND.read_text(encoding="utf-8"))
    projections = json.loads(args.projections.read_text(encoding="utf-8"))
    if [p["id"] for p in projections] != [s["id"] for s in seeds]:
        raise ValueError("Missing or mismatched input")
    report = manifest(SEEDS, BACKGROUND, args.projections, Path(__file__), HERE / "summaries.py",
                      ROOT / "replay.py", ROOT / "remote_probe.py")
    report["cases"] = []
    arms = args.arms

    def run(pair):
        i, seed = pair
        n = i % len(arms)
        row = {"id": seed["id"], "runs": [experiment(seed, projections[i], data, arm)
                                          for arm in arms[n:] + arms[:n]]}
        print(row["id"], "completed", len(row["runs"]), flush=True)
        return row

    with ThreadPoolExecutor(max_workers=3) as pool:
        for row in pool.map(run, enumerate(seeds)):
            report["cases"].append(row)
            save(args.output, report)
    report["totals"] = {a: {key: sum(bool(r[key]) for c in report["cases"] for r in c["runs"] if r["arm"] == a)
                           for key in ("value_ok", "source_visible", "joint")} for a in arms}
    save(args.output, report)
    print(report["totals"])


if __name__ == "__main__":
    main()
