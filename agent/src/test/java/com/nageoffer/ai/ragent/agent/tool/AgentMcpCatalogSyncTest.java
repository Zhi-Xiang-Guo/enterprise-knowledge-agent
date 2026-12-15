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

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.message.ToolResultState;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema.*;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentMcpCatalogSyncTest {
    static Tool tool(String name, String description) {
        return Tool.builder().name(name).description(description)
                .inputSchema(new JsonSchema("object", Map.of(), List.of(), false, null, null))
                .annotations(new ToolAnnotations(null, true, null, null, null, null)).build();
    }
    static AgentMcpProperties.ServerConfig server(String name) {
        var server = new AgentMcpProperties.ServerConfig();
        server.setName(name); server.setUrl("https://example.com/custom/mcp/"); server.setAutoDiscover(true);
        return server;
    }
    static McpClientWrapper client(String name, Tool... tools) {
        var client = mock(McpClientWrapper.class);
        when(client.getName()).thenReturn(name);
        when(client.initialize()).thenReturn(Mono.empty());
        when(client.listTools()).thenReturn(Mono.just(List.of(tools)));
        return client;
    }
    @Test
    void namespacesCollisionsAndAtomicallyRevokesChangedOrUnavailableTools() {
        var props = new AgentMcpProperties(); props.setRefreshSeconds(0);
        props.setServers(List.of(server("github"), server("jira")));
        var github = client("github", tool("search_issues", "github v1"));
        var jira = client("jira", tool("search_issues", "jira v1"));
        var clients = new AgentMcpClients(props, s -> s.getName().equals("github") ? github : jira);
        try {
            clients.init();
            var old = clients.snapshot();
            var previous = clients.get("github__search_issues");
            assertThat(old.tools()).containsOnlyKeys("github__search_issues", "jira__search_issues");
            assertThat(clients.get("search_issues")).isNull();
            clients.refresh();
            assertThat(clients.snapshot()).isSameAs(old);
            when(github.listTools()).thenReturn(Mono.just(List.of(tool("search_issues", "github v2"))));
            clients.refresh();
            assertThat(clients.isCurrent(previous)).isFalse();
            assertThat(old.get("github__search_issues").definition().description()).isEqualTo("github v1");
            when(github.listTools()).thenReturn(Mono.error(new IllegalStateException("unavailable")));
            clients.refresh();
            assertThat(clients.snapshot().tools()).containsOnlyKeys("jira__search_issues");
            assertThat(clients.get("search_issues").client()).isSameAs(jira);
        } finally { clients.close(); }
    }
    @Test
    void preservesConfiguredEndpointsAndUsesDeterministicModelSafeNames() {
        assertThat(AgentMcpClients.endpoint("https://example.com")).isEqualTo("https://example.com/mcp");
        assertThat(AgentMcpClients.endpoint("https://example.com/mcp/")).isEqualTo("https://example.com/mcp/");
        assertThat(AgentMcpClients.endpoint("https://example.com/mcp/x/all/readonly?a=1"))
                .isEqualTo("https://example.com/mcp/x/all/readonly?a=1");
        assertThatThrownBy(() -> AgentMcpClients.endpoint("file:///etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        String name = AgentMcpClients.qualifiedName("service", "long.tool.".repeat(20));
        assertThat(name).matches("[a-zA-Z0-9_-]{1,64}");
        assertThat(name).isEqualTo(AgentMcpClients.qualifiedName("service", "long.tool.".repeat(20)));
    }
    @Test
    void supportsListPaginationAndRejectsRepeatedCursors() {
        var sdk = mock(McpSyncClient.class);
        when(sdk.listTools((String) null)).thenReturn(new ListToolsResult(List.of(tool("one", "one")), "page2"));
        when(sdk.listTools("page2")).thenReturn(new ListToolsResult(List.of(tool("two", "two")), null));
        var wrapper = new HttpMcpClient("test", sdk);
        assertThat(wrapper.listTools().block()).extracting(Tool::name).containsExactly("one", "two");
        when(sdk.listTools("page2")).thenReturn(new ListToolsResult(List.of(), "page2"));
        assertThatThrownBy(() -> wrapper.listTools().block()).hasMessageContaining("分页游标");
    }
    @Test
    void proxyDispatchesRemoteNameAndRejectsPreviouslyValidDefinitionAfterRefresh() {
        var remote = client("github", tool("search_issues", "issues"));
        when(remote.callTool(eq("search_issues"), anyMap(), anyMap()))
                .thenReturn(Mono.just(CallToolResult.builder().content(List.of(new TextContent("live"))).isError(false).build()));
        var binding = AgentToolCatalog.McpToolBinding.of("github__search_issues", "issues", "issues", false,
                new AgentMcpClients.RemoteTool(tool("search_issues", "issues"), remote));
        var valid = new AtomicBoolean(true);
        var proxy = new McpToolProxy(binding, null, valid::get);
        var param = AgentToolSearchTest.param(binding.toolId(), Map.of(), null);
        assertThat(proxy.callAsync(param).block().getState()).isEqualTo(ToolResultState.SUCCESS);
        valid.set(false);
        assertThat(proxy.callAsync(param).block().getState()).isEqualTo(ToolResultState.ERROR);
        verify(remote, times(1)).callTool(eq("search_issues"), anyMap(), anyMap());
        verify(remote, never()).callTool(eq("github__search_issues"), anyMap(), anyMap());
    }
}
