"""Pinned inputs. Only scope() is allowed to construct the Java-side payload."""
import csv
import hashlib
import json
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
INDEXING = HERE.parent / "indexing-evaluation"
CUSTOM = ("core", "stress")
BEIR = ("scifact", "nfcorpus")
QA = ("hotpot", "squad2")
SUITES = CUSTOM + BEIR + QA


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def lines(path):
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            yield json.loads(line)


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            result.update(chunk)
    return result.hexdigest()


def check(condition, message):
    if not condition:
        raise ValueError(message)


def keyed(rows, key="id"):
    result = {}
    for row in rows:
        identifier = row[key]
        check(identifier and identifier not in result, f"Empty or duplicate {key}: {identifier}")
        result[identifier] = row
    return result


def parquet(path):
    try:
        import pyarrow.parquet as pq
    except ImportError:
        raise ValueError("NFCorpus / HotpotQA 需要 pyarrow，见 README.md") from None
    for batch in pq.ParquetFile(path).iter_batches(batch_size=128):
        yield from batch.to_pylist()


def custom(suite):
    path = INDEXING / ("dataset.json" if suite == "core" else "stress-dataset.json")
    data = read(path)
    docs = []
    for item in data["documents"]:
        file = INDEXING / item["path"]
        check(digest(file) == item["sha256"], f"Corpus changed: {file}")
        docs.append(dict(id=item["key"], title="", text=file.read_bytes().decode("utf-8")))
    version = dict(files={path.name: digest(path)}, version=data["version"],
                   documents=len(docs), questions=len(data["cases"]), split="frozen",
                   upstreamCommit=data.get("upstreamCommit"))
    return data["cases"], docs, version


def nfcorpus(folder):
    docs = [dict(id=r["_id"], title=r["title"], text=r["text"])
            for r in parquet(folder / "nfcorpus-corpus.parquet")]
    queries = keyed(parquet(folder / "nfcorpus-queries.parquet"), "_id")
    qrels = defaultdict(dict)
    with (folder / "nfcorpus-test.tsv").open(encoding="utf-8") as stream:
        for row in csv.DictReader(stream, delimiter="\t"):
            qid, doc = row["query-id"], row["corpus-id"]
            check(doc not in qrels[qid], f"Duplicate qrel: {qid}/{doc}")
            qrels[qid][doc] = int(row["score"])
    return [dict(id=q, question=queries[q]["text"], qrels=qrels[q]) for q in sorted(qrels)], docs


def hotpot(folder):
    def order(row):
        return hashlib.sha256(("evidence-rag-hotpotqa-v1/" + row["id"]).encode()).hexdigest()

    import heapq
    rows = heapq.nsmallest(100, parquet(folder / "hotpot-dev-distractor.parquet"), key=order)
    cases, docs = [], {}
    for row in rows:
        context, facts = row["context"], row["supporting_facts"]
        sources, paragraphs = {}, []
        for i, (title, sentences) in enumerate(zip(context["title"], context["sentences"])):
            key = f"D{i}"
            sources[key] = dict(title=title, sentences=sentences)
            text = "\n".join(f"[{key}.{j}] {s.strip()}" for j, s in enumerate(sentences) if s.strip())
            paragraphs.append(dict(id=key, title=title, text=text))
        check(len({p["title"] for p in paragraphs}) == 10, "Expected ten distractor paragraphs")
        docs[row["id"]] = paragraphs
        cases.append(dict(id=row["id"], question=row["question"], split=row["type"],
                          answer=row["answer"], sources=sources,
                          supporting_facts=[list(f) for f in zip(facts["title"], facts["sent_id"])]))
    return cases, docs


def squad(source, ids):
    selected = set(ids)
    cases, docs = {}, {}
    for article in read(source)["data"]:
        for para in article["paragraphs"]:
            for q in para["qas"]:
                uid = q["id"]
                if uid not in selected:
                    continue
                text = para["context"]
                doc = hashlib.sha256(("evidence-rag-squad2-v2/" + text).encode()).hexdigest()[:20]
                answers = sorted({a["text"] for a in q["answers"]})
                check(uid not in cases and bool(answers) != q["is_impossible"], f"Bad SQuAD case: {uid}")
                check(all(text.startswith(a["text"], a["answer_start"]) for a in q["answers"]),
                      f"Bad SQuAD span: {uid}")
                docs[uid] = [dict(id=doc, title=article["title"].replace("_", " "), text=text)]
                cases[uid] = dict(id=uid, question=q["question"], docId=doc,
                                  split="answerable" if answers else "unanswerable",
                                  isImpossible=q["is_impossible"], gold=answers)
    check(len({(c["docId"], c["split"]) for c in cases.values()}) == 100, "Expected 50 pairs")
    return [cases[uid] for uid in ids], docs


def load(suite, root):
    if suite in CUSTOM:
        cases, docs, version = custom(suite)
    else:
        check(root is not None, "Set RAG4PRO_EVAL or pass --public-root /path/to/rag4pro/evaluation")
        version = read(HERE / "public-lock.json")[suite]
        data = root / "data"
        for name, expected in version["files"].items():
            check(digest(data / name) == expected, f"Public input changed: {name}")
        folder = data / "public-2026-11-26"
        if suite == "scifact":
            docs = list(lines(data / "scifact/corpus.jsonl"))
            cases = list(lines(data / "scifact/test.jsonl"))
        elif suite == "nfcorpus":
            cases, docs = nfcorpus(folder)
        elif suite == "hotpot":
            cases, docs = hotpot(folder)
        else:
            cases, docs = squad(data / "squad-v2/dev-v2.0.json", version.pop("ids"))
        for case in cases:
            case.setdefault("split", version["split"])
    check(len(keyed(cases)) == version["questions"], "Case count changed")
    if suite in QA:
        count = len({(p["title"], p["text"]) for group in docs.values() for p in group})
    else:
        catalog = keyed(docs)
        count = len(catalog)
        for case in cases:
            check(case.get("qrels", {}).keys() <= catalog.keys(), f"Unknown qrel for {case['id']}")
    check(count == version["documents"], f"Document count changed: {count}")
    return cases, docs, version


def select(cases, limit=None, ids=None):
    if ids:
        wanted = ids.split(",")
        check(len(set(wanted)) == len(wanted) and set(wanted) <= keyed(cases).keys(), "Duplicate or unknown --ids")
        cases = [c for c in cases if c["id"] in wanted]
    check(limit is None or limit > 0, "--limit must be positive")
    return cases[:limit]


def scopes(cases, docs, mode, top_k, rerank):
    def scope(group, sources):
        return dict(mode=mode, topK=top_k, rerank=rerank, documents=sources,
                    queries=[dict(id=c["id"], question=c["question"]) for c in group])
    if isinstance(docs, list):
        yield scope(cases, docs)
    else:
        for case in cases:
            yield scope([case], docs[case["id"]])
