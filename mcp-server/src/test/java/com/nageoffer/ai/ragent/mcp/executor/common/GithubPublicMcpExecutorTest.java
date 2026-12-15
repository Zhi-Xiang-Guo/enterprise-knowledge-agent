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

package com.nageoffer.ai.ragent.mcp.executor.common;

import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema.*;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

class GithubPublicMcpExecutorTest {
    @Test
    void fetchesRealHttpDataWithRepositoryScopeAndPropagatesRateLimits() throws Exception {
        var path = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().toString());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            boolean limited = path.get().contains("limited");
            byte[] body = (limited ? "{}" : "{\"total_count\":1,\"incomplete_results\":false,\"items\":[{\"number\":7,\"title\":\"bug\",\"html_url\":\"https://github.com/o/r/issues/7\",\"state\":\"open\"}]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("x-ratelimit-reset", "12345");
            exchange.sendResponseHeaders(limited ? 429 : 200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            var executor = new GithubPublicMcpExecutor(HttpClient.newHttpClient(), URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            var result = executor.handle("search_issues", new CallToolRequest("search_issues", Map.of("owner", "o", "repo", "r", "label", "bug", "limit", 3, "sort", "created", "direction", "asc")));
            assertThat(result.isError()).isFalse();
            assertThat(((TextContent) result.content().get(0)).text()).contains("totalCount", "https://github.com/o/r/issues/7", "GitHub public REST API");
            assertThat(URLDecoder.decode(path.get(), StandardCharsets.UTF_8)).contains("repo:o/r is:issue state:open label:\"bug\"", "per_page=3", "sort=created&order=asc");
            assertThat(authorization.get()).isNull();
            var limited = executor.handle("get_repository", new CallToolRequest("get_repository", Map.of("owner", "o", "repo", "limited")));
            assertThat(limited.isError()).isTrue();
            assertThat(((TextContent) limited.content().get(0)).text()).contains("限流", "12345");
        } finally { server.stop(0); }
    }

    @Test
    void rejectsPathInjectionAndInvalidArgumentsWithoutFetching() {
        var executor = new GithubPublicMcpExecutor(HttpClient.newHttpClient(), URI.create("http://127.0.0.1:1"));
        for (var input : java.util.List.of(Map.<String, Object>of("owner", "../etc", "repo", "r"),
                Map.<String, Object>of("owner", "o", "repo", "r", "limit", 0),
                Map.<String, Object>of("owner", "o", "repo", "r", "query", "repo:other/private"))) {
            var result = executor.handle("search_issues", new CallToolRequest("search_issues", input));
            assertThat(result.isError()).isTrue();
            assertThat(((TextContent) result.content().get(0)).text()).doesNotContain("ConnectException");
        }
    }
}
