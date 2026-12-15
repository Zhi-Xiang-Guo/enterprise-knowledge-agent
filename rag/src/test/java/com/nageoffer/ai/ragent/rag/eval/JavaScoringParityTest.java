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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Re-score complete contract-v1 runs, with optional re-import from an independent historical raw source. */
@EnabledIfSystemProperty(named = "eval.parity", matches = ".+")
class JavaScoringParityTest {
    private static final Comparator<JsonNode> NUMERIC_TOLERANCE = (a, b) -> {
        if (a.isNumber() && b.isNumber()) return Math.abs(a.asDouble() - b.asDouble()) <= 1e-12 ? 0 : 1;
        return a.equals(b) ? 0 : 1;
    };

    @Test
    void compareLegacyScores(@TempDir Path tmp) throws IOException {
        Path dir = Path.of(System.getProperty("eval.parity"));
        String publicRoot = System.getenv("RAG4PRO_EVAL");
        List<Path> paths;
        try (var entries = Files.list(dir)) {
            paths = entries.filter(p -> Files.isRegularFile(p.resolve("run.json"))).sorted().toList();
        }
        assertFalse(paths.isEmpty(), "Point eval.parity to the parent of contract-v1 run directories");
        int rows = 0, history = 0;
        for (Path path : paths) {
            var run = EvaluationRun.load(path);
            assertEquals(1, run.meta().required("contract").asInt(), path.toString());
            int k = run.meta().required("k").asInt();
            String suite = run.meta().required("suite").asText();
            var config = run.meta().required("config");
            for (int i = 0; i < run.cases().size(); i++) {
                JsonNode gold = run.cases().get(i);
                String id = gold.required("id").asText();
                var scored = JavaScoring.score(suite, k, gold, run.rows().get(id), config.get("docIds"));
                ObjectNode metrics = (ObjectNode) scored.required("metrics");
                if (metrics.has("recall@" + k)) {
                    // Newly introduced in contract v2, validated separately against hand-computed examples.
                    for (String key : List.of("f1@" + k, "map@" + k)) {
                        JsonNode value = metrics.required(key);
                        assertTrue(value.isNumber() && value.asDouble() >= 0 && value.asDouble() <= 1, key);
                        metrics.remove(key);
                    }
                }
                assertTrue(run.scores().get(i).equals(NUMERIC_TOLERANCE, scored), path + " / " + id);
                rows++;
            }
            if (publicRoot != null && run.meta().required("source").asText().equals("rag4pro-history")) {
                verifyImport(run, Path.of(publicRoot), tmp.resolve(path.getFileName()));
                history += run.rows().size();
            }
        }
        assertTrue(rows > 0);
        System.out.printf("Verified %d score rows in %d legacy runs, %d raw historical rows re-imported%n",
                rows, paths.size(), history);
    }

    private static void verifyImport(EvaluationRun run, Path root, Path dir) throws IOException {
        var config = run.meta().required("config");
        Path regression = Files.isDirectory(Path.of("resources/regression"))
                ? Path.of("resources/regression") : Path.of("../resources/regression");
        try (var writer = EvaluationRun.responses(Files.createDirectory(dir))) {
            var metadata = JavaHistory.importRows(root, regression, run.meta().required("suite").asText(),
                    run.cases(), config.required("profile").asText(), config.required("strategy").asText(),
                    config.required("retry").asBoolean(), writer);
            assertTrue(config.equals(metadata), "History metadata mismatch for " + run.dir());
        }
        var imported = EvaluationRun.readLines(dir.resolve(EvaluationRun.ROWS));
        assertEquals(run.rows().keySet(), imported.keySet());
        run.rows().forEach((id, row) -> assertTrue(row.equals(imported.get(id)), run.dir() + " / " + id));
    }
}
