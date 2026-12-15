"""Verified, file-only view for the admin page and the standalone browser report."""
import hashlib
import re
import subprocess

import artifacts_io as runs
import review
from suite_data import REPO, check, digest

FORMAT = "ragent-evaluation/1"


def selection(paths):
    # Deliberately avoid recursive walks into caches, old audits and nested reports.
    seen = set()
    for path in paths:
        folders = [path] if (path / "run.json").is_file() else sorted(p.parent for p in path.glob("*/run.json"))
        check(folders, f"No run.json in {path} or its direct children")
        for folder in folders:
            if folder.resolve() not in seen:
                seen.add(folder.resolve())
                yield folder


def settings(meta):
    # Don't include arbitrary provider config, endpoint identities, prompt templates or error bodies.
    config = meta["config"]
    fields = ("mode", "profile", "strategy", "retry", "rerank", "engine", "storage", "analyzer",
              "recallBudget", "candidateLimit", "contextChars", "vector", "queryRewrite", "searchable",
              "extractiveModel", "parents", "scopes")
    result = {key: config[key] for key in fields if isinstance(config.get(key), (str, int, bool))}
    if "rerank" in config and not config["rerank"]:
        result["rerank"] = False
    generator = config.get("generator") or {}
    if generator:
        result["model"] = generator["model"]
        result["modelDigest"] = generator.get("digest", "")
    return result


def snapshot(case, row, score, compact):
    item = review.arm(score, row, case)
    trace = score["trace"]
    if item["error"]:
        code = re.search(r"\bHTTP [45]\d\d\b", item["error"])
        item["error"] = code[0] if code else score["status"]
    if compact:
        item.pop("context", None)
        item.pop("units", None)
    elif "finalContext" in (row.get("response") or {}):
        item["context"] = row["response"]["finalContext"]
    for key in ("missingDocs", "evidenceItems", "attempts", "answerStatus"):
        if key in trace:
            item[key] = trace[key]
    for stage, raw in zip(item["stages"], trace.get("stages", [])):
        stage["sub"] = raw.get("sub", 0)
        if raw["status"] not in ("SUCCESS", "EMPTY", "EMPTY_VERIFIED"):
            continue
        if "quoteHits" in raw and case.get("requiredEvidence"):
            stage["rate"] = len(raw["quoteHits"]) / len(case["requiredEvidence"])
        elif "supportHits" in raw:
            stage["rate"] = len(raw["supportHits"]) / len(set(map(tuple, case["supporting_facts"])))
        elif "spanHit" in raw:
            stage["rate"] = int(raw["spanHit"])
        elif "recallAll" in raw:
            stage["rate"] = raw["recallAll"]
    return dict(id=case["id"], **{k: v for k, v in item.items() if v is not None})


def question(case):
    gold, quotes = review.reference(case)
    return dict(id=case["id"], question=case["question"], split=case["split"], gold=gold, quotes=quotes)


def collect(paths, compact=False):
    groups = {}
    for folder in selection(paths):
        meta, cases, observations, scores = runs.load_run(folder)
        identity = runs.dumps(runs.cohort(meta), sort_keys=True, separators=(",", ":"))
        key = hashlib.sha256(identity.encode()).hexdigest()
        if key not in groups:
            version = meta["version"]
            groups[key] = dict(suite=meta["suite"], key=key, k=meta["k"], contract=meta["contract"],
                               gain=meta["gain"], split=version.get("split", ""), version=version.get("version"),
                               documents=version.get("documents"), cases=[question(c) for c in cases], runs=[])
        summary = runs.summarize(meta, list(scores.values()))
        group = groups[key]
        rows = [snapshot(c, observations.get(c["id"], {}), scores[c["id"]], compact) for c in cases]
        group["runs"].append(dict(name=folder.name, sha=digest(folder / "run.json"), source=meta["source"],
                                  created=meta["createdUtc"], primary=meta["primaryMetric"], config=settings(meta),
                                  metrics=summary["metrics"], fixed=summary["fixed"], rows=rows))
    return dict(format=FORMAT, groups=list(groups.values()))


def export(paths, out, json_only, compact):
    payload = collect(paths, compact)
    out.mkdir(parents=True, exist_ok=False)
    report = out / "report.json"
    report.write_text(runs.dumps(payload, separators=(",", ":")) + "\n", encoding="utf-8")
    print(report, flush=True)
    if not json_only:
        frontend = REPO / "frontend"
        subprocess.run(["node", "scripts/evaluation.mjs", str(report.resolve())], cwd=frontend, check=True)
        print(out / "index.html")
