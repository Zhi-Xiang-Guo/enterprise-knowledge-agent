"""Write-once run format and paired comparison. A replay never needs a corpus or a network."""
import collections
import datetime
import gzip
import json
import random
import statistics
import subprocess
import sys

import review
import scoring
from suite_data import CUSTOM, HERE, INDEXING, QA, REPO, check, digest, keyed, lines, read

CASES = "cases.jsonl"
RESPONSES = "responses.jsonl.gz"
SCORES = "scores.jsonl"


def dumps(value, **kwargs):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, **kwargs)


def write(path, data):
    path.write_text(dumps(data, indent=2) + "\n", encoding="utf-8")


def jsonl(path, rows):
    with path.open("x", encoding="utf-8") as stream:
        for item in rows:
            stream.write(dumps(item) + "\n")


def mean(values):
    values = list(values)
    return dict(n=len(values), mean=statistics.fmean(values) if values else None)


def fixed_metrics(meta):
    """Applicable metrics for the planned public QA cohort, including total outages."""
    hot = meta["suite"] == "hotpot"
    history = meta["source"] == "rag4pro-history"
    names = (["bothArticles", "retrievedComplete", "retrievedRecall", "contextComplete", "contextRecall"]
             if hot else ["evidenceRetrieved", "quotedGoldSpan" if history else "evidenceContext"])
    if history or meta["config"].get("generator"):
        names += ["answerEM", "answerF1"]
        names += (["spEM", "spF1", "jointEM", "jointF1", "citedComplete", "citedRecall"] if hot
                  else ["correctRefusal", "answered"])
    if history:
        names += ["draftEM", "draftF1"]
    return names


def fixed_eligible(name, row):
    if name == "correctRefusal":
        return row["split"] == "unanswerable"
    if name in ("evidenceRetrieved", "evidenceContext", "quotedGoldSpan", "answered"):
        return row["split"] == "answerable"
    return True


def summarize(meta, rows):
    names = sorted({name for r in rows for name in r["metrics"]})
    metrics = {name: mean(r["metrics"][name] for r in rows if name in r["metrics"]) for name in names}
    fixed = {}
    if meta["suite"] in QA:
        for name in fixed_metrics(meta):
            fixed[name] = mean(r["metrics"].get(name, 0) for r in rows if fixed_eligible(name, r))
    if meta["suite"] in CUSTOM:
        # Only labeled, answerable cases have document/evidence metrics.
        names = [f"unionRecall@{meta['k']}", "allEvidence", "answerCheckProxy"]
        for name in names:
            metrics.setdefault(name, mean([]))
    status = collections.Counter(r["status"] for r in rows)
    stages = collections.defaultdict(list)
    for row in rows:
        for stage in row["trace"].get("stages", []):
            stages[stage["stage"]].append(stage)
    stage_report = {}
    for key, entries in stages.items():
        stage_report[key] = dict(status=collections.Counter(s["status"] for s in entries),
                                 **{k: mean(s[k] for s in entries if k in s and s["status"] in
                                           ("SUCCESS", "EMPTY", "EMPTY_VERIFIED"))
                                    for k in ("recallAll", "recallAtK")})
    return dict(n=len(rows), ok=status["OK"], status=status, metrics=metrics, fixed=fixed,
                withIssues=sum(bool(r["issues"]) for r in rows),
                issues=collections.Counter(issue for r in rows for issue in r["issues"]),
                retried=sum(r["trace"].get("attempts", 0) > 1 for r in rows),
                stages=stage_report)


def format_stat(stat):
    if not stat or not stat["n"]:
        return "—"
    return f"{stat['mean']:.4f} ({stat['n']})"


