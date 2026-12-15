"""Read-only adapters for stored observations and the test-scoped Java retriever."""
import gzip
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

from suite_data import BEIR, CUSTOM, HERE, QA, REPO, check, digest, keyed, lines, read, scopes


def history(root, suite, cases, profile, strategy, retry):
    """Join by ID, never line number. Validate the complete historical cohort before slicing."""
    gold = keyed(cases)
    check(suite in BEIR + QA, "history is only for public data")
    check(not retry or (suite == "hotpot" and profile == "gateway"), "--retry requires hotpot --profile gateway")
    check(strategy == "rrf" or suite in BEIR, "Historical QA is RRF only")
    paths = []
    if suite == "scifact":
        check(profile in ("baseline", "test"), "SciFact requires --profile baseline or test")
        check(strategy in ("standard", "rrf"), "SciFact history has standard and rrf")
        if profile == "baseline":
            path = root / "baselines/scifact-2026-11-24.jsonl"
            rows = keyed(lines(path), "queryId")
            for qid, row in rows.items():
                check(row["qrels"] == gold[qid]["qrels"], f"SciFact qrels mismatch: {qid}")
                row["ranking"] = row.pop("rankings")[strategy]
            config = {"request": "unavailable in ranking-only baseline"}
        else:
            path = root / "runs/rag4pro-scifact-v1/test/results.jsonl"
            paths.append(path.with_name("run.json"))
            run = read(paths[0])
            config = dict(request=run["config"]["request"], sourceSha256=run["sourceSha256"],
                          embeddingIdentity=run["health"]["embeddingIdentity"])
            rows = keyed((r for r in lines(path) if r["variant"] == strategy), "queryId")
            for uid, row in rows.items():
                check(row["question"] == gold[uid]["question"], f"SciFact question mismatch: {uid}")
                row.pop("metrics", None)
    else:
        check(profile in ("local", "gateway"), "Expected --profile local or gateway")
        name = "public-2026-11-26" + ("-gateway" if profile == "gateway" else "")
        folder = root / "runs" / name / suite
        path = folder / "results.jsonl"
        paths.append(folder / "run.json")
        run = read(paths[0])
        expected = read(HERE / "public-lock.json")[suite]["files"]
        recorded = run.get("fileSha256", run.get("sourceSha256"))
        if suite == "nfcorpus":
            check(recorded == {Path(f).name: h for f, h in expected.items()}, "NFCorpus run inputs differ")
        else:
            check(recorded in expected.values(), "Historical QA corpus differs")
        config = {k: run[k] for k in ("dataset", "sourceFingerprint", "request", "embeddingIdentity",
                                      "extractiveModel", "extractiveContext", "scorerSha256") if k in run}
        if suite == "nfcorpus":
            check(strategy in run["strategies"], f"No history for {strategy}")
            rows = keyed((r for r in lines(path) if r["strategy"] == strategy), "queryId")
        else:
            hot = suite == "hotpot"
            paths.append(folder / ("all-gold.json" if hot else "gold.json"))
            stored = keyed(read(paths[-1]), "_id" if hot else "id")
            check(stored.keys() == gold.keys(), "Historical sample IDs differ")
            keys = ("question", "answer", "supporting_facts") if hot else ("question", "isImpossible", "gold", "docId")
            for uid, case in gold.items():
                check(all(case[k] == stored[uid][k] for k in keys), f"Historical QA gold mismatch: {uid}")
            rows = keyed(lines(path))
    paths.append(path)
    check(rows.keys() <= gold.keys(), "Unknown historical query IDs")
    observations = {uid: dict(id=uid, history=row) for uid, row in rows.items()}
    if retry:
        paths.append(folder / "retry/results.jsonl")
        attempts = keyed(lines(paths[-1]))
        check(attempts.keys() == {uid for uid, r in rows.items() if r.get("error")},
              "Retry IDs must match first-pass errors")
        for uid, row in attempts.items():
            observations[uid] = dict(id=uid, history=row, firstAttempt=rows[uid])
    config.update(profile=profile, strategy=strategy, retry=retry,
                  files={str(p.relative_to(root)): digest(p) for p in paths})
    return observations, config


def indexing(folder, mode, cases, version):
    """Import the existing indexing-evaluation/runner.py format, including repeat attempts."""
    path = folder / (mode + ".jsonl")
    ingest = folder / (mode + "-ingestion.json")
    mapping = folder / "mapping.json"
    if ingest.exists():
        receipt = read(ingest)
        check(receipt["datasetSha256"] in version["files"].values(), "Ingestion dataset differs")
        documents = receipt["mapping"]["documents"]
        mapping = ingest
    else:
        documents = read(mapping)["documents"]
    ids = {str(d["id"]): key for key, d in documents.items()}
    check(len(ids) == len(documents), "Duplicate internal document IDs")
    check(all(set(c["qrels"]) <= documents.keys() for c in cases), "Missing labeled documents")
    records, known = {}, keyed(cases)
    for row in lines(path):
        uid = row["id"]
        check(uid in known and row["mode"] == mode, f"Unknown ID or mode: {uid}")
        if uid in records:
            row["previous"] = records[uid]
        records[uid] = row
    config = dict(mode=mode, docIds=ids, files={p.name: digest(p) for p in (path, mapping)},
                  spec=receipt["spec"] if ingest.exists() else None,
                  transport=receipt["transport"] if ingest.exists() else "unknown")
    return records, config


