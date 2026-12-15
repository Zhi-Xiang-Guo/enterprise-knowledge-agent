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

package com.nageoffer.ai.ragent.infra.rerank;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import com.nageoffer.ai.ragent.infra.model.ModelTarget;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayRerankClientTest {

    private static final float RRF_SCORE = 0.0476F;

    private final GatewayRerankClient client = new GatewayRerankClient(new OkHttpClient());
    private final AtomicReference<String> lastRequest = new AtomicReference<>();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Gateway 使用扁平 rerank 协议并读取顶层 results")
    void sendsFlatRequestAndParsesTopLevelResults() throws IOException {
        serve("{\"results\":["
                + "{\"index\":1,\"relevance_score\":0.91},"
                + "{\"index\":0,\"relevance_score\":0.24}]}");

        List<RetrievedChunk> result = client.rerank(
                "Java Agent", List.of(chunk("a"), chunk("b")), 2, target());

        JsonObject request = JsonParser.parseString(lastRequest.get()).getAsJsonObject();
        assertEquals("bge-reranker-v2-m3", request.get("model").getAsString());
        assertEquals("Java Agent", request.get("query").getAsString());
        assertEquals(2, request.getAsJsonArray("documents").size());
        assertEquals(2, request.get("top_n").getAsInt());
        assertTrue(request.get("return_documents").getAsBoolean());

        assertEquals(List.of("b", "a"), result.stream().map(RetrievedChunk::getId).toList());
        assertEquals(0.91F, result.get(0).getScore(), 1e-6F);
        assertEquals(0.91F, result.get(0).getRerankScore(), 1e-6F);
    }

    @Test
    @DisplayName("Gateway 未返回分数的结果按未出分处理")
    void zeroesItemsWithoutScores() throws IOException {
        serve("{\"results\":[{\"index\":0}]}");

        RetrievedChunk result = client.rerank("问题", List.of(chunk("a")), 1, target()).get(0);

        assertEquals(0F, result.getScore(), 1e-6F);
        assertNull(result.getRerankScore());
    }

    private void serve(String responseJson) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            try (InputStream input = exchange.getRequestBody()) {
                lastRequest.set(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            byte[] body = responseJson.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
    }

    private ModelTarget target() {
        AIModelProperties.ProviderConfig provider = new AIModelProperties.ProviderConfig();
        provider.setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        provider.setApiKey("test-key");
        provider.setEndpoints(Map.of("rerank", "/rerank"));

        AIModelProperties.ModelCandidate candidate = new AIModelProperties.ModelCandidate();
        candidate.setProvider("gateway");
        candidate.setModel("bge-reranker-v2-m3");
        return new ModelTarget("gateway-bge-reranker-v2-m3", candidate, provider, null);
    }

    private static RetrievedChunk chunk(String id) {
        return RetrievedChunk.builder().id(id).text("正文-" + id).score(RRF_SCORE).build();
    }
}
