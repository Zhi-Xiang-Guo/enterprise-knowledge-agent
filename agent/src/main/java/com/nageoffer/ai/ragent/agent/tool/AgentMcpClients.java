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

import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** MCP 连接及目录同步。后台构建新快照后一次发布，搜索请求不进行网络发现。 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@EnableConfigurationProperties(AgentMcpProperties.class)
public class AgentMcpClients {
    private final AgentMcpProperties properties;
    private final Function<AgentMcpProperties.ServerConfig, McpClientWrapper> connector;
    private final Map<String, McpClientWrapper> clients = new LinkedHashMap<>();
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of());
    private ScheduledExecutorService scheduler;

    @Autowired
    public AgentMcpClients(AgentMcpProperties properties) {
        this.properties = properties;
        this.connector = server -> HttpMcpClient.connect(server, this::requestRefresh);
    }

    AgentMcpClients(AgentMcpProperties properties,
                    Function<AgentMcpProperties.ServerConfig, McpClientWrapper> connector) {
        this.properties = properties;
        this.connector = connector;
    }

    @PostConstruct
    public void init() {
        Set<String> names = new HashSet<>();
        if (properties.getRefreshSeconds() < 0) throw new IllegalArgumentException("refresh-seconds 不能为负数");
        for (var server : servers()) {
            if (server.getName() == null || !server.getName().matches("[a-zA-Z0-9_-]{1,32}")
                    || server.getName().contains("__") || !names.add(server.getName())) throw new IllegalArgumentException("MCP 服务名称必须合法且唯一");
            endpoint(server.getUrl());
            if (server.getTimeoutSeconds() < 1) throw new IllegalArgumentException("MCP timeout-seconds 必须为正数");
        }
        if (!servers().isEmpty()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "mcp-catalog-sync");
                thread.setDaemon(true);
                return thread;
            });
        }
        refresh();
        if (scheduler != null && properties.getRefreshSeconds() > 0) {
            scheduler.scheduleWithFixedDelay(this::safeRefresh, properties.getRefreshSeconds(),
                    properties.getRefreshSeconds(), TimeUnit.SECONDS);
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean refreshQueued = new java.util.concurrent.atomic.AtomicBoolean();

    private void requestRefresh() {
        var executor = scheduler;
        if (executor == null || executor.isShutdown() || !refreshQueued.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                try { safeRefresh(); } finally { refreshQueued.set(false); }
            });
        } catch (RejectedExecutionException ignored) { refreshQueued.set(false); }
    }

    private void safeRefresh() {
        try { refresh(); } catch (Exception e) { log.warn("MCP 目录刷新失败: {}", e.getClass().getSimpleName()); }
    }

    private List<AgentMcpProperties.ServerConfig> servers() {
        return properties.getServers() == null ? List.of() : properties.getServers().stream()
                .filter(AgentMcpProperties.ServerConfig::isEnabled).toList();
    }

    /** 手动刷新与后台轮询共享同一路径；单服务失败撤回该服务工具，下一周期重试。 */
    public synchronized void refresh() {
        Map<String, RemoteTool> next = new LinkedHashMap<>();
        for (var server : servers()) {
            McpClientWrapper client = clients.get(server.getName());
            try {
                if (client == null) {
                    client = connector.apply(server);
                    client.initialize().block(Duration.ofSeconds(server.getTimeoutSeconds()));
                    clients.put(server.getName(), client);
                }
                List<Tool> definitions = Objects.requireNonNull(client.listTools()
                        .block(Duration.ofSeconds(server.getTimeoutSeconds())), "tools/list returned null");
                Map<String, RemoteTool> serverTools = new LinkedHashMap<>();
                for (Tool definition : definitions) {
                    if ((!server.getIncludeTools().isEmpty() && !server.getIncludeTools().contains(definition.name()))
                            || server.getExcludeTools().contains(definition.name())) continue;
                    ToolSearchMetadata metadata = ToolSearchMetadata.from(server.getTools().get(definition.name()));
                    boolean readOnly = metadata.readOnly() != null ? metadata.readOnly()
                            : definition.annotations() != null && Boolean.TRUE.equals(definition.annotations().readOnlyHint());
                    if (server.isReadOnly() && !readOnly) continue;
                    RemoteTool remote = new RemoteTool(definition, client, server.isAutoDiscover(), metadata,
                            new ToolAccessPolicy(Set.copyOf(server.getAllowedUserIds()), server.isForwardUserIdentity()));
                    String id = qualifiedName(server.getName(), definition.name());
                    if (serverTools.putIfAbsent(id, remote) != null) throw new IllegalStateException("duplicate tool id");
                }
                next.putAll(serverTools);
            } catch (Exception e) {
                // 异常正文可能包含鉴权头或 URL 参数，不写入日志。
                log.warn("MCP 服务不可用，撤回工具，等待重试: server={}, error={}", server.getName(), e.getClass().getSimpleName());
                if (client != null) {
                    clients.remove(server.getName());
                    try { client.close(); } catch (Exception ignored) { }
                }
            }
        }
        Map<String, String> aliases = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        next.forEach((id, tool) -> {
            String name = tool.definition().name();
            if (aliases.putIfAbsent(name, id) != null) ambiguous.add(name);
        });
        ambiguous.forEach(aliases::remove);
        Snapshot old = snapshot;
        Snapshot fresh = new Snapshot(Collections.unmodifiableMap(next), Map.copyOf(aliases));
        if (!fresh.equals(old)) {
            snapshot = fresh;
            log.info("MCP 目录快照已更新, tools={}, ambiguousAliases={}", next.size(), ambiguous.size());
        }
    }

    public Snapshot snapshot() { return snapshot; }
    public RemoteTool get(String toolId) { return snapshot.get(toolId); }

    /** 旧 Agent 在途请求也必须与当前远端定义核对，不能只相信自己的旧快照。 */
    public boolean isCurrent(RemoteTool expected) {
        return expected.equals(snapshot.tools().get(qualifiedName(expected.client().getName(), expected.definition().name())));
    }

    static String endpoint(String configured) {
        URI uri = URI.create(Objects.requireNonNull(configured, "MCP URL is required"));
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("MCP URL 必须是 HTTP(S) 地址且不能包含用户信息或 fragment");
        // 兼容旧配置的服务根地址；有路径时保留完整端点，包括 /mcp/ 和 /readonly。
        if (uri.getPath() == null || uri.getPath().isEmpty() || "/".equals(uri.getPath())) {
            return uri.getScheme() + "://" + uri.getRawAuthority() + "/mcp"
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        }
        return configured;
    }

    public static String qualifiedName(String server, String remote) {
        String name = server + "__" + remote;
        if (name.matches("[a-zA-Z0-9_-]{1,64}")) return name;
        try {
            String suffix = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(name.getBytes(StandardCharsets.UTF_8))).substring(0, 12);
            String safe = name.replaceAll("[^a-zA-Z0-9_-]", "_");
            return safe.substring(0, Math.min(50, safe.length())) + "__" + suffix;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @PreDestroy
    public synchronized void close() {
        if (scheduler != null) scheduler.shutdownNow();
        snapshot = new Snapshot(Map.of(), Map.of());
        clients.values().forEach(client -> {
            try { client.close(); } catch (Exception ignored) { }
        });
        clients.clear();
    }

    public record Snapshot(Map<String, RemoteTool> tools, Map<String, String> aliases) {
        public RemoteTool get(String id) {
            String resolved = tools.containsKey(id) ? id : aliases.get(id);
            return resolved == null ? null : tools.get(resolved);
        }
    }

    public record RemoteTool(Tool definition, McpClientWrapper client, boolean autoDiscover,
                             ToolSearchMetadata metadata, ToolAccessPolicy policy) {
        public RemoteTool(Tool definition, McpClientWrapper client) {
            this(definition, client, false, ToolSearchMetadata.EMPTY, ToolAccessPolicy.PUBLIC);
        }
    }
}
