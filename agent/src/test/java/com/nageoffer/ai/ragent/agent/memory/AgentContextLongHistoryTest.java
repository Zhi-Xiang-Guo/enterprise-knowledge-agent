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

import com.fasterxml.jackson.databind.JsonNode;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重放两代代理模型返回的摘要，校验真实切点、来源、持久化往返与上行副本。
 * 原始 40 轮的摘要哈希由远程请求客户端生成。投影逻辑不接触答案、题型和证据轮次。
 */
class AgentContextLongHistoryTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path DATA = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize()
            .resolve("../resources/regression/context-engineering/long-history");

    record Wire(String content, String role) {
    }

    record Transcript(List<Msg> messages, Map<String, String> texts, String hash) {
    }

    record Projection(int candidates, List<String> selected, String extra) {
    }

    record Stats(int before, int after) {
    }

    record Case(String id, String historyHash, int fullChars, int tailChars, Stats first, Stats second,
                String summary, Projection recent, Projection focused) {
    }

    @Test
    void exportTwoGenerationRequests() throws IOException, NoSuchAlgorithmException {
        JsonNode seeds = JSON.readTree(DATA.resolve("interviewer.json").toFile());
        JsonNode background = JSON.readTree(DATA.resolve("background.json").toFile());
        JsonNode generations = JSON.readTree(DATA.resolve("generations.json").toFile()).get("cases");
        assertThat(seeds.size()).isEqualTo(12);
        assertThat(generations.size()).isEqualTo(seeds.size());
        List<Case> projections = new ArrayList<>();
        for (int i = 0; i < seeds.size(); i++) {
            JsonNode seed = seeds.get(i);
            JsonNode generated = generations.get(i);
            assertThat(generated.get("id")).isEqualTo(seed.get("id"));
            projections.add(replay(background, seed.get("turns"), seed.get("question").asText(), generated));
        }
        assertThat(projections).extracting(Case::id).doesNotHaveDuplicates();
        Case[] original = JSON.readValue(DATA.resolve("projections.json").toFile(), Case[].class);
        assertThat(projections).hasSameSizeAs(original);
        for (int i = 0; i < original.length; i++) {
            assertThat(projections.get(i)).usingRecursiveComparison().ignoringFields("focused").isEqualTo(original[i]);
        }
        Path file = Path.of("target/context-replay/long-inputs.json");
        Files.createDirectories(file.getParent());
        JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), projections);
        ContextReplayEvidence.verify(DATA.resolve("projections.json"), "results.json",
                List.of("full", "tail", "summary", "recent", "focused"));
        ContextReplayEvidence.verify(file, "tuned-results.json", List.of("focused"));
    }

    static Transcript build(JsonNode background, JsonNode overrides, String question)
            throws IOException, NoSuchAlgorithmException {
        List<Msg> history = new ArrayList<>();
        List<Wire> wire = new ArrayList<>();
        Map<String, String> texts = new HashMap<>();
        for (int i = 0; i < 40; i++) {
            String id = String.valueOf(i + 1);
            String topic = background.get("topics").get(i).asText();
            String user = background.get("questions").get(i % 8).asText().replace("{topic}", topic);
            String assistant = background.get("start").get(i % 8).asText().replace("{topic}", topic);
            for (int j = 0; j < 4; j++) {
                assistant += background.get("sections").get((i + j) % 6).asText();
            }
            if (overrides.has(id)) {
                user = overrides.get(id).asText();
                assistant = background.get("ack").asText();
            }
            texts.put(id, user);
            wire.add(new Wire(user, "user"));
            wire.add(new Wire(assistant, "assistant"));
            history.add(AgentContextSources.userMessage(user, id));
            history.add(Msg.builder().role(MsgRole.ASSISTANT).textContent(assistant).build());
        }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(wire)));
        history.add(AgentContextSources.userMessage(question, "41"));
        return new Transcript(history, texts, hash);
    }

    private Case replay(JsonNode background, JsonNode overrides, String question, JsonNode generated)
            throws IOException, NoSuchAlgorithmException {
        Transcript source = build(background, overrides, question);
        List<Msg> history = source.messages();
        String hash = source.hash();
        assertThat(hash).isEqualTo(generated.get("history_sha256").asText());

        AgentMemoryProperties config = spy(new AgentMemoryProperties());
        config.setContextWindowChars(8_000);
        config.setRecallMaxChars(1_200);
        config.setRecallCandidateLimit(48);
        AgentConversationSummarizer stub = mock(AgentConversationSummarizer.class);
        String first = generated.get("first").get("text").asText();
        String second = generated.get("second").get("text").asText();
        when(stub.summarize(anyList(), any(), any())).thenReturn(first, second);
        AgentContextCompactor compactor = new AgentContextCompactor(stub, config, mock(AgentContextCompactionMapper.class));
        AgentState state = AgentState.builder().userId("u").sessionId("s").build();
        state.contextMutable().addAll(history.subList(0, 45)); // 第 23 次提问
        // 控制组固定四轮原文，短回复时这四轮未必达到默认 20% 水位。
        // 只控制保留段长度，保证输入与已送往远端的 18 轮素材逐条一致。
        when(config.resolveKeepRecentChars()).thenReturn(AgentContextChars.total(history.subList(36, 45)));
        Stats round1 = compact(compactor, state);
        verify(stub).summarize(eq(history.subList(0, 36)), isNull(), any());
        state = AgentState.fromJsonString(state.toJson());
        state.contextMutable().addAll(history.subList(45, history.size()));
        when(config.resolveKeepRecentChars()).thenReturn(AgentContextChars.total(history.subList(72, 81)));
        Stats round2 = compact(compactor, state);
        // 经过 SDK 序列化，逐条核对模型收到的角色及文本。
        var captor = org.mockito.ArgumentCaptor.<List<Msg>>captor();
        verify(stub).summarize(captor.capture(), eq(first), any());
        assertThat(captor.getValue()).extracting(Msg::getTextContent)
                .containsExactlyElementsOf(history.subList(36, 72).stream().map(Msg::getTextContent).toList());
        assertThat(captor.getValue()).extracting(Msg::getRole)
                .containsExactlyElementsOf(history.subList(36, 72).stream().map(Msg::getRole).toList());

        state = AgentState.fromJsonString(state.toJson());
        String summary = state.getContext().get(0).getTextContent();
        assertThat(summary).endsWith(second);
        assertThat(state.getContext().subList(1, state.getContext().size())).extracting(Msg::getTextContent)
                .containsExactlyElementsOf(history.subList(72, 81).stream().map(Msg::getTextContent).toList());
        config.setRecallCandidateLimit(16);
        Projection recent = project(state, config, source.texts(), question, 36);
        config.setRecallCandidateLimit(48);
        Projection focused = project(state, config, source.texts(), question, 36);
        assertThat(state.getContext().get(0).getTextContent()).isEqualTo(summary);
        return new Case(generated.get("id").asText(), hash, AgentContextChars.total(history),
                AgentContextChars.total(history.subList(72, 81)), round1, round2, summary, recent, focused);
    }

    private Stats compact(AgentContextCompactor compactor, AgentState state) {
        int before = AgentContextChars.total(state.getContext());
        assertThat(before).isGreaterThan(6_400);
        assertThat(compactor.compactInPlace(state.contextMutable(), context(state))).isTrue();
        return new Stats(before, AgentContextChars.total(state.getContext()));
    }

    static Projection project(AgentState state, AgentMemoryProperties config, Map<String, String> texts,
                              String question, int end) {
        List<String> ids = IntStream.rangeClosed(Math.max(1, end - config.getRecallCandidateLimit() + 1), end)
                .mapToObj(String::valueOf).toList();
        AgentMemoryRepository repo = mock(AgentMemoryRepository.class);
        Map<String, String> rows = new HashMap<>(texts);
        rows.keySet().retainAll(ids);
        when(repo.loadCompactedUserTexts("u", "s", ids, 1_200)).thenReturn(rows);
        AtomicReference<List<Msg>> projected = new AtomicReference<>();
        AgentContextRecallMiddleware recall = new AgentContextRecallMiddleware(repo, config);
        recall.onReasoning(null, context(state), new ReasoningInput(state.getContext(), List.of(), null), request -> {
            projected.set(request.messages());
            return Flux.empty();
        }).blockLast(Duration.ofSeconds(5));
        verify(repo).loadCompactedUserTexts("u", "s", ids, 1_200);
        var selected = AgentContextQuoteSelector.select(ids, rows, question, 1_200);
        assertThat(selected.ids()).hasSizeLessThanOrEqualTo(16).doesNotHaveDuplicates();
        assertThat(selected.text().length()).isBetween(1, 1_200);
        assertThat(projected.get().get(0).getTextContent())
                .isEqualTo(state.getContext().get(0).getTextContent() + selected.text());
        assertThat(AgentContextChars.total(projected.get())).isLessThanOrEqualTo(8_000);
        return new Projection(ids.size(), selected.ids(), selected.text());
    }

    static RuntimeContext context(AgentState state) {
        return RuntimeContext.builder().userId("u").sessionId("s").agentState(state).build();
    }
}
