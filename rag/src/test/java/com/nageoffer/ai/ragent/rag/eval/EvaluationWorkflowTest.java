/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ContextUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.nageoffer.ai.ragent.rag.eval.EvaluationRun.JSON;
import static org.junit.jupiter.api.Assertions.*;

class EvaluationWorkflowTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("../resources/regression");

    private EvaluationRun run(String name, String mode, int k) throws Exception {
        var set = JavaDataset.load("stress", ROOT, null);
        var cases = set.cases().subList(0, 2);
        var dir = EvaluationRun.fresh(temp.resolve(name));
        try (var out = EvaluationRun.responses(dir)) {
            for (var scope : set.scopes(cases, mode, k, true)) {
                new OfflineRetrievalTest().runScope(scope, out, null, 0);
            }
        }
        var meta = JSON.createObjectNode().put("suite", "stress").put("k", k).put("source", "ragent-java")
                .put("primaryMetric", "allEvidence").put("gain", "2**grade-1");
        meta.putObject("config").put("mode", mode);
        meta.set("version", set.version());
        return EvaluationRun.finish(dir, meta, cases);
    }

    @Test
    void crossChunkRegressionAndVerifiedReplay() throws Exception {
        var a = run("a", "STANDARD", 10);
        var b = run("b", "PARENT_CHILD_DOC3", 10);
        assertTrue(a.healthy() && b.healthy());
        var delta = EvaluationStats.compare(a, b, temp.resolve("ab"));
        assertEquals(2, delta.at("/paired/allEvidence/wins").asInt());
        assertEquals(2, delta.at("/paired/recall@10/ties").asInt());
        assertEquals(1, delta.at("/paired/allEvidence/bootstrap95/0").asInt());
        var replay = EvaluationRun.fresh(temp.resolve("replay"));
        Files.copy(b.dir().resolve(EvaluationRun.ROWS), replay.resolve(EvaluationRun.ROWS));
        var restored = EvaluationRun.load(b.dir());
        EvaluationRun.finish(replay, restored.derived("replay"), restored.cases());
        assertEquals(-1, Files.mismatch(b.dir().resolve(EvaluationRun.SCORES), replay.resolve(EvaluationRun.SCORES)));
        var report = new EvaluationReport();
        report.add(a);
        report.add(b);
        report.write(temp);
        var payload = JSON.readTree(temp.resolve("report.json").toFile());
        assertEquals(2, payload.at("/groups/0/runs").size());
        assertTrue(Files.readString(temp.resolve("index.html")).contains("stress-01-7"));
        Files.writeString(b.dir().resolve(EvaluationRun.CASES), "{}");
        assertThrows(IOException.class, () -> EvaluationRun.load(b.dir()));
        assertThrows(IOException.class, () -> EvaluationRun.fresh(b.dir()));
    }

    @Test
    void incompatibleCutoffsCannotBePaired() throws Exception {
        var a = run("a", "STANDARD", 10);
        var b = run("b", "STANDARD", 20);
        assertThrows(IllegalArgumentException.class, () -> EvaluationStats.compare(a, b, temp.resolve("wrong")));
        assertEquals("quote[1]:lost_at:context:Expanded", b.scores().get(0).at("/issues/0").asText());
        assertEquals(1, b.scores().get(0).at("/trace/truncatedUnits").asInt());
    }

    @Test
    void fixedQaDoesNotDropMissingRequestsOrMiscountNoAnswer() throws Exception {
        JsonNode gold = JSON.readTree("""
                [{"id":"q1","split":"answerable","question":"How many?","isImpossible":false,"gold":["two"]},
                 {"id":"q2","split":"answerable","question":"How many?","isImpossible":false,"gold":["three"]},
                 {"id":"q3","split":"unanswerable","question":"Why?","isImpossible":true,"gold":[]}]
                """);
        var meta = JSON.createObjectNode().put("suite", "squad2").put("k", 8).put("source", "rag4pro-history");
        try (var out = EvaluationRun.responses(temp)) {
            out.write("""
                    {"id":"q1","history":{"isImpossible":false,"output":"two","refused":false}}
                    {"id":"q3","history":{"error":"timeout"}}
                    """);
        }
        var run = EvaluationRun.finish(temp, meta, gold.valueStream().toList());
        var stats = EvaluationStats.summarize(run);
        assertEquals(1, stats.at("/metrics/answerEM/n").asInt());
        assertEquals(1.0 / 3, stats.at("/fixed/answerEM/mean").asDouble());
        assertEquals(1, stats.at("/fixed/correctRefusal/n").asInt());
        assertEquals(0, stats.at("/fixed/correctRefusal/mean").asInt());
        assertEquals(1, stats.at("/status/MISSING").asInt());
        assertFalse(run.healthy());
    }

    @Test
    void snapshotRemapsSourceIdsAndValidatesDataset() throws Exception {
        var data = JavaDataset.load("stress", ROOT, null);
        var receipt = JSON.createObjectNode().put("datasetSha256", data.version().get("files").elements().next().asText());
        var docs = receipt.putObject("mapping").putObject("documents");
        for (int i = 1; i <= 8; i++) docs.putObject("stress-0" + i).put("id", i);
        Files.writeString(temp.resolve("baseline-ingestion.json"), receipt.toString());
        Files.writeString(temp.resolve("baseline.jsonl"), """
                {"mode":"baseline","id":"stress-01-7","error":"timeout"}
                {"mode":"baseline","id":"stress-01-7","response":{}}
                """);
        var out = temp.resolve("import");
        var config = EvaluationSnapshot.read(temp, out, data, data.cases(), "baseline");
        assertEquals("stress-01", config.at("/docIds/1").asText());
        assertEquals("timeout", EvaluationRun.readLines(out.resolve(EvaluationRun.ROWS))
                .get("stress-01-7").at("/previous/error").asText());
        Files.writeString(temp.resolve("baseline-ingestion.json"), receipt.put("datasetSha256", "bad").toString());
        assertThrows(IOException.class, () -> EvaluationSnapshot.read(temp, temp.resolve("bad"), data, data.cases(), "baseline"));
    }

    @Test
    void expansionKeepsLaterHitsFromSelectedDocuments() {
        var expander = OfflineRetrievalTest.limitDocuments(hits -> hits.stream().map(ContextUnit::original).toList(), 2);
        var hits = List.of("a", "b", "c", "a").stream()
                .map(d -> RetrievedChunk.builder().docId(d).text(d).build()).toList();
        assertEquals(List.of("a", "b", "a"), expander.expand(hits).stream().map(u -> u.chunk().getDocId()).toList());
    }

    @Test
    void publicQaIncludesNullableDashboardFields() throws Exception {
        JsonNode gold = JSON.readTree("""
                {"id":"q","question":"Where?","split":"answerable","gold":["here"],"isImpossible":false}
                """);
        var meta = JSON.createObjectNode().put("suite", "squad2").put("source", "rag4pro-history")
                .put("k", 8).putNull("gain").put("primaryMetric", "answerF1");
        meta.putObject("version").put("split", "dev").put("documents", 1);
        meta.putObject("config");
        try (var out = EvaluationRun.responses(temp)) {
            out.write("""
                    {"id":"q","history":{"isImpossible":false,"output":"here","refused":false}}
                    """);
        }
        var report = new EvaluationReport();
        report.add(EvaluationRun.finish(temp, meta, List.of(gold)));
        report.write(temp);
        var group = JSON.readTree(temp.resolve("report.json").toFile()).at("/groups/0");
        assertTrue(group.required("version").isNull());
        assertTrue(group.required("gain").isNull());
    }

    @Test
    void judgeErrorsDoNotBecomePerfectOrZeroGrounding() throws Exception {
        var a = run("a", "PARENT_CHILD", 10);
        var dir = EvaluationRun.fresh(temp.resolve("bad"));
        try (var out = EvaluationRun.responses(dir)) {
            for (var raw : a.rows().values()) {
                ((ObjectNode) raw).putObject("judge").put("status", "ERROR");
                out.write(raw + "\n");
            }
        }
        var b = EvaluationRun.finish(dir, a.derived("judge"), a.cases());
        assertFalse(b.healthy());
        var metrics = EvaluationStats.summarize(b).get("metrics");
        assertFalse(metrics.has("faithfulness"));
        assertEquals(1, metrics.at("/allEvidence/mean").asInt());
        assertTrue(EvaluationStats.compare(a, b, temp.resolve("ab")).get("paired").isEmpty());
        assertEquals(List.of("连续等待33分钟", "待处理数量严格低于150条"),
                JavaEvaluationTest.facts(a.cases().get(0), EvaluationReport.reference(a.cases().get(0))));
    }
}
