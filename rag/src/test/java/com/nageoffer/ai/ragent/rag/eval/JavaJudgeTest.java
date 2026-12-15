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
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Hand-labeled examples exercise the scoring contract, not the quality of an installed LLM. */
class JavaJudgeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String QUESTION = "恢复时要等多久，待处理量有什么限制？";
    private static final String CONTEXT = "手册原文：连续等待33分钟，且待处理量必须严格低于150条。";
    private static final String REFERENCE = "标准答案：需连续等待33分钟，并保证待处理量少于150条。";
    private static final List<String> FACTS = List.of("连续等待33分钟", "待处理量小于150条");
    private static final String PARTIAL_CLAIMS = """
            {"claims":{"1":{"label":"SUPPORTED","evidenceId":1,"reason":"同义改写"}}}
            """;
    private static final String PARTIAL_GRADE = """
            {"correct":true,"relevant":true,"reason":"所答准确但遗漏阈值",
             "facts":{"1":{"evidenceId":1},"2":{"evidenceId":0}}}
            """;
    private final Queue<String> replies = new ConcurrentLinkedQueue<>();
    private final Queue<JsonNode> requests = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private JavaJudge judge;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            try (exchange) {
                requests.add(JSON.readTree(exchange.getRequestBody()));
                String content = replies.poll();
                if (content == null) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                ObjectNode response = JSON.createObjectNode().put("done", true)
                        .put("done_reason", content.equals("cut") ? "length" : "stop")
                        .put("prompt_eval_count", 100).put("eval_count", 15);
                response.putObject("message").put("content", content);
                byte[] bytes = JSON.writeValueAsBytes(response);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        judge = new JavaJudge(server.getAddress().getPort(), "local:test");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void generateSendsOnlyQuestionAndActualContext() {
        replies.add("""
                {"answer":"  持续等候33分钟  ","citations":[]}
                """);
        ObjectNode row = judge.generate("stress", QUESTION, CONTEXT);
        assertEquals("SUCCESS", row.path("status").asText(), row::toString);
        assertEquals("持续等候33分钟", row.get("answer").asText());
        assertFalse(row.get("refused").asBoolean());
        assertEquals(15, row.get("completionTokens").intValue());
        JsonNode request = requests.remove();
        assertEquals(CONTEXT + "\n\nQuestion: " + QUESTION, request.at("/messages/1/content").textValue());
        assertFalse(request.toString().contains(REFERENCE));
        assertEquals(0, request.at("/options/temperature").intValue());
        assertFalse(request.get("stream").booleanValue());
        assertFalse(request.get("think").booleanValue());
    }

    @Test
    void aFaithfulParaphraseMayOmitARequiredFact() throws IOException {
        replies.add(PARTIAL_CLAIMS);
        replies.add(PARTIAL_GRADE);
        ObjectNode row = judge.judge(QUESTION, CONTEXT, "持续等候33分钟", REFERENCE, FACTS);
        assertEquals("SUCCESS", row.path("status").asText(), row::toString);
        assertEquals(1, row.at("/metrics/faithfulness").doubleValue());
        assertEquals(1, row.at("/metrics/correctness").intValue());
        assertEquals(1, row.at("/metrics/relevance").intValue());
        assertEquals(0.5, row.at("/metrics/completeness").doubleValue());
        assertEquals(2, row.get("calls").intValue());
        assertEquals(200, row.get("promptTokens").intValue());
        assertEquals(30, row.get("completionTokens").intValue());
        JsonNode grounding = JSON.readTree(requests.remove().at("/messages/1/content").asText());
        JsonNode grading = JSON.readTree(requests.remove().at("/messages/1/content").asText());
        assertEquals(CONTEXT, grounding.at("/context/0/text").textValue());
        assertEquals(CONTEXT, row.at("/claims/0/evidence").textValue());
        assertEquals("持续等候33分钟", row.at("/verdict/facts/0/evidence").textValue());
        assertFalse(grounding.has("reference") || grounding.has("required"));
        assertEquals(REFERENCE, grading.path("reference").textValue());
        assertFalse(grading.has("context") || grading.has("claims"));
    }

    @Test
    void wrongComparisonOperatorAndUnsupportedExtraClaimReduceFaithfulness() {
        replies.add("""
                {"claims":{
                 "1":{"label":"SUPPORTED","evidenceId":1,"reason":"同义"},
                 "2":{"label":"CONTRADICTED","evidenceId":1,"reason":"不能等于"},
                 "3":{"label":"UNKNOWN","evidenceId":0,"reason":"没有星期限制"}}}
                """);
        replies.add(PARTIAL_GRADE.replace("\"correct\":true", "\"correct\":false")
                .replace("所答准确但遗漏阈值", "阈值比较符错误且没有日期要求"));
        var row = judge.judge(QUESTION, CONTEXT, "持续等候33分钟，不超过150条，周一恢复", REFERENCE, FACTS);
        assertEquals(1.0 / 3, row.at("/metrics/faithfulness").doubleValue());
        assertEquals(0, row.at("/metrics/correctness").intValue());
        assertEquals(0.5, row.at("/metrics/completeness").doubleValue());
        assertEquals(1, row.at("/metrics/relevance").intValue());
    }

    @Test
    void refusesWithoutInventingGroundingScore() {
        assertEquals("NO_CONTEXT", judge.generate("squad2", QUESTION, "  ").get("status").asText());
        var row = judge.judge(QUESTION, CONTEXT, "", REFERENCE, FACTS);
        assertEquals("REFUSED", row.get("status").asText());
        assertFalse(row.get("metrics").has("faithfulness"));
        assertEquals(0, row.at("/metrics/completeness").intValue());
        assertEquals(1, judge.judge(QUESTION, "", "", "", List.of()).at("/metrics/correctRefusal").intValue());
        assertEquals(0, judge.judge(QUESTION, "", "编造的数值", "", List.of()).at("/metrics/correctRefusal").intValue());
        assertThrows(IllegalArgumentException.class, () -> judge.generate("scifact", QUESTION, CONTEXT));
        assertThrows(IllegalArgumentException.class, () -> judge.judge(QUESTION, CONTEXT, "", "", List.of("a", "a")));
        assertTrue(requests.isEmpty());
    }

    @Test
    void rejectFabricatedEvidenceAndDuplicateOrMissingFactVerdicts() {
        for (String bad : List.of(PARTIAL_CLAIMS.replace("\"evidenceId\":1", "\"evidenceId\":2"),
                PARTIAL_CLAIMS.replace("SUPPORTED", "MAYBE"), "{\"claims\":[]}", "{}{}")) {
            replies.add(bad);
            var result = judge.judge(QUESTION, CONTEXT, "持续等候33分钟", REFERENCE, FACTS);
            assertEquals("ERROR", result.path("status").asText());
            assertEquals(1, result.get("calls").intValue());
            assertFalse(result.has("metrics"));
        }
        for (String bad : List.of(PARTIAL_GRADE.replace("\"2\":", "\"1\":"),
                PARTIAL_GRADE.replace("\"evidenceId\":1", "\"evidenceId\":2"),
                PARTIAL_GRADE.replace("\"facts\"", "\"other\""))) {
            replies.add(PARTIAL_CLAIMS);
            replies.add(bad);
            var result = judge.judge(QUESTION, CONTEXT, "持续等候33分钟", REFERENCE, FACTS);
            assertEquals("ERROR", result.path("status").asText());
            assertEquals(2, result.get("calls").intValue());
            assertFalse(result.has("metrics"));
        }
    }

    @Test
    void invalidOrTruncatedModelOutputAndTransportErrorsAreNotRefusals() {
        for (String invalid : List.of("cut", "bad json", "{\"answer\":\"\",\"citations\":[1]}",
                "{\"answer\":\"a\",\"answer\":\"b\",\"citations\":[]}")) {
            replies.add(invalid);
            var row = judge.generate("hotpot", QUESTION, CONTEXT);
            assertEquals("ERROR", row.path("status").asText());
            assertFalse(row.has("refused"));
        }
        assertEquals("Ollama HTTP 503", judge.generate("hotpot", QUESTION, CONTEXT).get("error").textValue());
    }
}
