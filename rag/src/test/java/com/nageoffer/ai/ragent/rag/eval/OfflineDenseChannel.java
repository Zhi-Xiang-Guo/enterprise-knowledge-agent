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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelType;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Exact cosine search for small offline datasets. Production fusion consumes both original rankings. */
final class OfflineDenseChannel implements SearchChannel {
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String model;
    private final URI endpoint;
    private final List<KnowledgeChunkDO> rows;
    private final List<double[]> vectors = new ArrayList<>();

    OfflineDenseChannel(Map<String, KnowledgeChunkDO> data, String model, int port) {
        if (port < 1 || port > 65535 || model.isBlank() || model.contains("cloud")) {
            throw new IllegalArgumentException("Use a local embedding model and a valid port");
        }
        this.model = model;
        endpoint = URI.create("http://127.0.0.1:" + port + "/api/embed");
        rows = data.values().stream().filter(row -> !"PARENT".equals(row.getChunkType())).toList();
        for (int i = 0; i < rows.size(); i += 16) {
            vectors.addAll(embed(rows.subList(i, Math.min(rows.size(), i + 16)).stream()
                    .map(KnowledgeChunkDO::getEmbeddingText).toList()));
        }
    }

    private List<double[]> embed(List<String> input) {
        try {
            var body = json.writeValueAsBytes(Map.of("model", model, "input", input, "truncate", false));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IOException("Embedding HTTP " + response.statusCode());
            var result = new ArrayList<double[]>();
            for (var row : json.readTree(response.body()).required("embeddings")) {
                double[] v = json.treeToValue(row, double[].class);
                double norm = Math.sqrt(dot(v, v));
                if (!(norm > 0) || !Double.isFinite(norm)) throw new IOException("Invalid embedding");
                for (int i = 0; i < v.length; i++) v[i] /= norm;
                result.add(v);
            }
            if (input.size() != result.size()) throw new IOException("Embedding count mismatch");
            return result;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static double dot(double[] a, double[] b) {
        if (a.length != b.length) throw new IllegalArgumentException("Embedding dimensions differ");
        double total = 0;
        for (int i = 0; i < a.length; i++) total += a[i] * b[i];
        return total;
    }

    public String getName() { return "OfflineCosine"; }
    public boolean isEnabled(SearchContext context) { return true; }
    public SearchChannelType getType() { return SearchChannelType.VECTOR; }

    public SearchChannelResult search(SearchContext context) {
        long start = System.nanoTime();
        var query = embed(List.of(context.getMainQuestion())).get(0);
        var hits = new ArrayList<RetrievedChunk>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            hits.add(RetrievedChunk.builder().id(row.getId()).docId(row.getDocId())
                    .collectionName(OfflineKeywordIndex.COLLECTION).chunkIndex(row.getChunkIndex())
                    .text(row.getContent()).score((float) dot(query, vectors.get(i))).build());
        }
        return SearchChannelResult.builder().channelName(getName()).channelType(getType())
                .chunks(hits.stream().sorted(Comparator.comparing(RetrievedChunk::getScore).reversed())
                        .limit(context.getBudget().recallBudget()).toList())
                .latencyMs((System.nanoTime() - start) / 1_000_000).build();
    }
}
