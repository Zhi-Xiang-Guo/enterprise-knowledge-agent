"""A self-contained comparison view. All corpus text is data, never markup."""
import json
import re

from suite_data import HERE


def label(meta):
    config = meta["config"]
    if meta["source"] == "rag4pro-history":
        retry = " · 含重试" if config.get("retry") else ""
        return f"rag4pro 历史 · {config['profile']} · {config['strategy']}{retry}"
    generator = config.get("generator") or {}
    parts = [meta["source"], config.get("mode"), generator.get("model")]
    if "rerank" in config:
        parts.append("词法重排" if config["rerank"] else "BM25")
    return " · ".join(p for p in parts if p)


def reference(case):
    quotes = [e["quote"] for e in case.get("requiredEvidence", [])]
    if "sources" in case:
        facts = case["supporting_facts"]
        docs = {d["title"]: d["sentences"] for d in case["sources"].values()}
        quotes = [f"{title} [{i}]  {docs[title][i]}" for title, i in facts]
        return case["answer"], quotes
    if "gold" in case:
        return " / ".join(case["gold"]) or "应拒答", quotes
    if "referenceAnswer" in case:
        return case["referenceAnswer"], quotes
    return "　".join(f"{doc} ({grade})" for doc, grade in case["qrels"].items() if grade > 0), quotes


def stage_summary(stage, case):
    hits = stage["status"]
    if hits == "SUCCESS":
        if "quoteHits" in stage:
            hits = ", ".join(str(i + 1) for i in stage["quoteHits"]) or "无"
        elif "supportHits" in stage:
            hits = ", ".join(str(i + 1) for i, f in enumerate(case["supporting_facts"])
                             if f in stage["supportHits"]) or "无"
        elif "spanHit" in stage:
            hits = "是" if stage["spanHit"] else "否"
        elif "relevant" in stage:
            hits = f"{len(stage['relevant'])} 篇"
        else:
            hits = "—"
    return dict(name=stage["stage"], n=stage["chunks"], hits=hits)


def arm(score, row, case):
    response = row.get("response") or {}
    prediction = row.get("generation") or row.get("history") or response
    trace = score["trace"]
    issues = [re.sub(r"quote\[(\d+)\]", lambda m: f"证据 {int(m[1])+1}", issue)
              .replace(":lost_at:", " 在此阶段丢失 · ").replace(":no_exact_chunk", " 未完整出现在单个块中")
              .replace(":context_miss", " 未进入最终上下文") for issue in score["issues"]]
    result = dict(status=score["status"], error=score.get("error"), issues=issues,
                  metrics=score["metrics"], answer=prediction.get("answer", prediction.get("output")),
                  draft=prediction.get("draft"), cited=trace.get("citedFacts"),
                  stages=[stage_summary(s, case) for s in trace.get("stages", [])],
                  ranking=trace.get("ranking"))
    if "requiredEvidence" in case:
        result["context"] = response.get("finalContext")
        result["units"] = [", ".join(u.get("hitChunkIds", [])) + " → " + str(u["chunk"].get("id"))
                           + "  " + str(u.get("status")) for u in response.get("contextUnits") or []]
    return result


def render(out, summary, pairs, cases, a, b):
    items = []
    for pair, case in zip(pairs, cases):
        uid = case["id"]
        gold, quotes = reference(case)
        items.append(dict(id=uid, question=case["question"], split=case["split"], gold=gold, quotes=quotes,
                          delta=pair["delta"], a=arm(pair["baseline"], a.get(uid, {}), case),
                          b=arm(pair["candidate"], b.get(uid, {}), case)))
    dataset = dict(suite=summary["baseline"]["suite"], summary=summary["paired"], primary=summary["primary"],
                   labels=[label(summary[k]) for k in ("baseline", "candidate")], pairs=items,
                   crossSource=summary["baseline"]["source"] != summary["candidate"]["source"])
    data = json.dumps(dataset, ensure_ascii=False, allow_nan=False, separators=(",", ":")).replace("<", "\\u003c")
    template = (HERE / "comparison.html").read_text(encoding="utf-8")
    (out / "index.html").write_text(template.replace("__DATA__", data), encoding="utf-8")
