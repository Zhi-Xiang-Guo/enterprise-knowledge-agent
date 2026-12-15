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

import com.nageoffer.ai.ragent.agent.skill.AgentSkillMaskingMiddleware;
import com.nageoffer.ai.ragent.agent.skill.SkillLoadTool;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.nageoffer.ai.ragent.agent.tool.AgentToolSearchTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AgentToolDiscoveryIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void searchLoadsSchemaInNextIterationPersistsAndIsolatesSessions() {
        var directory = directory();
        var registry = registry(List.of());
        var state = new InMemoryAgentStateStore();
        var client = directory.entries().get("leave_query").binding().remote().client();
        when(client.callTool(eq("leave_query"), anyMap(), anyMap())).thenReturn(Mono.just(
                CallToolResult.builder().content(List.of(new TextContent("余额 6 天"))).isError(false).build()));
        List<Set<String>> seen = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        Model model = model((messages, tools) -> {
            seen.add(names(tools));
            return switch (step.getAndIncrement()) {
                case 0 -> call("search", "search_tools", Map.of("query", "年假余额", "limit", 1));
                case 1 -> call("query", "leave_query", Map.of());
                default -> answer();
            };
        });
        var agent = agent(directory, registry, state, model);
        agent.call(List.of(new UserMessage("查年假")), context("user", "a")).block(TIMEOUT);
        assertThat(seen.get(0)).containsExactlyInAnyOrder("search_tools", "load_skill");
        assertThat(seen.get(1)).contains("leave_query").doesNotContain("asset_query", "leave_submit");
        verify(client).callTool(eq("leave_query"), anyMap(), anyMap());
        // 发现状态使用独立 state key；即使搜索结果被上下文压缩移除，工具仍可按预算重新披露。
        var compacted = agent.getAgentState("user", "a");
        compacted.contextMutable().removeIf(message -> message.getRole() == MsgRole.TOOL
                && message.getContentBlocks(ToolResultBlock.class).stream()
                .anyMatch(result -> ToolSearchTool.TOOL_NAME.equals(result.getName())));
        agent.saveAgentState("user", "a");
        assertThat(compacted.getContext().stream().filter(message -> message.getRole() == MsgRole.TOOL)
                .flatMap(message -> message.getContentBlocks(ToolResultBlock.class).stream())
                .noneMatch(result -> ToolSearchTool.TOOL_NAME.equals(result.getName()))).isTrue();
        // 新 Agent 实例从相同 store 恢复，不能依赖旧实例内存。
        var restored = agent(directory, registry, state, model);
        restored.call(List.of(new UserMessage("继续")), context("user", "a")).block(TIMEOUT);
        assertThat(seen.get(3)).contains("leave_query");
        restored.call(List.of(new UserMessage("新会话")), context("user", "b")).block(TIMEOUT);
        assertThat(seen.get(4)).doesNotContain("leave_query");
        restored.call(List.of(new UserMessage("另一用户")), context("other", "a")).block(TIMEOUT);
        assertThat(seen.get(5)).doesNotContain("leave_query");
    }

    @Test
    void confirmationSurvivesAgentRebuildAndDoesNotRepeatSearch() {
        confirmAfterRebuild(false);
    }

    @Test
    void changedDefinitionCannotExecuteOldConfirmation() {
        confirmAfterRebuild(true);
    }

    @Test
    void disablingSearchPreservesConfirmationResume() { confirmAfterRebuild(false, false); }

    @Test
    void disablingSearchStillRejectsOldApprovalAfterDefinitionChange() { confirmAfterRebuild(true, false); }

    private void confirmAfterRebuild(boolean changed) { confirmAfterRebuild(changed, true); }

    private void confirmAfterRebuild(boolean changed, boolean discoveryEnabled) {
        var directory = directory();
        var registry = registry(List.of());
        var state = new InMemoryAgentStateStore();
        AtomicInteger step = new AtomicInteger();
        Model model = model((messages, tools) -> {
            int turn = step.getAndIncrement();
            if (discoveryEnabled && turn == 0) return call("search", "search_tools", Map.of("query", "leave_submit", "limit", 1));
            if (turn == (discoveryEnabled ? 1 : 0)) return call("submit", "leave_submit", Map.of());
            return answer();
        });
        var first = agent(directory, registry, state, model, discoveryEnabled);
        first.call(List.of(new UserMessage("提交")), context("user", "a")).block(TIMEOUT);
        var saved = first.getAgentState("user", "a");
        var pendingMsg = saved.getContext().stream().filter(m -> m.getRole() == MsgRole.ASSISTANT)
                .filter(m -> m.getContentBlocks(ToolUseBlock.class).stream().anyMatch(t -> t.getState() == ToolCallState.ASKING))
                .findFirst().orElseThrow();
        var pending = pendingMsg.getContentBlocks(ToolUseBlock.class).get(0);
        assertThat(pendingMsg.getMetadata()).containsKey(AgentToolDiscoveryMiddleware.CALL_VERSIONS_METADATA);
        var resumedDirectory = changed ? new AgentToolSearchService(List.of(binding("leave_submit", "提交请假", "已改动的业务含义", false)), Map.of()) : directory;
        var client = resumedDirectory.entries().get("leave_submit").binding().remote().client();
        when(client.callTool(eq("leave_submit"), anyMap(), anyMap())).thenReturn(Mono.just(CallToolResult.builder()
                .content(List.of(new TextContent("已提交"))).isError(false).build()));
        var restored = agent(resumedDirectory, registry, state, model, discoveryEnabled);
        Msg resume = UserMessage.builder().metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.of(new ConfirmResult(true, pending)))).build();
        restored.call(List.of(resume), context("user", "a")).block(TIMEOUT);
        verify(client, times(changed ? 0 : 1)).callTool(eq("leave_submit"), anyMap(), anyMap());
    }

    @Test
    void concurrentCallsOnSharedAgentNeverShareDiscoveredTools() {
        var directory = directory();
        Model model = model((messages, tools) -> {
            String target = messages.stream().anyMatch(m -> m.getRole() == MsgRole.USER && "资产".equals(m.getTextContent()))
                    ? "asset_query" : "leave_query";
            boolean searched = messages.stream().filter(m -> m.getRole() == MsgRole.TOOL)
                    .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                    .anyMatch(r -> ToolSearchTool.TOOL_NAME.equals(r.getName()));
            if (!searched) {
                assertThat(names(tools)).doesNotContain("asset_query", "leave_query");
                return call("search-" + target, "search_tools", Map.of("query", target, "limit", 1));
            }
            assertThat(names(tools)).contains(target).doesNotContain(target.equals("asset_query") ? "leave_query" : "asset_query");
            return answer();
        });
        var agent = agent(directory, registry(List.of()), new InMemoryAgentStateStore(), model);
        Mono.zip(agent.call(List.of(new UserMessage("资产")), context("a", "a"))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()),
                agent.call(List.of(new UserMessage("年假")), context("b", "b"))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())).block(TIMEOUT);
    }

    @Test
    void cannotSearchAndExecutePreviouslyHiddenToolInSameBatch() {
        var directory = directory();
        AtomicInteger step = new AtomicInteger();
        Model model = model((messages, tools) -> {
            if (step.getAndIncrement() == 0) return ChatResponse.builder().content(List.of(
                    ToolUseBlock.builder().id("search").name("search_tools").input(Map.of("query", "leave_query", "limit", 1))
                            .content("{\"query\":\"leave_query\",\"limit\":1}").build(),
                    ToolUseBlock.builder().id("guess").name("leave_query").input(Map.of()).content("{}").build()))
                    .finishReason("tool_calls").build();
            assertThat(messages.stream().filter(m -> m.getRole() == MsgRole.TOOL)
                    .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                    .filter(r -> "leave_query".equals(r.getName()))).singleElement()
                    .extracting(ToolResultBlock::getState).isEqualTo(ToolResultState.ERROR);
            return answer();
        });
        agent(directory, registry(List.of()), new InMemoryAgentStateStore(), model)
                .call(List.of(new UserMessage("猜测工具")), context("a", "a")).block(TIMEOUT);
        verify(directory.entries().get("leave_query").binding().remote().client(), never()).callTool(anyString(), anyMap(), anyMap());
    }

    private static ReActAgent agent(AgentToolSearchService directory, AgentSkillRegistry registry,
                                    InMemoryAgentStateStore store, Model model) {
        return agent(directory, registry, store, model, true);
    }

    private static ReActAgent agent(AgentToolSearchService directory, AgentSkillRegistry registry,
                                    InMemoryAgentStateStore store, Model model, boolean discoveryEnabled) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new ToolSearchTool(directory, registry, 3));
        toolkit.registerAgentTool(new SkillLoadTool(registry, directory));
        directory.entries().values().forEach(e -> toolkit.registerAgentTool(new McpToolProxy(e.binding(), e.version())));
        return ReActAgent.builder().name("test").sysPrompt("测试").model(model).stateStore(store).toolkit(toolkit)
                .middleware(new AgentSkillMaskingMiddleware(registry))
                .middleware(new AgentToolDiscoveryMiddleware(directory, registry, 3, 8000, discoveryEnabled)).maxIters(5).build();
    }

    private static RuntimeContext context(String user, String session) {
        return RuntimeContext.builder().userId(user).sessionId(session).build();
    }

    private static Set<String> names(List<ToolSchema> tools) {
        return new HashSet<>(tools.stream().map(ToolSchema::getName).toList());
    }

    private static ChatResponse call(String id, String name, Map<String, Object> input) {
        return ChatResponse.builder().content(List.of(ToolUseBlock.builder().id(id).name(name).input(input)
                .content(io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(input)).build())).finishReason("tool_calls").build();
    }

    private static ChatResponse answer() {
        return ChatResponse.builder().content(List.of(TextBlock.builder().text("完成").build())).finishReason("stop").build();
    }

    private interface Script { ChatResponse respond(List<Msg> messages, List<ToolSchema> tools); }
    private static Model model(Script script) {
        return new Model() {
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(script.respond(messages, tools));
            }
            public String getModelName() { return "deterministic-tool-discovery"; }
        };
    }
}
