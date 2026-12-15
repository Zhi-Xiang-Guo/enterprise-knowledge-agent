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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaHistoryTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path root;

    @Test
    void baselineJoinsByIdAndValidatesJudgmentsBeforePublishing() throws IOException {
        Path baseline = Files.createDirectory(root.resolve("baselines")).resolve("scifact-2026-11-24.jsonl");
        Files.writeString(baseline, """
                {"queryId":"b","qrels":{"B":1},"rankings":{"rrf":["B"],"standard":[]}}
                {"queryId":"a","qrels":{"A":1},"rankings":{"rrf":["A"],"standard":["B"]}}
                """);
        List<JsonNode> gold = List.of(JSON.readTree("{\"id\":\"a\",\"qrels\":{\"A\":1}}"),
                JSON.readTree("{\"id\":\"b\",\"qrels\":{\"B\":1}}"));
        var sink = new StringWriter();
        try (var output = new BufferedWriter(sink)) {
            var config = JavaHistory.importRows(root, root, "scifact", gold, "baseline", "rrf", false, output);
            assertEquals(EvaluationRun.hash(baseline), config.get("files").get("baselines/scifact-2026-11-24.jsonl").asText());
        }
        JsonNode first = JSON.readTree(sink.toString().lines().findFirst().orElseThrow());
        assertEquals("a", first.required("id").asText());
        assertEquals("A", first.at("/history/ranking/0").asText());
        assertFalse(first.at("/history").has("rankings"));

        Files.writeString(baseline, Files.readString(baseline).replace("\"A\":1", "\"A\":2"));
        var rejected = new StringWriter();
        try (var output = new BufferedWriter(rejected)) {
            assertThrows(IOException.class, () ->
                    JavaHistory.importRows(root, root, "scifact", gold, "baseline", "rrf", false, output));
        }
        assertTrue(rejected.toString().isEmpty());
    }

    @Test
    void retriesMustExactlyMatchFirstPassFailuresAndRetainInitialEvidence() throws IOException {
        Path lock = Files.createDirectory(root.resolve("offline-evaluation")).resolve("public-lock.json");
        Files.writeString(lock, "{\"hotpot\":{\"files\":{\"source\":\"abc\"}}}");
        Path folder = Files.createDirectories(root.resolve("runs/public-2026-11-26-gateway/hotpot"));
        Files.writeString(folder.resolve("run.json"), "{\"fileSha256\":\"abc\"}");
        Files.writeString(folder.resolve("all-gold.json"), """
                [{"_id":"q","question":"Where?","answer":"London","supporting_facts":[["A",0]]}]
                """);
        Files.writeString(folder.resolve("results.jsonl"), "{\"id\":\"q\",\"error\":\"timeout\"}");
        Path retry = Files.createDirectory(folder.resolve("retry")).resolve("results.jsonl");
        Files.writeString(retry, "{\"id\":\"q\",\"answer\":\"London\"}");
        var gold = List.of(JSON.readTree("""
                {"id":"q","question":"Where?","answer":"London","supporting_facts":[["A",0]]}
                """));
        var sink = new StringWriter();
        try (var output = new BufferedWriter(sink)) {
            JavaHistory.importRows(root, root, "hotpot", gold, "gateway", "rrf", true, output);
        }
        JsonNode captured = JSON.readTree(sink.toString());
        assertEquals("timeout", captured.at("/firstAttempt/error").asText());
        assertEquals("London", captured.at("/history/answer").asText());
        try (var output = new BufferedWriter(new StringWriter())) {
            Files.writeString(retry, "");
            assertThrows(IOException.class, () ->
                    JavaHistory.importRows(root, root, "hotpot", gold, "gateway", "rrf", true, output));
            Files.writeString(folder.resolve("run.json"), "{\"fileSha256\":\"different source\"}");
            assertThrows(IOException.class, () ->
                    JavaHistory.importRows(root, root, "hotpot", gold, "gateway", "rrf", false, output));
        }
    }
}
