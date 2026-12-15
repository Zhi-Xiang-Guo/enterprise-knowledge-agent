"""One trace and one score vector per intended query, including missing and degraded responses."""
import sys
from collections import defaultdict

import qa_scores as qa
from suite_data import BEIR, CUSTOM, HERE, INDEXING, check

sys.path[:0] = [str(INDEXING), str(HERE.parent / "retrieval-evaluation")]
import analyze as indexing
import metrics as retrieval

CONTRACT = 1


def ranking(suite, case, docs, k, values, trace, issues):
    result = retrieval.evaluate(docs, case["qrels"], k, linear_gain=suite in BEIR)
    trace["ranking"] = list(dict.fromkeys(docs))[:k]
    trace["unjudged"] = result["unjudged"]
    trace["missingDocs"] = result["missing_relevant"]
    if result["relevant_total"]:
        for metric in ("precision", "recall", "mrr", "ndcg"):
            values[f"{metric}@{k}"] = result[metric]
        if not result["hits"]:
            issues.append("retrieval:no_relevant_doc")


def doc_keys(response, mapping):
    """Use explicit docId, or the same collection+chunk identity seen later in this response."""
    known = {}
    groups = response["subQuestionResults"]
    for group in groups:
        for chunk in group["rankedChunks"]:
            if chunk.get("chunkId") and chunk.get("docId"):
                known[chunk.get("collectionName"), chunk["chunkId"]] = str(chunk["docId"])

    def key(chunk):
        identity = (chunk.get("collectionName"), chunk.get("chunkId"))
        doc = chunk.get("docId") or known.get(identity)
        if doc is None:
            return "unmapped-chunk:" + str(identity)
        return mapping.get(str(doc), "unmapped-doc:" + str(doc)) if mapping else str(doc)
    return key


def stage_trace(suite, case, response, key, verified_empty, k):
    rows, bad = [], []
    for n, group in enumerate(response["subQuestionResults"]):
        if group["status"] != "SUCCESS":
            bad.append(f"subQuestion:{n}:{group['status']}")
        for stage in group.get("stages", []):
            name, status, chunks = stage["stage"], stage["status"], stage["rankedChunks"]
            if verified_empty and name == "channel:KEYWORD" and status == "EMPTY_OR_DEGRADED" and not chunks:
                status = "EMPTY_VERIFIED"
            if name == "post:Rerank" and chunks and not any(c.get("rerankScore") is not None for c in chunks):
                status = "UNSCORED"
            if status not in ("SUCCESS", "EMPTY", "EMPTY_VERIFIED"):
                bad.append(name + ":" + status)
            docs = list(dict.fromkeys(key(c) for c in chunks))
            item = dict(sub=n, stage=name, status=status, docs=docs, chunks=len(chunks),
                        latencyMs=stage.get("latencyMs"))
            if case.get("qrels"):
                relevant = {doc for doc, grade in case["qrels"].items() if grade > 0}
                item["relevant"] = sorted(relevant.intersection(docs))
                item["recallAll"] = len(item["relevant"]) / len(relevant)
                if name != "post:Deduplication":
                    item["recallAtK"] = len(relevant.intersection(docs[:k])) / len(relevant)
            if suite in CUSTOM:
                by_doc = defaultdict(list)
                for chunk in chunks:
                    by_doc[key(chunk)].append(indexing.norm(chunk.get("text")))
                item["quoteHits"] = [i for i, e in enumerate(case["requiredEvidence"])
                                     if any(indexing.norm(e["quote"]) in t for t in by_doc[e["docKey"]])]
            elif suite == "hotpot":
                gold = set(map(tuple, case["supporting_facts"]))
                item["supportHits"] = sorted(gold & qa.facts(case, chunks))
            elif suite == "squad2" and case["gold"]:
                item["spanHit"] = any(qa.contains(c["text"], case["gold"]) for c in chunks)
            rows.append(item)
    return rows, bad


def custom(case, row, mapping, ranks, k, generation, values, trace, issues):
    response = row["response"]
    if not mapping:
        mapping = {e["docKey"]: e["docKey"] for e in case["requiredEvidence"]}
    score = indexing.score(case, row, mapping)
    if len(ranks) > 1 and case["qrels"]:
        # Keep separate rankings. No global MRR or nDCG can be inferred after a split.
        relevant = {d for d, grade in case["qrels"].items() if grade > 0}
        seen = {doc for rank in ranks for doc in rank[:k]}
        values[f"unionRecall@{k}"] = len(seen & relevant) / len(relevant)
        trace["missingDocs"] = sorted(relevant - seen)
        if not seen & relevant:
            issues.append("retrieval:no_relevant_doc")
    elif case["qrels"]:
        values[f"unionRecall@{k}"] = values[f"recall@{k}"]
    trace.update(evidenceItems=score["evidenceItems"], truncatedUnits=score["truncatedUnits"])
    if score["allEvidence"] is not None:
        values.update(allEvidence=int(score["allEvidence"]), evidenceCoverage=score["evidenceCoverage"])
        for i, ok in enumerate(score["evidenceItems"]):
            if ok:
                continue
            # Identify the first observed disappearance after any channel hit, per subquestion.
            stages = trace["stages"]
            transitions = []
            for sub in range(len(ranks)):
                seen = False
                for stage in (s for s in stages if s["sub"] == sub):
                    if i in stage["quoteHits"]:
                        seen = True
                    elif seen and not stage["stage"].startswith("channel:"):
                        transitions.append(stage["stage"])
                        break
            if transitions:
                issues.append(f"quote[{i}]:lost_at:" + ",".join(transitions))
            elif any(i in s["quoteHits"] for s in stages):
                issues.append(f"quote[{i}]:context_miss")
            else:
                issues.append(f"quote[{i}]:no_exact_chunk" if stages else f"quote[{i}]:no_snapshot")
    if generation:
        response = dict(response, answer=generation["answer"])
        score = indexing.score(case, dict(row, response=response), mapping)
    if generation or response.get("answerStatus") in ("SUCCESS", "NO_CONTEXT"):
        proxy = score["answerCheckProxy"]
        refused = generation["refused"] if generation else (
            response["answerStatus"] == "NO_CONTEXT" or score["abstentionProxy"])
        if case["answerable"]:
            values["answeredProxy"] = int(not refused)
            if refused:
                issues.append("answer:false_refusal_proxy")
        else:
            values["correctRefusalProxy"] = int(refused)
            proxy = refused
        if proxy is not None:
            values["answerCheckProxy"] = int(proxy)
            if not proxy:
                issues.append("answer:proxy_miss")


