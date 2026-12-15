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

import cn.hutool.core.collection.CollUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import com.nageoffer.ai.ragent.infra.enums.ModelCapability;
import com.nageoffer.ai.ragent.infra.enums.ModelProvider;
import com.nageoffer.ai.ragent.infra.http.HttpMediaTypes;
import com.nageoffer.ai.ragent.infra.http.HttpResponseHelper;
import com.nageoffer.ai.ragent.infra.http.ModelClientErrorType;
import com.nageoffer.ai.ragent.infra.http.ModelClientException;
import com.nageoffer.ai.ragent.infra.http.ModelUrlResolver;
import com.nageoffer.ai.ragent.infra.model.ModelTarget;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Gateway rerank client using the flat OpenAI-style rerank request and response. */
@Service
@Slf4j
public class GatewayRerankClient implements RerankClient {

    private final OkHttpClient httpClient;

    public GatewayRerankClient(@Qualifier("syncHttpClient") OkHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public String provider() {
        return ModelProvider.GATEWAY.getId();
    }

    @Override
    public List<RetrievedChunk> rerank(String query, List<RetrievedChunk> candidates, int topN, ModelTarget target) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        List<RetrievedChunk> deduplicated = deduplicate(candidates);
        if (topN <= 0) {
            return deduplicated;
        }

        int resultLimit = Math.min(topN, deduplicated.size());
        JsonObject response = execute(query, deduplicated, resultLimit, target);
        JsonArray results = response.getAsJsonArray("results");
        if (CollUtil.isEmpty(results)) {
            throw new ModelClientException(provider() + " rerank results 为空",
                    ModelClientErrorType.INVALID_RESPONSE, null);
        }

        List<RetrievedChunk> reranked = new ArrayList<>(resultLimit);
        Set<String> addedIds = new HashSet<>();
        for (JsonElement element : results) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            if (!item.has("index")) {
                continue;
            }
            int index = item.get("index").getAsInt();
            if (index < 0 || index >= deduplicated.size()) {
                continue;
            }

            RetrievedChunk source = deduplicated.get(index);
            Float score = item.has("relevance_score") && !item.get("relevance_score").isJsonNull()
                    ? item.get("relevance_score").getAsFloat()
                    : null;
            RetrievedChunk result = score == null
                    ? unscored(source)
                    : source.toBuilder().score(score).rerankScore(score).build();
            reranked.add(result);
            addedIds.add(source.getId());
            if (reranked.size() >= resultLimit) {
                break;
            }
        }

        for (RetrievedChunk candidate : deduplicated) {
            if (reranked.size() >= resultLimit) {
                break;
            }
            if (addedIds.add(candidate.getId())) {
                reranked.add(unscored(candidate));
            }
        }
        return reranked;
    }

    private JsonObject execute(String query, List<RetrievedChunk> candidates, int topN, ModelTarget target) {
        AIModelProperties.ProviderConfig providerConfig = HttpResponseHelper.requireProvider(target, provider());
        HttpResponseHelper.requireApiKey(providerConfig, provider());

        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("model", HttpResponseHelper.requireModel(target, provider()));
        requestBody.addProperty("query", query);
        JsonArray documents = new JsonArray();
        for (RetrievedChunk candidate : candidates) {
            documents.add(candidate.getText() == null ? "" : candidate.getText());
        }
        requestBody.add("documents", documents);
        requestBody.addProperty("top_n", topN);
        requestBody.addProperty("return_documents", true);

        Request request = new Request.Builder()
                .url(ModelUrlResolver.resolveUrl(providerConfig, target.candidate(), ModelCapability.RERANK))
                .addHeader("Authorization", "Bearer " + providerConfig.getApiKey())
                .post(RequestBody.create(requestBody.toString(), HttpMediaTypes.JSON))
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = HttpResponseHelper.readBody(response.body());
                log.warn("{} rerank 请求失败: status={}, body={}", provider(), response.code(), body);
                throw new ModelClientException(provider() + " rerank 请求失败: HTTP " + response.code(),
                        ModelClientErrorType.fromHttpStatus(response.code()), response.code());
            }
            JsonObject json = HttpResponseHelper.parseJson(response.body(), provider());
            if (!json.has("results") || !json.get("results").isJsonArray()) {
                throw new ModelClientException(provider() + " rerank 响应缺少 results",
                        ModelClientErrorType.INVALID_RESPONSE, null);
            }
            return json;
        } catch (IOException exception) {
            throw new ModelClientException(provider() + " rerank 请求失败: " + exception.getMessage(),
                    ModelClientErrorType.NETWORK_ERROR, null, exception);
        }
    }

    private static List<RetrievedChunk> deduplicate(List<RetrievedChunk> candidates) {
        List<RetrievedChunk> result = new ArrayList<>(candidates.size());
        Set<String> seen = new HashSet<>();
        for (RetrievedChunk candidate : candidates) {
            if (seen.add(candidate.getId())) {
                result.add(candidate);
            }
        }
        return result;
    }

    private static RetrievedChunk unscored(RetrievedChunk chunk) {
        return chunk.toBuilder().score(0F).build();
    }
}
