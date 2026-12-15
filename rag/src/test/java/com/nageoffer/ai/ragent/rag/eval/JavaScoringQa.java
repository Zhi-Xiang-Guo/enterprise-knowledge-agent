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

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static com.nageoffer.ai.ragent.rag.eval.JavaScoring.array;
import static com.nageoffer.ai.ragent.rag.eval.JavaScoring.check;
import static com.nageoffer.ai.ragent.rag.eval.JavaScoring.text;

/** Short-answer, citation, and refusal metrics. No model calls or knowledge of the ranking formula. */
final class JavaScoringQa {
    private static final Pattern PUNCTUATION = Pattern.compile("\\p{Punct}");
    private static final Pattern ARTICLES = Pattern.compile("(?U)\\b(a|an|the)\\b");
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final Pattern CITATION = Pattern.compile("(D\\d+)\\.(\\d+)");
    private static final Set<String> SPECIAL = Set.of("yes", "no", "noanswer");

    private JavaScoringQa() {}

    private static String normalized(String s) {
        String stripped = PUNCTUATION.matcher(s.toLowerCase(Locale.ROOT)).replaceAll("");
        return SPACE.matcher(ARTICLES.matcher(stripped).replaceAll(" ")).replaceAll(" ").trim();
    }

    private static boolean containsAnswer(String s, JsonNode choices) {
        String corpus = " " + normalized(s) + " ";
        for (JsonNode a : choices) {
            String answer = normalized(a.asText());
            if (!answer.isEmpty() && corpus.contains(" " + answer + " ")) return true;
        }
        return false;
    }

    static boolean spanHit(JsonNode chunks, JsonNode choices) {
        for (JsonNode chunk : chunks) {
            if (containsAnswer(text(chunk, "text"), choices)) return true;
        }
        return false;
    }

    private static double harmonic(double p, double r) {
        return p + r == 0 ? 0 : 2 * p * r / (p + r);
    }

    private record Match(int exact, double f1, double precision, double recall) {
        void save(ObjectNode metrics, String prefix) {
            metrics.put(prefix + "EM", exact).put(prefix + "F1", f1);
        }
    }

    /** Token multiset overlap. Repeated predictions cannot earn extra credit for a single gold token. */
    private static Match match(String prediction, String reference, boolean hotpot) {
        String pred = normalized(prediction);
        String gold = normalized(reference);
        int exact = pred.equals(gold) ? 1 : 0;
        if (hotpot && exact == 0 && (SPECIAL.contains(pred) || SPECIAL.contains(gold))) {
            return new Match(0, 0, 0, 0);
        }
        if (pred.isEmpty() || gold.isEmpty()) return new Match(exact, hotpot ? 0 : exact, 0, 0);
        String[] tokens = pred.split(" ");
        String[] expected = gold.split(" ");
        var remaining = new HashMap<String, Integer>();
        for (String s : expected) remaining.merge(s, 1, Integer::sum);
        int hits = 0;
        for (String s : tokens) {
            if (remaining.getOrDefault(s, 0) > 0) {
                remaining.merge(s, -1, Integer::sum);
                hits++;
            }
        }
        double p = (double) hits / tokens.length, r = (double) hits / expected.length;
        return new Match(exact, harmonic(p, r), p, r);
    }

    private static void best(ObjectNode metrics, String name, String prediction, JsonNode choices) {
        if (choices.isEmpty()) {
            match(prediction, "", false).save(metrics, name);
            return;
        }
        int exact = 0;
        double f1 = 0;
        for (JsonNode answer : choices) {
            Match result = match(prediction, answer.asText(), false);
            exact = Math.max(exact, result.exact);
            f1 = Math.max(f1, result.f1);
        }
        metrics.put(name + "EM", exact).put(name + "F1", f1);
    }

    private record Fact(String title, int sentence) implements Comparable<Fact> {
        @Override
        public int compareTo(Fact other) {
            int cmp = title.compareTo(other.title);
            return cmp == 0 ? Integer.compare(sentence, other.sentence) : cmp;
        }
    }

