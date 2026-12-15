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
import com.nageoffer.ai.ragent.rag.eval.OfflineRetrievalTest.Query;
import com.nageoffer.ai.ragent.rag.eval.OfflineRetrievalTest.Scope;
import com.nageoffer.ai.ragent.rag.eval.OfflineRetrievalTest.Source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Loads pinned data and projects it to a gold-free retrieval scope only after validating the entire cohort. */
final class JavaDataset {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final List<JsonNode> cases = new ArrayList<>();
    private final List<Source> corpus = new ArrayList<>();
    private final Map<String, List<Source>> paragraphs = new HashMap<>();
    private final ObjectNode version;

    private JavaDataset(ObjectNode version) {
        this.version = version;
    }

    JsonNode version() {
        return version;
    }

    List<JsonNode> cases() {
        return List.copyOf(cases);
    }

    static JavaDataset load(String suite, Path regressionRoot, Path publicRoot) throws IOException {
        JavaDataset data;
        if (suite.equals("core") || suite.equals("stress")) {
            Path file = regressionRoot.resolve("indexing-evaluation")
                    .resolve(suite.equals("core") ? "dataset.json" : "stress-dataset.json");
            data = custom(file);
        } else {
            Path lock = regressionRoot.resolve("offline-evaluation/public-lock.json");
            JsonNode entry = JSON.readTree(lock.toFile()).path(suite);
            check(entry.isObject(), "Unknown suite: " + suite);
            check(publicRoot != null, "Set RAG4PRO_EVAL to the rag4pro/evaluation directory");
            Path root = publicRoot.resolve("data");
            ObjectNode version = (ObjectNode) entry;
            for (var file : version.required("files").properties()) {
                verify(root.resolve(file.getKey()), file.getValue().asText());
            }
            data = new JavaDataset(version);
            Path folder = root.resolve("public-2026-11-26");
            switch (suite) {
                case "scifact" -> data.sciFact(root.resolve("scifact"));
                case "squad2" -> data.squad(root.resolve("squad-v2/dev-v2.0.json"), version.remove("ids"));
                case "nfcorpus" -> JavaDatasetParquet.nfCorpus(folder, data.corpus, data.cases);
                case "hotpot" -> JavaDatasetParquet.hotpot(folder, data.paragraphs, data.cases);
                default -> throw new IllegalArgumentException("Unsupported suite: " + suite);
            }
        }
        data.validate();
        return data;
    }

    List<Scope> scopes(List<JsonNode> selected, String mode, int k, boolean rerank) {
        check(!selected.isEmpty(), "No questions selected");
        check(k > 0, "K must be positive");
        Map<String, JsonNode> known = new HashMap<>();
        cases.forEach(c -> known.put(c.get("id").asText(), c));
        List<Query> queries = new ArrayList<>();
        for (JsonNode item : selected) {
            String id = item.required("id").asText();
            check(item.equals(known.remove(id)), "Unknown, modified or repeated query: " + id);
            queries.add(new Query(id, item.required("question").asText()));
        }
        // A query limit must never shrink the document pool or merge different QA questions' sources.
        if (paragraphs.isEmpty()) {
            return List.of(new Scope(mode, k, rerank, List.copyOf(corpus), List.copyOf(queries)));
        }
        return queries.stream().map(q -> new Scope(mode, k, rerank, paragraphs.get(q.id()), List.of(q))).toList();
    }

    private static JavaDataset custom(Path file) throws IOException {
        JsonNode input = JSON.readTree(file.toFile());
        ObjectNode version = JSON.createObjectNode();
        version.putObject("files").put(file.getFileName().toString(), EvaluationRun.hash(file));
        version.set("version", input.required("version"));
        version.put("documents", input.required("documents").size()).put("questions", input.required("cases").size())
                .put("split", "frozen");
        version.set("upstreamCommit", input.get("upstreamCommit"));
        JavaDataset dataset = new JavaDataset(version);
        for (JsonNode item : input.get("documents")) {
            Path path = file.getParent().resolve(item.required("path").asText()).normalize();
            check(path.startsWith(file.getParent().normalize()), "Source outside corpus: " + path);
            verify(path, item.required("sha256").asText());
            dataset.corpus.add(new Source(item.required("key").asText(), "", Files.readString(path)));
        }
        input.get("cases").forEach(dataset.cases::add);
        return dataset;
    }

