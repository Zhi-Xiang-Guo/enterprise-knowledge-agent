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
import com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.Transcript;
import com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.Wire;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;

import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.DATA;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.JSON;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextLongHistoryTest.build;
import static org.assertj.core.api.Assertions.assertThat;

/** 独立于采集脚本验算输入、原话来源、答案与分母。只读合成素材和已冻结的模型输出。 */
final class ContextReplayEvidence {
    private static final String SYSTEM = "你在回答最后一条用户追问。只参考当前会话，不查资料、不调用工具。"
            + "按同一事项最后明确表达的值作答，临时举例、助手转述和未确定的讨论不能覆盖确认。"
            + "只返回 JSON 对象，不加代码块。value 是原文中的短值字符串，保留大小写、前导零、符号、空格和单位。"
            + "如果有用户原话，quote 必须是支持该值的那一整条用户发言，逐字包含原有标点。"
            + "最新提问也可以是依据。只在摘要中出现、没有原始发言时仍可答确定的值，但 quote 必须为 null。"
            + "不能确定值时返回 {\"value\":\"UNKNOWN\",\"quote\":null}。";
    private static final String QUESTION_HASH = "546531733d7ffd61e3837113cd12d61853feb9d6088d78472a055fc8e8a9858d";

    private ContextReplayEvidence() {
    }

    static void verify(Path inputs, String reportName, List<String> arms) throws IOException, NoSuchAlgorithmException {
        JsonNode report = JSON.readTree(DATA.resolve(reportName).toFile());
        JsonNode seeds = JSON.readTree(DATA.resolve("interviewer.json").toFile());
        JsonNode background = JSON.readTree(DATA.resolve("background.json").toFile());
        JsonNode projections = JSON.readTree(inputs.toFile());
        assertThat(report.at("/sha256/interviewer.json").asText()).isEqualTo(QUESTION_HASH);
        for (Path file : List.of(inputs, DATA.resolve("interviewer.json"), DATA.resolve("background.json"),
                DATA.resolve("read_history.py"), DATA.resolve("summaries.py"), DATA.resolve("../remote_probe.py"),
                DATA.resolve("../replay.py"))) {
            assertThat(sha256(Files.readAllBytes(file))).as("%s, %s", reportName, file.getFileName())
                    .isEqualTo(report.path("sha256").path(file.getFileName().toString()).asText());
        }
        assertThat(seeds.size()).isEqualTo(12);
        assertThat(projections.size()).isEqualTo(seeds.size());
        assertThat(report.path("cases").size()).isEqualTo(seeds.size());
        assertThat(report.path("totals").size()).isEqualTo(arms.size());
        Map<String, int[]> totals = new HashMap<>();
        for (int i = 0; i < seeds.size(); i++) {
            JsonNode seed = seeds.get(i);
            JsonNode input = projections.get(i);
            JsonNode row = report.get("cases").get(i);
            assertThat(row.get("id")).isEqualTo(seed.get("id")).isEqualTo(input.get("id"));
            Transcript script = build(background, seed.get("turns"), seed.get("question").asText());
            assertThat(script.hash()).isEqualTo(input.get("historyHash").asText());
            List<String> seen = new ArrayList<>();
            for (JsonNode run : row.get("runs")) {
                String arm = run.path("arm").asText();
                seen.add(arm);
                List<Integer> visible = verifyRequest(script, input, run, arm, report);
                score(seed, script, run, visible, totals.computeIfAbsent(arm, key -> new int[3]));
            }
            assertThat(seen).containsExactlyInAnyOrderElementsOf(arms);
        }
        totals.forEach((arm, counts) -> {
            JsonNode total = report.path("totals").get(arm);
            assertThat(total.get("value_ok").intValue()).isEqualTo(counts[0]);
            assertThat(total.get("source_visible").intValue()).isEqualTo(counts[1]);
            assertThat(total.get("joint").intValue()).isEqualTo(counts[2]);
        });
    }