    private static Set<Fact> facts(JsonNode pairs) {
        Set<Fact> result = new TreeSet<>();
        for (JsonNode pair : pairs) {
            check(pair.isArray() && pair.size() == 2 && pair.get(0).isTextual() && pair.get(1).isIntegralNumber(),
                    "Expected a title and a sentence index");
            result.add(new Fact(pair.get(0).asText(), pair.get(1).intValue()));
        }
        return result;
    }

    private static void saveFacts(ObjectNode target, String key, Collection<Fact> facts) {
        ArrayNode pairs = target.putArray(key);
        for (Fact fact : facts) pairs.addArray().add(fact.title).add(fact.sentence);
    }

    private static JsonNode source(JsonNode gold, JsonNode chunk) {
        return gold.required("sources").required(text(chunk, "docId"));
    }

    /** A sentence in a different source or cut from the actual prompt body is not a context hit. */
    private static Set<Fact> found(JsonNode gold, JsonNode chunks, String rendered) {
        Set<Fact> result = new TreeSet<>();
        String prompt = rendered == null ? null : SPACE.matcher(rendered).replaceAll("");
        for (JsonNode chunk : chunks) {
            JsonNode doc = source(gold, chunk);
            String body = SPACE.matcher(text(chunk, "text")).replaceAll("");
            JsonNode sentences = array(doc, "sentences");
            for (int i = 0; i < sentences.size(); i++) {
                String s = SPACE.matcher(sentences.get(i).asText()).replaceAll("");
                if (!s.isEmpty() && body.contains(s) && (prompt == null || prompt.contains(s))) {
                    result.add(new Fact(text(doc, "title"), i));
                }
            }
        }
        return result;
    }

    static void supportHits(ObjectNode stage, JsonNode gold, JsonNode chunks) {
        Set<Fact> hits = found(gold, chunks, null);
        hits.retainAll(facts(array(gold, "supporting_facts")));
        saveFacts(stage, "supportHits", hits);
    }

    private static Set<Fact> citations(JsonNode gold, JsonNode labels, Set<Fact> context, String rendered) {
        Set<Fact> result = new TreeSet<>();
        for (JsonNode node : labels) {
            String label = node.asText();
            var match = CITATION.matcher(label);
            if (match.matches() && gold.path("sources").has(match.group(1)) && rendered.contains("[" + label + "]")) {
                String title = text(gold.path("sources").get(match.group(1)), "title");
                try {
                    var fact = new Fact(title, Integer.parseInt(match.group(2)));
                    if (context.contains(fact)) {
                        result.add(fact);
                        continue;
                    }
                } catch (NumberFormatException ignored) {
                    // An out-of-range label counts as an invented citation.
                }
            }
            result.add(new Fact("INVALID:" + label, -1));
        }
        return result;
    }

    /** Adapt local snapshots to the same QA fields that are available in recorded historical responses. */
    static JsonNode local(String suite, JsonNode gold, JsonNode response, JsonNode generation) {
        JsonNode chunks = array(response.required("subQuestionResults").required(0), "rankedChunks");
        ArrayNode units = JsonNodeFactory.instance.arrayNode();
        for (JsonNode unit : array(response, "contextUnits")) units.add(unit.required("chunk"));
        String rendered = text(response, "finalContext");
        ObjectNode row = JsonNodeFactory.instance.objectNode();
        if ("hotpot".equals(suite)) {
            ArrayNode titles = row.putArray("retrievedTitles");
            for (JsonNode chunk : chunks) titles.add(text(source(gold, chunk), "title"));
            Set<Fact> context = found(gold, units, rendered);
            saveFacts(row, "retrievedFacts", found(gold, chunks, null));
            saveFacts(row, "contextFacts", context);
            if (generation != null) {
                row.put("answer", text(generation, "answer"));
                saveFacts(row, "citedFacts", citations(gold, array(generation, "citations"), context, rendered));
            }
        } else {
            String doc = text(gold, "docId");
            for (JsonNode group : List.of(chunks, units)) {
                for (JsonNode c : group) check(doc.equals(text(c, "docId")), "Wrong SQuAD paragraph");
            }
            JsonNode choices = array(gold, "gold");
            row.set("isImpossible", gold.required("isImpossible"));
            row.put("evidenceRetrieved", spanHit(chunks, choices));
            row.put("evidenceContext", containsAnswer(rendered, choices));
            if (generation != null) {
                row.put("output", text(generation, "answer"));
                row.set("refused", generation.required("refused"));
            }
        }
        return row;
    }

