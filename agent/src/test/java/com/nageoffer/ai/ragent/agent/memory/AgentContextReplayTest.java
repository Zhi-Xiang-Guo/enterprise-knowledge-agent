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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentContextCompactionMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 固定错误摘要，隔离“原话是否可见”这一个变量。导出的是阅读探针，排除长尾填充、工具执行和检索。 */
class AgentContextReplayTest {

    record Case(String id, String bucket, String utterance, String summary, String question, String expected) {
    }

    record Probe(String id, String bucket, String question, String expected,
                 String summary, String distractors, String recovered) {
    }

    @Test
    void exportControlledReadingProbes() throws IOException {
        ObjectMapper json = new ObjectMapper();
        List<Probe> probes = new ArrayList<>();
        try (var stream = getClass().getResourceAsStream("/context-engineering/reading-cases.json")) {
            for (Case item : json.readValue(stream, Case[].class)) {
                Probe probe = replay(item);
                assertThat(probe.summary()).doesNotContain(item.utterance());
                assertThat(probe.distractors()).startsWith(probe.summary()).doesNotContain(item.utterance());
                assertThat(probe.recovered()).startsWith(probe.summary()).containsOnlyOnce(item.utterance());
                assertThat(probe.recovered().length() - probe.summary().length()).isLessThanOrEqualTo(1_200);
                probes.add(probe);
            }
        }
        assertThat(probes).hasSize(16).extracting(Probe::id).doesNotHaveDuplicates();
        Path output = Path.of("target/context-replay/inputs.json");
        Files.createDirectories(output.getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), probes);
    }

    private Probe replay(Case item) {
        AgentMemoryProperties properties = new AgentMemoryProperties();
        properties.setContextWindowChars(8_000);
        properties.setRecallMaxChars(1_200);
        properties.setRecallCandidateLimit(16); // 固定首版阅读对照，升级策略见两代压缩回放
        AgentState state = AgentState.builder().userId("u").sessionId("s").build();
        List<Msg> messages = state.contextMutable();
        Map<String, String> texts = new HashMap<>();
        for (int turn = 1; turn <= 19; turn++) {
            String id = String.valueOf(turn);
            String text = turn == 6 ? item.utterance() : "列出图表 " + turn + " 的字段。";
            texts.put(id, text);
            messages.add(AgentContextSources.userMessage(text, id));
            messages.add(Msg.builder().role(MsgRole.ASSISTANT).textContent("图表说明。".repeat(53)).build());
        }
        messages.add(AgentContextSources.userMessage("还有哪些列？", "20"));
        messages.add(Msg.builder().role(MsgRole.ASSISTANT).textContent("列名。".repeat(550)).build());
        messages.add(AgentContextSources.userMessage(item.question(), "21"));
        assertThat(AgentContextChars.total(messages)).isGreaterThan(properties.resolveCompactTriggerChars());
        AgentConversationSummarizer stub = mock(AgentConversationSummarizer.class);
        when(stub.summarize(anyList(), any(), any())).thenReturn(item.summary());
        AgentContextCompactor compactor = new AgentContextCompactor(stub, properties, mock(AgentContextCompactionMapper.class));
        assertThat(compactor.compactInPlace(messages, run(state))).isTrue();

        String summary = messages.get(0).getTextContent();
        List<String> ids = AgentContextSources.read(messages.get(0));
        assertThat(ids).hasSize(16).contains("6").doesNotContain("20", "21");
        String recovered = project(state, ids, texts, properties);
        texts.put("6", "列出图表 6 的字段。");
        String distractors = project(state, ids, texts, properties);
        return new Probe(item.id(), item.bucket(), item.question(), item.expected(), summary, distractors, recovered);
    }

    private String project(AgentState state, List<String> ids, Map<String, String> texts, AgentMemoryProperties properties) {
        AgentMemoryRepository repository = mock(AgentMemoryRepository.class);
        when(repository.loadCompactedUserTexts("u", "s", ids, 1_200)).thenReturn(Map.copyOf(texts));
        AgentContextRecallMiddleware middleware = new AgentContextRecallMiddleware(repository, properties);
        AtomicReference<String> answer = new AtomicReference<>();
        middleware.onReasoning(null, run(state), new ReasoningInput(state.getContext(), List.of(), null), next -> {
            answer.set(next.messages().get(0).getTextContent());
            return Flux.empty();
        }).blockLast(Duration.ofSeconds(5));
        return answer.get();
    }

    private RuntimeContext run(AgentState state) {
        return RuntimeContext.builder().userId("u").sessionId("s").agentState(state).build();
    }
}
