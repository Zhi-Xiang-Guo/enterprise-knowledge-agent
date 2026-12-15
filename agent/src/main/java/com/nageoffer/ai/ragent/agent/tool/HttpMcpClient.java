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

import io.agentscope.core.tool.mcp.McpSyncClientWrapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Duration;
import java.util.*;

/** 保留 AgentScope 执行适配，补齐 tools/list 分页与列表变化通知。 */
final class HttpMcpClient extends McpSyncClientWrapper {
    private final McpSyncClient delegate;

    HttpMcpClient(String name, McpSyncClient delegate) {
        super(name, delegate);
        this.delegate = delegate;
    }

    static HttpMcpClient connect(AgentMcpProperties.ServerConfig server, Runnable changed) {
        URI endpoint = URI.create(AgentMcpClients.endpoint(server.getUrl()));
        String base = endpoint.getScheme() + "://" + endpoint.getRawAuthority();
        String path = endpoint.getRawPath() + (endpoint.getRawQuery() == null ? "" : "?" + endpoint.getRawQuery());
        Duration timeout = Duration.ofSeconds(server.getTimeoutSeconds());
        var transport = HttpClientStreamableHttpTransport.builder(base).endpoint(path)
                .connectTimeout(timeout).customizeRequest(request -> server.getHeaders().forEach(request::header)).build();
        var client = McpClient.sync(transport).requestTimeout(timeout).initializationTimeout(timeout)
                .toolsChangeConsumer(ignored -> changed.run()).build();
        return new HttpMcpClient(server.getName(), client);
    }

    @Override
    public Mono<List<Tool>> listTools() {
        return Mono.fromCallable(() -> {
            List<Tool> tools = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            String cursor = null;
            do {
                var page = delegate.listTools(cursor);
                tools.addAll(page.tools());
                cursor = page.nextCursor();
                if (cursor != null && (!seen.add(cursor) || seen.size() > 1000))
                    throw new IllegalStateException("MCP tools/list 分页游标重复或页数过多");
            } while (cursor != null);
            return List.copyOf(tools);
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