    static void hotpot(JsonNode gold, JsonNode row, ObjectNode metrics, ObjectNode trace, ArrayNode issues) {
        Set<Fact> expected = facts(array(gold, "supporting_facts"));
        check(!expected.isEmpty(), "No supporting facts");
        for (String stage : List.of("retrieved", "context", "cited")) {
            if (!row.has(stage + "Facts")) continue;
            Set<Fact> missing = new TreeSet<>(expected);
            missing.removeAll(facts(array(row, stage + "Facts")));
            saveFacts(trace, stage + "Missing", missing);
            metrics.put(stage + "Complete", missing.isEmpty() ? 1 : 0);
            metrics.put(stage + "Recall", (double) (expected.size() - missing.size()) / expected.size());
        }
        if (row.has("retrievedTitles")) {
            Set<String> titles = new HashSet<>();
            for (JsonNode title : array(row, "retrievedTitles")) titles.add(title.asText());
            metrics.put("bothArticles", expected.stream().allMatch(f -> titles.contains(f.title)) ? 1 : 0);
        }
        if (metrics.required("retrievedComplete").asInt() == 0) issues.add("retrieval:incomplete_support");
        else if (metrics.required("contextComplete").asInt() == 0) issues.add("context:incomplete_support");
        if (!row.has("answer")) return;
        Set<Fact> cited = facts(array(row, "citedFacts"));
        saveFacts(trace, "citedFacts", cited);
        Match answer = match(text(row, "answer"), text(gold, "answer"), true);
        answer.save(metrics, "answer");
        double hits = cited.stream().filter(expected::contains).count();
        double p = cited.isEmpty() ? 0 : hits / cited.size(), r = hits / expected.size();
        int exact = cited.equals(expected) ? 1 : 0;
        metrics.put("spEM", exact).put("spF1", harmonic(p, r));
        metrics.put("jointEM", answer.exact * exact).put("jointF1", harmonic(p * answer.precision, r * answer.recall));
        if (row.has("draft")) match(text(row, "draft"), text(gold, "answer"), true).save(metrics, "draft");
        if (exact == 0) issues.add("citations:mismatch");
        if (answer.exact == 0) issues.add("answer:em_miss");
    }

    static void squad(JsonNode gold, JsonNode row, ObjectNode metrics, ArrayNode issues) {
        check(gold.required("isImpossible").isBoolean() && gold.get("isImpossible").equals(row.required("isImpossible")),
                "Answerability mismatch");
        boolean impossible = gold.get("isImpossible").asBoolean();
        if (!impossible) {
            for (String field : List.of("evidenceRetrieved", "evidenceContext", "quotedGoldSpan")) {
                if (!row.has(field)) continue;
                boolean hit = row.get(field).asBoolean();
                metrics.put(field, hit ? 1 : 0);
                if (!hit) issues.add(switch (field) {
                    case "evidenceRetrieved" -> "retrieval:span_miss";
                    case "evidenceContext" -> "context:span_miss";
                    default -> "citations:span_miss";
                });
            }
        }
        if (!row.has("output")) return;
        String answer = text(row, "output");
        check(row.required("refused").isBoolean(), "Missing refusal decision");
        boolean refused = row.get("refused").asBoolean();
        check(refused == answer.isBlank(), "Inconsistent refusal decision");
        JsonNode choices = array(gold, "gold");
        best(metrics, "answer", answer, choices);
        if (row.has("draft")) best(metrics, "draft", text(row, "draft"), choices);
        if (impossible) {
            metrics.put("correctRefusal", refused ? 1 : 0);
            if (!refused) issues.add("answer:should_refuse");
        } else {
            metrics.put("answered", refused ? 0 : 1);
            if (refused) issues.add("answer:false_refusal");
            else if (metrics.get("answerEM").asInt() == 0) issues.add("answer:em_miss");
        }
    }
}
