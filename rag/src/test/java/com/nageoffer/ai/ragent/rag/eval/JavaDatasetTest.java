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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaDatasetTest {
    private static final Path REGRESSION = Files.isDirectory(Path.of("resources/regression"))
            ? Path.of("resources/regression") : Path.of("../resources/regression");

    @Test
    void questionLimitKeepsAllCandidatesAndHidesGold() throws IOException {
        var data = JavaDataset.load("core", REGRESSION, null);
        assertEquals(102, data.cases().size());
        var selected = data.cases().subList(0, 1);
        var scopes = data.scopes(selected, "STANDARD", 10, true);
        assertEquals(1, scopes.size());
        assertEquals(45, scopes.get(0).documents().size());
        assertEquals(1, scopes.get(0).queries().size());
        JsonNode projected = new ObjectMapper().valueToTree(scopes.get(0).queries().get(0));
        assertEquals(2, projected.size());
        assertEquals(selected.get(0).get("id"), projected.get("id"));
        assertEquals(selected.get(0).get("question"), projected.get("question"));
        assertFalse(projected.has("referenceAnswer"));
        assertThrows(IllegalArgumentException.class, () ->
                data.scopes(List.of(selected.get(0), selected.get(0)), "STANDARD", 10, true));
    }

    @Test
    void validatesCorpusAndGoldReferences(@TempDir Path temp) throws IOException {
        Path root = Files.createDirectory(temp.resolve("indexing-evaluation"));
        Path source = root.resolve("source.md");
        Path dataset = root.resolve("stress-dataset.json");
        Files.writeString(source, "original");
        String template = """
                {"version":2,"documents":[{"path":"source.md","key":"x","sha256":"%s"}],
                 "cases":[{"id":"a","question":"why?","qrels":{"%s":1}}]}
                """;
        String hash = JavaDataset.hash("original");
        Files.writeString(dataset, template.formatted(hash, "missing"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JavaDataset.load("stress", temp, null)).getMessage().contains("Unknown document"));
        Files.writeString(dataset, template.formatted(hash, "x"));
        assertEquals(1, JavaDataset.load("stress", temp, null).cases().size());
        Files.writeString(source, "changed");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JavaDataset.load("stress", temp, null)).getMessage().contains("checksum"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG4PRO_EVAL", matches = ".+")
    void publicCohortsKeepQaScopesSeparateAndSearchFullBeirCorpus() throws IOException {
        Path root = Path.of(System.getenv("RAG4PRO_EVAL"));
        for (String suite : List.of("scifact", "nfcorpus", "hotpot", "squad2")) {
            var data = JavaDataset.load(suite, REGRESSION, root);
            var scopes = data.scopes(data.cases().subList(0, 2), "DOCUMENT", 8, true);
            boolean qa = suite.equals("hotpot") || suite.equals("squad2");
            assertEquals(qa ? 2 : 1, scopes.size());
            for (var scope : scopes) {
                assertEquals(qa ? 1 : 2, scope.queries().size());
                assertEquals(switch (suite) {
                    case "hotpot" -> 10;
                    case "squad2" -> 1;
                    case "scifact" -> 5183;
                    default -> 3633;
                }, scope.documents().size());
            }
        }
    }
}
