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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DemoLogResultReducerTest {
    @Test
    void shouldRoundTripEveryRowAndKeepErrorAtTailAndPagination() {
        Map<String, Object> page = page(false);
        CallToolResult raw = result(page);
        CallToolResult reduced = DemoLogResultReducer.reduce("demo_query_logs", raw);
        Map<?, ?> compact = parse(reduced);
        assertThat(text(reduced).length()).isLessThan(text(raw).length());
        assertThat(restore(compact)).isEqualTo(page.get("records"));
        assertThat(compact.get("next_offset")).isEqualTo(20);
        assertThat(text(reduced)).contains("最后的异常\\n堆栈 😀");
        assertThat(reduced.meta()).isEqualTo(raw.meta());
        assertThat(((TextContent) reduced.content().get(0)).meta()).isEqualTo(Map.of("source", "test"));
        assertThat(reduced.isError()).isFalse();
    }

    @Test
    void shouldKeepDifferentTracesInColumns() {
        Map<String, Object> page = page(true);
        Map<?, ?> compact = parse(DemoLogResultReducer.reduce("demo_query_logs", result(page)));
        assertThat(((Map<?, ?>) compact.get("shared")).containsKey("trace_id")).isFalse();
        assertThat(restore(compact)).isEqualTo(page.get("records"));
    }

    @Test
    void shouldPassThroughErrorsOtherToolsStructuredAndMultipleBlocks() {
        CallToolResult raw = result(page(false));
        assertThat(DemoLogResultReducer.reduce("query_order", raw)).isSameAs(raw);
        for (CallToolResult unsupported : List.of(
                new CallToolResult(raw.content(), true, null, raw.meta()),
                new CallToolResult(raw.content(), false, Map.of("records", List.of()), raw.meta()),
                new CallToolResult(List.of(new TextContent("part1"), new TextContent("part2")), false),
                new CallToolResult(List.of(new TextContent("not json")), false))) {
            assertThat(DemoLogResultReducer.reduce("demo_query_logs", unsupported)).isSameAs(unsupported);
        }
    }

    @Test
    void shouldNotSilentlyDropUnknownFieldsOrNulls() {
        Map<String, Object> page = page(false);
        page.put("new_server_field", "keep me");
        CallToolResult unknownPage = result(page);
        assertThat(DemoLogResultReducer.reduce("demo_query_logs", unknownPage)).isSameAs(unknownPage);
        page.remove("new_server_field");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) page.get("records");
        rows.get(0).put("stack_trace", "must not disappear");
        CallToolResult unknownRow = result(page);
        assertThat(DemoLogResultReducer.reduce("demo_query_logs", unknownRow)).isSameAs(unknownRow);
        rows.get(0).remove("stack_trace");
        rows.get(0).put("log_message", null);
        CallToolResult nullable = result(page);
        assertThat(DemoLogResultReducer.reduce("demo_query_logs", nullable)).isSameAs(nullable);
    }

    @Test
    void shouldNeverExpandSmallResults() {
        Map<String, Object> page = page(false);
        page.put("records", List.of());
        CallToolResult empty = result(page);
        assertThat(DemoLogResultReducer.reduce("demo_query_logs", empty)).isSameAs(empty);
        page.put("records", List.of(Map.of("event_timestamp", "t", "log_level", "I", "service_name", "s",
                "trace_id", "x", "log_message", "m")));
        CallToolResult small = result(page);
        assertThat(DemoLogResultReducer.reduce("demo_query_logs", small)).isSameAs(small);
    }

    static Map<String, Object> page(boolean mixedTrace) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("event_timestamp", "2026-10-01T10:00:%02d+08:00".formatted(i));
            row.put("log_level", i == 19 ? "ERROR" : "INFO");
            row.put("service_name", "payment-service");
            row.put("trace_id", mixedTrace && i > 9 ? "trace-2" : "trace-1");
            row.put("log_message", i == 19 ? "最后的异常\n堆栈 😀" : "request accepted");
            rows.add(row);
        }
        return new LinkedHashMap<>(Map.of("format", "ragent.demo.logs.v1", "total_count", 100,
                "offset", 0, "returned_count", 20, "has_more", true, "next_offset", 20, "records", rows));
    }

    static CallToolResult result(Map<String, Object> page) {
        return new CallToolResult(List.of(new TextContent(null, JsonUtils.getJsonCodec().toJson(page),
                Map.of("source", "test"))), false, null, Map.of("audit", "keep"));
    }

    private static String text(CallToolResult result) { return ((TextContent) result.content().get(0)).text(); }
    private static Map<?, ?> parse(CallToolResult result) {
        return JsonUtils.getJsonCodec().fromJson(text(result), Map.class);
    }
    private static List<Map<Object, Object>> restore(Map<?, ?> compact) {
        List<Map<Object, Object>> records = new ArrayList<>();
        List<?> columns = (List<?>) compact.get("columns");
        for (Object item : (List<?>) compact.get("rows")) {
            Map<Object, Object> row = new LinkedHashMap<>((Map<?, ?>) compact.get("shared"));
            for (int i = 0; i < columns.size(); i++) row.put(columns.get(i), ((List<?>) item).get(i));
            records.add(row);
        }
        return records;
    }
}
