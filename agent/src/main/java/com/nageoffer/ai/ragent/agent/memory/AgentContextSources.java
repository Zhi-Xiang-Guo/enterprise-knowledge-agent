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

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.UserMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 只从服务端写入的消息元数据传递来源。模型生成的摘要、工具文本和 SDK 的随机消息 ID 均不参与寻址。
 */
public final class AgentContextSources {

    private static final String SOURCE = "ragent_user_message_id";
    private static final String SOURCES = "ragent_compacted_user_ids";
    private static final String OLDER = "ragent_compacted_older_ids";
    static final int RECENT_IDS = 16;
    static final int MAX_IDS = 48;

    private AgentContextSources() {
    }

    public static UserMessage userMessage(String question, String messageId) {
        return validId(messageId)
                ? UserMessage.builder().textContent(question).metadata(Map.of(SOURCE, messageId)).build()
                : new UserMessage(question);
    }

    /**
     * 逆序取最近一段连续来源，再转回对话顺序。遇到升级前没有来源的用户发言就停，
     * 避免跳过一次可能的改口，只给模型更早的原话。
     */
    static Map<String, Object> forSummary(List<Msg> prefix, int limit) {
        limit = Math.min(MAX_IDS, Math.max(RECENT_IDS, limit));
        LinkedHashSet<String> newest = new LinkedHashSet<>();
        for (int i = prefix.size() - 1; i >= 0 && newest.size() < limit; i--) {
            Msg message = prefix.get(i);
            if (message.getRole() != MsgRole.USER) {
                continue;
            }
            if (i == 0 && AgentContextCompactor.isSummary(message)) {
                List<String> previous = readCandidates(message, limit);
                for (int j = previous.size() - 1; j >= 0 && newest.size() < limit; j--) {
                    newest.add(previous.get(j));
                }
                break;
            }
            Object id = message.getMetadata().get(SOURCE);
            if (!(id instanceof String value) || !validId(value)) {
                break;
            }
            newest.add(value);
        }
        List<String> ids = new ArrayList<>(newest);
        Collections.reverse(ids);
        // 保持旧字段的含义和长度。旧版本忽略扩展字段即可继续读取最近 16 条。
        if (ids.size() > RECENT_IDS) {
            int split = ids.size() - RECENT_IDS;
            return Map.of(SOURCES, List.copyOf(ids.subList(split, ids.size())),
                    OLDER, List.copyOf(ids.subList(0, split)));
        }
        return ids.isEmpty() ? Map.of() : Map.of(SOURCES, List.copyOf(ids));
    }

    static List<String> read(Msg summary) {
        return validate(summary.getMetadata().get(SOURCES), RECENT_IDS);
    }

    static List<String> readCandidates(Msg summary, int limit) {
        List<String> recent = read(summary);
        if (recent.size() != RECENT_IDS || limit <= RECENT_IDS) {
            return recent;
        }
        List<String> older = validate(summary.getMetadata().get(OLDER), MAX_IDS - RECENT_IDS);
        if (older.isEmpty() || !Collections.disjoint(older, recent)) {
            return recent;
        }
        int start = Math.max(0, older.size() + recent.size() - limit);
        List<String> ids = new ArrayList<>(older.subList(start, older.size()));
        ids.addAll(recent);
        return List.copyOf(ids);
    }

    // 只使用本轮服务端标记的真实用户问题，不把工具补写的提示当作检索词。
    static String latestQuestion(List<Msg> messages) {
        for (int i = messages.size() - 1; i > 0; i--) {
            Msg message = messages.get(i);
            if (message.getRole() == MsgRole.USER) {
                Object source = message.getMetadata().get(SOURCE);
                return source instanceof String id && validId(id) ? message.getTextContent() : "";
            }
        }
        return "";
    }

    private static List<String> validate(Object raw, int limit) {
        if (!(raw instanceof List<?> values) || values.size() > limit) {
            return List.of();
        }
        List<String> ids = new ArrayList<>(values.size());
        for (Object item : values) {
            if (!(item instanceof String id) || !validId(id) || ids.contains(id)) {
                return List.of();
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    private static boolean validId(String id) {
        return id != null && !id.isBlank() && id.length() <= 20;
    }
}
