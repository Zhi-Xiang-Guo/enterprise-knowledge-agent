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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.util.HtmlUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * One independent evaluation per planned query. Invalid input and outages are
 * not zero-hit retrievals. Ranking metrics are defined on unique documents,
 * evidence checks on text, and QA metrics on the actual answer and citations.
 */
final class JavaScoring {
    private static final Pattern TAG = Pattern.compile("</?[A-Za-z][^>]*>");
    private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern REFUSAL = Pattern.compile(
            "信息不足|不足以回答|未包含|没有关于.{0,30}(信息|说明)|未.{0,12}(提供|说明|提及|检索|找到|制定)"
                    + "|没有.{0,12}(信息|说明|提供|规定)|无法.{0,8}(确定|得知|回答|推断)|不清楚|不能.{0,6}(确定|推断)");
    private static final Set<String> OK_STAGES = Set.of("SUCCESS", "EMPTY", "EMPTY_VERIFIED");
    private static final Set<String> OK_ANSWERS = Set.of("SUCCESS", "NO_CONTEXT", "NOT_REQUESTED");

    private final ObjectNode result = JsonNodeFactory.instance.objectNode();
    private final ObjectNode metrics = result.putObject("metrics");
    private final ObjectNode trace = result.putObject("trace");
    private final ArrayNode issues = result.putArray("issues");
    private final String suite;
    private final int k;
    private final JsonNode gold;
    private final JsonNode docIds;
    private final boolean custom;
    private final boolean beir;
    private final Map<String, Integer> grades = new LinkedHashMap<>();
    private final Set<String> relevant = new LinkedHashSet<>();
    private final Map<ChunkKey, String> knownIds = new HashMap<>();

    private record ChunkKey(String collection, String id) {
        static ChunkKey of(JsonNode chunk) {
            return new ChunkKey(chunk.path("collectionName").asText(null), chunk.path("chunkId").asText(null));
        }
    }

    private JavaScoring(String suite, int k, JsonNode gold, JsonNode docIds) {
        this.suite = suite;
        this.k = k;
        this.gold = gold;
        this.docIds = docIds;
        this.custom = "core".equals(suite) || "stress".equals(suite);
        this.beir = "scifact".equals(suite) || "nfcorpus".equals(suite);
        for (String key : List.of("id", "question", "split")) result.set(key, gold.get(key));
        result.put("status", "OK");
    }

    static ObjectNode score(String suite, int k, JsonNode gold, JsonNode row) {
        return score(suite, k, gold, row, null);
    }

