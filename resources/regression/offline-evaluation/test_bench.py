import contextlib
import io
import json
import math
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import artifacts_io as runs
import bench
import dashboard
import inputs
import local_model
import qa_scores as qa
import scoring
import suite_data as data


def custom_case():
    return dict(id="one", question="How long?", qrels={"A": 3}, answerable=True, split="dev",
                requiredEvidence=[dict(docKey="A", quote="wait 10")], sourceKind="synthetic", answerChecks=["10"])


def capture():
    chunk = dict(docId="7", chunkId="c", collectionName="kb", text="wait 10", rerankScore=0.9)
    group = dict(status="SUCCESS", rankedChunks=[chunk], stages=[
        dict(stage="channel:KEYWORD", status="SUCCESS", rankedChunks=[chunk]),
        dict(stage="post:Rerank", status="SUCCESS", rankedChunks=[chunk])])
    return dict(id="one", mode="parent-child", response=dict(
        answerStatus="SUCCESS", answer="10", finalContext="wait 10",
        subQuestionResults=[group], contextUnits=[dict(chunk=chunk)]))


def custom_score(case, row):
    return scoring.score(dict(suite="core", k=10, config={"docIds": {"7": "A"}}), case, row)


class ScoringTests(unittest.TestCase):
    def test_graded_trec_gain_and_dedup(self):
        docs = ["b", "b", "a"]
        grades = {"a": 2, "b": 1}
        result = scoring.retrieval.evaluate(docs, grades, 2, linear_gain=True)
        self.assertAlmostEqual(result["ndcg"], (1 + 2/math.log2(3))/(2 + 1/math.log2(3)))
        self.assertEqual(result["recall"], 1)
        self.assertNotEqual(result["ndcg"], scoring.retrieval.evaluate(docs, grades, 2)["ndcg"])

    def test_quote_needs_both_source_and_rendering(self):
        case, row = custom_case(), capture()
        self.assertEqual(custom_score(case, row)["metrics"]["allEvidence"], 1)
        row["response"]["contextUnits"][0]["chunk"] = dict(docId="8", text="wait 10")
        self.assertEqual(custom_score(case, row)["metrics"]["allEvidence"], 0)
        row = capture()
        row["response"]["finalContext"] = "wait"
        self.assertEqual(custom_score(case, row)["metrics"]["allEvidence"], 0)
        case["answerChecks"] = []
        self.assertNotIn("answerCheckProxy", custom_score(case, row)["metrics"])

    def test_drop_and_multiple_groups(self):
        row = capture()
        response = row["response"]
        group = response["subQuestionResults"][0]
        group["stages"][1].update(rankedChunks=[], status="EMPTY")
        group["rankedChunks"] = []
        response.update(finalContext="", contextUnits=[])
        score = custom_score(custom_case(), row)
        self.assertIn("quote[0]:lost_at:post:Rerank", score["issues"])
        response["subQuestionResults"].append(capture()["response"]["subQuestionResults"][0])
        score = custom_score(custom_case(), row)
        self.assertEqual(score["metrics"]["unionRecall@10"], 1)
        self.assertNotIn("ndcg@10", score["metrics"])

    def test_bad_stages_and_answer_errors_are_distinct(self):
        for status in ("TIMEOUT", "ERROR", "EMPTY_OR_DEGRADED"):
            row = capture()
            row["response"]["subQuestionResults"][0]["stages"][0]["status"] = status
            score = custom_score(custom_case(), row)
            self.assertEqual(score["status"], "DEGRADED")
            self.assertEqual(score["metrics"], {})
        row = capture()
        row["response"]["answerStatus"] = "ERROR"
        score = custom_score(custom_case(), row)
        self.assertEqual(score["status"], "ANSWER_ERROR")
        self.assertNotIn("answerCheckProxy", score["metrics"])
        self.assertEqual(score["metrics"]["allEvidence"], 1)

    def test_empty_verified_is_a_miss_not_an_outage(self):
        row = capture()
        row["verifiedEmpty"] = True
        group = row["response"]["subQuestionResults"][0]
        group["rankedChunks"] = []
        group["stages"] = [dict(stage="channel:KEYWORD", status="EMPTY_OR_DEGRADED", rankedChunks=[])]
        score = scoring.score(dict(suite="nfcorpus", config={}, k=10), custom_case(), row)
        self.assertEqual(score["status"], "OK")
        self.assertEqual(score["metrics"]["ndcg@10"], 0)

    def test_hotpot_yes_no_joint_and_duplicate_facts(self):
        self.assertEqual(qa.answer_score("Yes indeed", "yes", True)[1], 0)
        case = dict(answer="James Smith", supporting_facts=[["A", 0], ["B", 1]])
        facts = [["A", 0], ["A", 0]]
        row = dict(retrievedFacts=facts, contextFacts=facts, citedFacts=facts, answer="James")
        metrics = {}
        qa.hotpot(case, row, metrics, {}, [])
        self.assertAlmostEqual(metrics["spF1"], 2/3)
        self.assertEqual(metrics["jointEM"], 0)
        self.assertAlmostEqual(metrics["jointF1"], 0.4)
        self.assertEqual(metrics["citedComplete"], 0)

    def test_invalid_citations_never_get_credit(self):
        case = {"sources": {"D1": dict(title="cat")}}
        guessed = qa.local_citations(case, ["D1.0", "D9.1"], set(), "[D1.0]")
        self.assertEqual(qa.support_score(guessed, {("cat", 0)})[1], 0)
        self.assertEqual(len(guessed), 2)

    def test_squad_best_gold_and_no_answer_failures(self):
        self.assertEqual(qa.best_answer("The CAT!", ["dog", "A cat"]), (1, 1))
        meta = runs.metadata("squad2", {}, "rag4pro-history", {}, 8)
        case = dict(id="x", split="unanswerable", question="?", gold=[], isImpossible=True)
        row = dict(history=dict(isImpossible=True, refused=True, output="", draft=""))
        results = [scoring.score(meta, case, r) for r in (row, dict(history=dict(error="HTTP 502")), None)]
        stats = runs.summarize(meta, results)
        self.assertEqual(stats["metrics"]["correctRefusal"], dict(mean=1, n=1))
        self.assertEqual(stats["fixed"]["correctRefusal"], dict(mean=1/3, n=3))
        self.assertEqual(stats["fixed"]["answerEM"]["mean"], 1/3)
        self.assertEqual(stats["fixed"]["evidenceRetrieved"]["n"], 0)

    def test_question_selection_and_gold_isolation(self):
        cases, docs, _ = data.load("core", None)
        self.assertEqual((len(cases), len(docs)), (102, 45))
        self.assertEqual(sum(bool(c["requiredEvidence"]) for c in cases), 98)
        self.assertEqual(sum(bool(c["answerChecks"]) or not c["answerable"] for c in cases), 82)
        self.assertEqual(len(data.load("stress", None)[0]), 16)
        selected = data.select(cases, limit=2)
        payload = next(data.scopes(selected, docs, "STANDARD", 10, False))
        self.assertEqual(len(payload["documents"]), 45)
        self.assertEqual(set(payload["queries"][0]), {"id", "question"})
        for ids in ("missing", "cook-01-1,cook-01-1"):
            with self.assertRaises(ValueError):
                data.select(cases, ids=ids)
        with self.assertRaises(ValueError):
            data.keyed(cases + cases)

    @patch("local_model.request")
    def test_model_failure_is_not_refusal(self, request):
        request.return_value = {"message": {"content": '{"answer":""}'}, "done_reason": "length"}
        settings = dict(system="system", template="{context}/{question}", model="local",
                        options={}, think=False, format={})
        result = local_model.generate(1234, settings, "Question", "Actual prompt")
        self.assertEqual(result["status"], "ERROR")
        self.assertNotIn("refused", result)
        self.assertEqual(request.call_args.args[2]["messages"][1]["content"], "Actual prompt/Question")


class ArtifactTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        self.meta = runs.metadata("scifact", {}, "rag4pro-history",
                                  dict(strategy="rrf", profile="baseline"), 10)
        self.cases = [dict(id=str(i), split="test", question="</script>", qrels={"a": 1}) for i in range(3)]
        self.rows = {str(i): dict(id=str(i), history=dict(ranking=["a"])) for i in range(2)}

    def test_replay_show_and_drift_detection(self):
        path, replay = self.dir / "a", self.dir / "r"
        runs.save(path, self.meta, self.cases, self.rows)
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(bench.main(["replay", str(path), "--out", str(replay), "--strict"]), 2)
        self.assertEqual((path / runs.SCORES).read_bytes(), (replay / runs.SCORES).read_bytes())
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            bench.main(["show", str(path), "2"])
        self.assertEqual(json.loads(output.getvalue())["score"]["status"], "MISSING")
        with self.assertRaises(FileExistsError):
            runs.save(path, self.meta, self.cases, self.rows)
        (path / runs.RESPONSES).write_bytes(b"modified")
        with self.assertRaisesRegex(ValueError, "changed"):
            runs.load_run(path)

    def test_pairs_are_matched_and_escaped(self):
        a, b, out = self.dir / "a", self.dir / "b", self.dir / "compare"
        runs.save(a, self.meta, self.cases, self.rows)
        self.rows["0"]["history"]["ranking"] = ["noise"]
        self.rows["1"]["history"]["error"] = "timeout"
        runs.save(b, self.meta, self.cases, self.rows)
        result = runs.compare(a, b, out)
        self.assertEqual(result["paired"]["ndcg@10"]["n"], 1)
        self.assertEqual(result["paired"]["ndcg@10"]["losses"], 1)
        self.assertEqual(next(data.lines(out / "pairs.jsonl"))["lostDocs"], ["a"])
        self.assertIn(r"\u003c/script>", (out / "index.html").read_text())

    def test_reject_unpaired_runs(self):
        a = self.dir / "a"
        runs.save(a, self.meta, self.cases, self.rows)
        for change, cases in ((dict(k=5), self.cases), ({}, self.cases[:1]),
                              ({}, [dict(c, question="new") for c in self.cases])):
            b = self.dir / str(len(list(self.dir.iterdir())))
            runs.save(b, dict(self.meta, **change), cases, self.rows)
            with self.assertRaises(ValueError):
                runs.compare(a, b, self.dir / "mismatch")

    def test_dashboard_partitions_by_contract_and_checks_input(self):
        runs.save(self.dir / "a", self.meta, self.cases, self.rows)
        runs.save(self.dir / "b", self.meta, self.cases, self.rows)
        runs.save(self.dir / "other-k", dict(self.meta, k=5), self.cases, self.rows)
        runs.save(self.dir / "other-gold", self.meta, [dict(c, qrels={"b": 2}) for c in self.cases], self.rows)
        runs.save(self.dir / "subset", self.meta, self.cases[:1], {"0": self.rows["0"]})
        out = self.dir / "dashboard"
        with contextlib.redirect_stdout(io.StringIO()):
            bench.main(["dashboard", str(self.dir), str(self.dir / "a"), "--json-only", "--out", str(out)])
        report = data.read(out / "report.json")
        self.assertEqual(report["format"], dashboard.FORMAT)
        self.assertEqual([len(g["runs"]) for g in report["groups"]], [2, 1, 1, 1])
        run = report["groups"][0]["runs"][0]
        self.assertEqual(run["metrics"]["ndcg@10"], {"n": 2, "mean": 1})
        self.assertEqual(run["rows"][-1]["status"], "MISSING")
        self.assertNotIn("context", run["rows"][0])
        (self.dir / "a" / runs.SCORES).write_text("corrupt")
        with self.assertRaisesRegex(ValueError, "changed"):
            dashboard.collect([self.dir])

    def test_dashboard_snapshot_omits_private_configuration_and_error_body(self):
        row, case = capture(), custom_case()
        score = custom_score(case, row)
        self.assertEqual(dashboard.snapshot(case, row, score, False)["context"], "wait 10")
        compact = dashboard.snapshot(case, row, score, True)
        self.assertNotIn("context", compact)
        self.assertEqual(compact["stages"][0]["rate"], 1)
        self.meta["config"].update(embeddingIdentity="private", rerank=None)
        self.rows["1"]["history"]["error"] = "RuntimeError: HTTP 503: private"
        runs.save(self.dir / "history", self.meta, self.cases, self.rows)
        groups = dashboard.collect([self.dir / "history"])["groups"]
        self.assertNotIn("private", json.dumps(groups))
        run = groups[0]["runs"][0]
        self.assertEqual(run["rows"][1]["error"], "HTTP 503")
        self.assertFalse(run["config"]["rerank"])

    def test_import_indexing_with_previous_attempt(self):
        runs.write(self.dir / "mapping.json", dict(documents={"A": dict(id="7")}))
        runs.jsonl(self.dir / "parent-child.jsonl", [dict(id="one", mode="parent-child", error="retry"), capture()])
        rows, config = inputs.indexing(self.dir, "parent-child", [custom_case()], {})
        self.assertEqual(rows["one"]["previous"]["error"], "retry")
        self.assertEqual(config["docIds"], {"7": "A"})


