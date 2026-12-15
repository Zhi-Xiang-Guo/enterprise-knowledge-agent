"""Answer, support and abstention metrics following the pinned local QA scorers."""
import re
import string
from collections import Counter

from suite_data import check


def normalize(text):
    cleaned = text.lower().translate(str.maketrans("", "", string.punctuation))
    return " ".join(re.sub(r"\b(a|an|the)\b", " ", cleaned).split())


def contains(text, answers):
    haystack = f" {normalize(text)} "
    return any(normalize(a) and f" {normalize(a)} " in haystack for a in answers)


def harmonic(p, r):
    return 2 * p * r / (p + r) if p + r else 0.0


def answer_score(prediction, gold, hot=False):
    pred, ref = normalize(prediction), normalize(gold)
    exact = int(pred == ref)
    special = {"yes", "no", "noanswer"}
    if hot and not exact and (pred in special or ref in special):
        return 0, 0, 0, 0
    if not pred or not ref:
        return exact, 0 if hot else exact, 0, 0
    a, b = pred.split(), ref.split()
    hits = sum((Counter(a) & Counter(b)).values())
    p, r = hits / len(a), hits / len(b)
    return exact, harmonic(p, r), p, r


def best_answer(prediction, gold):
    scores = [answer_score(prediction, answer) for answer in gold or [""]]
    return max(v[0] for v in scores), max(v[1] for v in scores)


def facts(case, chunks, final=None):
    """A whole sentence must occur in the attributed chunk and, for context, the actual prompt body."""
    matched = set()
    rendered = "".join(final.split()) if final is not None else None
    for chunk in chunks:
        doc = case["sources"][chunk["docId"]]
        body = "".join(chunk["text"].split())
        for i, sentence in enumerate(doc["sentences"]):
            needle = "".join(sentence.split())
            if needle and needle in body and (rendered is None or needle in rendered):
                matched.add((doc["title"], i))
    return matched


def local_citations(case, labels, context_facts, final):
    predicted = set()
    for label in labels:
        parts = re.fullmatch(r"(D\d+)\.(\d+)", label)
        if parts and parts[1] in case["sources"]:
            pair = (case["sources"][parts[1]]["title"], int(parts[2]))
            if pair in context_facts and f"[{label}]" in final:
                predicted.add(pair)
                continue
        # Never give credit for a guessed label outside the rendered evidence.
        predicted.add(("INVALID:" + label, -1))
    return predicted


def support_score(predicted, gold):
    hits = len(predicted & gold)
    p = hits / len(predicted) if predicted else 0
    r = hits / len(gold)
    return int(predicted == gold), harmonic(p, r), p, r


def hotpot(case, row, metrics, trace, issues):
    gold = set(map(tuple, case["supporting_facts"]))
    for stage in ("retrieved", "context", "cited"):
        if stage + "Facts" not in row:
            continue
        found = set(map(tuple, row[stage + "Facts"]))
        trace[stage + "Missing"] = sorted(gold - found)
        metrics[stage + "Complete"] = int(gold <= found)
        metrics[stage + "Recall"] = len(found & gold) / len(gold)
    if "retrievedTitles" in row:
        metrics["bothArticles"] = int({t for t, _ in gold} <= set(row["retrievedTitles"]))
    if not metrics["retrievedComplete"]:
        issues.append("retrieval:incomplete_support")
    elif not metrics["contextComplete"]:
        issues.append("context:incomplete_support")
    if "answer" not in row:
        return
    cited = set(map(tuple, row["citedFacts"]))
    trace["citedFacts"] = sorted(cited)
    em, f1, p, r = answer_score(row["answer"], case["answer"], hot=True)
    sp_em, sp_f1, sp_p, sp_r = support_score(cited, gold)
    metrics.update(answerEM=em, answerF1=f1, spEM=sp_em, spF1=sp_f1,
                   jointEM=em * sp_em, jointF1=harmonic(p * sp_p, r * sp_r))
    if "draft" in row:
        metrics["draftEM"], metrics["draftF1"] = answer_score(row["draft"], case["answer"], hot=True)[:2]
    if not sp_em:
        issues.append("citations:mismatch")
    if not em:
        issues.append("answer:em_miss")


def squad(case, row, metrics, trace, issues):
    check(case["isImpossible"] == row["isImpossible"], "Answerability mismatch")
    if not case["isImpossible"]:
        for name in ("evidenceRetrieved", "evidenceContext", "quotedGoldSpan"):
            if name in row:
                metrics[name] = int(row[name])
                if not row[name]:
                    issues.append({"evidenceRetrieved": "retrieval", "evidenceContext": "context",
                                   "quotedGoldSpan": "citations"}[name] + ":span_miss")
    if "output" not in row:
        return
    check(isinstance(row["refused"], bool), "Missing refusal decision")
    answer = row["output"]
    check(row["refused"] == (not answer.strip()), "Inconsistent refusal decision")
    metrics["answerEM"], metrics["answerF1"] = best_answer(answer, case["gold"])
    if "draft" in row:
        metrics["draftEM"], metrics["draftF1"] = best_answer(row["draft"], case["gold"])
    if case["isImpossible"]:
        metrics["correctRefusal"] = int(row["refused"])
        if not row["refused"]:
            issues.append("answer:should_refuse")
    else:
        metrics["answered"] = int(not row["refused"])
        if row["refused"]:
            issues.append("answer:false_refusal")
        elif not metrics["answerEM"]:
            issues.append("answer:em_miss")
