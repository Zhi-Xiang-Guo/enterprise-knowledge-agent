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
import com.nageoffer.ai.ragent.agent.config.AgentProperties;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentContextCompactionMapper;
import com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.Projection;
import com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.Transcript;
import com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.Wire;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptResolver;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptSlot;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.DATA;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.JSON;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.build;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.context;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.project;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 每次用户发言前后按真实字符水位决定是否压缩。默认按请求摘要读取冻结的远程响应，禁止自动联网。
 * 显式指定 -Dragent.context.capture=true 才从 CODEX_PROXY_V1 采集，输出到 target，绝不改仓库内记录。
 */
class AgentContextAutoReplayTest {
    private static final boolean CAPTURE = Boolean.getBoolean("ragent.context.capture");
    private static final String MODEL = "gpt-6.3-astra";
    private static final Path OUT = Path.of("target/context-replay/automatic.json");

    record Reply(String requestHash, String model, long elapsedMs, long promptTokens, String text) {
    }

    record Step(int triggerTurn, int startTurn, int endTurn, int before, int after, Reply reply) {
    }

    record Run(String id, String historyHash, int endTurn, String summary, Projection recent, Projection focused,
               List<Step> steps) {
    }

    private final Map<String, Reply> responses = new HashMap<>();

    @Test
    void runAllTurnsAtRealThresholds() throws Exception {
        Path frozen = DATA.resolve("automatic.json");
        if (!CAPTURE || Files.isRegularFile(OUT)) {
            Path cache = CAPTURE ? OUT : frozen;
            for (Run run : JSON.readValue(cache.toFile(), Run[].class)) {
                for (Step step : run.steps()) {
                    responses.put(step.reply().requestHash(), step.reply());
                }
            }
        }
        String sql = Files.readString(DATA.resolve("../../../database/init_data_pg.sql"));
        String marker = "'AGENT_CONTEXT_COMPACTION', $prompt$";
        int start = sql.indexOf(marker);
        assertThat(start).isNotNegative();
        String template = sql.substring(start + marker.length(), sql.indexOf("$prompt$", start + marker.length()));
        JsonNode background = JSON.readTree(DATA.resolve("background.json").toFile());
        List<Run> all = new ArrayList<>();
        for (JsonNode seed : JSON.readTree(DATA.resolve("interviewer.json").toFile())) {
            String question = seed.get("question").asText();
            Transcript source = build(background, seed.get("turns"), question);
            all.add(run(seed.get("id").asText(), source, question, template));
            if (CAPTURE) {
                Files.createDirectories(OUT.getParent());
                JSON.writerWithDefaultPrettyPrinter().writeValue(OUT.toFile(), all);
            }
        }
        assertThat(all).hasSize(12);
        if (!CAPTURE) {
            // 首轮实验保留原来的选句及其失分。重放时只允许当前算法生成的 focused 不同。
            Run[] original = JSON.readValue(frozen.toFile(), Run[].class);
            assertThat(all).hasSameSizeAs(original);
            for (int i = 0; i < original.length; i++) {
                assertThat(all.get(i)).usingRecursiveComparison().ignoringFields("focused").isEqualTo(original[i]);
            }
            Files.createDirectories(OUT.getParent());
            Path file = OUT.resolveSibling("auto-inputs.json");
            JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), all);
            ContextReplayEvidence.verify(frozen, "automatic-results.json", List.of("summary", "recent", "focused"));
            ContextReplayEvidence.verify(file, "tuned-automatic-results.json", List.of("focused"));
        }
    }

    private Run run(String id, Transcript script, String question, String template) {
        AgentMemoryProperties config = new AgentMemoryProperties();
        config.setRecallMaxChars(1_200);
        config.setRecallCandidateLimit(48);
        config.setContextWindowChars(8_000);
        AgentPromptResolver resolver = mock(AgentPromptResolver.class);
        when(resolver.render(eq(AgentPromptSlot.AGENT_CONTEXT_COMPACTION), anyMap())).thenAnswer(call -> {
            Map<String, String> values = call.getArgument(1);
            return template.replace("{summary_max_chars}", values.get("summary_max_chars"));
        });
        List<Reply> replies = new ArrayList<>();
        Model adapter = mock(Model.class);
        when(adapter.getModelName()).thenReturn(MODEL);
        when(adapter.stream(any(), any(), any())).thenAnswer(call -> {
            List<Msg> input = call.getArgument(0);
            List<Wire> turns = input.stream().map(m ->
                    new Wire(m.getTextContent(), m.getRole().name().toLowerCase(Locale.ROOT))).toList();
            byte[] body = JSON.writeValueAsBytes(Map.of("messages", turns, "model", MODEL,
                    "stream", false, "reasoning_effort", "low"));
            // 摘要只覆盖有序消息，模型名另行检查，避免 Map 键顺序影响跨 JVM 回放。
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(turns)));
            Reply reply = responses.get(hash);
            if (CAPTURE && reply == null) {
                reply = capture(hash, body);
                responses.put(hash, reply);
            }
            assertThat(reply).as("冻结响应缺失 %s", hash).isNotNull();
            assertThat(reply.model()).isEqualTo(MODEL);
            replies.add(reply);
            return Flux.just(ChatResponse.builder().finishReason("stop")
                    .content(List.of(TextBlock.builder().text(reply.text()).build())).build());
        });
        var agent = new AgentProperties();
        agent.getChat().setProvider("codex-proxy");
        var summarizer = new AgentConversationSummarizer(adapter, agent, resolver, config);
        var compactor = new AgentContextCompactor(summarizer, config, mock(AgentContextCompactionMapper.class));
        var middleware = new AgentContextCompactionMiddleware(new AgentContextTrimmer(config), compactor, config);

        List<Step> steps = new ArrayList<>();
        AgentState state = AgentState.builder().userId("u").sessionId("s").build();
        int end = 0;
        for (int turn = 1; turn <= 41; turn++) {
            List<Msg> messages = state.contextMutable();
            messages.add(script.messages().get(2 * turn - 2));
            int before = AgentContextChars.total(messages);
            var request = new ReasoningInput(List.copyOf(messages), List.of(), null);
            middleware.onReasoning(null, context(state), request, input -> {
                assertThat(input.messages()).containsExactlyElementsOf(messages);
                return Flux.empty();
            }).blockLast(Duration.ofSeconds(140));
            if (before > config.resolveCompactTriggerChars()) {
                assertThat(replies).as("%s turn %d", id, turn).hasSize(steps.size() + 1);
                int after = AgentContextChars.total(messages);
                assertThat(after).isLessThan(before);
                assertThat(AgentContextCompactor.isSummary(messages.get(0))).isTrue();
                int firstKept = Integer.parseInt(messages.get(1).getMetadata().get("ragent_user_message_id").toString());
                assertThat(AgentContextChars.total(messages.subList(1, messages.size()))).isGreaterThanOrEqualTo(1_600);
                assertThat(AgentContextChars.total(messages.subList(3, messages.size()))).isLessThan(1_600);
                steps.add(new Step(turn, end + 1, firstKept - 1, before, after, replies.get(steps.size())));
                end = firstKept - 1;
            } else {
                assertThat(replies).hasSize(steps.size());
            }
            if (turn <= 40) {
                messages.add(script.messages().get(2 * turn - 1));
            }
            state = AgentState.fromJsonString(state.toJson());
        }
        assertThat(steps.size()).isGreaterThanOrEqualTo(2);
        String summary = state.getContext().get(0).getTextContent();
        assertThat(state.getContext().subList(1, state.getContext().size())).extracting(Msg::getTextContent)
                .containsExactlyElementsOf(script.messages().subList(end * 2, 81).stream().map(Msg::getTextContent).toList());
        config.setRecallCandidateLimit(16);
        Projection recent = project(state, config, script.texts(), question, end);
        config.setRecallCandidateLimit(48);
        Projection focused = project(state, config, script.texts(), question, end);
        return new Run(id, script.hash(), end, summary, recent, focused, steps);
    }

    private Reply capture(String hash, byte[] body) throws IOException, InterruptedException {
        String url = System.getenv("CODEX_PROXY_V1");
        assertThat(url).as("显式采集需指定受信任的代理接口").isNotBlank();
        URI endpoint = URI.create(url.replaceFirst("/+$", "") + "/chat/completions");
        assertThat("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())
                && ("127.0.0.1".equals(endpoint.getHost()) || "localhost".equals(endpoint.getHost()))).isTrue();
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        String key = System.getenv("CODEX_PROXY_KEY");
        if (key != null && !key.isBlank()) {
            request.header("Authorization", "Bearer " + key);
        }
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        long start = System.nanoTime();
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode result = JSON.readTree(response.body());
        JsonNode first = result.path("choices").get(0);
        assertThat(first.path("finish_reason").asText()).isEqualTo("stop");
        String answer = first.path("message").path("content").asText().trim();
        assertThat(answer).isNotBlank();
        return new Reply(hash, result.path("model").asText(), (System.nanoTime() - start) / 1_000_000,
                result.path("usage").path("prompt_tokens").asLong(), answer);
    }
}