    private void sciFact(Path root) throws IOException {
        try (var input = Files.newBufferedReader(root.resolve("corpus.jsonl"))) {
            String line;
            while ((line = input.readLine()) != null) {
                corpus.add(JSON.readValue(line, Source.class));
            }
        }
        try (var input = Files.newBufferedReader(root.resolve("test.jsonl"))) {
            String line;
            while ((line = input.readLine()) != null) {
                cases.add(JSON.readTree(line));
            }
        }
    }

    private void squad(Path path, JsonNode ids) throws IOException {
        Set<String> wanted = new HashSet<>();
        for (JsonNode id : ids) {
            check(wanted.add(id.asText()), "Duplicate SQuAD ID: " + id);
        }
        Map<String, JsonNode> questions = new HashMap<>();
        Set<String> pairs = new HashSet<>();
        for (JsonNode article : JSON.readTree(path.toFile()).required("data")) {
            String title = article.required("title").asText().replace('_', ' ');
            for (JsonNode para : article.required("paragraphs")) {
                String text = para.required("context").asText();
                for (JsonNode query : para.required("qas")) {
                    String id = query.required("id").asText();
                    if (!wanted.contains(id)) continue;
                    String docId = hash("evidence-rag-squad2-v2/" + text).substring(0, 20);
                    boolean impossible = query.required("is_impossible").asBoolean();
                    Set<String> answers = new TreeSet<>();
                    for (JsonNode answer : query.required("answers")) {
                        String span = answer.required("text").asText();
                        int start = text.offsetByCodePoints(0, answer.required("answer_start").asInt());
                        check(text.startsWith(span, start), "Bad answer offset: " + id);
                        answers.add(span);
                    }
                    check(answers.isEmpty() == impossible && pairs.add(docId + "/" + impossible),
                            "Invalid SQuAD pair: " + id);
                    ObjectNode item = JSON.createObjectNode().put("id", id).put("question", query.required("question").asText())
                            .put("docId", docId).put("split", impossible ? "unanswerable" : "answerable")
                            .put("isImpossible", impossible);
                    item.set("gold", JSON.valueToTree(answers));
                    check(questions.put(id, item) == null, "Repeated SQuAD ID: " + id);
                    paragraphs.put(id, List.of(new Source(docId, title, text)));
                }
            }
        }
        check(questions.keySet().equals(wanted), "Incomplete SQuAD selection");
        ids.forEach(id -> cases.add(questions.get(id.asText())));
    }

    private void validate() {
        check(!cases.isEmpty() && cases.size() == version.required("questions").asInt(), "Case count changed");
        Set<String> docs = new HashSet<>();
        for (Source source : corpus) {
            check(!source.id().isBlank() && docs.add(source.id()), "Invalid document ID: " + source.id());
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode item : cases) {
            String id = item.required("id").asText();
            check(!id.isBlank() && seen.add(id), "Empty or duplicate question ID: " + id);
            check(!item.required("question").asText().isBlank(), "Empty question: " + id);
            ((ObjectNode) item).putIfAbsent("split", version.required("split"));
            if (paragraphs.isEmpty()) {
                for (var rel : item.required("qrels").properties()) {
                    check(docs.contains(rel.getKey()), "Unknown document for " + id + ": " + rel.getKey());
                }
            } else {
                check(paragraphs.containsKey(id), "No candidate paragraphs: " + id);
            }
        }
        record Body(String title, String text) {}
        long count = paragraphs.isEmpty() ? docs.size() : paragraphs.values().stream().flatMap(List::stream)
                .map(p -> new Body(p.title(), p.text())).distinct().count();
        check(count == version.required("documents").asLong(), "Document count changed: " + count);
    }

    static void check(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    private static void verify(Path path, String expected) throws IOException {
        check(EvaluationRun.hash(path).equals(expected), "Corpus checksum mismatch: " + path);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String hash(String value) {
        return HexFormat.of().formatHex(sha256().digest(value.getBytes(UTF_8)));
    }
}
