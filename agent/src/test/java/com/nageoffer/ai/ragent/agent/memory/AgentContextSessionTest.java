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
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 按仓库 10 万字符配置跑实际 AgentScope 生命周期。模型、数据库和审计均用替身。 */
class AgentContextSessionTest {

    @Test
    void checksLatestQuestionInTheRealReasoningChainAcrossFortyTwoTurnsAndCacheReloads() {
        AgentMemoryProperties config = new AgentMemoryProperties();
        config.setContextWindowChars(100_000);
        config.setRecallMaxChars(1_200);
        assertThat(config.resolveTrimTriggerChars()).isEqualTo(50_000);
        assertThat(config.resolveCompactTriggerChars()).isEqualTo(80_000);
        assertThat(config.resolveKeepRecentChars()).isEqualTo(20_000);
        String old = "春川画册的中文封底先用横排。";
        String correction = "中文那一套用竖排，其他沿用。";
        String stale = "画册最终沿用横排。";
        String question = "春川画册中文说明的排版最后是哪版？";
        var summarizer = mock(AgentConversationSummarizer.class);
        when(summarizer.summarize(anyList(), any(), any())).thenReturn(stale);
        var compactor = new AgentContextCompactor(summarizer, config, mock(AgentContextCompactionMapper.class));
        var repo = mock(AgentMemoryRepository.class);
        Map<String, String> source = new HashMap<>();
        when(repo.loadCompactedUserTexts(eq("u"), eq("s"), anyList(), eq(1_200))).thenAnswer(call -> {
            Map<String, String> result = new HashMap<>(source);
            List<String> ids = call.getArgument(2);
            result.keySet().retainAll(ids);
            return result;
        });

        List<String> projected = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("test-double");
        when(model.stream(any(), any(), any())).thenAnswer(call -> {
            List<Msg> upstream = call.getArgument(0);
            projected.add(upstream.stream().filter(AgentContextCompactor::isSummary)
                    .map(Msg::getTextContent).findFirst().orElse(""));
            asked.add(upstream.get(upstream.size() - 1).getTextContent());
            return Flux.just(ChatResponse.builder().finishReason("stop")
                    .content(List.of(TextBlock.builder().text("答".repeat(3_500)).build())).build());
        });
        var store = new InMemoryAgentStateStore();
        List<Integer> cutAt = new ArrayList<>();
        int lastEnd = 0;
        try (ReActAgent agent = ReActAgent.builder().name("test").sysPrompt("只读问答").model(model)
                .stateStore(store).middleware(new AgentContextCompactionMiddleware(
                        new AgentContextTrimmer(config), compactor, config))
                .middleware(new AgentContextRecallMiddleware(repo, config)).build()) {
            for (int turn = 1; turn <= 42; turn++) {
                String text = switch (turn) {
                    case 3 -> old;
                    case 6 -> correction;
                    case 41, 42 -> question;
                    default -> "第 " + turn + " 张报表说明。";
                };
                if (turn == 42) {
                    source.remove("20");
                }
                String id = String.valueOf(turn);
                source.put(id, text);
                agent.streamEvents(AgentContextSources.userMessage(text, id),
                                RuntimeContext.builder().userId("u").sessionId("s").build())
                        .collectList().block(Duration.ofSeconds(5));
                assertThat(asked).hasSize(turn);
                assertThat(asked.get(turn - 1)).isEqualTo(text);
                agent.clearStateCache("u", "s");
                AgentState saved = store.get("u", "s", "agent_state", AgentState.class).orElseThrow();
                Msg first = AgentState.fromJsonString(saved.toJson()).getContext().get(0);
                if (AgentContextCompactor.isSummary(first)) {
                    assertThat(first.getTextContent()).endsWith(stale).doesNotContain(correction);
                    List<String> ids = AgentContextSources.readCandidates(first, 48);
                    if (ids.size() > lastEnd) {
                        lastEnd = ids.size();
                        cutAt.add(turn);
                        assertThat(ids).containsExactlyElementsOf(
                                IntStream.rangeClosed(1, lastEnd).mapToObj(String::valueOf).toList());
                    }
                }
            }
        }
        assertThat(cutAt).containsExactly(24, 41);
        assertThat(lastEnd).isEqualTo(34);
        assertThat(projected.get(40)).containsSubsequence(stale, old, correction);
        assertThat(projected.get(41)).doesNotContain(stale, old, correction).contains("第 34 张报表说明");
        verify(summarizer, times(2)).summarize(anyList(), any(), any());
        verify(repo, times(19)).loadCompactedUserTexts(eq("u"), eq("s"), anyList(), eq(1_200));
    }
}
