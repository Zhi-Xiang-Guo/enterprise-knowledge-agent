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
import com.nageoffer.ai.ragent.agent.web.WebSearchClient;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class WebSearchToolTest {
    private final WebSearchClient client = mock(WebSearchClient.class);
    private final WebSearchTool tool = new WebSearchTool(client);

    @Test
    void toolkitExecutesNativeToolAndPreservesSources() {
        when(client.search("RAG 新闻", 3, "week")).thenReturn(Mono.just(List.of(
                new WebSearchClient.SearchResult("标题", "https://example.com/news", "摘录", "2026-10-22", "news"))));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);
        var input = Map.<String, Object>of("query", " RAG 新闻 ", "count", 3, "freshness", "week");
        var results = toolkit.callTools(List.of(ToolUseBlock.builder().id("web-1").name(tool.getName())
                .input(input).content("{\"query\":\" RAG 新闻 \",\"count\":3,\"freshness\":\"week\"}").build()),
                null, null, RuntimeContext.empty()).block();
        assertThat(results).singleElement().satisfies(result -> {
            assertThat(result.getState()).isEqualTo(ToolResultState.SUCCESS);
            assertThat(result.getId()).isEqualTo("web-1");
            assertThat(text(result)).contains("https://example.com/news", "摘录", "retrievedAt", "不可信", "\"noResults\":false");
        });
        verify(client).search("RAG 新闻", 3, "week");
    }

    @Test
    void rejectsInvalidInputWithoutNetworkCall() {
        for (Map<String, Object> input : List.<Map<String, Object>>of(
                Map.of(), Map.of("query", " "), Map.of("query", 42), Map.of("query", "x".repeat(1001)),
                Map.of("query", "q", "count", 0), Map.of("query", "q", "count", 11),
                Map.of("query", "q", "count", 1.5), Map.of("query", "q", "count", "5"),
                Map.of("query", "q", "count", 4294967297L), Map.of("query", "q", "freshness", "today"),
                Map.of("query", "q", "freshness", 1), Map.of("query", "q", "url", "http://internal"))) {
            assertThat(call(input).getState()).as("input %s", input).isEqualTo(ToolResultState.ERROR);
        }
        assertThat(tool.callAsync(null).block().getState()).isEqualTo(ToolResultState.ERROR);
        verifyNoInteractions(client);
    }

    @Test
    void emptyResultsAreSuccessfulButServiceFailureIsError() {
        when(client.search("q", 5, null)).thenReturn(Mono.just(List.of()));
        ToolResultBlock empty = call(Map.of("query", "q"));
        assertThat(empty.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(text(empty)).contains("\"noResults\":true");

        when(client.search("q", 5, null)).thenReturn(Mono.error(
                new WebSearchClient.SearchException("联网搜索服务限流，请稍后重试")));
        ToolResultBlock failure = call(Map.of("query", "q"));
        assertThat(failure.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(text(failure)).contains("限流").doesNotContain("noResults");
    }

    @Test
    void errorsAreSanitizedAndRecordedAsReturnedErrors() {
        when(client.search(any(), anyInt(), any())).thenReturn(Mono.error(new IllegalStateException("key=secret.internal")));
        RuntimeContext context = RuntimeContext.empty();
        var facts = new AgentToolExecutionFacts("run", Clock.systemUTC());
        context.put(AgentToolExecutionFacts.RUNTIME_CONTEXT_KEY, facts);
        ToolResultBlock result = tool.callAsync(ToolCallParam.builder().input(Map.of("query", "q"))
                .toolUseBlock(ToolUseBlock.builder().id("web-error").name(tool.getName()).build())
                .runtimeContext(context).build()).block();
        assertThat(result.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(text(result)).doesNotContain("secret", "internal");
        assertThat(facts.toolFact("web-error").result()).isSameAs(result);
        assertThat(facts.toolFact("web-error").durationMs()).isNotNull();
    }

    @Test
    void cancellationRemainsInterruptedThroughToolkit() {
        when(client.search(eq("q"), eq(5), any())).thenReturn(Mono.error(new CancellationException()));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);
        var results = toolkit.callTools(List.of(ToolUseBlock.builder().id("web-stop").name(tool.getName())
                .input(Map.of("query", "q")).content("{\"query\":\"q\"}").build()),
                null, null, RuntimeContext.empty()).block();
        assertThat(results).singleElement().satisfies(result ->
                assertThat(result.getState()).isEqualTo(ToolResultState.INTERRUPTED));
    }

    @Test
    void maskedToolDoesNotExecuteOrStartTrace() {
        RuntimeContext context = RuntimeContext.empty();
        var facts = new AgentToolExecutionFacts("run", Clock.systemUTC());
        context.put(AgentToolExecutionFacts.RUNTIME_CONTEXT_KEY, facts);
        context.put(AgentSkillMaskingMiddleware.MASKED_TOOLS_ATTRIBUTE, Set.of(tool.getName()));
        ToolResultBlock result = tool.callAsync(ToolCallParam.builder().input(Map.of("query", "q"))
                .toolUseBlock(ToolUseBlock.builder().id("masked").name(tool.getName()).build())
                .runtimeContext(context).build()).block();
        assertThat(result.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(facts.toolFact("masked").startedAt()).isNull();
        assertThat(facts.toolFact("masked").shortCircuitReason()).isEqualTo(AgentToolExecutionFacts.SHORT_CIRCUIT_MASKED);
        verifyNoInteractions(client);
    }

    private ToolResultBlock call(Map<String, Object> input) {
        return tool.callAsync(ToolCallParam.builder().input(input).build()).block();
    }

    private String text(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