def report(meta, summary, failures):
    header = [f"# {meta['suite']} · {review.label(meta)}", "",
              f"本轮共 {summary['n']} 题，成功 {summary['ok']} 题，标记质量问题 {summary['withIssues']} 题。",
              f"检索 K 为 {meta['k']}。括号为有效分母，空项表示未采集或不适用。", ""]
    if meta["suite"] in QA:
        header += ["固定样本列对失败项记零。"]
        if meta["suite"] == "squad2":
            header += ["片段指标只看可答题，正确拒答只看不可答题。"]
        header += [""]
    elif meta["suite"] in CUSTOM:
        header += ["精确引文要求来源与最终上下文均命中。answerCheckProxy 只检查要点或拒答。", ""]
    header += ["| 指标 | 有可用观测 | 固定样本 |", "|---|---:|---:|"]
    for key in sorted(summary["metrics"].keys() | summary["fixed"].keys()):
        header.append(f"| {key} | {format_stat(summary['metrics'].get(key))} | {format_stat(summary['fixed'].get(key))} |")
    header += ["", "## 分组", "", "| 分组 | 成功 / 总数 | 主要指标（可用观测） |", "|---|---:|---:|"]
    metric = meta["primaryMetric"]
    for split, group in summary["groups"].items():
        header.append(f"| {split} | {group['ok']}/{group['n']} | {metric} {format_stat(group['metrics'].get(metric))} |")
    if summary["stages"]:
        header += ["", "## 检索阶段", "", "按子问题统计。完整候选与截断后分别计分。", "",
                   "| 阶段 | 状态计数 | 全部候选 Recall | Recall@K |", "|---|---|---:|---:|"]
        for name, stage in summary["stages"].items():
            status = " · ".join(f"{k} {v}" for k, v in stage["status"].items())
            header.append(f"| {name} | {status} | {format_stat(stage['recallAll'])} | {format_stat(stage['recallAtK'])} |")
    header += ["", "## 失败和待复核样本", "", "完整明细见 failures.jsonl。用 show 命令按 ID 查看题目、金标和阶段。", ""]
    for row in failures[:10]:
        why = ", ".join(row["issues"]) or row["status"]
        header.append(f"- \x60{row['id']}\x60 {why}  {row['question']}")
    return "\n".join(header) + "\n"


def code_info():
    files = [*sorted(p for p in HERE.glob("*.py") if not p.name.startswith("test_")), INDEXING / "analyze.py", HERE.parent / "retrieval-evaluation/metrics.py"]
    try:
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO,
                                         text=True, stderr=subprocess.DEVNULL).strip()
    except (OSError, subprocess.CalledProcessError):
        commit = None
    return dict(baseCommit=commit, python=sys.version.split()[0],
                scorerFiles={str(p.relative_to(REPO)): digest(p) for p in sorted(files)})


def metadata(suite, version, source, config, k):
    primary = "allEvidence" if suite in CUSTOM else f"ndcg@{k}"
    if suite in QA:
        if source == "rag4pro-history" or config.get("generator"):
            primary = "answerF1"
        else:
            primary = "contextComplete" if suite == "hotpot" else "evidenceContext"
    return dict(suite=suite, version=version, source=source, config=config, k=k,
                primaryMetric=primary, contract=scoring.CONTRACT,
                gain="2**grade-1" if suite in CUSTOM else "linear" if suite not in QA else None)


def save(out, meta, cases, observations):
    check(cases and len(keyed(cases)) == len(cases), "Empty or duplicate cohort")
    out.mkdir(parents=True, exist_ok=False)
    jsonl(out / CASES, cases)
    results = []
    with gzip.open(out / RESPONSES, "xt", encoding="utf-8", compresslevel=3) as stream:
        for case in cases:
            uid = case["id"]
            row = observations.get(uid)
            if row is not None:
                check(row["id"] == uid, f"Observation ID mismatch: {uid}")
                stream.write(dumps(row) + "\n")
            results.append(scoring.score(meta, case, row))
    failures = [r for r in results if r["status"] != "OK" or r["issues"]]
    summary = summarize(meta, results)
    summary["groups"] = {name: summarize(meta, [r for r in results if r["split"] == name])
                         for name in sorted({r["split"] for r in results})}
    jsonl(out / SCORES, results)
    jsonl(out / "failures.jsonl", failures)
    write(out / "summary.json", summary)
    (out / "report.md").write_text(report(meta, summary, failures), encoding="utf-8")
    write(out / "run.json", dict(meta, createdUtc=datetime.datetime.now(datetime.timezone.utc).isoformat(),
                                 code=code_info(), ids=[c["id"] for c in cases],
                                 sha256={name: digest(out / name) for name in (CASES, RESPONSES, SCORES)}))
    return summary


def load_run(path):
    meta = read(path / "run.json")
    check(meta["contract"] == scoring.CONTRACT, "Incompatible scoring contract")
    for name in (CASES, RESPONSES, SCORES):
        check(digest(path / name) == meta["sha256"][name], f"Run file changed: {name}")
    cases = list(lines(path / CASES))
    scores = keyed(lines(path / SCORES))
    check(meta["ids"] == list(keyed(cases)) == list(scores), "Run cohort differs")
    with gzip.open(path / RESPONSES, "rt", encoding="utf-8") as stream:
        observations = keyed(map(json.loads, stream))
    check(observations.keys() <= scores.keys(), "Unknown observation ID")
    return meta, cases, observations, scores


