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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.nageoffer.ai.ragent.rag.eval.EvaluationRun.JSON;

/** Produce the standalone HTML and the admin import payload from the same verified observations. */
final class EvaluationReport {
    private final Map<String, ObjectNode> groups = new LinkedHashMap<>();

    void add(EvaluationRun run) throws IOException {
        String key = JavaDataset.hash(run.cohort().toString());
        var meta = run.meta();
        var group = groups.computeIfAbsent(key, unused -> {
            var g = JSON.createObjectNode().put("key", key);
            copy(meta, g, "suite", "k", "contract");
            g.set("gain", meta.get("gain"));
            var version = meta.required("version");
            g.put("split", version.path("split").asText());
            g.set("version", version.get("version"));
            g.set("documents", version.get("documents"));
            var cases = g.putArray("cases");
            for (var gold : run.cases()) {
                var item = cases.addObject();
                copy(gold, item, "id", "question", "split");
                var quotes = item.putArray("quotes");
                gold.path("requiredEvidence").forEach(e -> quotes.add(e.path("quote").asText()));
                for (var fact : gold.path("supporting_facts")) {
                    String title = fact.get(0).asText();
                    int index = fact.get(1).asInt();
                    for (var doc : gold.path("sources")) {
                        if (title.equals(doc.path("title").asText())) {
                            quotes.add(title + " [" + index + "] " + doc.path("sentences").path(index).asText());
                        }
                    }
                }
                String reference = reference(gold);
                item.put("gold", reference.isBlank() ? "应拒答" : reference);
            }
            g.putArray("runs");
            return g;
        });
        var item = group.withArray("runs").addObject().put("name", run.dir().getParent().getFileName()
                        + "/" + run.dir().getFileName())
                .put("sha", EvaluationRun.hash(run.dir().resolve("run.json")))
                .put("source", meta.required("source").asText()).put("created", meta.path("createdUtc").asText())
                .put("primary", meta.path("primaryMetric").asText());
        var config = item.putObject("config");
        copy(meta.get("config"), config, "mode", "rerank", "engine", "vector", "queryRewrite", "recallBudget",
                "candidateLimit", "contextChars", "searchable", "parents", "profile", "strategy", "retry",
                "embeddingModel", "judgeModel", "storage", "scopes", "analyzer", "contextDocumentLimit");
        copy(meta.path("config").path("generator"), config, "model");
        copy(EvaluationStats.summarize(run), item, "metrics", "fixed", "runtime");
        var rows = item.putArray("rows");
        for (int i = 0; i < run.cases().size(); i++) {
            var gold = run.cases().get(i);
            var score = run.scores().get(i);
            var raw = run.rows().getOrDefault(gold.get("id").asText(), JSON.createObjectNode());
            var row = rows.addObject();
            copy(score, row, "id", "status", "issues", "metrics");
            if (score.has("error")) row.put("error", score.path("status").asText());
            var trace = score.path("trace");
            copy(trace, row, "missingDocs", "evidenceItems", "attempts", "answerStatus", "ranking");
            if (trace.has("citedFacts")) row.set("cited", trace.get("citedFacts"));
            var response = raw.path("response");
            if (response.hasNonNull("finalContext")) row.set("context", response.get("finalContext"));
            var units = row.putArray("units");
            for (var unit : response.path("contextUnits")) {
                units.add(unit.path("hitChunkIds") + " → " + unit.path("chunk").path("id").asText()
                        + " · " + unit.path("status").asText());
            }
            JsonNode prediction = raw.has("generation") ? raw.get("generation") : raw.path("history");
            if (prediction.isMissingNode()) prediction = response;
            copy(prediction, row, "answer", "draft");
            if (prediction.hasNonNull("output")) row.set("answer", prediction.get("output"));
            copy(raw, row, "judge");
            var stages = row.putArray("stages");
            for (var stage : trace.path("stages")) {
                var target = stages.addObject().put("name", stage.path("stage").asText())
                        .put("sub", stage.path("sub").asInt()).put("n", stage.path("chunks").asInt())
                        .put("hits", stage.path("status").asText());
                if (!List.of("SUCCESS", "EMPTY", "EMPTY_VERIFIED").contains(target.get("hits").asText())) continue;
                if (stage.has("quoteHits") && !gold.path("requiredEvidence").isEmpty()) {
                    hits(target, stage.path("quoteHits").size(), gold.path("requiredEvidence").size());
                } else if (stage.has("supportHits")) {
                    var unique = new java.util.HashSet<JsonNode>();
                    gold.path("supporting_facts").forEach(unique::add);
                    hits(target, stage.path("supportHits").size(), unique.size());
                } else if (stage.has("spanHit")) {
                    hits(target, stage.path("spanHit").asBoolean() ? 1 : 0, 1);
                } else if (stage.has("recallAll")) {
                    target.put("hits", stage.path("relevant").size() + " 篇").set("rate", stage.get("recallAll"));
                }
            }
        }
    }

    private static void hits(ObjectNode stage, int found, int total) {
        stage.put("hits", found + "/" + total);
        if (total > 0) stage.put("rate", (double) found / total);
    }

    static String reference(JsonNode gold) {
        if (!gold.path("answerable").asBoolean(true) || gold.path("isImpossible").asBoolean()) return "";
        if (gold.has("answer")) return gold.get("answer").asText();
        if (gold.has("referenceAnswer")) return gold.get("referenceAnswer").asText();
        if (gold.has("gold")) {
            List<String> answers = new ArrayList<>();
            gold.get("gold").forEach(a -> answers.add(a.asText()));
            return String.join(" / ", answers);
        }
        return gold.path("qrels").properties().stream().filter(e -> e.getValue().asInt() > 0)
                .map(e -> e.getKey() + " (" + e.getValue().asInt() + ")").collect(Collectors.joining(" "));
    }

    private static void copy(JsonNode source, ObjectNode target, String... keys) {
        for (String key : keys) if (source.hasNonNull(key)) target.set(key, source.get(key));
    }

    void write(Path dir) throws IOException {
        if (groups.isEmpty()) throw new IllegalArgumentException("No runs");
        var report = JSON.createObjectNode().put("format", "ragent-evaluation/1");
        var data = report.putArray("groups");
        groups.values().forEach(data::add);
        JSON.writeValue(dir.resolve("report.json").toFile(), report);
        JavaHtmlReport.write(dir.resolve("index.html"), report);
    }
}
