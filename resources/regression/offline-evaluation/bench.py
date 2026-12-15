#!/usr/bin/env python3
"""Offline RAG benchmark CLI. See README.md for the six task contracts."""
import argparse
import os
from pathlib import Path
import subprocess
import sys

import artifacts_io as runs
import dashboard
import inputs
import local_model
import suite_data as data
from suite_data import BEIR, CUSTOM, QA, SUITES, check


def parser():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="command", required=True)
    local = sub.add_parser("local", help="Run the Java retrieval engine with an isolated Lucene index")
    local.add_argument("--strategy", choices=["standard", "parent-child", "sentence-window"], default="standard")
    local.add_argument("--no-rerank", action="store_true", help="Use truncated BM25 without lexical rescoring")
    local.add_argument("--fetch", action="store_true", help="Allow Maven to fetch missing dependencies")
    history = sub.add_parser("history", help="Rescore rag4pro observations, without running retrieval")
    history.add_argument("--profile", choices=["baseline", "test", "local", "gateway"])
    history.add_argument("--strategy", choices=["standard", "rrf", "dense", "lexical"], default="rrf")
    history.add_argument("--retry", action="store_true", help="Include recorded Hotpot retries")
    indexing = sub.add_parser("indexing", help="Import indexing-evaluation/runner.py captures")
    indexing.add_argument("--folder", required=True, type=Path)
    indexing.add_argument("--mode", required=True, choices=["baseline", "parent-child", "sentence-window"])
    generate = sub.add_parser("generate", help="Answer from a completed local run via loopback Ollama")
    generate.add_argument("--model", default="qwen3:4b")
    generate.add_argument("--port", type=int, default=11434)
    replay = sub.add_parser("replay", help="Rescore a saved run without Java, model or corpus")
    compare = sub.add_parser("compare", help="Pair identical cohorts and compare successful observations")
    compare.add_argument("baseline", type=Path)
    compare.add_argument("candidate", type=Path)
    page = sub.add_parser("dashboard", help="Bundle verified runs into a portable offline evaluation page")
    page.add_argument("paths", nargs="+", type=Path, help="Run directories or directories containing runs")
    page.add_argument("--out", type=Path, required=True)
    page.add_argument("--json-only", action="store_true", help="Export only the JSON for admin import")
    page.add_argument("--compact", action="store_true", help="Omit prompt contexts and chunk mappings")
    show = sub.add_parser("show", help="Inspect the evidence and scores of a single query")
    show.add_argument("--raw", action="store_true", help="Include full response, prompt context and scores")
    for cmd in (local, history, indexing, generate, replay, compare):
        cmd.add_argument("--out", required=True, type=Path)
        if cmd != compare:
            cmd.add_argument("--strict", action="store_true", help="Return 2 on operational failures")
    for cmd in (generate, replay, show):
        cmd.add_argument("run", type=Path)
    show.add_argument("id")
    for cmd in (local, history, indexing, generate):
        selection = cmd.add_mutually_exclusive_group()
        selection.add_argument("--limit", type=int)
        selection.add_argument("--ids", help="Comma-separated IDs in frozen dataset order")
    for cmd in (local, history, indexing):
        cmd.add_argument("suite", choices=SUITES if cmd == local else CUSTOM if cmd == indexing else BEIR + QA)
    for cmd in (history, local):
        cmd.add_argument("--public-root", type=Path, default=os.getenv("RAG4PRO_EVAL"))
        cmd.add_argument("--k", type=int)
    return p


