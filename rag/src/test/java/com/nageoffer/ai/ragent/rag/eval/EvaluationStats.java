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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.DoubleSummaryStatistics;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static com.nageoffer.ai.ragent.rag.eval.EvaluationRun.JSON;

final class EvaluationStats {
    private EvaluationStats() {}

    private static void increment(ObjectNode counts, String key) {
        counts.put(key, counts.path(key).asInt() + 1);
    }

    private static void stats(ObjectNode out, String key, DoubleSummaryStatistics data) {
        var entry = out.putObject(key).put("n", data.getCount());
        if (data.getCount() == 0) entry.putNull("mean");
        else entry.put("mean", data.getAverage());
    }

    // Fixed denominators include failed requests, but only for tasks with applicable labels.
    private static List<String> fixedKeys(JsonNode meta) {
        String suite = meta.path("suite").asText();
        boolean hot = "hotpot".equals(suite);
        if (!hot && !"squad2".equals(suite)) return List.of();
        boolean history = "rag4pro-history".equals(meta.path("source").asText());
        var names = new ArrayList<>(hot
                ? List.of("bothArticles", "retrievedComplete", "retrievedRecall", "contextComplete", "contextRecall")
                : List.of("evidenceRetrieved", history ? "quotedGoldSpan" : "evidenceContext"));
        if (history || meta.path("config").hasNonNull("generator")) {
            names.addAll(List.of("answerEM", "answerF1"));
            names.addAll(hot ? List.of("spEM", "spF1", "jointEM", "jointF1", "citedComplete", "citedRecall")
                    : List.of("answered", "correctRefusal"));
        }
        if (history) names.addAll(List.of("draftEM", "draftF1"));
        return names;
    }

    private static boolean eligible(String metric, String split) {
        return switch (metric) {
            case "correctRefusal" -> "unanswerable".equals(split);
            case "answered", "evidenceRetrieved", "evidenceContext", "quotedGoldSpan" -> "answerable".equals(split);
            default -> true;
        };
    }

    static ObjectNode summarize(EvaluationRun run) {
        var result = JSON.createObjectNode().put("n", run.cases().size());
        var status = result.putObject("status");
        var issues = result.putObject("issues");
        var metrics = result.putObject("metrics");
        var fixed = result.putObject("fixed");
        Map<String, DoubleSummaryStatistics> values = new TreeMap<>();
        Map<String, Map<String, DoubleSummaryStatistics>> recall = new TreeMap<>();
        var stages = result.putObject("stages");
        for (int i = 0; i < run.scores().size(); i++) {
            var score = run.scores().get(i);
            increment(status, score.path("status").asText());
            score.path("issues").forEach(issue -> increment(issues, issue.asText()));
            score.path("metrics").properties().forEach(e -> {
                double value = e.getValue().asDouble(Double.NaN);
                if (!Double.isFinite(value) || value < 0 || value > 1.00000001) {
                    throw new IllegalArgumentException("Invalid metric: " + e);
                }
                values.computeIfAbsent(e.getKey(), x -> new DoubleSummaryStatistics()).accept(value);
            });
            for (var stage : score.path("trace").path("stages")) {
                String name = stage.path("stage").asText();
                var stats = stages.withObjectProperty(name);
                increment(stats.withObjectProperty("status"), stage.path("status").asText());
                if (!List.of("SUCCESS", "EMPTY_VERIFIED", "EMPTY").contains(stage.path("status").asText())) continue;
                if (stage.has("recallAll")) {
                    var sums = recall.computeIfAbsent(name, unused -> new TreeMap<>());
                    sums.computeIfAbsent("recallAll", unused -> new DoubleSummaryStatistics())
                            .accept(stage.get("recallAll").asDouble());
                    if (stage.has("recallAtK")) {
                        var qrels = run.cases().get(i).path("qrels");
                        long relevant = qrels.valueStream().filter(v -> v.asInt() > 0).count();
                        for (int k : List.of(5, 20)) {
                            long hit = stage.path("docs").valueStream().limit(k)
                                    .filter(doc -> qrels.path(doc.asText()).asInt() > 0).count();
                            sums.computeIfAbsent("recall@" + k, unused -> new DoubleSummaryStatistics())
                                    .accept((double) hit / relevant);
                        }
                    }
                }
                if (stage.has("quoteHits")) {
                    int total = run.cases().get(i).path("requiredEvidence").size();
                    if (total > 0) {
                        increment(stats, "labeled");
                        if (stage.get("quoteHits").size() == total) increment(stats, "complete");
                    }
                }
            }
        }
        values.forEach((k, v) -> stats(metrics, k, v));
        recall.forEach((stage, sums) -> sums.forEach((key, sum) -> stats((ObjectNode) stages.get(stage), key, sum)));
        for (var name : fixedKeys(run.meta())) {
            stats(fixed, name, run.scores().stream().filter(s -> eligible(name, s.path("split").asText()))
                    .mapToDouble(s -> s.path("metrics").path(name).asDouble(0)).summaryStatistics());
        }
        result.put("ok", status.path("OK").asInt());
        var runtime = result.putObject("runtime");
        long[] latencies = run.scores().stream().map(s -> s.path("trace").path("latencyMs"))
                .filter(JsonNode::isNumber).mapToLong(JsonNode::asLong).sorted().toArray();
        runtime.put("latencySamples", latencies.length);
        if (latencies.length > 0) {
            runtime.put("p50Ms", latencies[(latencies.length - 1) / 2]);
            runtime.put("p95Ms", latencies[(int) Math.ceil(latencies.length * .95) - 1]);
        }
        run.scores().stream().map(s -> s.path("trace").path("contextChars")).filter(JsonNode::isNumber)
                .mapToInt(JsonNode::asInt).average().ifPresent(x -> runtime.put("avgContextChars", x));
        for (var field : List.of("calls", "promptTokens", "completionTokens", "latencyMs")) {
            var counts = run.rows().values().stream().flatMap(r -> java.util.stream.Stream.of(
                    r.path("generation"), r.path("judge"))).filter(JsonNode::isObject).map(r -> r.path(field)).toList();
            String key = switch (field) {
                case "calls" -> "modelCalls";
                case "latencyMs" -> "modelLatencyMs";
                default -> field;
            };
            if ("rag4pro-history".equals(run.meta().path("source").asText())) runtime.putNull(key);
            else if (counts.stream().allMatch(JsonNode::isNumber)) runtime.put(key, counts.stream().mapToLong(JsonNode::asLong).sum());
            else runtime.putNull(key);
        }
        return result;
    }

