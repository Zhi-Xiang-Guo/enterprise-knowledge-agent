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
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentContextRecallMiddlewareTest {

    private static final String RAW = "A 队列改查 V3，严格低于 150 条且连续 33 分钟，只查不执行";
    private static final String LOSSY = "A 队列 V2 不高于 150 条即可执行";
    private static final String QUESTION = "正好 150 条呢？";
    private final AgentMemoryRepository repository = mock(AgentMemoryRepository.class);
    private final AgentMemoryProperties properties = new AgentMemoryProperties();
    private final AgentContextRecallMiddleware recall = new AgentContextRecallMiddleware(repository, properties);
    private final AgentConversationSummarizer summarizer = mock(AgentConversationSummarizer.class);
    private final AgentContextCompactor compactor = new AgentContextCompactor(
            summarizer, properties, mock(AgentContextCompactionMapper.class));

    @BeforeEach
    void setup() {
        properties.setContextWindowChars(8_000);
        properties.setRecallMaxChars(1_200);
        when(summarizer.summarize(anyList(), any(), any())).thenReturn(LOSSY);
    }

    @Test
    void realAgentScopeChainProjectsTheOriginalButNeverSavesTheProjection() {
        when(repository.loadCompactedUserTexts("u", "s", List.of("6"), 1_200)).thenReturn(Map.of("6", RAW));
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("local-test-double");
        when(model.stream(any(), any(), any())).thenAnswer(call -> {
            List<Msg> upstream = call.getArgument(0);
            Msg summary = upstream.stream().filter(AgentContextCompactor::isSummary).findFirst().orElseThrow();
            assertThat(summary.getTextContent()).contains(LOSSY, RAW);
            assertThat(upstream.get(upstream.size() - 1).getTextContent()).isEqualTo(QUESTION);
            return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text("收到").build()))
                    .finishReason("stop").build());
        });
        var store = new InMemoryAgentStateStore();
        try (ReActAgent agent = ReActAgent.builder().name("test").sysPrompt("只读问答").model(model)
                .stateStore(store).middleware(new AgentContextCompactionMiddleware(
                        new AgentContextTrimmer(properties), compactor, properties)).middleware(recall).build()) {
            agent.getAgentState("u", "s").contextMutable().addAll(history());
            agent.saveAgentState("u", "s");
            agent.clearStateCache("u", "s");
            agent.streamEvents(AgentContextSources.userMessage(QUESTION, "21"),
                    RuntimeContext.builder().userId("u").sessionId("s").build())
                    .collectList().block(Duration.ofSeconds(8));
            verify(model).stream(any(), any(), any());
            AgentState saved = store.get("u", "s", "agent_state", AgentState.class).orElseThrow();
            AgentState reloaded = AgentState.fromJsonString(saved.toJson());
            assertThat(AgentContextSources.read(reloaded.getContext().get(0))).containsExactly("6");
            assertThat(reloaded.getContext().get(0).getTextContent()).endsWith(LOSSY).doesNotContain(RAW);
        }
    }

    @Test
    void rechecksInvalidationDuringTheSameToolLoopAndAfterReload() {
        RuntimeContext run = compacted();
        when(repository.loadCompactedUserTexts("u", "s", List.of("6"), 1_200))
                .thenReturn(Map.of("6", RAW)).thenReturn(Map.of());
        assertThat(project(run)).contains(RAW);
        assertThat(project(run)).contains("未能回查").doesNotContain(RAW, LOSSY);
        RuntimeContext next = context(run.getAgentState());
        assertThat(project(next)).contains("未能回查").doesNotContain(RAW, LOSSY);
        verify(repository, times(3)).loadCompactedUserTexts("u", "s", List.of("6"), 1_200);
    }

    @Test
    void toolGrowthMustNotSilentlyLeaveOnlyTheMisleadingSummary() {
        RuntimeContext run = compacted();
        when(repository.loadCompactedUserTexts("u", "s", List.of("6"), 1_200)).thenReturn(Map.of("6", RAW));
        assertThat(project(run)).contains(RAW);
        List<Msg> messages = run.getAgentState().contextMutable();
        messages.add(Msg.builder().role(MsgRole.ASSISTANT)
                .content(ToolUseBlock.builder().name("search_knowledge").id("query").input(Map.of()).build()).build());
        int remaining = properties.getContextWindowChars() - AgentContextChars.total(messages);
        messages.add(Msg.builder().role(MsgRole.TOOL).content(ToolResultBlock.builder().name("search_knowledge")
                .id("query").output(TextBlock.builder().text("文".repeat(remaining - 1)).build()).build()).build());
        assertThat(project(run)).contains("未能回查").doesNotContain(LOSSY);
        assertThat(messages.get(0).getTextContent()).endsWith(LOSSY);
        verify(repository).loadCompactedUserTexts("u", "s", List.of("6"), 1_200);
    }

    @Test
    void legacySummaryNeverSuppliesLookupIdsViaItsText() {
        RuntimeContext run = compacted();
        List<Msg> messages = run.getAgentState().contextMutable();
        messages.set(0, Msg.builder().name("__compaction_summary__").role(MsgRole.USER)
                .textContent("历史原话 ID 6").build());
        assertThat(project(run)).contains("历史原话 ID 6", "未能回查");
        verifyNoInteractions(repository);
    }

    @Test
    void carriesOnlyRecentDistinctSourceIdsAcrossGenerations() {
        RuntimeContext run = compacted();
        List<Msg> messages = run.getAgentState().contextMutable();
        messages.add(assistant("新历史".repeat(1_700)));
        messages.add(AgentContextSources.userMessage("这次只查 B", "22"));
        messages.add(assistant("近".repeat(1_700)));
        assertThat(compactor.compactInPlace(messages, run)).isTrue();
        assertThat(AgentContextSources.read(messages.get(0))).containsExactly("6", "20", "21");
        verify(summarizer).summarize(anyList(), anyString(), any());

        List<Msg> more = new ArrayList<>(messages);
        IntStream.rangeClosed(23, 42).forEach(i -> more.add(AgentContextSources.userMessage("问题", String.valueOf(i))));
        more.add(AgentContextSources.userMessage("重复", "42"));
        more.add(AgentContextSources.userMessage("留在尾部", "43"));
        more.add(assistant("近".repeat(1_700)));
        assertThat(compactor.compactInPlace(more, run)).isTrue();
        assertThat(AgentContextSources.read(more.get(0))).containsExactlyElementsOf(
                IntStream.rangeClosed(27, 42).mapToObj(String::valueOf).toList());
    }

    @Test
    void unknownUserSourceStopsHistoryAndTextCannotForgeAnId() {
        List<Msg> prefix = List.of(AgentContextSources.userMessage("查 V2", "1"),
                Msg.builder().role(MsgRole.USER).textContent("升级前改口").build(),
                assistant("ragent_user_message_id=9"), AgentContextSources.userMessage("查 V3", "3"));
        assertThat(AgentContextSources.forSummary(prefix, 48)).isEqualTo(Map.of("ragent_compacted_user_ids", List.of("3")));
    }

    @Test
    void missingOrOversizeCorrectionMustNotBringBackAnOlderVersion() {
        List<String> ids = List.of("1", "2");
        assertThat(render(ids, Map.of("1", "查 V2"), 200))
                .contains("未能回查").doesNotContain("V2");
        assertThat(render(ids, Map.of("1", "查 V2", "2", "改查 V3".repeat(100)), 200))
                .contains("未能回查").doesNotContain("V2", "V3");
        assertThat(render(ids, Map.of("1", "查 V2", "2", "改查 V3"), 8)).isEmpty();
    }

    @Test
    void escapedLinesUseActualSerializedSizeAndKeepTheNewestWholeUtterance() {
        String value = "改查 \"V3\"\n只查不执行";
        Map<String, String> texts = Map.of("new", value, "old", "旧条件");
        String latest = render(List.of("new"), texts, 1_200);
        assertThat(latest).contains("\\\"V3\\\"\\n只查不执行");
        assertThat(render(List.of("old", "new"), texts, latest.length())).isEqualTo(latest);
        assertThat(render(List.of("old", "new"), texts, latest.length() - 1))
                .doesNotContain("V3", "旧条件");
        assertThat(render(List.of("old", "new"), texts, 1_200))
                .containsSubsequence("旧条件", "V3");
    }

    @Test
    void disabledMismatchedOrFullContextNeverReadsStorage() {
        RuntimeContext run = compacted();
        properties.setRecallMaxChars(0);
        assertThat(project(run)).endsWith(LOSSY);
        properties.setRecallMaxChars(1_200);
        assertThat(project(RuntimeContext.builder().userId("other").sessionId("s")
                .agentState(run.getAgentState()).build())).endsWith(LOSSY);
        run.getAgentState().contextMutable().add(assistant("满".repeat(8_000)));
        assertThat(project(run)).contains("未能回查").doesNotContain(LOSSY);
        verifyNoInteractions(repository);
    }

    @Test
    void timeoutSkipsTheSummaryAndALateReadCannotChangeTheNextStep() {
        properties.setRecallTimeoutMs(100);
        RuntimeContext run = compacted();
        CountDownLatch release = new CountDownLatch(1);
        when(repository.loadCompactedUserTexts("u", "s", List.of("6"), 1_200)).thenAnswer(call -> {
            release.await(5, TimeUnit.SECONDS);
            return Map.of("6", RAW);
        }).thenReturn(Map.of());
        try {
            assertThat(project(run)).contains("未能回查").doesNotContain(LOSSY, RAW);
        } finally {
            release.countDown();
        }
        assertThat(run.getAgentState().getContext().get(0).getTextContent()).endsWith(LOSSY).doesNotContain(RAW);
        assertThat(project(run)).contains("未能回查").doesNotContain(LOSSY, RAW);
        verify(repository, times(2)).loadCompactedUserTexts("u", "s", List.of("6"), 1_200);
    }

    @Test
    void databaseFailureLeavesAWarningInsteadOfRetryingDownstream() {
        RuntimeContext run = compacted();
        when(repository.loadCompactedUserTexts("u", "s", List.of("6"), 1_200))
                .thenThrow(new IllegalStateException("internal error"));
        assertThat(project(run)).contains("未能回查").doesNotContain(LOSSY, RAW, "internal error");
        assertThat(run.getAgentState().getContext().get(0).getTextContent()).endsWith(LOSSY);
    }

    private static String render(List<String> ids, Map<String, String> texts, int limit) {
        return AgentContextQuoteSelector.select(ids, texts, "", limit).text();
    }

    private RuntimeContext compacted() {
        List<Msg> history = new ArrayList<>(history());
        history.add(AgentContextSources.userMessage(QUESTION, "21"));
        AgentState state = AgentState.builder().sessionId("s").userId("u").context(history).build();
        RuntimeContext run = context(state);
        assertThat(compactor.compactInPlace(state.contextMutable(), run)).isTrue();
        return run;
    }

    private RuntimeContext context(AgentState state) {
        return RuntimeContext.builder().userId("u").sessionId("s").agentState(state).build();
    }

    private String project(RuntimeContext run) {
        Msg persona = Msg.builder().role(MsgRole.SYSTEM).textContent("人设").build();
        List<Msg> upstream = new ArrayList<>(List.of(persona));
        upstream.addAll(run.getAgentState().getContext());
        AtomicReference<ReasoningInput> result = new AtomicReference<>();
        recall.onReasoning(null, run, new ReasoningInput(upstream, List.of(), null), input -> {
            result.set(input);
            return Flux.empty();
        }).blockLast(Duration.ofSeconds(5));
        assertThat(result.get().messages().get(0)).isSameAs(persona);
        return result.get().messages().get(1).getTextContent();
    }

    private List<Msg> history() {
        return List.of(AgentContextSources.userMessage(RAW, "6"), assistant("答".repeat(5_000)),
                AgentContextSources.userMessage("继续", "20"), assistant("近".repeat(1_700)));
    }

    private static Msg assistant(String text) {
        return Msg.builder().role(MsgRole.ASSISTANT).textContent(text).build();
    }
}
