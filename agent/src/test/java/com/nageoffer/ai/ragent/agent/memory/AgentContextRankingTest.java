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
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class AgentContextRankingTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rareConditionOutranksLaterGenericMatchesEvenWhenTheCorrectionIsNotAdjacent() {
        List<String> ids = ids(1, 36);
        Map<String, String> texts = filler(ids);
        texts.put("3", "春川画册的中文封底先用横排。");
        texts.put("6", "中文那一套用竖排，其他沿用。");
        var result = AgentContextQuoteSelector.select(ids, texts, "春川画册中文说明的排版最后是哪版？", 1_200);
        assertThat(result.ids()).containsSubsequence("3", "6", "33", "34", "35", "36");
        assertThat(result.text()).containsSubsequence("横排", "竖排");
    }

    @Test
    void scoresDoNotTreatARepeatedFragmentAsMultipleVotesAndTiesPreferNewerTurns() {
        List<String> ids = ids(1, 36);
        Map<String, String> texts = filler(ids);
        texts.put("1", "甲乙，".repeat(20));
        for (String id : List.of("3", "5", "7", "9")) {
            texts.put(id, "甲乙，编号" + id);
        }
        var result = AgentContextQuoteSelector.select(ids, texts, "甲乙用哪个代号？", 1_200);
        assertThat(result.ids()).doesNotContain("1").containsSubsequence("3", "5", "7", "9");
    }

    @Test
    void unrelatedChangesCannotCrowdOutEveryMatchForTheQuestion() {
        List<String> ids = ids(1, 40);
        Map<String, String> texts = filler(ids);
        texts.put("2", "白鹭场次是下午三点。");
        texts.put("3", "调整到四点。");
        for (String id : ids(24, 30)) {
            texts.put(id, "第 " + id + " 页的图表改为折线。");
        }
        var selected = AgentContextQuoteSelector.select(ids, texts, "白鹭几点？", 1_200);
        assertThat(selected.ids()).containsSubsequence("2", "3", "37", "38", "39", "40");
        assertThat(selected.ids()).contains("30");
    }

    @Test
    void nonLexicalParaphraseOutsideRecentQuotesRemainsUnrecoverable() {
        List<String> ids = ids(1, 40);
        Map<String, String> texts = filler(ids);
        texts.put("3", "展馆在周四闭馆。");
        var result = AgentContextQuoteSelector.select(ids, texts, "哪天不开放？", 1_200);
        assertThat(result.ids()).containsExactlyElementsOf(ids(25, 40));
        assertThat(result.text()).doesNotContain("周四");
    }

    @Test
    void absenceOfMatchingTermsOrAnActualNewUserMessageFallsBackToRecentQuotes() {
        List<String> ids = ids(1, 48);
        Map<String, String> texts = filler(ids);
        for (String question : new String[]{null, "   ", "📝", "其他内容呢"}) {
            var result = AgentContextQuoteSelector.select(ids, texts, question, 1_200);
            assertThat(result.ids()).containsExactlyElementsOf(ids(33, 48));
        }
        Msg summary = summary(AgentContextSources.forSummary(messages(1, 48), 48));
        Msg real = AgentContextSources.userMessage("用户问题", "49");
        Msg assistant = Msg.builder().role(MsgRole.ASSISTANT).textContent("助手复述").build();
        assertThat(AgentContextSources.latestQuestion(List.of(summary, real, assistant))).isEqualTo("用户问题");
        assertThat(AgentContextSources.latestQuestion(List.of(summary, real, new UserMessage("工具补充")))).isEmpty();
    }

    @Test
    void oldReadersSeeOnlyRecentIdsAndUnknownOrOverlappingOlderIdsAreNotTrusted() {
        for (int n : List.of(15, 16, 17, 48, 49)) {
            Msg msg = summary(AgentContextSources.forSummary(messages(1, n), 48));
            assertThat(AgentContextSources.read(msg)).containsExactlyElementsOf(ids(Math.max(1, n - 15), n));
            for (int limit : List.of(16, 17, 31, 48)) {
                assertThat(AgentContextSources.readCandidates(msg, limit))
                        .containsExactlyElementsOf(ids(Math.max(1, n - limit + 1), n));
            }
            assertThat(msg.getMetadata().toString()).doesNotContain("正文");
        }
        Map<String, Object> data = new HashMap<>(AgentContextSources.forSummary(messages(1, 48), 48));
        for (Object invalid : List.of(List.of("1", "1"), List.of("33"), ids(1, 33),
                List.of(""), List.of("x".repeat(21)), List.of(1), "33")) {
            data.put("ragent_compacted_older_ids", invalid);
            assertThat(AgentContextSources.readCandidates(summary(data), 48)).containsExactlyElementsOf(ids(33, 48));
        }
        data.put("ragent_compacted_user_ids", List.of("34", "34"));
        assertThat(AgentContextSources.readCandidates(summary(data), 48)).isEmpty();
    }

    @Test
    void rollingSourceHistoryIsBoundedAndStopsAtAnUntraceableMessage() {
        List<Msg> prefix = new ArrayList<>();
        prefix.add(summary(AgentContextSources.forSummary(messages(1, 40), 48)));
        prefix.addAll(messages(41, 70));
        var rolled = summary(AgentContextSources.forSummary(prefix, 48));
        assertThat(AgentContextSources.readCandidates(rolled, 48)).containsExactlyElementsOf(ids(23, 70));
        prefix.set(5, new UserMessage("缺少来源的旧消息"));
        var withGap = summary(AgentContextSources.forSummary(prefix, 48));
        assertThat(AgentContextSources.readCandidates(withGap, 48)).containsExactlyElementsOf(ids(46, 70));
    }

    @Test
    void sweepEveryPositionIncludingChangesOutsideTheRecoverableRange() {
        int recentPairs = 0;
        int focusedPairs = 0;
        for (int turn = 1; turn < 64; turn++) {
            List<String> all = ids(1, 64);
            Map<String, String> texts = filler(all);
            String old = String.valueOf(turn);
            String next = String.valueOf(turn + 1);
            texts.put(old, "青芒会签人先填老高。");
            texts.put(next, "用小秦。");
            String ask = "青芒会签人最后填谁？";
            var summary = summary(AgentContextSources.forSummary(messages(1, 64), 48));
            List<String> recent = AgentContextSources.read(summary);
            List<String> candidates = AgentContextSources.readCandidates(summary, 48);
            var v1 = AgentContextQuoteSelector.select(recent, texts, ask, 1_200);
            var selected = AgentContextQuoteSelector.select(candidates, texts, ask, 1_200);
            boolean pair1 = v1.ids().containsAll(List.of(old, next));
            boolean pair2 = selected.ids().containsAll(List.of(old, next));
            assertThat(pair1).as("recent pair at %d", turn).isEqualTo(turn >= 49);
            assertThat(pair2).as("focused pair at %d", turn).isEqualTo(turn >= 17);
            recentPairs += pair1 ? 1 : 0;
            focusedPairs += pair2 ? 1 : 0;
            texts.remove(next);
            var missing = AgentContextQuoteSelector.select(candidates, texts, ask, 1_200);
            assertThat(missing.ids()).doesNotContain(old, next);
            if (turn + 1 >= 17) {
                assertThat(missing.keepSummary()).isFalse();
            }
        }
        assertThat(recentPairs).isEqualTo(15);
        assertThat(focusedPairs).isEqualTo(47);
    }

    @Test
    void randomizedBudgetsNeverSplitEscapedUtf16LinesOrCrossAGap() throws Exception {
        Random random = new Random(20261215);
        for (int sample = 0; sample < 300; sample++) {
            int n = random.nextInt(1, 49);
            int gap = random.nextInt(n + 1);
            int limit = random.nextInt(1_201);
            List<String> ids = ids(1, n);
            Map<String, String> texts = new HashMap<>();
            for (String id : ids) {
                texts.put(id, id + " 改用 " + "🧭 \"中文\"\n".repeat(random.nextInt(1, 21)));
            }
            texts.remove(String.valueOf(gap));
            var result = AgentContextQuoteSelector.select(ids, texts, "中文改用哪个？", limit);
            assertThat(result.text().length()).as("sample %d", sample).isLessThanOrEqualTo(limit);
            assertThat(result.ids()).hasSizeLessThanOrEqualTo(16).doesNotHaveDuplicates();
            int previous = gap;
            List<String> lines = result.text().lines().filter(s -> s.startsWith("\"")).toList();
            assertThat(lines).hasSameSizeAs(result.ids());
            for (int i = 0; i < result.ids().size(); i++) {
                String id = result.ids().get(i);
                assertThat(Integer.parseInt(id)).isGreaterThan(previous);
                previous = Integer.parseInt(id);
                assertThat(JSON.readValue(lines.get(i), String.class)).isEqualTo(texts.get(id));
            }
            if (gap > 0) {
                assertThat(result.keepSummary()).isFalse();
            }
        }
    }

    private static Msg summary(Map<String, Object> data) {
        return Msg.builder().name("__compaction_summary__").role(MsgRole.USER)
                .textContent("摘要").metadata(data).build();
    }

    private static List<String> ids(int first, int last) {
        return IntStream.rangeClosed(first, last).mapToObj(String::valueOf).toList();
    }

    private static List<Msg> messages(int first, int last) {
        return ids(first, last).stream().<Msg>map(id -> AgentContextSources.userMessage("正文" + id, id)).toList();
    }

    private static Map<String, String> filler(List<String> ids) {
        Map<String, String> texts = new HashMap<>();
        ids.forEach(id -> texts.put(id, "第 " + id + " 张报表说明。"));
        return texts;
    }
}
