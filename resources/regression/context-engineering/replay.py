"""Remote-only reading probe. Requires Python 3.10+ and an existing Codex proxy."""
import argparse
import hashlib
import json
import os
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CHAT = "gpt-6.3-astra"
ARMS = ("summary", "distractors", "recovered")
INSTRUCTION = (
    "只做阅读理解，不用工具。根据对话材料和当前问题，判断用户最后明确表达的要求。"
    "从给出的 A、B 中选一项。信息不足选 C。只输出一个大写字母。"
)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def post(url, body, key=None):
    headers = {"Content-Type": "application/json"}
    if key:
        headers["Authorization"] = "Bearer " + key
    request = urllib.request.Request(url, data=json.dumps(body).encode(), headers=headers)
    with urllib.request.build_opener(NoRedirect).open(request, timeout=120) as response:
        return json.load(response)


def chat(instruction, text):
    base = os.environ["CODEX_PROXY_V1"].rstrip("/")
    reply = post(base + "/chat/completions", {
        "model": CHAT, "reasoning_effort": "low", "stream": False,
        "messages": [{"role": "system", "content": instruction}, {"role": "user", "content": text}],
    }, os.getenv("CODEX_PROXY_KEY"))
    choice = reply["choices"][0]
    if reply["model"] != CHAT or choice["finish_reason"] != "stop":
        raise ValueError("Unexpected proxy model or incomplete answer")
    return choice["message"]["content"].strip(), reply.get("usage", {}).get("prompt_tokens")


def read(job):
    item, arm, reverse = job
    question, expected = item["question"], item["expected"]
    if reverse:
        stem, options = question.rsplit("？A ", 1)
        a, b = options.removesuffix("。").split("，B ")
        question = f"{stem}？A {b}，B {a}。"
        expected = {"A": "B", "B": "A", "C": "C"}[expected]
    answer, tokens = chat(INSTRUCTION, item[arm] + "\n当前问题\n" + question)
    return {"answer": answer, "expected": expected, "ok": answer == expected, "prompt_tokens": tokens}


def manifest(*paths):
    return {"started_utc": datetime.now(timezone.utc).isoformat(), "proxy_model": CHAT, "effort": "low",
            "sha256": {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in paths}}


def save(path, result):
    path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inputs", type=Path, default=ROOT / "inputs.json")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    cases = json.loads(args.inputs.read_text(encoding="utf-8"))
    report = manifest(args.inputs, Path(__file__))
    report["cases"] = []
    jobs = [(item, arm, reverse) for item in cases for arm in ARMS for reverse in (False, True)]
    with ThreadPoolExecutor(max_workers=3) as pool:
        replies = pool.map(read, jobs)
        for item in cases:
            row = {"id": item["id"], "bucket": item["bucket"]}
            for arm in ARMS:
                pair = [next(replies), next(replies)]
                row[arm] = {"pair_ok": all(r["ok"] for r in pair), "responses": pair}
            report["cases"].append(row)
            print(item["id"], *(row[a]["pair_ok"] for a in ARMS), flush=True)
    report["paired_correct"] = {a: sum(row[a]["pair_ok"] for row in report["cases"]) for a in ARMS}
    save(args.output, report)
    print(report["paired_correct"])


if __name__ == "__main__":
    main()
