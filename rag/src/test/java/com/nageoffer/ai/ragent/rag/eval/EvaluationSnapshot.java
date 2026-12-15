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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static com.nageoffer.ai.ragent.rag.eval.EvaluationRun.JSON;

/** Map stored service IDs back to the frozen corpus. Keep previous attempts for diagnosis. */
final class EvaluationSnapshot {
    static ObjectNode read(Path root, Path dir, JavaDataset data, List<JsonNode> selected, String mode) throws IOException {
        if (!Set.of("baseline", "parent-child", "sentence-window").contains(mode)) {
            throw new IllegalArgumentException("Unknown snapshot mode");
        }
        Path source = root.resolve(mode + ".jsonl"), mapping = root.resolve(mode + "-ingestion.json");
        JsonNode docs;
        if (Files.exists(mapping)) {
            var receipt = JSON.readTree(mapping.toFile());
            if (data.version().get("files").valueStream().noneMatch(receipt.required("datasetSha256")::equals)) {
                throw new IOException("Ingestion used a different dataset");
            }
            docs = receipt.required("mapping").required("documents");
        } else {
            mapping = root.resolve("mapping.json");
            docs = JSON.readTree(mapping.toFile()).required("documents");
        }
        var config = JSON.createObjectNode().put("mode", mode).put("mappingSha256", EvaluationRun.hash(mapping))
                .put("sourceSha256", EvaluationRun.hash(source));
        var ids = config.putObject("docIds");
        for (var doc : docs.properties()) {
            String id = doc.getValue().required("id").asText("");
            if (id.isBlank() || ids.has(id)) throw new IOException("Empty or duplicate document ID");
            ids.put(id, doc.getKey());
        }
        var known = new HashSet<String>();
        for (var c : data.cases()) {
            known.add(c.get("id").asText());
            if (c.get("qrels").properties().stream().anyMatch(e -> !docs.has(e.getKey()))) {
                throw new IOException("Missing labeled document");
            }
        }
        var observed = new LinkedHashMap<String, JsonNode>();
        try (var reader = Files.newBufferedReader(source)) {
            String line;
            while ((line = reader.readLine()) != null) {
                var row = (ObjectNode) JSON.readTree(line);
                String id = row.required("id").asText();
                if (!known.contains(id) || !mode.equals(row.path("mode").asText())) throw new IOException("Wrong ID or mode");
                var prior = observed.put(id, row);
                if (prior != null) row.set("previous", prior);
            }
        }
        try (var writer = EvaluationRun.responses(EvaluationRun.fresh(dir))) {
            for (var c : selected) {
                var row = observed.get(c.get("id").asText());
                if (row != null) writer.write(row + "\n");
            }
        }
        return config;
    }
}
