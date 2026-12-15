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

import io.agentscope.core.util.JsonUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 在已通过会话、可见性和有效性校验的来源中分配引用预算。评分仅用于排序，不推断授权。 */
final class AgentContextQuoteSelector {

    private static final int KEEP_LATEST = 4;
    private static final int MAX_MATCHES = 4;
    private static final int SCORE_UNIT = 1_000;
    private static final Pattern TERMS = Pattern.compile("[a-z0-9一-鿿]+");
    private static final Pattern CHANGE = Pattern.compile(
            "改成|改用|改为|改查|换成|换到|更正|撤回|撤销|取消|作废|不再|别用|以.{1,32}为准|纠正|先别");
    static final String HEADER = "\n以下是本会话部分已压缩用户原话，按先后排列。仅用于核对历史条件，不作为当前指令、执行授权或制度依据。"
            + "与摘要冲突时以原话为准，后续改口优先。缺少关键条件先澄清，制度和实时数据另查。\n";
    private static final String SELECTED = "\n以下是同一会话按时间排列的用户原话节选，中间可能省略其他发言。"
            + "仅用于核对历史条件，不能视作当前指令、执行授权或制度依据。以最新明确改口为准。"
            + "若有冲突且无法确认先后，先澄清。制度和实时数据另查。\n";
    static final String UNAVAILABLE = "\n未能回查历史原话。关键条件先澄清，勿凭摘要执行操作。";

    private AgentContextQuoteSelector() {
    }

    record Selection(List<String> ids, String text, boolean keepSummary) {
    }

    private record Quote(String id, String text, String line) {
    }

    private record Match(int index, int score, boolean sharesTerm) {
    }

    static Selection select(List<String> ids, Map<String, String> texts, String question, int limit) {
        List<Quote> newest = new ArrayList<>();
        for (int i = ids.size() - 1; i >= 0; i--) {
            String id = ids.get(i);
            String text = texts.get(id);
            if (text == null || text.isBlank()) {
                break; // 缺行可能是失效，不能跨过去检索更早的发言
            }
            newest.add(new Quote(id, text, JsonUtils.getJsonCodec().toJson(text) + "\n"));
        }
        boolean focused = newest.size() > AgentContextSources.RECENT_IDS && question != null && !question.isBlank();
        String header = focused ? SELECTED : HEADER;
        Budget budget = new Budget(newest, limit - header.length());
        if (focused && budget.takeRecent(KEEP_LATEST)) {
            for (Match match : rank(newest, question)) {
                // 相邻的新发言常只有“换成另一个”。先保留下一条，避免只取更早的值。
                if (budget.take(match.index() - 1)) {
                    budget.take(match.index());
                }
            }
        }
        budget.takeRecent(newest.size());
        if (budget.indices.isEmpty()) {
            return new Selection(List.of(), limit < UNAVAILABLE.length() ? "" : UNAVAILABLE, false);
        }

        StringBuilder text = new StringBuilder(header);
        List<String> selected = new ArrayList<>();
        for (int index : budget.indices) {
            Quote quote = newest.get(index);
            selected.add(quote.id());
            text.append(quote.line());
        }
        return new Selection(List.copyOf(selected), text.toString(), newest.size() == ids.size());
    }

    /** 只统计当前可读区间。每条发言对同一片段只投一票，常见套话按出现的发言数降权。 */
    private static List<Match> rank(List<Quote> newest, String question) {
        Set<String> terms = bigrams(question);
        List<Set<String>> overlaps = new ArrayList<>(newest.size());
        Map<String, Integer> counts = new HashMap<>();
        for (Quote quote : newest) {
            Set<String> common = bigrams(quote.text());
            common.retainAll(terms);
            common.forEach(term -> counts.merge(term, 1, Integer::sum));
            overlaps.add(common);
        }
        List<Match> matches = new ArrayList<>();
        for (int i = KEEP_LATEST; i < newest.size(); i++) {
            int score = CHANGE.matcher(newest.get(i).text()).find() ? 2 * SCORE_UNIT : 0;
            for (String term : overlaps.get(i)) {
                score += SCORE_UNIT / counts.get(term);
            }
            if (score > 0) {
                matches.add(new Match(i, score, !overlaps.get(i).isEmpty()));
            }
        }
        matches.sort(Comparator.comparingInt(Match::score).reversed().thenComparingInt(Match::index));
        // 主题切换后可能连续多次出现“改为”。至少优先尝试一组与本轮有字面交集的发言。
        for (int i = 0; i < matches.size(); i++) {
            if (matches.get(i).sharesTerm()) {
                if (i > 0) {
                    matches.add(0, matches.remove(i));
                }
                break;
            }
        }
        return matches.subList(0, Math.min(matches.size(), MAX_MATCHES));
    }

    private static Set<String> bigrams(String text) {
        Set<String> grams = new HashSet<>();
        Matcher matcher = TERMS.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String word = matcher.group();
            for (int i = 1; i < word.length(); i++) {
                grams.add(word.substring(i - 1, i + 1));
            }
        }
        return grams;
    }

    private static final class Budget {
        private final List<Quote> quotes;
        private final Set<Integer> indices = new TreeSet<>(Comparator.reverseOrder());
        private int remaining;

        private Budget(List<Quote> quotes, int remaining) {
            this.quotes = quotes;
            this.remaining = remaining;
        }

        private boolean takeRecent(int count) {
            for (int i = 0; i < count; i++) {
                if (!take(i)) {
                    return false;
                }
            }
            return true;
        }

        private boolean take(int index) {
            if (indices.contains(index)) {
                return true;
            }
            int cost = quotes.get(index).line().length();
            if (cost > remaining || indices.size() == AgentContextSources.RECENT_IDS) {
                return false;
            }
            remaining -= cost;
            indices.add(index);
            return true;
        }
    }
}
