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

import com.nageoffer.ai.ragent.agent.memory.AgentMemoryFlusher;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryProperties;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNodeRegistry;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptSlot;
import com.nageoffer.ai.ragent.rag.service.KnowledgeSearchFacade;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.util.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import reactor.core.publisher.Flux;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 真实 MCP + 生产 Catalog/Middleware/Proxy；模型是确定性驱动器，不能算真实 LLM 评测。 */
@EnabledIfEnvironmentVariable(named = "RAGENT_LIVE_MCP", matches = "true")
class ExternalMcpRuntimeLiveTest {
    @Test
    void discoversCallsAndRestoresRealPublicToolsAcrossAgentInstances() throws Exception {
        var properties = new AgentMcpProperties(); properties.setRefreshSeconds(0);
        var github = AgentMcpCatalogSyncTest.server("github_public");
        github.setUrl(System.getenv().getOrDefault("RAGENT_MCP_URL", "http://127.0.0.1:9099/mcp"));
        github.setIncludeTools(List.of("get_repository", "search_issues"));
        var deepwiki = AgentMcpCatalogSyncTest.server("deepwiki");
        deepwiki.setUrl("https://mcp.deepwiki.com/mcp"); deepwiki.setTimeoutSeconds(60);
        deepwiki.setIncludeTools(List.of("read_wiki_structure"));
        var metadata = new AgentMcpProperties.ToolMetadata(); metadata.setReadOnly(true);
        deepwiki.setTools(Map.of("read_wiki_structure", metadata));
        properties.setServers(List.of(github, deepwiki));
        var clients = new AgentMcpClients(properties);
        try {
            clients.init();
            var skills = AgentToolSearchTest.registry(List.of());
            var catalog = new AgentToolCatalog(mock(KnowledgeSearchFacade.class), mock(IntentNodeRegistry.class), clients,
                    new AgentMemoryProperties(), mock(AgentMemoryFlusher.class), skills, new AgentToolSearchProperties());
            var snapshot = catalog.resolve(Map.of(AgentPromptSlot.KNOWLEDGE_TOOL_DESCRIPTION.name(), "知识库查询"));
            var store = new InMemoryAgentStateStore();
            var step = new AtomicInteger();
            List<Set<String>> seen = new ArrayList<>();
            Model driver = new Model() {
                public String getModelName() { return "deterministic-live-mcp-driver"; }
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    Set<String> names = new TreeSet<>(tools.stream().map(ToolSchema::getName).toList()); seen.add(names);
                    ChatResponse response;
                    switch (step.getAndIncrement()) {
                        case 0 -> {
                            assertThat(names).doesNotContain("github_public__get_repository", "deepwiki__read_wiki_structure");
                            response = calls(call("search", "search_tools", Map.of("query", "select:github_public__get_repository,deepwiki__read_wiki_structure", "limit", 2)));
                        }
                        case 1 -> {
                            assertThat(names).contains("github_public__get_repository", "deepwiki__read_wiki_structure");
                            response = calls(call("repo", "github_public__get_repository", Map.of("owner", "modelcontextprotocol", "repo", "java-sdk")),
                                    call("wiki", "deepwiki__read_wiki_structure", Map.of("repoName", "modelcontextprotocol/java-sdk")));
                        }
                        case 3 -> {
                            assertThat(names).contains("github_public__get_repository", "deepwiki__read_wiki_structure");
                            response = calls(call("reuse", "github_public__get_repository", Map.of("owner", "modelcontextprotocol", "repo", "java-sdk")));
                        }
                        case 5 -> {
                            assertThat(names).doesNotContain("github_public__get_repository", "deepwiki__read_wiki_structure");
                            response = answer();
                        }
                        default -> response = answer();
                    }
                    return Flux.just(response);
                }
            };
            var agent = ReActAgent.builder().name("live-mcp").sysPrompt("测试").model(driver).stateStore(store)
                    .toolkit(catalog.buildToolkit(snapshot)).middleware(catalog.discoveryMiddleware(snapshot)).maxIters(5).build();
            var context = RuntimeContext.builder().userId("live-public").sessionId("reuse").build();
            agent.call(List.of(new UserMessage("验证公开 MCP")), context).block(Duration.ofSeconds(120));
            var state = agent.getAgentState("live-public", "reuse");
            var results = state.getContext().stream().filter(m -> m.getRole() == MsgRole.TOOL)
                    .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream()).toList();
            assertThat(results).hasSize(3).allSatisfy(result -> assertThat(result.getState()).isEqualTo(ToolResultState.SUCCESS));
            assertThat(results.stream().filter(r -> r.getName().equals("github_public__get_repository")).findFirst().orElseThrow().getOutput().stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast).map(TextBlock::getText).collect(java.util.stream.Collectors.joining("\n")))
                    .contains("modelcontextprotocol/java-sdk", "GitHub public REST API");
            state.contextMutable().removeIf(m -> m.getRole() == MsgRole.TOOL
                    && m.getContentBlocks(ToolResultBlock.class).stream().anyMatch(r -> r.getName().equals("search_tools")));
            agent.saveAgentState("live-public", "reuse");
            var restored = ReActAgent.builder().name("live-mcp").sysPrompt("测试").model(driver).stateStore(store)
                    .toolkit(catalog.buildToolkit(snapshot)).middleware(catalog.discoveryMiddleware(snapshot)).maxIters(5).build();
            restored.call(List.of(new UserMessage("复用")), context).block(Duration.ofSeconds(120));
            var restoredResults = restored.getAgentState("live-public", "reuse").getContext().stream()
                    .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream()).filter(r -> r.getId().equals("reuse")).toList();
            assertThat(restoredResults).singleElement().extracting(ToolResultBlock::getState).isEqualTo(ToolResultState.SUCCESS);
            restored.call(List.of(new UserMessage("新会话")), RuntimeContext.builder().userId("live-public").sessionId("new").build()).block(Duration.ofSeconds(20));
            Files.createDirectories(Path.of("target"));
            Files.writeString(Path.of("target/external-mcp-live.json"), JsonUtils.getJsonCodec().toJson(Map.of(
                    "status", "PASS", "model", driver.getModelName(), "visibleSchemasByRound", seen,
                    "results", results, "restoredResults", restoredResults)));
        } finally { clients.close(); }
    }
    private static ToolUseBlock call(String id, String name, Map<String, Object> input) {
        return ToolUseBlock.builder().id(id).name(name).input(input).content(JsonUtils.getJsonCodec().toJson(input)).build();
    }
    private static ChatResponse calls(ToolUseBlock... calls) { return ChatResponse.builder().content(List.of(calls)).finishReason("tool_calls").build(); }
    private static ChatResponse answer() { return ChatResponse.builder().content(List.of(TextBlock.builder().text("完成").build())).finishReason("stop").build(); }
}