    static ObjectNode score(String suite, int k, JsonNode gold, JsonNode row, JsonNode docIds) {
        var scorer = new JavaScoring(suite, k, gold, docIds);
        try {
            scorer.evaluate(row);
        } catch (IllegalArgumentException ex) {
            scorer.metrics.removeAll();
            scorer.fail("INVALID", ex.getMessage());
        }
        return scorer.result;
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    static JsonNode array(JsonNode node, String key) {
        check(node.path(key).isArray(), "Expected array: " + key);
        return node.get(key);
    }

    static String text(JsonNode node, String key) {
        check(node.path(key).isTextual(), "Expected string: " + key);
        return node.get(key).asText();
    }

    private void fail(String status, String error) {
        result.put("status", status).put("error", error);
    }

    private void evaluate(JsonNode row) {
        check(k > 0, "K must be positive");
        check(custom || beir || "hotpot".equals(suite) || "squad2".equals(suite), "Unsupported suite");
        if (row == null || row.isNull() || row.isMissingNode() || row.isEmpty()) {
            fail("MISSING", "Missing observation");
            return;
        }
        if (row.has("id")) check(row.get("id").equals(gold.required("id")), "Unexpected question ID");
        if (custom || beir) {
            JsonNode qrels = gold.required("qrels");
            check(qrels.isObject(), "Expected document judgments");
            for (var entry : qrels.properties()) {
                JsonNode grade = entry.getValue();
                String id = entry.getKey();
                check(!id.isBlank() && grade.isIntegralNumber() && grade.canConvertToInt()
                        && grade.intValue() >= 0 && grade.intValue() <= 3, "Invalid document judgment");
                grades.put(id, grade.intValue());
                if (grade.intValue() > 0) relevant.add(id);
            }
        }
        if (row.has("history")) {
            history(row);
            return;
        }
        if (!row.path("error").asText("").isEmpty()) {
            fail("ERROR", row.get("error").asText());
            return;
        }

        JsonNode response = row.required("response");
        JsonNode groups = array(response, "subQuestionResults");
        check(!groups.isEmpty() && (custom || groups.size() == 1), "Unexpected subquestion count");
        for (JsonNode group : groups) {
            for (JsonNode chunk : array(group, "rankedChunks")) {
                if (chunk.hasNonNull("chunkId") && chunk.hasNonNull("docId")) {
                    knownIds.put(ChunkKey.of(chunk), chunk.get("docId").asText());
                }
            }
        }

        List<List<String>> ranks = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        ArrayNode stages = trace.putArray("stages");
        ArrayNode rankings = trace.putArray("perSubQuestion");
        for (int i = 0; i < groups.size(); i++) {
            JsonNode group = groups.get(i);
            String status = text(group, "status");
            if (!"SUCCESS".equals(status)) errors.add("subQuestion:" + i + ":" + status);
            for (JsonNode stage : group.path("stages")) {
                stageTrace(stages.addObject(), i, stage, row.path("verifiedEmpty").asBoolean(), errors);
            }
            List<String> rank = documents(group.get("rankedChunks"));
            ranks.add(rank);
            rank.forEach(rankings.addArray()::add);
        }
        trace.set("latencyMs", response.get("latencyMs"));
        String context = response.path("finalContext").asText("");
        trace.put("contextChars", context.codePointCount(0, context.length()));
        trace.set("answerStatus", response.get("answerStatus"));
        trace.put("attempts", Math.max(1, row.path("attempts").size()));
        if (!errors.isEmpty()) {
            fail("DEGRADED", String.join(", ", errors));
            return;
        }

        JsonNode generation = row.hasNonNull("generation") ? row.get("generation") : null;
        if (generation != null) {
            trace.set("answerStatus", generation.required("status"));
            trace.set("generationMs", generation.get("latencyMs"));
        }
        if (!OK_ANSWERS.contains(trace.path("answerStatus").asText())) {
            fail("ANSWER_ERROR", generation == null ? "Answer failed" : generation.path("error").asText("Answer failed"));
            generation = null;
        }
        if (ranks.size() == 1 && gold.has("qrels")) ranking(ranks.get(0));
        if (custom) {
            custom(response, generation, ranks);
        } else if (beir) {
            if (issues.valueStream().anyMatch(v -> "retrieval:no_relevant_doc".equals(v.asText()))) retrievalLoss(stages);
        } else {
            qa(JavaScoringQa.local(suite, gold, response, generation));
        }
    }

    private void history(JsonNode row) {
        JsonNode history = row.required("history");
        trace.put("attempts", row.has("firstAttempt") ? 2 : 1);
        trace.set("latencyMs", history.get("latencyMs"));
        if (!history.path("error").asText("").isEmpty()) {
            fail("ERROR", history.get("error").asText());
        } else if (beir) {
            var unique = new LinkedHashSet<String>();
            for (JsonNode doc : array(history, "ranking")) {
                check(doc.isTextual() && !doc.asText().isBlank(), "Invalid document ID");
                unique.add(doc.asText());
            }
            ranking(List.copyOf(unique));
        } else {
            check("hotpot".equals(suite) ? history.has("answer") && history.has("citedFacts")
                    : history.has("output"), "Missing historical answer or citations");
            qa(history);
        }
    }

    private void qa(JsonNode row) {
        if ("hotpot".equals(suite)) JavaScoringQa.hotpot(gold, row, metrics, trace, issues);
        else JavaScoringQa.squad(gold, row, metrics, issues);
    }

    private String key(JsonNode chunk) {
        String id = chunk.path("docId").asText(null);
        if (id == null || id.isEmpty()) id = knownIds.get(ChunkKey.of(chunk));
        if (id == null) return "unmapped-chunk:" + ChunkKey.of(chunk);
        return docIds == null || docIds.isEmpty() ? id : docIds.path(id).asText("unmapped-doc:" + id);
    }

    private List<String> documents(JsonNode chunks) {
        Set<String> rank = new LinkedHashSet<>();
        for (JsonNode chunk : chunks) rank.add(key(chunk));
        return List.copyOf(rank);
    }

    private double discountedGain(int grade, int rank) {
        int gain = beir ? grade : (1 << grade) - 1;
        return gain / (Math.log(rank + 1) / Math.log(2));
    }

    /** AP@K divides by all positive judgments. The macro average of these per-query APs is MAP@K. */
    private void ranking(List<String> docs) {
        List<String> prefix = docs.subList(0, Math.min(k, docs.size()));
        prefix.forEach(trace.putArray("ranking")::add);
        prefix.stream().filter(doc -> !grades.containsKey(doc)).forEach(trace.putArray("unjudged")::add);
        relevant.stream().filter(doc -> !prefix.contains(doc)).forEach(trace.putArray("missingDocs")::add);
        if (relevant.isEmpty()) return;

        int hits = 0;
        double rr = 0, accumulatedPrecision = 0, dcg = 0, ideal = 0;
        for (int i = 0; i < prefix.size(); i++) {
            int grade = grades.getOrDefault(prefix.get(i), 0);
            int rank = i + 1;
            if (grade > 0) {
                if (hits == 0) rr = 1.0 / rank;
                hits++;
                accumulatedPrecision += (double) hits / rank;
                dcg += discountedGain(grade, rank);
            }
        }
        List<Integer> best = grades.values().stream().sorted(Comparator.reverseOrder()).limit(k).toList();
        for (int i = 0; i < best.size(); i++) ideal += discountedGain(best.get(i), i + 1);
        metrics.put("precision@" + k, (double) hits / k);
        metrics.put("recall@" + k, (double) hits / relevant.size());
        metrics.put("f1@" + k, 2.0 * hits / (k + (double) relevant.size()));
        metrics.put("mrr@" + k, rr);
        metrics.put("map@" + k, accumulatedPrecision / relevant.size());
        metrics.put("ndcg@" + k, dcg / ideal);
        if (hits == 0) issues.add("retrieval:no_relevant_doc");
    }

    private void stageTrace(ObjectNode item, int sub, JsonNode stage, boolean verifiedEmpty, List<String> errors) {
        JsonNode chunks = array(stage, "rankedChunks");
        String name = text(stage, "stage");
        String status = text(stage, "status");
        if (verifiedEmpty && "channel:KEYWORD".equals(name) && "EMPTY_OR_DEGRADED".equals(status)
                && chunks.isEmpty()) status = "EMPTY_VERIFIED";
        if ("post:Rerank".equals(name) && !chunks.isEmpty()) {
            boolean scored = false;
            for (JsonNode chunk : chunks) scored |= chunk.hasNonNull("rerankScore");
            if (!scored) status = "UNSCORED";
        }
        if (!OK_STAGES.contains(status)) errors.add(name + ":" + status);
        List<String> docs = documents(chunks);
        item.put("sub", sub).put("stage", name).put("status", status).put("chunks", chunks.size());
        item.set("latencyMs", stage.get("latencyMs"));
        docs.forEach(item.putArray("docs")::add);
        if (!relevant.isEmpty()) {
            var hits = item.putArray("relevant");
            docs.stream().filter(relevant::contains).sorted().forEach(hits::add);
            item.put("recallAll", (double) hits.size() / relevant.size());
            if (!"post:Deduplication".equals(name)) {
                long topHits = docs.stream().limit(k).filter(relevant::contains).count();
                item.put("recallAtK", (double) topHits / relevant.size());
            }
        }
        if (custom) {
            var byDoc = new HashMap<String, List<String>>();
            for (JsonNode chunk : chunks) {
                byDoc.computeIfAbsent(key(chunk), ignored -> new ArrayList<>()).add(norm(chunk.path("text").asText("")));
            }
            ArrayNode hits = item.putArray("quoteHits");
            JsonNode evidence = array(gold, "requiredEvidence");
            for (int i = 0; i < evidence.size(); i++) {
                JsonNode e = evidence.get(i);
                String quote = norm(text(e, "quote"));
                List<String> bodies = byDoc.getOrDefault(text(e, "docKey"), List.of());
                if (bodies.stream().anyMatch(body -> body.contains(quote))) hits.add(i);
            }
        } else if ("hotpot".equals(suite)) {
            JavaScoringQa.supportHits(item, gold, chunks);
        } else if ("squad2".equals(suite) && !array(gold, "gold").isEmpty()) {
            item.put("spanHit", JavaScoringQa.spanHit(chunks, gold.get("gold")));
        }
    }

    private void retrievalLoss(ArrayNode stages) {
        boolean seen = false;
        for (JsonNode stage : stages) {
            String name = stage.path("stage").asText();
            if (!stage.path("relevant").isEmpty()) seen = true;
            else if (seen && !name.startsWith("channel:")) {
                issues.add("retrieval:lost_at:" + name);
                break;
            }
        }
    }

    private void custom(JsonNode response, JsonNode generation, List<List<String>> ranks) {
        if (!relevant.isEmpty()) {
            Set<String> seen = new HashSet<>();
            for (List<String> rank : ranks) rank.stream().limit(k).forEach(seen::add);
            seen.retainAll(relevant);
            metrics.put("unionRecall@" + k, (double) seen.size() / relevant.size());
            if (ranks.size() > 1) {
                Set<String> missing = new TreeSet<>(relevant);
                missing.removeAll(seen);
                missing.forEach(trace.putArray("missingDocs")::add);
                if (seen.isEmpty()) issues.add("retrieval:no_relevant_doc");
            }
        }
        String rendered = norm(text(response, "finalContext"));
        Map<String, StringBuilder> byDoc = new HashMap<>();
        int truncated = 0;
        for (JsonNode unit : array(response, "contextUnits")) {
            JsonNode chunk = unit.required("chunk");
            byDoc.computeIfAbsent(key(chunk), ignored -> new StringBuilder()).append(chunk.path("text").asText("")).append('\n');
            if (unit.path("status").asText().contains("TRUNCATED")) truncated++;
        }
        trace.put("truncatedUnits", truncated);
        ArrayNode items = trace.putArray("evidenceItems");
        int hits = 0;
        for (JsonNode evidence : array(gold, "requiredEvidence")) {
            String quote = norm(text(evidence, "quote"));
            check(!quote.isEmpty(), "Empty evidence");
            StringBuilder source = byDoc.get(text(evidence, "docKey"));
            boolean hit = source != null && norm(source.toString()).contains(quote) && rendered.contains(quote);
            if (hit) hits++;
            else quoteLoss(items.size(), ranks.size());
            items.add(hit);
        }
        if (!items.isEmpty()) {
            metrics.put("allEvidence", hits == items.size() ? 1 : 0);
            metrics.put("evidenceCoverage", (double) hits / items.size());
        }
        if (generation != null || Set.of("SUCCESS", "NO_CONTEXT").contains(response.path("answerStatus").asText())) {
            answerProxy(response, generation);
        }
    }

    private static String norm(String value) {
        String body = TAG.matcher(HtmlUtils.htmlUnescape(value)).replaceAll("");
        return NON_ALNUM.matcher(body).replaceAll("").toLowerCase(Locale.ROOT);
    }

    private void quoteLoss(int index, int groups) {
        List<String> transitions = new ArrayList<>();
        JsonNode stages = trace.get("stages");
        boolean ever = false;
        for (int sub = 0; sub < groups; sub++) {
            boolean seen = false;
            for (JsonNode stage : stages) {
                if (stage.get("sub").asInt() != sub) continue;
                String name = text(stage, "stage");
                if (stage.get("quoteHits").valueStream().anyMatch(hit -> hit.asInt() == index)) {
                    seen = true;
                    ever = true;
                } else if (seen && !name.startsWith("channel:")) {
                    transitions.add(name);
                    break;
                }
            }
        }
        String prefix = "quote[" + index + "]:";
        if (!transitions.isEmpty()) issues.add(prefix + "lost_at:" + String.join(",", transitions));
        else if (ever) issues.add(prefix + "context_miss");
        else issues.add(prefix + (stages.isEmpty() ? "no_snapshot" : "no_exact_chunk"));
    }

    private void answerProxy(JsonNode response, JsonNode generation) {
        String answer = generation == null ? response.path("answer").asText("") : text(generation, "answer");
        boolean refused = generation == null
                ? "NO_CONTEXT".equals(response.path("answerStatus").asText()) || REFUSAL.matcher(answer).find()
                : generation.required("refused").asBoolean();
        boolean passed;
        if (gold.required("answerable").asBoolean()) {
            metrics.put("answeredProxy", refused ? 0 : 1);
            if (refused) issues.add("answer:false_refusal_proxy");
            JsonNode checks = gold.path("answerChecks");
            if (checks.isEmpty()) return;
            passed = true;
            for (JsonNode regex : checks) {
                if (!Pattern.compile(regex.asText(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(answer).find()) {
                    passed = false;
                    break;
                }
            }
        } else {
            metrics.put("correctRefusalProxy", refused ? 1 : 0);
            passed = refused;
        }
        metrics.put("answerCheckProxy", passed ? 1 : 0);
        if (!passed) issues.add("answer:proxy_miss");
    }
}
