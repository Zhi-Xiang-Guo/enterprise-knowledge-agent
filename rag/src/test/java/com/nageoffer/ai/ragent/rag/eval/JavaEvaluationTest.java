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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.nageoffer.ai.ragent.rag.eval.EvaluationRun.JSON;
import static com.nageoffer.ai.ragent.rag.eval.EvaluationRun.fresh;

/** Maven entry point. No subprocesses. Retrieval, generation and scoring have distinct input contracts. */
@EnabledIfSystemProperty(named = "eval.action", matches = ".+")
class JavaEvaluationTest {
    private static final Path ROOT = Path.of("../resources/regression").toAbsolutePath().normalize();
    private static final Path HOME = ROOT.resolve("offline-evaluation");
    private final int port = Integer.parseInt(option("port", "11434"));
    private final List<Path> runs = new ArrayList<>();
    private boolean healthy = true;

    private static String option(String key, String fallback) {
        return System.getProperty("eval." + key, fallback);
    }

    private static boolean flag(String key, boolean fallback) {
        String value = option(key, String.valueOf(fallback));
        if (!Set.of("true", "false").contains(value)) throw new IllegalArgumentException("Invalid eval." + key);
        return Boolean.parseBoolean(value);
    }

    private static Path input(String key) {
        String value = option(key, "");
        if (value.isBlank()) throw new IllegalArgumentException("Missing -Deval." + key);
        return HOME.resolve(value);
    }

