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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultState;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.nageoffer.ai.ragent.agent.tool.AgentToolSearchTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ToolDiscoveryPolicyTest {
    @Test
    void filtersEverySearchBranchBeforeTopKAndRechecksExecutionIdentity() {
        var base = binding("restricted", "secret issue", "github issue search", true);
        var remote = new AgentMcpClients.RemoteTool(base.remote().definition(), base.remote().client(), true,
                new ToolSearchMetadata(null, null, "github", List.of("内部工单"), List.of(), null),
                new ToolAccessPolicy(Set.of("alice")));
        var restricted = AgentToolCatalog.McpToolBinding.of("restricted", "secret issue", base.description(), false, remote);
        var publicTool = binding("public", "public issue", "github issue search", true);
        var service = new AgentToolSearchService(List.of(restricted, publicTool), Map.of());
        for (String query : List.of("restricted", "RESTRICTED", "secret issue", "内部工单", "select:restricted")) {
            assertThat(service.search(query, 1, List.of(), "bob")).isEmpty();
            assertThat(service.search(query, 1, List.of(), "alice")).hasSize(1);
        }
        assertThat(service.search("github issue", 1, List.of(), "bob")).singleElement()
                .extracting(m -> m.entry().binding().toolId()).isEqualTo("public");
        var proxy = new McpToolProxy(restricted);
        var context = RuntimeContext.builder().userId("bob").build();
        assertThat(proxy.callAsync(param("restricted", Map.of(), context)).block().getState()).isEqualTo(ToolResultState.ERROR);
        verify(remote.client(), never()).callTool(anyString(), anyMap(), anyMap());
    }
    @Test
    void accessPolicySerializationIsCanonicalForDefinitionHashes() {
        var forward = new ToolAccessPolicy(new LinkedHashSet<>(List.of("alice", "bob", "carol")));
        var reverse = new ToolAccessPolicy(new LinkedHashSet<>(List.of("carol", "bob", "alice")));
        String first = io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(forward);
        String second = io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(reverse);
        assertThat(first).isEqualTo(second).contains("alice", "bob", "carol");
        assertThat(new ArrayList<>(forward.allowedUserIds())).containsExactly("alice", "bob", "carol");
    }

    @Test
    void disablingSearchStillFiltersUnauthorizedSchemas() {
        var base = binding("restricted", "restricted", "restricted", true);
        var restricted = AgentToolCatalog.McpToolBinding.of("restricted", "restricted", "restricted", false,
                new AgentMcpClients.RemoteTool(base.remote().definition(), base.remote().client(), true,
                        ToolSearchMetadata.EMPTY, new ToolAccessPolicy(Set.of("alice"))));
        var publicTool = binding("public", "public", "public", true);
        var service = new AgentToolSearchService(List.of(restricted, publicTool), Map.of());
        var toolkit = new io.agentscope.core.tool.Toolkit();
        service.entries().values().forEach(entry -> toolkit.registerAgentTool(new McpToolProxy(entry.binding(), entry.version())));
        var observed = new ArrayList<Set<String>>();
        io.agentscope.core.model.Model driver = new io.agentscope.core.model.Model() {
            public String getModelName() { return "disabled-search-policy-test"; }
            public reactor.core.publisher.Flux<io.agentscope.core.model.ChatResponse> stream(
                    List<io.agentscope.core.message.Msg> messages, List<io.agentscope.core.model.ToolSchema> tools,
                    io.agentscope.core.model.GenerateOptions options) {
                observed.add(new HashSet<>(tools.stream().map(io.agentscope.core.model.ToolSchema::getName).toList()));
                return reactor.core.publisher.Flux.just(io.agentscope.core.model.ChatResponse.builder().content(List.of(
                        io.agentscope.core.message.TextBlock.builder().text("done").build())).finishReason("stop").build());
            }
        };
        var agent = io.agentscope.core.ReActAgent.builder().name("policy").sysPrompt("test").model(driver).toolkit(toolkit)
                .stateStore(new io.agentscope.core.state.InMemoryAgentStateStore())
                .middleware(new AgentToolDiscoveryMiddleware(service, registry(List.of()), 1, 1, false)).build();
        for (String user : List.of("bob", "alice")) agent.call(List.of(new io.agentscope.core.message.UserMessage("test")),
                RuntimeContext.builder().userId(user).sessionId("test").build()).block(java.time.Duration.ofSeconds(5));
        assertThat(observed.get(0)).containsExactly("public");
        // 搜索关闭时不应用工作集数量/token 预算，但权限仍然生效。
        assertThat(observed.get(1)).containsExactlyInAnyOrder("public", "restricted");
    }

    @Test
    void externalServiceDoesNotReceiveInternalUserIdentity() {
        var base = binding("external", "external", "external", true);
        var remote = new AgentMcpClients.RemoteTool(base.remote().definition(), base.remote().client(), true,
                ToolSearchMetadata.EMPTY, new ToolAccessPolicy(Set.of(), false));
        when(remote.client().callTool(eq("external"), anyMap(), anyMap())).thenReturn(reactor.core.publisher.Mono.just(
                io.modelcontextprotocol.spec.McpSchema.CallToolResult.builder().content(List.of(
                        new io.modelcontextprotocol.spec.McpSchema.TextContent("ok"))).isError(false).build()));
        var context = RuntimeContext.builder().userId("internal-user").build();
        context.put(io.agentscope.core.tool.mcp.McpMeta.class,
                new io.agentscope.core.tool.mcp.McpMeta(Map.of("userId", "internal-user")));
        var proxy = new McpToolProxy(AgentToolCatalog.McpToolBinding.of("external", "external", "external", false, remote));
        assertThat(proxy.callAsync(param("external", Map.of(), context)).block().getState()).isEqualTo(ToolResultState.SUCCESS);
        verify(remote.client()).callTool("external", Map.of(), Map.of());
    }

    @Test
    void proxyRejectsInvalidArgumentsBeforeNetworkCall() {
        var base = binding("required", "test", "test", true);
        var definition = Tool.builder().name("required").description("test")
                .inputSchema(new JsonSchema("object", Map.of("repo", Map.of("type", "string")), List.of("repo"), false, null, null)).build();
        var binding = AgentToolCatalog.McpToolBinding.of("required", "test", "test", false,
                new AgentMcpClients.RemoteTool(definition, base.remote().client()));
        var proxy = new McpToolProxy(binding);
        assertThat(proxy.callAsync(param("required", Map.of(), null)).block().getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(proxy.callAsync(param("required", Map.of("repo", 123), null)).block().getState()).isEqualTo(ToolResultState.ERROR);
        verify(base.remote().client(), never()).callTool(anyString(), anyMap(), anyMap());
    }
    @Test
    void invertedIndexVisitsCandidatesAndIgnoresSchemaStructureWords() {
        var bindings = new ArrayList<AgentToolCatalog.McpToolBinding>();
        for (int i = 0; i < 1000; i++) bindings.add(binding("tool_" + i, "name", "business " + i, true));
        var catalog = new AgentToolDefinitionCatalog(bindings, Map.of());
        var index = new AgentToolSearchIndex(catalog, Map.of());
        assertThat(index.candidateCount("777")).isEqualTo(1);
        assertThat(index.search("properties", 5)).isEmpty();
        assertThat(index.search("employee", 5)).hasSize(5);
    }
}
