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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaScoringTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode json(String value) throws IOException {
        return (ObjectNode) JSON.readTree(value);
    }

    private static ObjectNode customGold() throws IOException {
        return json("""
                {"id":"one","split":"test","question":"How long?","qrels":{"A":3},"answerable":true,
                 "requiredEvidence":[{"docKey":"A","quote":"Wait 10"}],"answerChecks":["10"]}
                """);
    }

    private static ObjectNode observation() throws IOException {
        return json("""
                {"id":"one","response":{"answerStatus":"NOT_REQUESTED","finalContext":"Wait 10",
                 "contextUnits":[{"status":"ORIGINAL","chunk":{"docId":"A","text":"wait 10"}}],
                 "subQuestionResults":[{"status":"SUCCESS","rankedChunks":[{"docId":"A","chunkId":"c"}],
                 "stages":[{"stage":"channel:KEYWORD","status":"SUCCESS",
                 "rankedChunks":[{"chunkId":"c","text":"wait 10"}]}]}]}}
                """);
    }

    @Test
    void rankAfterDedupAndDivideApByAllPositiveJudgments() throws IOException {
        var gold = json("""
                {"id":"q","qrels":{"A":3,"B":1}}
                """);
        var row = json("""
                {"id":"q","history":{"ranking":["A","A","C","D","B","E"]}}
                """);
        var p3 = JavaScoring.score("nfcorpus", 3, gold, row).required("metrics");
        assertEquals(1.0 / 3, p3.required("precision@3").asDouble());
        assertEquals(0.5, p3.required("recall@3").asDouble());
        assertEquals(0.4, p3.required("f1@3").asDouble());
        assertEquals(1.0, p3.required("mrr@3").asDouble());
        assertEquals(0.5, p3.required("map@3").asDouble());
        var score = JavaScoring.score("nfcorpus", 5, gold, row);
        JsonNode p5 = score.required("metrics");
        assertEquals(0.4, p5.required("precision@5").asDouble());
        assertEquals(1.0, p5.required("recall@5").asDouble());
        assertEquals(0.75, p5.required("map@5").asDouble());
        double dcg = 3 + Math.log(2) / Math.log(5);
        assertEquals(dcg / (3 + Math.log(2) / Math.log(3)), p5.required("ndcg@5").asDouble(), 1e-12);
        assertEquals(3, score.at("/trace/unjudged").size());
        assertEquals(0.2, JavaScoring.score("nfcorpus", 10, gold, row).at("/metrics/precision@10").asDouble());
    }

    @Test
    void noPositiveJudgmentsAndMalformedRanksNeverEarnCredit() throws IOException {
        var row = json("""
                {"history":{"ranking":["x"]}}
                """);
        assertTrue(JavaScoring.score("scifact", 3, json("{\"qrels\":{}}"), row).required("metrics").isEmpty());
        assertEquals("INVALID", JavaScoring.score("scifact", 3, json("{\"qrels\":{\"x\":-1}}"), row).get("status").asText());
        ((ObjectNode) row.get("history")).putArray("ranking").addNull();
        assertEquals("INVALID", JavaScoring.score("scifact", 3, customGold(), row).get("status").asText());
    }

    @Test
    void quoteNeedsBothCorrectAttributionAndActualPrompt() throws IOException {
        var row = observation();
        var gold = customGold();
        var score = JavaScoring.score("core", 10, gold, row);
        assertEquals(1, score.at("/metrics/allEvidence").asInt());
        assertFalse(score.required("metrics").has("answerCheckProxy"));
        assertEquals(1, score.at("/trace/stages/0/quoteHits").size());
        ((ObjectNode) row.at("/response/contextUnits/0/chunk")).put("docId", "B");
        assertEquals(0, JavaScoring.score("core", 10, gold, row).at("/metrics/allEvidence").asInt());
        row = observation();
        ((ObjectNode) row.at("/response")).put("finalContext", "Wait");
        score = JavaScoring.score("core", 10, gold, row);
        assertEquals(1.0, score.at("/metrics/recall@10").asDouble());
        assertEquals(0.0, score.at("/metrics/evidenceCoverage").asDouble());
        assertEquals("quote[0]:context_miss", score.at("/issues/0").asText());
    }

    @Test
    void fragmentedQueriesOnlyHaveUnionRecallAndRespectSourceMapping() throws IOException {
        var row = observation();
        var groups = ((ObjectNode) row.at("/response")).withArray("subQuestionResults");
        groups.add(groups.get(0).deepCopy());
        ((ObjectNode) groups.get(0)).putArray("rankedChunks");
        ((ObjectNode) groups.get(1).at("/rankedChunks/0")).put("docId", "7");
        var score = JavaScoring.score("stress", 10, customGold(), row, json("{\"7\":\"A\"}"));
        assertEquals(1.0, score.at("/metrics/unionRecall@10").asDouble());
        assertFalse(score.required("metrics").has("ndcg@10"));
        assertFalse(score.required("metrics").has("map@10"));
    }

    @Test
    void firstObservedDropIsReportedWithoutAttributingItToAnAlgorithm() throws IOException {
        var row = observation();
        ObjectNode group = (ObjectNode) row.at("/response/subQuestionResults/0");
        group.withArray("stages").addObject().put("stage", "post:Rerank").put("status", "EMPTY").putArray("rankedChunks");
        ((ObjectNode) row.at("/response")).putArray("contextUnits");
        var score = JavaScoring.score("stress", 10, customGold(), row);
        assertEquals("quote[0]:lost_at:post:Rerank", score.at("/issues/0").asText());
    }

    @Test
    void failedGenerationKeepsRetrievalScoresAndDoesNotBecomeARefusal() throws IOException {
        var row = observation();
        row.putObject("generation").put("status", "ERROR").put("error", "timeout");
        var score = JavaScoring.score("core", 10, customGold(), row);
        assertEquals("ANSWER_ERROR", score.get("status").asText());
        assertEquals(1, score.at("/metrics/allEvidence").asInt());
        assertFalse(score.required("metrics").has("answeredProxy"));
    }

    @Test
    void verifiedZeroIsDifferentFromMissingAndDegraded() throws IOException {
        var row = observation();
        var gold = customGold();
        ObjectNode group = (ObjectNode) row.at("/response/subQuestionResults/0");
        group.putArray("rankedChunks");
        ((ObjectNode) group.at("/stages/0")).put("status", "EMPTY_OR_DEGRADED").putArray("rankedChunks");
        var unknown = JavaScoring.score("nfcorpus", 10, gold, row);
        assertEquals("MISSING", JavaScoring.score("nfcorpus", 10, gold, null).get("status").asText());
        assertEquals("DEGRADED", unknown.get("status").asText());
        assertTrue(unknown.required("metrics").isEmpty());
        var zero = JavaScoring.score("nfcorpus", 10, gold, row.put("verifiedEmpty", true));
        assertEquals("OK", zero.required("status").asText());
        assertEquals(0.0, zero.required("metrics").required("ndcg@10").asDouble());
        assertEquals(0.0, zero.required("metrics").required("f1@10").asDouble());
    }

    @Test
    void duplicateSupportDoesNotInflateRecallAndJointScoreUsesPrecisionRecallProducts() throws IOException {
        var gold = json("""
                {"answer":"James Smith","supporting_facts":[["A",0],["B",1]]}
                """);
        var row = json("""
                {"history":{"answer":"James","retrievedFacts":[["A",0],["B",1]],
                 "contextFacts":[["A",0]],"citedFacts":[["A",0],["A",0]]}}
                """);
        var score = JavaScoring.score("hotpot", 8, gold, row);
        assertEquals(2.0 / 3, score.at("/metrics/spF1").asDouble(), 1e-12);
        assertEquals(0.4, score.at("/metrics/jointF1").asDouble(), 1e-12);
        assertEquals(0.5, score.at("/metrics/citedRecall").asDouble());
        assertEquals("context:incomplete_support", score.at("/issues/0").asText());
        gold.put("answer", "yes");
        ((ObjectNode) row.get("history")).put("answer", "yes indeed");
        assertEquals(0, JavaScoring.score("hotpot", 8, gold, row).at("/metrics/answerF1").asDouble());
    }

    @Test
    void inventedCitationsCountAsFalsePositivesEvenWhenAnswerIsRight() throws IOException {
        var gold = json("""
                {"answer":"James Smith","sources":{"D1":{"title":"A","sentences":["He is James Smith."]}},
                 "supporting_facts":[["A",0]]}
                """);
        var row = json("""
                {"response":{"answerStatus":"NOT_REQUESTED","finalContext":"[D1.0] He is James Smith.",
                  "contextUnits":[{"chunk":{"docId":"D1","text":"He is James Smith."}}],
                  "subQuestionResults":[{"status":"SUCCESS","rankedChunks":[{"docId":"D1","text":"He is James Smith."}]}]},
                 "generation":{"status":"SUCCESS","answer":"James Smith","citations":["D1.0","D9.1"]}}
                """);
        var score = JavaScoring.score("hotpot", 8, gold, row);
        assertEquals(1, score.at("/metrics/answerEM").asInt());
        assertEquals(1, score.at("/metrics/citedComplete").asInt());
        assertEquals(0, score.at("/metrics/spEM").asInt());
        assertEquals(2.0 / 3, score.at("/metrics/jointF1").asDouble(), 1e-12);
        assertEquals("INVALID:D9.1", score.at("/trace/citedFacts/1/0").asText());
    }

    @Test
    void squadScoresBestReferenceAndOnlyCountsCorrectRefusalForUnanswerableQuestions() throws IOException {
        var gold = json("""
                {"isImpossible":false,"gold":["dog","A cat"]}
                """);
        var row = json("""
                {"history":{"isImpossible":false,"refused":false,"output":"The CAT!"}}
                """);
        var result = JavaScoring.score("squad2", 8, gold, row);
        assertEquals(1, result.at("/metrics/answerEM").asInt());
        assertFalse(result.required("metrics").has("correctRefusal"));
        gold.put("isImpossible", true).putArray("gold");
        ((ObjectNode) row.get("history")).put("isImpossible", true).put("refused", true).put("output", "");
        result = JavaScoring.score("squad2", 8, gold, row);
        assertEquals(1, result.at("/metrics/correctRefusal").asInt());
        assertFalse(result.required("metrics").has("answered"));
        assertEquals(1.0, result.at("/metrics/answerF1").asDouble());
    }
}