def paired_delta(deltas, bootstrap):
    result = mean(deltas)
    result.update(wins=sum(v > 0 for v in deltas), losses=sum(v < 0 for v in deltas),
                  ties=sum(v == 0 for v in deltas))
    if bootstrap and len(deltas) >= 2:
        rng = random.Random(42)
        samples = sorted(statistics.fmean(rng.choices(deltas, k=len(deltas))) for _ in range(2000))
        result["bootstrap95"] = [samples[50], samples[1949]]
    return result


def cohort(meta):
    """Use the same pairing contract for CLI comparisons and the interactive report."""
    keys = ("suite", "version", "contract", "gain", "k", "ids")
    return {**{key: meta[key] for key in keys}, "cases": meta["sha256"][CASES]}


def compare(baseline, candidate, out):
    a, cases, responses_a, left = load_run(baseline)
    b, _, responses_b, right = load_run(candidate)
    group = cohort(b)
    for field, value in cohort(a).items():
        check(value == group[field], f"Cannot pair unequal {field}")
    pairs, changes = [], collections.defaultdict(list)
    for uid, old in left.items():
        new = right[uid]
        delta = {}
        if old["status"] == new["status"] == "OK":
            for name in sorted(old["metrics"].keys() & new["metrics"].keys()):
                delta[name] = new["metrics"][name] - old["metrics"][name]
                changes[name].append(delta[name])
        missing_a, missing_b = (set(r["trace"].get("missingDocs", [])) for r in (old, new))
        pairs.append(dict(id=uid, question=old["question"], split=old["split"],
                          baseline=old, candidate=new, delta=delta,
                          lostDocs=sorted(missing_b - missing_a) if delta else None,
                          gainedDocs=sorted(missing_a - missing_b) if delta else None))
    primary = a["primaryMetric"] if a["primaryMetric"] == b["primaryMetric"] else None
    report_data = dict(baseline=a, candidate=b, n=len(pairs), primary=primary,
                       transitions=collections.Counter(p["baseline"]["status"] + " -> " + p["candidate"]["status"]
                                                       for p in pairs),
                       paired={k: paired_delta(v, k == primary) for k, v in changes.items()})
    for name, stat in report_data["paired"].items():
        for side in ("baseline", "candidate"):
            stat[side] = statistics.fmean(p[side]["metrics"][name] for p in pairs if name in p["delta"])
    md = [f"# {a['suite']} · {review.label(a)} → {review.label(b)}", "",
          "逐题相减，正值表示候选更高。每项只配对双方成功且该指标均有定义的题。", "",
          f"状态变化为 {dict(report_data['transitions'])}。两次运行的配置见 comparison.json。", "",
          "| 指标 | 配对数 | 基线 | 候选 | 平均差 | 提升 | 持平 | 下降 |", "|---|---:|---:|---:|---:|---:|---:|---:|"]
    if a["source"] != b["source"]:
        md[2:2] = ["本次跨来源对照。检索实现、输出形式或模型可能同时变化，差值无法归因于单一策略。", ""]
    for name, stat in sorted(report_data["paired"].items()):
        md.append(f"| {name} | {stat['n']} | {stat['baseline']:.4f} | {stat['candidate']:.4f} | {stat['mean']:+.4f} | {stat['wins']} | {stat['ties']} | {stat['losses']} |")
    md += ["", "查看 [逐题对照页](index.html) 或 pairs.jsonl。", "", "## 逐题变化", ""]
    for pair in pairs:
        delta = pair["delta"].get(primary)
        if delta or pair["baseline"]["status"] != pair["candidate"]["status"]:
            change = f"{primary} {delta:+.4f}" if delta else "请求状态变化"
            md.append(f"- \x60{pair['id']}\x60 {change}  {pair['question']}")
    out.mkdir(parents=True, exist_ok=False)
    jsonl(out / "pairs.jsonl", pairs)
    write(out / "comparison.json", report_data)
    (out / "report.md").write_text("\n".join(md) + "\n", encoding="utf-8")
    review.render(out, report_data, pairs, cases, responses_a, responses_b)
    return report_data
