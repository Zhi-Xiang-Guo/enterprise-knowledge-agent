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

package com.nageoffer.ai.ragent.agent.tool;

import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 本地无模型压缩：公共字段提取 + 列名只写一次；不删行、不删异常、不截断字符串。 */
@Slf4j
public final class DemoLogResultReducer {
    private static final List<String> FIELDS = List.of(
            "event_timestamp", "log_level", "service_name", "trace_id", "log_message");
    private static final Set<String> PAGE_FIELDS = Set.of(
            "format", "total_count", "offset", "returned_count", "has_more", "next_offset", "records");

    private DemoLogResultReducer() { }

    public static CallToolResult reduce(String remoteName, CallToolResult raw) {
        // 仅处理已知 demo 契约。错误、多模态、structuredContent 和未知工具保持原样。
        if (!"demo_query_logs".equals(remoteName) || raw == null || Boolean.TRUE.equals(raw.isError())
                || raw.structuredContent() != null || raw.content() == null || raw.content().size() != 1
                || !(raw.content().get(0) instanceof TextContent text)) return raw;
        try {
            Map<?, ?> data = JsonUtils.getJsonCodec().fromJson(text.text(), Map.class);
            if (!"ragent.demo.logs.v1".equals(data.get("format")) || !data.keySet().equals(PAGE_FIELDS)
                    || !(data.get("records") instanceof List<?> records) || records.isEmpty()) return raw;
            List<Map<?, ?>> logs = new ArrayList<>();
            for (Object record : records) {
                if (!(record instanceof Map<?, ?> row) || !row.keySet().equals(Set.copyOf(FIELDS))
                        || row.values().stream().anyMatch(value -> !(value instanceof String))) return raw;
                logs.add(row);
            }
            Map<String, Object> shared = new LinkedHashMap<>();
            for (String field : List.of("service_name", "trace_id")) {
                Object first = logs.get(0).get(field);
                if (logs.stream().allMatch(row -> first.equals(row.get(field)))) shared.put(field, first);
            }
            List<String> columns = FIELDS.stream().filter(field -> !shared.containsKey(field)).toList();
            List<List<Object>> rows = logs.stream()
                    .map(row -> columns.stream().<Object>map(row::get).toList()).toList();
            Map<String, Object> compact = new LinkedHashMap<>();
            data.forEach((key, value) -> { if (!"records".equals(key)) compact.put((String) key, value); });
            compact.put("format", "ragent.demo.logs.table.v1");
            compact.put("shared", shared);
            compact.put("columns", columns);
            compact.put("rows", rows);
            String reduced = JsonUtils.getJsonCodec().toJson(compact);
            if (reduced.length() >= text.text().length()) return raw;
            log.info("MCP 日志本地压缩, tool={}, rawChars={}, contextChars={}",
                    remoteName, text.text().length(), reduced.length());
            return new CallToolResult(List.of(new TextContent(text.annotations(), reduced, text.meta())),
                    raw.isError(), null, raw.meta());
        } catch (RuntimeException e) {
            // demo 的优化失败不影响原工具结果；不把原始日志或解析异常内容打到应用日志中。
            log.debug("MCP 日志不符合 demo 压缩契约，保留原结果");
            return raw;
        }
    }
}