    private static List<Integer> verifyRequest(Transcript script, JsonNode input, JsonNode run, String arm,
                                               JsonNode report) throws IOException, NoSuchAlgorithmException {
        List<Wire> messages = new ArrayList<>(List.of(new Wire(SYSTEM, "system")));
        List<Integer> visible = new ArrayList<>();
        int end = "full".equals(arm) ? 0 : input.path("endTurn").asInt(36);
        if (!"full".equals(arm) && !"tail".equals(arm)) {
            String summary = input.get("summary").asText();
            if ("recent".equals(arm) || "focused".equals(arm)) {
                JsonNode projection = input.get(arm);
                String extra = projection.get("extra").asText();
                assertThat(extra.length()).isLessThanOrEqualTo(1_200);
                for (JsonNode n : projection.get("selected")) {
                    visible.add(Integer.valueOf(n.asText()));
                }
                assertThat(visible).hasSizeLessThanOrEqualTo(16).isSorted().doesNotHaveDuplicates()
                        .allSatisfy(n -> assertThat(n).isBetween(1, end));
                List<String> quotes = extra.lines().filter(line -> line.startsWith("\"")).toList();
                assertThat(quotes).hasSameSizeAs(visible);
                for (int i = 0; i < quotes.size(); i++) {
                    assertThat(JSON.readValue(quotes.get(i), String.class))
                            .isEqualTo(script.texts().get(visible.get(i).toString()));
                }
                summary += extra;
            }
            messages.add(new Wire(summary, "user"));
        }
        script.messages().subList(2 * end, 81).forEach(m ->
                messages.add(new Wire(m.getTextContent(), m.getRole().name().toLowerCase(Locale.ROOT))));
        IntStream.rangeClosed(end + 1, 41).forEach(visible::add);
        assertThat(JSON.valueToTree(visible).equals(run.get("visible"))).isTrue();
        int chars = messages.stream().skip(1).mapToInt(m -> m.content().length()).sum();
        assertThat(chars).isEqualTo(run.get("input_chars").intValue());
        if (!"full".equals(arm)) {
            assertThat(chars).isLessThanOrEqualTo(8_000);
        }
        // 与远程客户端的 sort_keys=True 保持一致。Wire 字段顺序为 content, role。
        var request = new TreeMap<>(Map.of("messages", messages, "model", report.get("proxy_model").asText(),
                "reasoning_effort", report.get("effort").asText(), "stream", false));
        assertThat(sha256(JSON.writeValueAsBytes(request))).as("%s %s", input.get("id"), arm)
                .isEqualTo(run.at("/completion/request_sha256").asText());
        return visible;
    }

    private static void score(JsonNode seed, Transcript script, JsonNode run, List<Integer> visible, int[] counts)
            throws IOException {
        JsonNode answer = JSON.readTree(run.at("/completion/text").asText());
        boolean value = seed.get("expected").equals(answer.get("value")) && answer.has("quote");
        boolean unknown = "UNKNOWN".equals(seed.path("expected").asText());
        boolean present = false;
        boolean quote = unknown && value && answer.path("quote").isNull();
        for (JsonNode evidence : seed.get("evidence")) {
            int turn = evidence.intValue();
            if (visible.contains(turn)) {
                present = true;
                quote |= script.messages().get(2 * turn - 2).getTextContent().equals(answer.path("quote").asText());
            }
        }
        assertThat(run.get("value_ok").booleanValue()).isEqualTo(value);
        if (unknown) {
            assertThat(run.get("source_visible").isNull()).isTrue();
        } else {
            assertThat(run.get("source_visible").booleanValue()).isEqualTo(present);
        }
        assertThat(run.get("quote_ok").booleanValue()).isEqualTo(quote);
        assertThat(run.get("joint").booleanValue()).isEqualTo(value && quote);
        counts[0] += value ? 1 : 0;
        counts[1] += present ? 1 : 0;
        counts[2] += value && quote ? 1 : 0;
    }

    private static String sha256(byte[] data) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