@unittest.skipUnless(os.getenv("RAG4PRO_EVAL"), "Optional local public benchmarks")
class FrozenHistoryTests(unittest.TestCase):
    def test_reproduce_external_scores(self):
        root = Path(os.environ["RAG4PRO_EVAL"])
        for suite, profile, retry, name, expected, ok in (
            ("scifact", "test", False, "ndcg@10", .69867543, 300),
            ("nfcorpus", "gateway", False, "ndcg@10", .37127, 323),
            ("hotpot", "gateway", False, "answerF1", .0913, 68),
            ("hotpot", "gateway", True, "spF1", .49981, 89),
            ("squad2", "local", False, "answerEM", .19, 63),
            ("squad2", "gateway", False, "correctRefusal", .68, 100),
        ):
            with self.subTest(suite=suite, profile=profile, retry=retry):
                cases, _, version = data.load(suite, root)
                obs, config = inputs.history(root, suite, cases, profile, "rrf", retry)
                meta = runs.metadata(suite, version, "rag4pro-history", config, 8 if suite in data.QA else 10)
                stats = runs.summarize(meta, [scoring.score(meta, c, obs[c["id"]]) for c in cases])
                self.assertEqual(stats["ok"], ok)
                self.assertAlmostEqual((stats["fixed"] or stats["metrics"])[name]["mean"], expected, places=4)
                if retry:
                    self.assertEqual(stats["retried"], 32)


if __name__ == "__main__":
    unittest.main()
