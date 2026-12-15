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

package com.nageoffer.ai.ragent.mcp.executor.common;

import cn.hutool.json.JSONUtil;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.HashSet;

import static org.assertj.core.api.Assertions.assertThat;

class DemoLogQueryMcpExecutorTest {
    private final DemoLogQueryMcpExecutor executor = new DemoLogQueryMcpExecutor();

    @Test
    void shouldReturnAbout3kCharsOfValidJsonByDefault() {
        CallToolResult result = call(Map.of());
        String text = text(result);
        assertThat(result.isError()).isFalse();
        assertThat(text.length()).isBetween(2700, 3000);
        var data = JSONUtil.parseObj(text);
        assertThat(data.getInt("total_count")).isEqualTo(100);
        assertThat(data.getBool("has_more")).isTrue();
        assertThat(data.getJSONArray("records").size()).isEqualTo(data.getInt("returned_count"));
        assertThat(text).contains("ERROR", "TimeoutException");
    }

    @Test
    void shouldPageThroughAllFilteredRowsWithoutLossOrDuplicates() {
        int offset = 0;
        var timestamps = new HashSet<String>();
        while (true) {
            String text = text(call(Map.of("traceId", "demo-trace-002", "maxChars", 512, "offset", offset)));
            assertThat(text.length()).isLessThanOrEqualTo(512);
            var page = JSONUtil.parseObj(text);
            assertThat(page.getInt("total_count")).isEqualTo(50);
            var rows = page.getJSONArray("records");
            assertThat(rows).isNotEmpty();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.getJSONObject(i);
                assertThat(row.getStr("trace_id")).isEqualTo("demo-trace-002");
                assertThat(timestamps.add(row.getStr("event_timestamp"))).isTrue();
            }
            if (!page.getBool("has_more")) {
                assertThat(page.get("next_offset")).isEqualTo(cn.hutool.json.JSONNull.NULL);
                break;
            }
            int next = page.getInt("next_offset");
            assertThat(next).isGreaterThan(offset);
            offset = next;
        }
        assertThat(timestamps).hasSize(50);
    }

    @Test
    void shouldReturnAnEmptyPageForUnknownTrace() {
        var page = JSONUtil.parseObj(text(call(Map.of("traceId", "absent"))));
        assertThat(page.getJSONArray("records")).isEmpty();
        assertThat(page.getBool("has_more")).isFalse();
    }

    @Test
    void shouldRejectInvalidBudgetsAndOffsets() {
        for (Object max : new Object[]{0, 511, 30001, 512.5, "3000", Double.NaN})
            assertThat(call(Map.of("maxChars", max)).isError()).isTrue();
        assertThat(call(Map.of("offset", -1)).isError()).isTrue();
        assertThat(call(Map.of("traceId", "absent", "offset", 1)).isError()).isTrue();
        assertThat(call(Map.of("traceId", 123)).isError()).isTrue();
    }

    private CallToolResult call(Map<String, Object> args) {
        return executor.handleCall(new CallToolRequest(DemoLogQueryMcpExecutor.TOOL_ID, args));
    }
    private String text(CallToolResult result) { return ((TextContent) result.content().get(0)).text(); }
}