    private record Pair(double a, double b) {
        double delta() { return b - a; }
    }

    static ObjectNode compare(EvaluationRun a, EvaluationRun b, Path out) throws IOException {
        if (!a.cohort().equals(b.cohort())) throw new IllegalArgumentException("Different cases, K or score contract");
        var result = JSON.createObjectNode().put("baseline", a.dir().getFileName().toString())
                .put("candidate", b.dir().getFileName().toString()).put("n", a.cases().size());
        var transitions = result.putObject("transitions");
        var paired = result.putObject("paired");
        Map<String, List<Pair>> data = new TreeMap<>();
        EvaluationRun.fresh(out);
        try (var writer = Files.newBufferedWriter(out.resolve("pairs.jsonl"))) {
            for (int i = 0; i < a.scores().size(); i++) {
                JsonNode x = a.scores().get(i), y = b.scores().get(i);
                String change = x.path("status").asText() + " -> " + y.path("status").asText();
                increment(transitions, change);
                var row = JSON.createObjectNode().put("id", x.path("id").asText()).put("transition", change);
                var delta = row.putObject("delta");
                if ("OK -> OK".equals(change)) {
                    for (var item : x.path("metrics").properties()) {
                        String key = item.getKey();
                        if (!y.path("metrics").hasNonNull(key)) continue;
                        var p = new Pair(item.getValue().asDouble(), y.path("metrics").get(key).asDouble());
                        delta.put(key, p.delta());
                        data.computeIfAbsent(key, unused -> new ArrayList<>()).add(p);
                    }
                }
                writer.write(row + "\n");
            }
        }
        data.forEach((key, pairs) -> {
            var item = paired.putObject(key).put("n", pairs.size())
                    .put("baseline", pairs.stream().mapToDouble(Pair::a).average().orElseThrow())
                    .put("candidate", pairs.stream().mapToDouble(Pair::b).average().orElseThrow())
                    .put("mean", pairs.stream().mapToDouble(Pair::delta).average().orElseThrow());
            for (var label : List.of("wins", "ties", "losses")) item.put(label, 0);
            pairs.forEach(p -> increment(item, p.delta() > 0 ? "wins" : p.delta() < 0 ? "losses" : "ties"));
            if (pairs.size() >= 2 && key.equals(a.meta().path("primaryMetric").asText())
                    && key.equals(b.meta().path("primaryMetric").asText())) {
                var random = new Random(42);
                double[] samples = new double[2000];
                for (int i = 0; i < samples.length; i++) {
                    for (int j = 0; j < pairs.size(); j++) samples[i] += pairs.get(random.nextInt(pairs.size())).delta();
                    samples[i] /= pairs.size();
                }
                Arrays.sort(samples);
                item.putArray("bootstrap95").add(samples[50]).add(samples[1949]);
            }
        });
        EvaluationRun.write(out.resolve("comparison.json"), result);
        return result;
    }
}