def inspect(args):
    meta, cases, observations, scores = runs.load_run(args.run)
    check(args.id in scores, "Unknown ID")
    case = data.keyed(cases)[args.id]
    row = observations.get(args.id, {})
    score = scores[args.id]
    info = dict(source=meta["source"], suite=meta["suite"], k=meta["k"], case=case, score=score)
    if args.raw:
        info.update(observation=row, config=meta["config"])
    else:
        info["case"] = {k: v for k, v in case.items() if k != "sources"}
        if "sources" in case:
            docs = {d["title"]: d["sentences"] for d in case["sources"].values()}
            info["goldSentences"] = [docs[t][i] for t, i in case["supporting_facts"]]
        prediction = row.get("generation") or row.get("history") or row.get("response", {})
        info["prediction"] = {k: prediction[k] for k in ("answer", "output", "draft", "refused",
                              "citations", "supportQuotes", "quotedGoldSpan") if k in prediction}
        for stage in score["trace"].get("stages", []):
            stage.pop("docs", None)
        units = row.get("response", {}).get("contextUnits") or []
        info["units"] = [dict(id=u["chunk"].get("id"), doc=u["chunk"].get("docId"),
                              fromHits=u.get("hitChunkIds"), status=u.get("status")) for u in units]
    print(runs.dumps(info, indent=2))


def from_run(args):
    previous, cases, observations, scores = runs.load_run(args.run)
    config = dict(previous["config"])
    suite, source = previous["suite"], previous["source"]
    if args.command == "generate":
        check(source == "ragent-java" and not config.get("generator"), "Expected a local retrieval run")
        cases = data.select(cases, args.limit, args.ids)
        settings = local_model.profile(suite, args.model, args.port)
        config["generator"] = settings
        source = "ragent-java+ollama"
        for i, case in enumerate(cases, 1):
            uid = case["id"]
            if scores[uid]["status"] == "OK":
                row = observations[uid]
                row["generation"] = local_model.generate(args.port, settings, case["question"],
                                                         row["response"]["finalContext"])
                print(f"{i}/{len(cases)}  {uid}  {row['generation']['status']}", flush=True)
    meta = runs.metadata(suite, previous["version"], source, config, previous["k"])
    meta["parent"] = dict(operation=args.command, sha256=data.digest(args.run / "run.json"))
    return meta, cases, observations


def collect(args):
    suite = args.suite
    cases, docs, version = data.load(suite, getattr(args, "public_root", None))
    selected = data.select(cases, args.limit, args.ids)
    k = getattr(args, "k", None)
    k = (8 if suite in QA else 10) if k is None else k
    check(1 <= k <= 20, "Expected K in [1,20]")
    if args.command == "history":
        source = "rag4pro-history"
        check(suite not in QA or k == 8, "Historical QA uses topK=8")
        profile = args.profile or ("baseline" if suite == "scifact" else "local")
        observations, config = inputs.history(args.public_root, suite, cases, profile, args.strategy, args.retry)
    elif args.command == "indexing":
        source = "ragent-snapshot"
        observations, config = inputs.indexing(args.folder, args.mode, cases, version)
    else:
        source = "ragent-java"
        observations, config = inputs.local(suite, selected, docs, args.strategy, k, not args.no_rerank, args.fetch)
    return runs.metadata(suite, version, source, config, k), selected, observations


def main(argv=None):
    args = parser().parse_args(argv)
    if args.command == "show":
        inspect(args)
        return 0
    check(not args.out.exists(), f"Output already exists: {args.out}")
    if args.command == "dashboard":
        dashboard.export(args.paths, args.out, args.json_only, args.compact)
        return 0
    if args.command == "compare":
        comparison = runs.compare(args.baseline, args.candidate, args.out)
        print(runs.dumps(comparison["paired"], indent=2))
        print(args.out / "report.md")
        return 0
    meta, cases, observations = from_run(args) if args.command in ("generate", "replay") else collect(args)
    summary = runs.save(args.out, meta, cases, observations)
    print(meta["suite"], meta["source"], dict(summary["status"]))
    print(runs.dumps(summary["fixed"] or summary["metrics"]))
    print(args.out / "report.md")
    return 2 if args.strict and summary["ok"] != summary["n"] else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (KeyError, ValueError, OSError, subprocess.CalledProcessError) as exc:
        sys.exit(str(exc))
