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

package com.nageoffer.ai.ragent.agent.tool;

import java.text.Normalizer;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 按字段 BM25 加权求和；倒排召回后只给候选打分，无网络依赖。 */
public final class AgentToolSearchIndex {
    private static final Pattern WORDS = Pattern.compile("[a-z0-9]+|[\\p{IsHan}]+");
    private static final Set<String> STOP_WORDS = Set.of("查询", "工具", "帮我", "一下", "请问", "可以", "数据", "the", "tool");
    private static final double K1 = 1.2, B = 0.75;
    private final Map<String, Document> documents;
    private final Map<String, Set<String>> postings;
    private final Map<ToolSearchDocument.Field, Map<String, Integer>> frequencies;
    private final Map<ToolSearchDocument.Field, Double> averages;

    public AgentToolSearchIndex(AgentToolDefinitionCatalog catalog, Map<String, String> keywords) {
        Map<String, Document> docs = new LinkedHashMap<>();
        Map<String, Set<String>> inverted = new HashMap<>();
        Map<ToolSearchDocument.Field, Map<String, Integer>> df = new EnumMap<>(ToolSearchDocument.Field.class);
        Map<ToolSearchDocument.Field, Integer> lengths = new EnumMap<>(ToolSearchDocument.Field.class);
        for (var entry : catalog.entries().values()) {
            ToolSearchDocument document = ToolSearchDocument.from(entry, keywords.getOrDefault(entry.binding().toolId(), ""));
            Map<ToolSearchDocument.Field, FieldTerms> fields = new EnumMap<>(ToolSearchDocument.Field.class);
            document.fields().forEach((field, text) -> {
                List<String> terms = tokens(text);
                Map<String, Integer> tf = new HashMap<>();
                terms.forEach(term -> tf.merge(term, 1, Integer::sum));
                tf.keySet().forEach(term -> {
                    inverted.computeIfAbsent(term, ignored -> new LinkedHashSet<>()).add(document.toolId());
                    df.computeIfAbsent(field, ignored -> new HashMap<>()).merge(term, 1, Integer::sum);
                });
                lengths.merge(field, terms.size(), Integer::sum);
                fields.put(field, new FieldTerms(Map.copyOf(tf), terms.size()));
            });
            docs.put(document.toolId(), new Document(document.toolId(), Map.copyOf(fields)));
        }
        documents = Collections.unmodifiableMap(docs);
        Map<String, Set<String>> frozen = new HashMap<>();
        inverted.forEach((term, ids) -> frozen.put(term, Set.copyOf(ids)));
        postings = Map.copyOf(frozen);
        Map<ToolSearchDocument.Field, Map<String, Integer>> frozenDf = new EnumMap<>(ToolSearchDocument.Field.class);
        df.forEach((field, terms) -> frozenDf.put(field, Map.copyOf(terms)));
        frequencies = Map.copyOf(frozenDf);
        Map<ToolSearchDocument.Field, Double> avg = new EnumMap<>(ToolSearchDocument.Field.class);
        lengths.forEach((field, length) -> avg.put(field, Math.max(1.0, (double) length / Math.max(1, docs.size()))));
        averages = Map.copyOf(avg);
    }

    public List<SearchHit> search(String query, int limit) { return search(query, limit, id -> true); }

    public List<SearchHit> search(String query, int limit, Predicate<String> allowed) {
        Set<String> terms = new LinkedHashSet<>(tokens(query));
        return candidates(terms).stream().filter(allowed)
                .map(id -> new SearchHit(id, score(documents.get(id), terms)))
                .filter(hit -> hit.score() > 0)
                .sorted(Comparator.comparingDouble(SearchHit::score).reversed().thenComparing(SearchHit::toolId))
                .limit(limit).toList();
    }

    int candidateCount(String query) { return candidates(new HashSet<>(tokens(query))).size(); }

    private Set<String> candidates(Set<String> terms) {
        Set<String> result = new HashSet<>();
        terms.forEach(term -> result.addAll(postings.getOrDefault(term, Set.of())));
        return result;
    }

    private double score(Document doc, Set<String> terms) {
        double score = 0;
        for (var field : doc.fields().entrySet()) {
            for (String term : terms) {
                int tf = field.getValue().tf().getOrDefault(term, 0);
                if (tf == 0) continue;
                int df = frequencies.get(field.getKey()).getOrDefault(term, 0);
                double idf = Math.log(1 + (documents.size() - df + 0.5) / (df + 0.5));
                double norm = tf + K1 * (1 - B + B * field.getValue().length() / averages.get(field.getKey()));
                score += field.getKey().boost * idf * tf * (K1 + 1) / norm;
            }
        }
        return score;
    }

    static String normalize(String text) {
        return Normalizer.normalize(Objects.toString(text, ""), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
    }

    private static List<String> tokens(String text) {
        String normalized = normalize(Objects.toString(text, "").replaceAll("([a-z0-9])([A-Z])", "$1 $2"));
        List<String> result = new ArrayList<>();
        Matcher matcher = WORDS.matcher(normalized);
        while (matcher.find()) {
            String word = matcher.group();
            if (word.codePoints().allMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)) {
                int[] points = word.codePoints().toArray();
                if (points.length == 1) result.add(word);
                else for (int i = 0; i < points.length - 1; i++) result.add(new String(points, i, 2));
            } else {
                // 轻量处理 tools/issues 等常见复数，保留原词保证准确检索。
                result.add(word);
                if (word.length() > 3 && word.endsWith("s") && !word.endsWith("ss")) result.add(word.substring(0, word.length() - 1));
            }
        }
        result.removeAll(STOP_WORDS);
        return result;
    }

    private record FieldTerms(Map<String, Integer> tf, int length) { }
    private record Document(String toolId, Map<ToolSearchDocument.Field, FieldTerms> fields) { }
    public record SearchHit(String toolId, double score) { }
}
