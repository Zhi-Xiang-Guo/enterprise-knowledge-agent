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
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentContextFocusedTest {
    private static final String OLD = "项目代号先用北窗，工单只起草。";
    private static final String CHANGE = "用南桥，继续等我确认。";
    private static final String SUMMARY = "工作计划沿用北窗。";
    private final AgentMemoryProperties properties = new AgentMemoryProperties();
    private final AgentState state = AgentState.builder().userId("u").sessionId("s").build();
    private final RuntimeContext run = RuntimeContext.builder().userId("u").sessionId("s").agentState(state).build();
    private final Map<String, String> raw = new HashMap<>();
    private final List<List<String>> lookups = new ArrayList<>();
    private final AgentMemoryRepository repository = mock(AgentMemoryRepository.class);
    private final AgentConversationSummarizer summarizer = mock(AgentConversationSummarizer.class);
    private final AgentContextCompactor compactor = new AgentContextCompactor(
            summarizer, properties, mock(AgentContextCompactionMapper.class));

    @BeforeEach
    void setUp() {
        properties.setRecallMaxChars(1_200);
        properties.setContextWindowChars(8_000);
        when(summarizer.summarize(anyList(), any(), any())).thenReturn(SUMMARY);
        when(repository.loadCompactedUserTexts(eq("u"), eq("s"), anyList(), eq(1_200))).thenAnswer(call -> {
            List<String> keys = call.getArgument(2);
            lookups.add(List.copyOf(keys));
            Map<String, String> result = new HashMap<>(raw);
            result.keySet().retainAll(keys);
            return result;
        });
    }

    @Test
    void originalAndBriefCorrectionMustSurviveTwoCompactions() {
        prepare();
        String input = project();
        assertThat(input).containsSubsequence(OLD, CHANGE, "第 36 张报表");
        assertThat(input.length() - state.getContext().get(0).getTextContent().length()).isBetween(1, 1_200);
        assertThat(lookups).hasSize(1);
        assertThat(lookups.get(0)).hasSize(36);
        assertThat(state.getContext().get(0).getTextContent()).doesNotContain(CHANGE);
    }

    @Test
    void revokedSourceBlocksItsOlderNeighborsAndTheDerivedSummary() {
        prepare();
        raw.remove("18");
        assertThat(project()).doesNotContain(OLD, CHANGE, SUMMARY).contains("第 36 张报表");
    }

    private void append(int turn, String user) {
        String id = String.valueOf(turn);
        raw.put(id, user);
        state.contextMutable().add(AgentContextSources.userMessage(user, id));
        state.contextMutable().add(Msg.builder().role(MsgRole.ASSISTANT)
                .textContent("答".repeat(turn == 19 || turn == 37 ? 1_650 : 300)).build());
    }

    private void prepare() {
        for (int turn = 1; turn <= 37; turn++) {
            append(turn, turn == 3 ? OLD : turn == 4 ? CHANGE : "第 " + turn + " 张报表的统计时间怎么理解？");
            if (turn == 19) {
                assertThat(compactor.compactInPlace(state.contextMutable(), run)).isTrue();
            }
        }
        state.contextMutable().add(AgentContextSources.userMessage("项目代号最后定的哪个？", "38"));
        assertThat(compactor.compactInPlace(state.contextMutable(), run)).isTrue();
    }

    private String project() {
        AtomicReference<String> projected = new AtomicReference<>();
        AgentContextRecallMiddleware recall = new AgentContextRecallMiddleware(repository, properties);
        recall.onReasoning(null, run, new ReasoningInput(state.getContext(), List.of(), null), input -> {
            projected.set(input.messages().get(0).getTextContent());
            return Flux.empty();
        }).blockLast(Duration.ofSeconds(5));
        return projected.get();
    }
}
