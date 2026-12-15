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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.agent.tool.WebSearchTool;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.Toolkit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class YouComWebSearchClientTest {
    private static final String SAMPLE = """
            {"results":{"web":[
              {"url":"https://example.com/a","title":"标题","snippets":["摘录一","摘录二"],"page_age":"2026-10-22"},
              {"url":"https://example.com/a","title":"重复"},
              {"url":"javascript:alert(1)","title":"无效链接"},
              {"url":"https://user:password@example.com/private"},
              {"title":"无来源"}],
              "news":[{"url":"https://example.com/news","title":"新闻","description":"新闻描述"}]}}
            """;
    private HttpServer server;
    private ExecutorService executor;
    private OkHttpClient http;
    private WebSearchProperties properties;
    private YouComWebSearchClient client;
    private final BlockingQueue<Received> requests = new LinkedBlockingQueue<>();
    private volatile String body = SAMPLE;
    private volatile int status = 200;
    private volatile long delayMs = 0;
    private final AtomicInteger redirects = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        executor = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/search", exchange -> {
            requests.add(new Received(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("X-API-Key"),
                    query(exchange.getRequestURI().getRawQuery())));
            try {
                Thread.sleep(delayMs);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                if (status == 302) exchange.getResponseHeaders().add("Location", "/redirect");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.createContext("/redirect", exchange -> {
            redirects.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        http = new OkHttpClient();
        properties = new WebSearchProperties();
        properties.setEnabled(true);
        properties.setApiKey("test-secret");
        properties.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/search");
        properties.setMaxConcurrentRequests(1);
        client = new YouComWebSearchClient(properties, http, new ObjectMapper());
    }

    @AfterEach
    void stop() {
        server.stop(0);
        executor.shutdownNow();
        http.dispatcher().cancelAll();
        http.dispatcher().executorService().shutdownNow();
        http.connectionPool().evictAll();
    }

    @Test
    void nativeToolkitCallsHttpAndReturnsBoundedCitableResults() throws Exception {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new WebSearchTool(client));
        var results = toolkit.callTools(List.of(ToolUseBlock.builder().id("web-http").name("search_web")
                .input(Map.of("query", "中文 & RAG", "count", 3, "freshness", "week"))
                .content("{\"query\":\"中文 & RAG\",\"count\":3,\"freshness\":\"week\"}").build()),
                null, null, RuntimeContext.empty()).block(Duration.ofSeconds(5));
        assertThat(results).singleElement().satisfies(result -> {
            assertThat(result.getState()).isEqualTo(ToolResultState.SUCCESS);
            assertThat(((TextBlock) result.getOutput().get(0)).getText())
                    .contains("https://example.com/a", "https://example.com/news", "摘录一", "新闻描述")
                    .doesNotContain("test-secret", "javascript", "password", "重复");
        });
        Received received = requests.poll(1, TimeUnit.SECONDS);
        assertThat(received.method()).isEqualTo("GET");
        assertThat(received.key()).isEqualTo("test-secret");
        assertThat(received.query()).containsExactlyInAnyOrderEntriesOf(
                Map.of("query", "中文 & RAG", "count", "3", "freshness", "week"));
    }

    @Test
    void switchAndCredentialAreBothRequiredAndCheckedOnEveryCall() {
        assertThat(client.isAvailable()).isTrue();
        properties.setEnabled(false);
        assertUnavailable();
        properties.setEnabled(true);
        properties.setApiKey(" ");
        assertUnavailable();
        assertThat(requests).isEmpty();
    }

    @Test
    void mapsSnippetsAndDatesAndCapsMergedResultCount() {
        var results = client.search("q", 1, null).block(Duration.ofSeconds(5));
        assertThat(results).singleElement().satisfies(item -> {
            assertThat(item.publishedAt()).isEqualTo("2026-10-22");
            assertThat(item.snippet()).isEqualTo("摘录一\n摘录二");
        });
    }

    @Test
    void longExcerptsAreClippedAndUnsafeUrlsSkipped() {
        body = "{\"results\":{\"web\":[{\"url\":\"https://example.com/a\",\"title\":\""
                + "t".repeat(500) + "\",\"snippets\":[\"" + "s".repeat(5000) + "\"]}]}}";
        var result = client.search("q", 5, null).block(Duration.ofSeconds(5)).get(0);
        assertThat(result.title().length()).isLessThanOrEqualTo(201);
        assertThat(result.snippet().length()).isLessThanOrEqualTo(1201);
    }

    @Test
    void emptySearchIsDistinctFromMalformedOrOversizedResponse() {
        body = "{\"results\":{\"web\":[],\"news\":[]}}";
        assertThat(client.search("q", 5, null).block(Duration.ofSeconds(5))).isEmpty();
        for (String invalid : List.of("not json", "{}", "{\"results\":{\"web\":{}}}",
                "x".repeat(YouComWebSearchClient.MAX_RESPONSE_BYTES + 1))) {
            body = invalid;
            assertThatThrownBy(() -> client.search("q", 5, null).block(Duration.ofSeconds(5)))
                    .isInstanceOf(WebSearchClient.SearchException.class).hasMessageContaining("响应无效");
        }
    }

    @Test
    void httpFailuresAreSanitizedAndNeverAutomaticallyRetried() {
        body = "key=test-secret; internal-host";
        for (int code : List.of(401, 403, 429, 500, 503)) {
            status = code;
            assertThatThrownBy(() -> client.search("q", 5, null).block(Duration.ofSeconds(5)))
                    .isInstanceOf(WebSearchClient.SearchException.class)
                    .hasMessageNotContaining("test-secret").hasMessageNotContaining("internal-host");
        }
        assertThat(requests).hasSize(5);
    }

    @Test
    void redirectsDoNotForwardApiKey() {
        status = 302;
        assertThatThrownBy(() -> client.search("q", 5, null).block(Duration.ofSeconds(5)))
                .isInstanceOf(WebSearchClient.SearchException.class);
        assertThat(redirects).hasValue(0);
    }

    @Test
    void deadlineTerminatesSlowSearchAndReleasesConcurrencyPermit() {
        properties.setTimeoutSeconds(1);
        delayMs = 3000;
        long started = System.nanoTime();
        assertThatThrownBy(() -> client.search("q", 5, null).block(Duration.ofSeconds(5)))
                .isInstanceOf(WebSearchClient.SearchException.class).hasMessageContaining("超时");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        delayMs = 0;
        assertThat(client.search("q", 5, null).block(Duration.ofSeconds(5))).hasSize(2);
    }

    @Test
    void cancellingSubscriptionCancelsHttpAndReleasesConcurrencyPermit() throws Exception {
        delayMs = 5000;
        var running = client.search("first", 5, null).subscribe();
        assertThat(requests.poll(2, TimeUnit.SECONDS)).isNotNull();
        assertThatThrownBy(() -> client.search("second", 5, null).block(Duration.ofSeconds(2)))
                .isInstanceOf(WebSearchClient.SearchException.class).hasMessageContaining("繁忙");
        running.dispose();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (http.dispatcher().runningCallsCount() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(http.dispatcher().runningCallsCount()).isZero();
        delayMs = 0;
        assertThat(client.search("third", 5, null).block(Duration.ofSeconds(5))).hasSize(2);
    }

    private void assertUnavailable() {
        assertThat(client.isAvailable()).isFalse();
        assertThatThrownBy(() -> client.search("q", 5, null).block()).isInstanceOf(WebSearchClient.SearchException.class);
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> params = new HashMap<>();
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            params.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return params;
    }

    private record Received(String method, String key, Map<String, String> query) { }
}
