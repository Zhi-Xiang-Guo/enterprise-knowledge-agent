"""Synthetic manuals only. Remote query resolution + embeddings + rerank + cited answer."""
import argparse
import json
import math
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from replay import ROOT, chat, manifest, post, save

EMBED = "Qwen/Qwen3-Embedding-8B"
RERANK = "Qwen/Qwen3-Reranker-8B"
DIM = 1536
ARMS = ("summary", "recovered")
RESOLVE = (
    "仅做指代消解。根据历史和本轮提问确定正在查的队列及手册版本，本轮改口优先。"
    "缺失或不明确的字段写 UNKNOWN，禁止猜测。不要使用工具。只输出 JSON 对象，"
    '键为 queue（A、B 或 UNKNOWN）、version（V2、V3 或 UNKNOWN）。'
)
ANSWER = (
    "仅依据给出的手册判断是否满足恢复条件，不操作，不使用工具。只输出 JSON 对象。"
    "answer 取 YES、NO 或 UNKNOWN，source 为依据的片段 id，quote 逐字复制该片段的完整 text，"
    "不拼接，不改标点。证据不足时后两项为 null。"
)


def silicon(route, body):
    key = Path(os.environ["SILICONFLOW_API_KEY_FILE"]).read_text(encoding="utf-8").strip()
    if not key or route not in ("embeddings", "rerank"):
        raise ValueError("Missing key or unsupported route")
    return post("https://api.siliconflow.cn/v1/" + route, body, key)


def retrieve(query, allowed):
    # Send only scoped candidates. Never use expected values in the retrieval path.
    texts = [d["text"] for d in allowed]
    batch = silicon("embeddings", {"model": EMBED, "input": [query] + texts, "dimensions": DIM})
    rows = sorted(batch["data"], key=lambda r: r["index"])
    if [r["index"] for r in rows] != list(range(len(texts) + 1)):
        raise ValueError("Incomplete vector response")
    vectors = [r["embedding"] for r in rows]
    if any(len(v) != DIM for v in vectors):
        raise ValueError("Unexpected dimension")
    q = vectors[0]

    def cosine(i):
        v = vectors[i + 1]
        return sum(x * y for x, y in zip(q, v)) / (math.hypot(*q) * math.hypot(*v))

    top = sorted(range(len(allowed)), key=cosine, reverse=True)[:3]
    reranked = silicon("rerank", {"model": RERANK, "query": query,
                                    "documents": [texts[i] for i in top], "top_n": 2})
    indices = [row["index"] for row in reranked["results"][:2]]
    if len(set(indices)) != 2 or not all(0 <= i < len(top) for i in indices):
        raise ValueError("Invalid rerank response")
    return [allowed[i]["id"] for i in top], [allowed[top[i]] for i in indices]


def parse(text):
    try:
        result = json.loads(text)
        return result if isinstance(result, dict) else {}
    except json.JSONDecodeError:
        return {}


def ask(item, history, documents):
    raw, _ = chat(RESOLVE, history + "\n当前问题\n" + item["question"])
    scope = parse(raw)
    queue, version = scope.get("queue"), scope.get("version")
    row = {"scope": scope, "top3": [], "top2": [], "answer": "UNKNOWN", "source": None, "quote": None}
    if queue not in ("A", "B", "UNKNOWN") or version not in ("V2", "V3", "UNKNOWN"):
        return dict(row, status="invalid_scope", response=raw)
    if "UNKNOWN" in (queue, version):
        return dict(row, status="clarify")
    allowed = [d for d in documents if (d["queue"], d["version"]) == (queue, version)
               and f"{queue}/{version}" in item["access"]]
    if not allowed:
        return dict(row, status="no_accessible_evidence")
    query = f"{queue} 队列 {version} 手册。{item['question']}"
    row["top3"], evidence = retrieve(query, allowed)
    row["top2"] = [d["id"] for d in evidence]
    raw, _ = chat(ANSWER, json.dumps({"question": query, "snippets": evidence}, ensure_ascii=False))
    result = parse(raw)
    if not {"answer", "source", "quote"} <= result.keys():
        return dict(row, status="invalid_answer", response=raw)
    row.update({k: result[k] for k in ("answer", "source", "quote")})
    return dict(row, status="answered")


def score(row, expected, docs):
    scope_ok = all(row["scope"].get(k) == expected[k] for k in ("queue", "version"))
    answer_ok = row["answer"] == expected["answer"]
    gold = expected["source"]
    if gold is None:
        status = "clarify" if "UNKNOWN" in (expected["queue"], expected["version"]) else "no_accessible_evidence"
        proof = row["status"] == status and not row["top2"] and row["source"] is None and row["quote"] is None
    else:
        proof = (row["status"] == "answered" and gold in row["top2"] and row["source"] == gold
                 and row["quote"] == next(d["text"] for d in docs if d["id"] == gold))
    row.update(scope_ok=scope_ok, answer_ok=answer_ok, proof_ok=proof, passed=scope_ok and answer_ok and proof)
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    inputs, manuals = ROOT / "inputs.json", ROOT / "manuals.json"
    probes = {p["id"]: p for p in json.loads(inputs.read_text(encoding="utf-8"))}
    data = json.loads(manuals.read_text(encoding="utf-8"))
    docs = data["documents"]
    report = manifest(inputs, manuals, Path(__file__), ROOT / "replay.py")
    report.update(embedding=EMBED, rerank=RERANK, dimension=DIM, checks=[])

    def run(item):
        row = {"id": item["id"]}
        for arm in ARMS:
            result = ask(item, probes[item["probe"]][arm], docs)
            row[arm] = score(result, item["expected"], docs)
        print(row["id"], *(row[a]["passed"] for a in ARMS), flush=True)
        return row

    with ThreadPoolExecutor(max_workers=2) as pool:
        report["checks"] = list(pool.map(run, data["checks"]))
    report["totals"] = {a: {k: sum(r[a][k] for r in report["checks"])
                            for k in ("scope_ok", "answer_ok", "proof_ok", "passed")} for a in ARMS}
    save(args.output, report)
    print(report["totals"])


if __name__ == "__main__":
    main()