def local_qa(suite, case, response, generation):
    chunks = response["subQuestionResults"][0]["rankedChunks"]
    units = [unit["chunk"] for unit in response["contextUnits"]]
    final = response["finalContext"]
    if suite == "hotpot":
        context = qa.facts(case, units, final)
        row = dict(retrievedTitles=[case["sources"][chunk["docId"]]["title"] for chunk in chunks],
                   retrievedFacts=qa.facts(case, chunks), contextFacts=context)
        if generation:
            row.update(answer=generation["answer"], citedFacts=qa.local_citations(
                case, generation["citations"], context, final))
    else:
        check(all(c["docId"] == case["docId"] for c in chunks + units), "Wrong SQuAD paragraph")
        row = dict(isImpossible=case["isImpossible"],
                   evidenceRetrieved=any(qa.contains(c["text"], case["gold"]) for c in chunks),
                   evidenceContext=qa.contains(final, case["gold"]))
        if generation:
            row.update(output=generation["answer"], refused=generation["refused"])
    return row


def evaluate(meta, case, row, result):
    suite, k = meta["suite"], meta["k"]
    values, trace, issues = result["metrics"], result["trace"], result["issues"]
    if not row:
        result.update(status="MISSING", error="Missing observation")
        return
    if "history" in row:
        history = row["history"]
        trace["attempts"] = 1 + int("firstAttempt" in row)
        trace["latencyMs"] = history.get("latencyMs")
        if history.get("error"):
            result.update(status="ERROR", error=history["error"])
        elif suite in BEIR:
            ranking(suite, case, history["ranking"], k, values, trace, issues)
        elif suite == "hotpot":
            check("answer" in history and "citedFacts" in history, "Missing answer or citations")
            qa.hotpot(case, history, values, trace, issues)
        else:
            check("output" in history, "Missing SQuAD output")
            qa.squad(case, history, values, trace, issues)
        return
    if row.get("error"):
        result.update(status="ERROR", error=row["error"])
        return
    response = row["response"]
    groups = response["subQuestionResults"]
    check(groups and (suite in CUSTOM or len(groups) == 1), "Unexpected subquestion count")
    mapping = meta["config"].get("docIds")
    key = doc_keys(response, mapping)
    stages, errors = stage_trace(suite, case, response, key, row.get("verifiedEmpty"), k)
    ranks = [list(dict.fromkeys(key(c) for c in group["rankedChunks"])) for group in groups]
    trace.update(stages=stages, perSubQuestion=ranks, latencyMs=response.get("latencyMs"),
                 contextChars=len(response.get("finalContext") or ""), answerStatus=response.get("answerStatus"),
                 attempts=len(row.get("attempts") or [1]))
    if errors:
        result.update(status="DEGRADED", error=", ".join(errors))
        return
    generation = row.get("generation")
    if generation:
        trace.update(answerStatus=generation["status"], generationMs=generation.get("latencyMs"))
    if trace["answerStatus"] not in ("SUCCESS", "NO_CONTEXT", "NOT_REQUESTED"):
        result.update(status="ANSWER_ERROR", error=(generation or {}).get("error", "Answer failed"))
        generation = None
    if len(ranks) == 1 and "qrels" in case:
        ranking(suite, case, ranks[0], k, values, trace, issues)
    if suite in BEIR and "retrieval:no_relevant_doc" in issues:
        seen = False
        for stage in stages:
            if stage.get("relevant"):
                seen = True
            elif seen and not stage["stage"].startswith("channel:"):
                issues.append("retrieval:lost_at:" + stage["stage"])
                break
    if suite in CUSTOM:
        check(isinstance(response.get("contextUnits"), list)
              and isinstance(response.get("finalContext"), str), "Missing context snapshots")
        custom(case, row, mapping, ranks, k, generation, values, trace, issues)
    elif suite not in BEIR:
        data = local_qa(suite, case, response, generation)
        (qa.hotpot if suite == "hotpot" else qa.squad)(case, data, values, trace, issues)


def score(meta, case, row):
    result = dict(id=case["id"], question=case["question"], split=case["split"], status="OK",
                  metrics={}, trace={}, issues=[])
    try:
        evaluate(meta, case, row, result)
    except (KeyError, TypeError, ValueError, IndexError, AttributeError) as exc:
        result.update(status="INVALID", error=f"{type(exc).__name__}: {exc}", metrics={})
    return result
