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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only rag4pro import. Match by stable ID, retain raw observations, never import scores as metrics. */
final class JavaHistory {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final Path root;
    private final ObjectNode config = JSON.createObjectNode();
    private final ObjectNode files = config.putObject("files");
    private final Map<String, JsonNode> gold;
    private final Map<String, ObjectNode> rows = new LinkedHashMap<>();

    private JavaHistory(Path root, List<JsonNode> cases) throws IOException {
        this.root = root;
        this.gold = keyed(cases, "id");
        check(!gold.isEmpty(), "Empty cohort");
    }

    static ObjectNode importRows(Path publicRoot, Path regressionRoot, String suite, List<JsonNode> allCases,
                                 String profile, String strategy, boolean retry, BufferedWriter output) throws IOException {
        check(Set.of("scifact", "nfcorpus", "hotpot", "squad2").contains(suite), "Expected a public suite");
        check(!retry || ("hotpot".equals(suite) && "gateway".equals(profile)), "Retry requires HotpotQA gateway");
        JavaHistory adapter = new JavaHistory(publicRoot, allCases);
        adapter.config.put("profile", profile).put("strategy", strategy).put("retry", retry);
        if ("scifact".equals(suite)) {
            adapter.sciFact(profile, strategy);
        } else {
            check("local".equals(profile) || "gateway".equals(profile), "Expected local or gateway");
            Path lock = regressionRoot.resolve("offline-evaluation/public-lock.json");
            JsonNode expected = JSON.readTree(lock.toFile()).required(suite).required("files");
            adapter.publicRun(suite, profile, strategy, expected, retry);
        }
        check(!adapter.rows.isEmpty(), "No observations for selected variant");
        for (String id : adapter.gold.keySet()) {
            ObjectNode observation = adapter.rows.get(id);
            if (observation != null) {
                output.write(observation.toString());
                output.newLine();
            }
        }
        return adapter.config;
    }

    private static void check(boolean ok, String message) throws IOException {
        if (!ok) throw new IOException(message);
    }

    private static Map<String, JsonNode> keyed(Iterable<JsonNode> data, String key) throws IOException {
        var result = new LinkedHashMap<String, JsonNode>();
        for (JsonNode item : data) {
            String id = item.path(key).asText("");
            check(!id.isBlank() && result.put(id, item) == null, "Missing or duplicate " + key + ": " + id);
        }
        return result;
    }

    private Path record(Path source) throws IOException {
        files.put(root.relativize(source).toString(), EvaluationRun.hash(source));
        return source;
    }

    private JsonNode read(Path source) throws IOException {
        return JSON.readTree(record(source).toFile());
    }

    @FunctionalInterface
    private interface ReadRow {
        void accept(String id, ObjectNode row) throws IOException;
    }

    private void lines(Path file, String idKey, String selector, String variant, ReadRow consumer) throws IOException {
        var seen = new HashSet<String>();
        try (var reader = Files.newBufferedReader(record(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode row = JSON.readTree(line);
                check(row != null && row.isObject(), "Invalid history row in " + file);
                if (selector != null && !variant.equals(row.required(selector).asText())) continue;
                String id = row.path(idKey).asText("");
                check(gold.containsKey(id) && seen.add(id), "Unknown or duplicate query ID: " + id);
                consumer.accept(id, (ObjectNode) row);
            }
        }
    }

    private void capture(String id, ObjectNode row) {
        ObjectNode observation = JSON.createObjectNode().put("id", id);
        observation.set("history", row);
        rows.put(id, observation);
    }

    private void sciFact(String profile, String strategy) throws IOException {
        check("standard".equals(strategy) || "rrf".equals(strategy), "SciFact expects standard or rrf");
        if ("baseline".equals(profile)) {
            config.put("request", "unavailable in ranking-only baseline");
            lines(root.resolve("baselines/scifact-2026-11-24.jsonl"), "queryId", null, null, (id, row) -> {
                check(gold.get(id).required("qrels").equals(row.get("qrels")), "SciFact qrels mismatch: " + id);
                JsonNode ranking = row.required("rankings").required(strategy);
                check(ranking.isArray(), "Missing ranking for " + id);
                row.remove("rankings");
                row.set("ranking", ranking);
                capture(id, row);
            });
        } else {
            check("test".equals(profile), "SciFact expects baseline or test");
            Path folder = root.resolve("runs/rag4pro-scifact-v1/test");
            JsonNode run = read(folder.resolve("run.json"));
            config.set("request", run.required("config").required("request"));
            config.set("sourceSha256", run.required("sourceSha256"));
            config.set("embeddingIdentity", run.required("health").required("embeddingIdentity"));
            lines(folder.resolve("results.jsonl"), "queryId", "variant", strategy, (id, row) -> {
                check(gold.get(id).required("question").equals(row.get("question")), "SciFact question mismatch: " + id);
                row.remove("metrics");
                capture(id, row);
            });
        }
    }

    private void publicRun(String suite, String profile, String strategy, JsonNode expected, boolean retry) throws IOException {
        Path folder = root.resolve("runs/public-2026-11-26" + ("gateway".equals(profile) ? "-gateway" : "")).resolve(suite);
        JsonNode run = read(folder.resolve("run.json"));
        for (String key : List.of("dataset", "sourceFingerprint", "request", "embeddingIdentity",
                "extractiveModel", "extractiveContext", "scorerSha256")) {
            if (run.has(key)) config.set(key, run.get(key));
        }
        JsonNode sha = run.has("fileSha256") ? run.get("fileSha256") : run.required("sourceSha256");
        Path path = folder.resolve("results.jsonl");
        if ("nfcorpus".equals(suite)) {
            var hashes = JSON.createObjectNode();
            expected.properties().forEach(e -> hashes.set(Path.of(e.getKey()).getFileName().toString(), e.getValue()));
            check(sha.equals(hashes), "NFCorpus run inputs differ");
            check(run.required("strategies").valueStream().anyMatch(s -> s.asText().equals(strategy)),
                    "Unknown NFCorpus strategy");
            lines(path, "queryId", "strategy", strategy, this::capture);
            return;
        }
        check("rrf".equals(strategy), "Historical QA requires rrf");
        check(expected.valueStream().anyMatch(sha::equals), "Historical QA corpus differs");
        boolean hot = "hotpot".equals(suite);
        var stored = keyed(read(folder.resolve(hot ? "all-gold.json" : "gold.json")), hot ? "_id" : "id");
        check(stored.keySet().equals(gold.keySet()), "Historical sample IDs differ");
        var fields = hot ? List.of("question", "answer", "supporting_facts") : List.of("question", "isImpossible", "gold", "docId");
        for (String id : gold.keySet()) {
            for (String key : fields) {
                check(gold.get(id).required(key).equals(stored.get(id).get(key)), "Historical QA gold mismatch: " + id);
            }
        }
        lines(path, "id", null, null, this::capture);
        if (retry) {
            Set<String> failed = new HashSet<>();
            rows.forEach((id, row) -> {
                if (!row.path("history").path("error").asText("").isEmpty()) failed.add(id);
            });
            lines(folder.resolve("retry/results.jsonl"), "id", null, null, (id, attempt) -> {
                check(failed.remove(id), "Unexpected retry ID: " + id);
                ObjectNode observation = rows.get(id);
                observation.set("firstAttempt", observation.get("history"));
                observation.set("history", attempt);
            });
            check(failed.isEmpty(), "Missing retry results");
        }
    }
}
