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

package com.nageoffer.ai.ragent.agent.memory;

import com.nageoffer.ai.ragent.agent.dao.mapper.AgentContextCompactionMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentContextCompactionMiddlewareTest {

    private final AgentMemoryProperties properties = new AgentMemoryProperties();
    private final AgentConversationSummarizer summarizer = mock(AgentConversationSummarizer.class);
    private final AgentContextCompactionMapper audit = mock(AgentContextCompactionMapper.class);
    private final AgentState state = AgentState.builder().userId("u").sessionId("s").build();
    private final Msg persona = text(MsgRole.SYSTEM, "人设");
    private final Msg memory = text(MsgRole.USER, "长期偏好");

    @Test
    void clearingAloneAvoidsSummaryEvenWhenStartingAboveEightyPercent() {
        prepare(5_000, 200);
        int before = AgentContextChars.total(state.getContext());
        assertThat(before).isGreaterThan(6_400);
        ReasoningInput input = run();
        assertThat(AgentContextChars.total(state.getContext())).isLessThan(4_000);
        assertThat(input.messages()).startsWith(persona, memory);
        assertThat(input.messages().subList(2, input.messages().size())).containsExactlyElementsOf(state.getContext());
        assertThat(input.messages().get(4)).isSameAs(state.getContext().get(2));
        assertThat(AgentContextTrimmer.isEvicted(state.getContext().get(2).getContentBlocks(ToolResultBlock.class).get(0))).isTrue();
        verifyNoInteractions(summarizer, audit);
    }

    @Test
    void compactsOnlyAfterClearingAndKeepsTheFrameworkPrefix() {
        prepare(3_000, 5_000);
        when(summarizer.summarize(anyList(), isNull(), any())).thenAnswer(call -> {
            List<Msg> material = call.getArgument(0);
            assertThat(AgentContextTrimmer.isEvicted(material.get(2).getContentBlocks(ToolResultBlock.class).get(0))).isTrue();
            return "A 队列只查不执行";
        });
        ReasoningInput input = run();
        assertThat(input.messages()).startsWith(persona, memory);
        assertThat(input.messages().get(2).getTextContent()).endsWith("A 队列只查不执行");
        assertThat(input.messages().subList(2, input.messages().size())).containsExactlyElementsOf(state.getContext());
        assertThat(AgentContextChars.total(state.getContext())).isLessThan(4_000);
    }

    @Test
    void failedSummaryKeepsTheSameTrimmedMessagesInStateAndRequest() {
        prepare(3_000, 5_000);
        when(summarizer.summarize(anyList(), isNull(), any())).thenThrow(new IllegalStateException("超时"));
        ReasoningInput input = run();
        verify(summarizer).summarize(anyList(), isNull(), any());
        assertThat(input.messages().get(4)).isSameAs(state.getContext().get(2));
        assertThat(AgentContextTrimmer.isEvicted(input.messages().get(4).getContentBlocks(ToolResultBlock.class).get(0))).isTrue();
        assertThat(input.messages()).endsWith(state.getContext().get(state.getContext().size() - 1));
        verifyNoInteractions(audit);
    }

    @Test
    void doesNotCompactInTheMiddleOfAToolLoop() {
        prepare(3_000, 5_000);
        cycle(state.contextMutable(), "current", 2_000);
        Msg current = state.getContext().get(state.getContext().size() - 1);
        assertThat(run().messages()).endsWith(current);
        verifyNoInteractions(summarizer, audit);
    }

    private void prepare(int oldResultChars, int oldAnswerChars) {
        properties.setContextWindowChars(8_000);
        List<Msg> messages = state.contextMutable();
        messages.add(text(MsgRole.USER, "查询 A 队列"));
        cycle(messages, "old", oldResultChars);
        cycle(messages, "second", 100);
        cycle(messages, "third", 100);
        messages.add(text(MsgRole.ASSISTANT, "答".repeat(oldAnswerChars)));
        messages.add(text(MsgRole.USER, "改查 V3，只查不执行"));
        messages.add(text(MsgRole.ASSISTANT, "近".repeat(1_700)));
        messages.add(text(MsgRole.USER, "正好 150 条呢？"));
    }

    private ReasoningInput run() {
        AgentContextCompactionMiddleware middleware = new AgentContextCompactionMiddleware(
                new AgentContextTrimmer(properties), new AgentContextCompactor(summarizer, properties, audit), properties);
        RuntimeContext context = RuntimeContext.builder().userId("u").sessionId("s").agentState(state).build();
        List<Msg> upstream = new ArrayList<>(List.of(persona, memory));
        upstream.addAll(state.getContext());
        AtomicReference<ReasoningInput> observed = new AtomicReference<>();
        middleware.onReasoning(null, context, new ReasoningInput(upstream, List.of(), null), input -> {
            observed.set(input);
            return Flux.empty();
        }).blockLast(Duration.ofSeconds(5));
        return observed.get();
    }

    private static Msg text(MsgRole role, String value) {
        return Msg.builder().role(role).textContent(value).build();
    }

    private static void cycle(List<Msg> messages, String id, int size) {
        messages.add(Msg.builder().role(MsgRole.ASSISTANT)
                .content(ToolUseBlock.builder().name("search_knowledge").id(id).input(Map.of("query", id)).build()).build());
        messages.add(Msg.builder().role(MsgRole.TOOL).content(ToolResultBlock.builder()
                .name("search_knowledge").id(id).output(TextBlock.builder().text("文".repeat(size)).build()).build()).build());
    }
}
