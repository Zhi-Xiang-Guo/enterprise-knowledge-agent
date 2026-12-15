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

package com.nageoffer.ai.ragent.agent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;

/** 后端直连搜索 API。请求地址和凭据只能来自服务端配置，模型只提供搜索参数。 */
@Component
@ConditionalOnAgentEngine
public class YouComWebSearchClient implements WebSearchClient {
    static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_SNIPPET_CHARS = 1200;
    private final WebSearchProperties properties;
    private final OkHttpClient httpClient;
    private final ObjectMapper mapper;
    private final Semaphore permits;

    public YouComWebSearchClient(WebSearchProperties properties,
                                 @Qualifier("syncHttpClient") OkHttpClient httpClient,
                                 ObjectMapper mapper) {
        this.properties = properties;
        this.httpClient = httpClient;
        this.mapper = mapper;
        this.permits = new Semaphore(Math.max(1, properties.getMaxConcurrentRequests()));
    }

    @Override
    public boolean isAvailable() {
        return properties.isEnabled() && StringUtils.hasText(properties.getApiKey());
    }

    @Override
    public Mono<List<SearchResult>> search(String query, int count, String freshness) {
        return Mono.defer(() -> {
            if (!isAvailable()) {
                return Mono.error(new SearchException("联网搜索未启用或未配置凭据"));
            }
            if (!permits.tryAcquire()) {
                return Mono.error(new SearchException("联网搜索繁忙，请稍后重试"));
            }
            return request(query, count, freshness).doFinally(ignored -> permits.release());
        });
    }

    private Mono<List<SearchResult>> request(String query, int count, String freshness) {
        return Mono.create(sink -> {
            HttpUrl endpoint = HttpUrl.parse(properties.getApiUrl());
            if (endpoint == null || !endpoint.username().isEmpty() || !endpoint.password().isEmpty()) {
                sink.error(new SearchException("联网搜索服务配置无效"));
                return;
            }
            HttpUrl.Builder url = endpoint.newBuilder()
                    .setQueryParameter("query", query)
                    .setQueryParameter("count", Integer.toString(count));
            if (freshness != null) {
                url.setQueryParameter("freshness", freshness);
            }
            OkHttpClient client = httpClient.newBuilder()
                    .callTimeout(Duration.ofSeconds(Math.max(1, Math.min(60, properties.getTimeoutSeconds()))))
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .build();
            Request request = new Request.Builder().url(url.build())
                    .header("X-API-Key", properties.getApiKey())
                    .header("Accept", "application/json").get().build();
            Call call = client.newCall(request);
            sink.onCancel(call::cancel);
            call.enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException error) {
                    sink.error(new SearchException("联网搜索请求失败或超时，请稍后重试"));
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try (response) {
                        if (!response.isSuccessful()) {
                            sink.error(new SearchException(response.code() == 429
                                    ? "联网搜索服务限流，请稍后重试" : "联网搜索服务暂不可用，请稍后重试"));
                            return;
                        }
                        if (response.body() == null) {
                            throw new IOException("Missing body");
                        }
                        byte[] bytes = response.body().byteStream().readNBytes(MAX_RESPONSE_BYTES + 1);
                        if (bytes.length > MAX_RESPONSE_BYTES) {
                            throw new IOException("Response too large");
                        }
                        sink.success(parseResults(mapper.readTree(bytes), count));
                    } catch (Exception error) {
                        // 响应正文和异常可能包含凭据、内部地址或供应商诊断信息，禁止回灌模型。
                        sink.error(new SearchException("联网搜索响应无效或读取超时，请稍后重试"));
                    }
                }
            });
        });
    }

    private List<SearchResult> parseResults(JsonNode root, int count) throws IOException {
        JsonNode results = root == null ? null : root.get("results");
        if (results == null || !results.isObject()
                || (!results.path("web").isArray() && !results.path("news").isArray())) {
            throw new IOException("Invalid search response");
        }
        List<SearchResult> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String type : List.of("web", "news")) {
            JsonNode items = results.path(type);
            if (!items.isMissingNode() && !items.isArray()) {
                throw new IOException("Invalid result section");
            }
            for (JsonNode item : items) {
                String rawUrl = item.path("url").asText("");
                HttpUrl url = rawUrl.length() <= 2048 ? HttpUrl.parse(rawUrl) : null;
                if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
                        || !seen.add(url.toString())) {
                    continue;
                }
                StringBuilder snippet = new StringBuilder();
                if (item.path("snippets").isArray()) {
                    for (JsonNode part : item.path("snippets")) {
                        if (snippet.length() >= MAX_SNIPPET_CHARS) break;
                        if (part.isTextual()) snippet.append(clip(part.asText(), MAX_SNIPPET_CHARS)).append('\n');
                    }
                }
                String excerpt = snippet.toString().strip();
                if (excerpt.isEmpty()) excerpt = item.path("description").asText("");
                found.add(new SearchResult(clip(item.path("title").asText(""), 200), url.toString(),
                        clip(excerpt, MAX_SNIPPET_CHARS), clip(item.path("page_age").asText(""), 64), type));
                if (found.size() >= count) return List.copyOf(found);
            }
        }
        return List.copyOf(found);
    }

    private static String clip(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit) + "…";
    }
}
