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
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Data contract for a single treatment. The last file written, run.json, is its completion marker. */
record EvaluationRun(Path dir, ObjectNode meta, List<JsonNode> cases, Map<String, JsonNode> rows,
                     List<JsonNode> scores) {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String CASES = "cases.jsonl", ROWS = "responses.jsonl.gz", SCORES = "scores.jsonl";
    static final int CONTRACT = 2;

    static String hash(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Path fresh(Path path) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        return Files.createDirectory(path);
    }

    static void write(Path path, JsonNode value) throws IOException {
        Files.writeString(path, value.toPrettyString() + "\n", CREATE_NEW);
    }

    static BufferedWriter responses(Path path) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(path.resolve(ROWS), CREATE_NEW)), UTF_8));
    }

    static Map<String, JsonNode> readLines(Path file) throws IOException {
        var result = new LinkedHashMap<String, JsonNode>();
        try (var stream = Files.newInputStream(file);
             var in = new BufferedReader(new InputStreamReader(file.endsWith(ROWS)
                     ? new GZIPInputStream(stream) : stream, UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                var row = JSON.readTree(line);
                String id = row.path("id").asText("");
                if (id.isBlank() || result.put(id, row) != null) throw new IOException("Bad/duplicate ID in " + file);
            }
        }
        return result;
    }

    static EvaluationRun load(Path dir) throws IOException {
        ObjectNode meta = (ObjectNode) JSON.readTree(dir.resolve("run.json").toFile());
        for (String name : List.of(CASES, ROWS, SCORES)) {
            if (!hash(dir.resolve(name)).equals(meta.path("sha256").path(name).asText())) {
                throw new IOException("Run digest mismatch: " + dir.resolve(name));
            }
        }
        var cases = readLines(dir.resolve(CASES));
        var scores = readLines(dir.resolve(SCORES));
        var rows = readLines(dir.resolve(ROWS));
        if (!JSON.valueToTree(cases.keySet()).equals(meta.path("ids"))
                || !List.copyOf(cases.keySet()).equals(List.copyOf(scores.keySet()))
                || !cases.keySet().containsAll(rows.keySet())) throw new IOException("Mismatched IDs: " + dir);
        return new EvaluationRun(dir, meta, List.copyOf(cases.values()), rows, List.copyOf(scores.values()));
    }

    static EvaluationRun finish(Path dir, ObjectNode meta, List<JsonNode> cases) throws IOException {
        var rows = readLines(dir.resolve(ROWS));
        var scores = new ArrayList<JsonNode>();
        var ids = new java.util.LinkedHashSet<String>();
        String suite = meta.required("suite").asText();
        int k = meta.required("k").asInt();
        if (cases.isEmpty()) throw new IllegalArgumentException("Empty cohort");
        try (var gold = Files.newBufferedWriter(dir.resolve(CASES), CREATE_NEW);
             var out = Files.newBufferedWriter(dir.resolve(SCORES), CREATE_NEW);
             var failed = Files.newBufferedWriter(dir.resolve("failures.jsonl"), CREATE_NEW)) {
            for (var c : cases) {
                String id = c.required("id").asText();
                if (id.isBlank() || !ids.add(id)) throw new IOException("Invalid ID: " + id);
                JsonNode row = rows.get(id);
                ObjectNode score = JavaScoring.score(suite, k, c, row, meta.path("config").get("docIds"));
                if (row != null && row.has("judge") && score.path("status").asText().equals("OK")) {
                    JsonNode judge = row.get("judge");
                    if (Set.of("SUCCESS", "REFUSED").contains(judge.path("status").asText())) {
                        ((ObjectNode) score.get("metrics")).setAll((ObjectNode) judge.required("metrics"));
                    } else {
                        score.put("status", "JUDGE_ERROR").put("error", judge.path("error").asText("Judge failed"));
                    }
                }
                scores.add(score);
                gold.write(c + "\n");
                out.write(score + "\n");
                if (!score.path("status").asText().equals("OK") || !score.path("issues").isEmpty()) {
                    failed.write(score + "\n");
                }
            }
        }
        if (!ids.containsAll(rows.keySet())) throw new IOException("Observation outside cohort");
        meta.put("contract", CONTRACT).put("createdUtc", Instant.now().toString()).set("ids", JSON.valueToTree(ids));
        var files = meta.putObject("sha256");
        for (String name : List.of(CASES, ROWS, SCORES)) files.put(name, hash(dir.resolve(name)));
        var run = new EvaluationRun(dir, meta, cases, rows, scores);
        var summary = EvaluationStats.summarize(run);
        write(dir.resolve("summary.json"), summary);
        write(dir.resolve("run.json"), meta);
        System.out.println("RAG evaluation " + dir + " " + summary.get("status") + " " + summary.get("metrics"));
        return run;
    }

    ObjectNode derived(String action) throws IOException {
        var next = meta.deepCopy();
        next.putObject("parent").put("action", action).put("sha256", hash(dir.resolve("run.json")));
        return next;
    }

    ObjectNode cohort() {
        ObjectNode result = JSON.createObjectNode();
        for (String key : List.of("suite", "version", "contract", "gain", "k", "ids")) result.set(key, meta.get(key));
        result.set("cases", meta.required("sha256").required(CASES));
        return result;
    }

    boolean healthy() {
        return scores.stream().allMatch(s -> "OK".equals(s.path("status").asText()));
    }
}