WINDOW = "c99344c7d497b5deecfd7c7b8214560e70f1b9a7"
TEST_DIR = Path("rag/src/test/java/com/nageoffer/ai/ragent/rag/eval")


def window_sources(tmp):
    """Compile the other experiment from an immutable Git object, with no branch switch or merge."""
    base = tmp / "window"
    base.mkdir()
    paths = ["pom.xml", "lombok.config", "framework", "infra-ai", "system", "rag",
             "agent/pom.xml", "bootstrap/pom.xml", "mcp-server/pom.xml", "resources/format"]
    archive = subprocess.check_output(["git", "archive", WINDOW, *paths], cwd=REPO)
    subprocess.run(["tar", "-xf", "-", "-C", str(base)], input=archive, check=True)
    # The two snapshots have the same rag/pom.xml before adding test-only Lucene.
    shutil.copyfile(REPO / "rag/pom.xml", base / "rag/pom.xml")
    for name in ("OfflineRetrievalTest.java", "OfflineKeywordIndex.java"):
        shutil.copyfile(REPO / TEST_DIR / name, base / TEST_DIR / name)
    shutil.copyfile(HERE / "sentence-window/OfflineIndexing.java", base / TEST_DIR / "OfflineIndexing.java")
    return base


def local(suite, cases, docs, strategy, top_k, rerank, fetch):
    check(suite in CUSTOM or strategy == "standard", "Public data uses whole documents/paragraphs")
    mode = strategy.upper().replace("-", "_") if suite in CUSTOM else "DOCUMENT"
    config = dict(mode=mode, topK=top_k, recallBudget=20, candidateLimit=20 if rerank else top_k,
                  contextChars=8192, engine="Ragent RetrievalEngine / Lucene 9.12.3 BM25",
                  analyzer="CJKAnalyzer" if suite in CUSTOM else "EnglishAnalyzer",
                  rerank="0.7*BM25/max + 0.3*query term coverage" if rerank else None,
                  queryRewrite=False, vector=False, generator=None, storage="in-memory")
    if mode == "SENTENCE_WINDOW":
        config.update(engineCommit=WINDOW, chunking=dict(windowRadius=2, maxSentenceChars=384))
    elif suite in CUSTOM:
        config["chunking"] = dict(maxChars=512, overlap=64, rows=8, tolerance=3)
        if mode == "PARENT_CHILD":
            config["chunking"].update(parentMax=2048, childMax=384, childOverlap=64)
    with tempfile.TemporaryDirectory(prefix="ragent-eval-") as tmp:
        directory = Path(tmp)
        base = window_sources(directory) if mode == "SENTENCE_WINDOW" else REPO
        sources = [*(base / TEST_DIR).glob("Offline*.java"), base / "rag/pom.xml",
                   base / "rag/src/main/resources/prompt/context-format.st"]
        config["files"] = {str(f.relative_to(base)): digest(f) for f in sorted(sources)}
        with (directory / "scopes.jsonl").open("w", encoding="utf-8") as stream:
            for group in scopes(cases, docs, mode, top_k, rerank):
                stream.write(json.dumps(group, ensure_ascii=False) + "\n")
        config["scopeSha256"] = digest(directory / "scopes.jsonl")
        cmd = ["mvn", "-q", "-pl", "rag", "-am", "-Dspotless.skip=true",
               "-Dsurefire.failIfNoSpecifiedTests=false", "-Dtest=OfflineRetrievalTest",
               f"-Doffline.eval.dir={tmp}", "test"]
        if not fetch:
            cmd.insert(1, "-o")
        config["maven"] = subprocess.check_output(["mvn", "-v"], cwd=REPO, text=True).splitlines()[0]
        java = Path(os.environ["JAVA_HOME"]) / "bin/java" if os.getenv("JAVA_HOME") else "java"
        config["java"] = subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True).splitlines()[0]
        result = subprocess.run(cmd, cwd=base, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        check(result.returncode == 0, f"Maven failed. Check JDK 17+ and dependency cache.\n{result.stdout[-3000:]}")
        if " ERROR " in result.stdout:
            i = result.stdout.index(" ERROR ")
            print(result.stdout[i:i + 1200], file=sys.stderr)
        with gzip.open(directory / "responses.jsonl.gz", "rt", encoding="utf-8") as stream:
            rows = keyed(map(json.loads, stream))
    check(rows.keys() == keyed(cases).keys(), "Incomplete Java output")
    config["scopes"] = len(cases) if suite in QA else 1
    if suite not in QA:
        first = next(iter(rows.values()))
        config.update(searchable=first["searchable"], parents=first["parents"])
    return rows, config