    @Test
    void execute() throws Exception {
        String action = option("action", "demo");
        Path out = fresh(HOME.resolve(option("out", "artifacts/java-" + Instant.now().toEpochMilli())));
        String suite = option("suite", "stress");
        switch (action) {
            case "demo", "full" -> {
                for (String s : List.of("stress", "core")) {
                    var data = load(s);
                    var base = local(out.resolve(s), s, data, "STANDARD", 10, true, null);
                    var parent = local(out.resolve(s + "-pc"), s, data, "PARENT_CHILD", 10, true, null);
                    var window = local(out.resolve(s + "-sw"), s, data, "SENTENCE_WINDOW", 10, true, null);
                    EvaluationStats.compare(base, parent, out.resolve(s + "-compare"));
                    EvaluationStats.compare(base, window, out.resolve(s + "-window"));
                    var small = local(out.resolve(s + "-k3"), s, data, "STANDARD", 3, true, null);
                    var compact = local(out.resolve(s + "-pc-k3"), s, data, "PARENT_CHILD", 3, true, null);
                    EvaluationStats.compare(small, compact, out.resolve(s + "-k3-compare"));
                    var capped = local(out.resolve(s + "-pc-doc3"), s, data, "PARENT_CHILD_DOC3", 10, true, null);
                    EvaluationStats.compare(parent, capped, out.resolve(s + "-context-compare"));
                    if ("stress".equals(s)) {
                        var plain = local(out.resolve("stress-bm25"), s, data, "STANDARD", 10, false, null);
                        EvaluationStats.compare(base, plain, out.resolve("stress-rerank-check"));
                        local(out.resolve("stress-k20"), s, data, "STANDARD", 20, true, null);
                    }
                }
                if (action.equals("full")) {
                    for (String s : List.of("scifact", "nfcorpus", "hotpot", "squad2")) {
                        local(out.resolve(s), s, load(s), "DOCUMENT", defaultK(s), true, null);
                    }
                }
            }
            case "local" -> local(out.resolve(suiteName(suite)), suite, load(suite),
                    option("mode", custom(suite) ? "STANDARD" : "DOCUMENT"),
                    Integer.parseInt(option("k", String.valueOf(defaultK(suite)))),
                    flag("rerank", true), option("embedding", null));
            case "history" -> history(out.resolve(suiteName(suite)), suite);
            case "snapshot" -> {
                if (!custom(suite)) throw new IllegalArgumentException("Snapshot requires core or stress");
                var data = load(suite);
                var selected = select(data.cases());
                var dir = out.resolve(suite);
                var cfg = EvaluationSnapshot.read(input("input"), dir, data, selected, option("mode", "baseline"));
                record(dir, meta(suite, data, "ragent-snapshot", 10, cfg), selected);
            }
            case "replay", "generate", "judge" -> derive(out.resolve("result"), action);
            case "compare" -> {
                var a = EvaluationRun.load(input("a"));
                var b = EvaluationRun.load(input("b"));
                EvaluationStats.compare(a, b, out.resolve("paired"));
                runs.add(a.dir());
                runs.add(b.dir());
            }
            case "report" -> {
                for (String source : option("input", "").split(",")) {
                    if (source.isBlank()) throw new IllegalArgumentException("Missing -Deval.input");
                    Path dir = HOME.resolve(source);
                    if (Files.isRegularFile(dir.resolve("run.json"))) runs.add(dir);
                    else try (var files = Files.list(dir)) {
                        var found = files.filter(p -> Files.isRegularFile(p.resolve("run.json"))).sorted().toList();
                        if (found.isEmpty()) throw new IllegalArgumentException("No run in " + dir);
                        runs.addAll(found);
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unknown eval.action=" + action);
        }
        var report = new EvaluationReport();
        for (var dir : runs.stream().distinct().toList()) report.add(EvaluationRun.load(dir));
        report.write(out);
        System.out.println("RAG report: " + out.resolve("index.html"));
        if (!healthy && flag("strict", true)) throw new IllegalStateException("Failed cases; inspect failures.jsonl");
    }

    private static boolean custom(String suite) {
        return suite.equals("core") || suite.equals("stress");
    }

    private static int defaultK(String suite) {
        return Set.of("hotpot", "squad2").contains(suite) ? 8 : 10;
    }

    private static String suiteName(String suite) {
        if (!Set.of("core", "stress", "scifact", "nfcorpus", "hotpot", "squad2").contains(suite)) {
            throw new IllegalArgumentException("Unknown suite: " + suite);
        }
        return suite;
    }

    private static Path publicRoot() {
        var path = System.getenv("RAG4PRO_EVAL");
        return path == null ? null : Path.of(path);
    }

    private static JavaDataset load(String suite) throws IOException {
        return JavaDataset.load(suiteName(suite), ROOT, publicRoot());
    }

    private static List<JsonNode> select(List<JsonNode> cases) {
        String requested = option("ids", null);
        int limit = Integer.parseInt(option("limit", String.valueOf(cases.size())));
        if (limit <= 0) throw new IllegalArgumentException("Expected positive eval.limit");
        if (requested == null) return cases.stream().limit(limit).toList();
        if (option("limit", null) != null) throw new IllegalArgumentException("Choose ids or limit");
        Set<String> ids = Set.of(requested.split(",", -1));
        var selected = cases.stream().filter(c -> ids.contains(c.get("id").asText())).toList();
        if (ids.size() != selected.size()) throw new IllegalArgumentException("Unknown question IDs");
        return selected;
    }

    private static ObjectNode meta(String suite, JavaDataset data, String source, int k, ObjectNode config) {
        var meta = JSON.createObjectNode().put("suite", suite).put("source", source).put("k", k);
        meta.set("version", data.version());
        meta.set("config", config);
        meta.put("gain", custom(suite) ? "2**grade-1" : defaultK(suite) == 10 ? "linear" : null);
        meta.put("primaryMetric", custom(suite) ? "allEvidence" : defaultK(suite) == 10 ? "ndcg@" + k
                : source.equals("rag4pro-history") ? "answerF1" : suite.equals("hotpot") ? "contextComplete" : "evidenceContext");
        return meta;
    }

    private EvaluationRun record(Path dir, ObjectNode meta, List<JsonNode> selected) throws IOException {
        var code = meta.putObject("code").put("java", System.getProperty("java.version"));
        var sources = code.putObject("files");
        Path base = Path.of("src/test/java/com/nageoffer/ai/ragent/rag/eval");
        try (var stream = Files.list(base)) {
            for (var source : stream.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                sources.put(source.getFileName().toString(), EvaluationRun.hash(source));
            }
        }
        var run = EvaluationRun.finish(dir, meta, selected);
        runs.add(dir);
        healthy &= run.healthy();
        return run;
    }

    private EvaluationRun local(Path dir, String suite, JavaDataset data, String mode, int k,
                                boolean rerank, String embedding) throws Exception {
        if (k < 1 || k > 20) throw new IllegalArgumentException("K must be in [1,20]");
        if (custom(suite) ? !Set.of("STANDARD", "PARENT_CHILD", "PARENT_CHILD_DOC3", "SENTENCE_WINDOW").contains(mode)
                : !"DOCUMENT".equals(mode)) throw new IllegalArgumentException("Invalid mode for " + suite);
        var selected = select(data.cases());
        var scopes = data.scopes(selected, mode, k, rerank);
        var cfg = JSON.createObjectNode().put("mode", mode).put("topK", k).put("recallBudget", 20)
                .put("candidateLimit", rerank ? 20 : k).put("contextChars", 8192).put("rerank", rerank)
                .put("vector", embedding != null).put("engine", "Lucene 9.12.3 BM25")
                .put("analyzer", custom(suite) ? "CJKAnalyzer" : "EnglishAnalyzer")
                .put("storage", "in-memory").put("queryRewrite", false).put("scopes", scopes.size());
        if (embedding != null) cfg.put("embeddingModel", embedding).put("engine", "BM25 + cosine + RRF");
        if (custom(suite)) {
            var chunks = cfg.putObject("chunking").put("maxChars", 512).put("overlap", 64);
            if (mode.startsWith("PARENT_CHILD")) chunks.put("parentMax", 2048).put("childMax", 384);
            if ("PARENT_CHILD_DOC3".equals(mode)) cfg.put("contextDocumentLimit", 3);
            if ("SENTENCE_WINDOW".equals(mode)) chunks.removeAll().put("radius", 2).put("maxSentenceChars", 384);
        }
        var bridge = new OfflineRetrievalTest();
        try (var writer = EvaluationRun.responses(fresh(dir))) {
            for (var scope : scopes) bridge.runScope(scope, writer, embedding, port);
        }
        if (scopes.size() == 1) {
            var first = EvaluationRun.readLines(dir.resolve(EvaluationRun.ROWS)).values().iterator().next();
            cfg.set("searchable", first.get("searchable"));
            cfg.set("parents", first.get("parents"));
        }
        return record(dir, meta(suite, data, "ragent-java", k, cfg), selected);
    }

    private void history(Path dir, String suite) throws IOException {
        if (custom(suite)) throw new IllegalArgumentException("History requires a public suite");
        var data = load(suite);
        ObjectNode cfg;
        try (var writer = EvaluationRun.responses(fresh(dir))) {
            cfg = JavaHistory.importRows(publicRoot(), ROOT, suite, data.cases(),
                    option("profile", suite.equals("scifact") ? "baseline" : "local"),
                    option("strategy", "rrf"), flag("retry", false), writer);
        }
        record(dir, meta(suite, data, "rag4pro-history", defaultK(suite), cfg), data.cases());
    }

    static List<String> facts(JsonNode gold, String reference) {
        if (reference.isBlank()) return List.of();
        var facts = new ArrayList<String>();
        gold.path("requiredFacts").forEach(f -> facts.add(f.asText()));
        if (!facts.isEmpty()) return facts;
        if (gold.path("split").asText().equals("stress")) {
            // Two independently checkable conditions, not the boilerplate introducing the procedure.
            var parts = reference.split("，且|，两个条件");
            if (parts.length == 3) return List.of(parts[0], parts[1]);
        }
        if (gold.has("referenceAnswer")) return java.util.Arrays.stream(reference.split("；"))
                .map(String::strip).filter(s -> !s.isBlank()).distinct().toList();
        return List.of(reference);
    }

    private void derive(Path dir, String action) throws IOException {
        var previous = EvaluationRun.load(input("input"));
        var selected = select(previous.cases());
        var meta = previous.derived(action);
        boolean generate = action.equals("generate"), evaluate = action.equals("judge");
        if (!generate && !evaluate) {
            fresh(dir);
            if (selected.size() != previous.cases().size()) throw new IllegalArgumentException("Replay uses all IDs");
            Files.copy(previous.dir().resolve(EvaluationRun.ROWS), dir.resolve(EvaluationRun.ROWS));
            record(dir, meta, selected);
            return;
        }
        String suite = meta.path("suite").asText(), model = option("model", "qwen3:4b");
        if (!custom(suite) && defaultK(suite) != 8) throw new IllegalArgumentException("No answer labels");
        if (!(generate ? "ragent-java" : "ragent-java+ollama").equals(meta.path("source").asText())) {
            throw new IllegalArgumentException("Generate from retrieval, judge from generated responses");
        }
        var config = (ObjectNode) meta.required("config");
        if (generate) {
            config.putObject("generator").put("model", model);
            meta.put("source", "ragent-java+ollama");
            meta.put("primaryMetric", custom(suite) ? "answerCheckProxy" : "answerF1");
        } else {
            config.put("judgeModel", model);
            meta.put("primaryMetric", "completeness");
        }
        JavaJudge client = new JavaJudge(port, model);
        try (var writer = EvaluationRun.responses(fresh(dir))) {
            for (var gold : selected) {
                String id = gold.get("id").asText(), question = gold.get("question").asText();
                JsonNode raw = previous.rows().get(id);
                if (raw == null) continue;
                var row = (ObjectNode) raw.deepCopy();
                var oldScore = previous.scores().get(previous.cases().indexOf(gold));
                if ("OK".equals(oldScore.path("status").asText())) {
                    String context = row.required("response").required("finalContext").asText();
                    if (generate) row.set("generation", client.generate(suite, question, context));
                    else {
                        String reference = EvaluationReport.reference(gold);
                        String answer = row.required("generation").required("answer").asText();
                        row.set("judge", client.judge(question, context, answer, reference, facts(gold, reference)));
                    }
                }
                writer.write(row + "\n");
                writer.flush();
            }
        }
        record(dir, meta, selected);
    }
}
