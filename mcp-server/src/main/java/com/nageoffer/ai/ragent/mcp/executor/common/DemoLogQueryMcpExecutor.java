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

import com.nageoffer.ai.ragent.mcp.config.McpToolAnnotations;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults;
import com.nageoffer.ai.ragent.mcp.executor.McpToolSchema;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.nageoffer.ai.ragent.mcp.executor.McpToolSchema.integer;
import static com.nageoffer.ai.ragent.mcp.executor.McpToolSchema.string;

/** 固定模拟日志，不读取真实日志；默认返回不超过 3000 字符的完整 JSON 页。 */
@Component
public class DemoLogQueryMcpExecutor {
    public static final String TOOL_ID = "demo_query_logs";
    public static final String FORMAT = "ragent.demo.logs.v1";

    @Bean
    public McpServerFeatures.SyncToolSpecification demoLogQueryToolSpecification() {
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(Tool.builder().name(TOOL_ID)
                        .description("查询模拟支付日志，演示客户端本地压缩；默认最多 3000 字符。"
                                + "next_offset 非空时可翻页；这不是生产日志。")
                        .inputSchema(McpToolSchema.object()
                                .optional(string("traceId", "过滤模拟 trace：demo-trace-001 / demo-trace-002"))
                                .optional(integer("maxChars", "原始 JSON 页字符预算，512..30000，默认 3000").defaultTo(3000))
                                .optional(integer("offset", "匹配结果中的行偏移，默认 0").defaultTo(0))
                                .build())
                        .annotations(McpToolAnnotations.READ_ONLY).build())
                .callHandler((exchange, request) -> handleCall(request)).build();
    }

    CallToolResult handleCall(CallToolRequest request) {
        try {
            Map<String, Object> args = McpToolResults.args(request);
            if (!List.of("traceId", "maxChars", "offset").containsAll(args.keySet()))
                throw new IllegalArgumentException("未知参数");
            int maxChars = integerArg(args, "maxChars", 3000, 512, 30000);
            int offset = integerArg(args, "offset", 0, 0, 100);
            Object trace = args.get("traceId");
            if (trace != null && !(trace instanceof String))
                throw new IllegalArgumentException("traceId 必须是字符串");
            List<Map<String, Object>> matches = sampleLogs().stream()
                    .filter(row -> trace == null || trace.equals(row.get("trace_id"))).toList();
            if (offset > matches.size()) throw new IllegalArgumentException("offset 超出匹配结果范围");
            List<Map<String, Object>> page = new ArrayList<>();
            String result = encodePage(matches.size(), offset, page);
            for (int i = offset; i < matches.size(); i++) {
                page.add(matches.get(i));
                String candidate = encodePage(matches.size(), offset, page);
                if (candidate.length() > maxChars) {
                    page.remove(page.size() - 1);
                    break;
                }
                result = candidate;
            }
            return McpToolResults.success(result);
        } catch (IllegalArgumentException e) {
            return McpToolResults.error(e.getMessage());
        }
    }

    private static int integerArg(Map<String, Object> args, String name, int fallback, int min, int max) {
        Object value = args.get(name);
        if (!args.containsKey(name)) return fallback;
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())
                || number.doubleValue() != number.intValue() || number.intValue() < min || number.intValue() > max)
            throw new IllegalArgumentException(name + " 必须是 " + min + ".." + max + " 的整数");
        return number.intValue();
    }

    private static String encodePage(int total, int offset, List<Map<String, Object>> page) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("format", FORMAT);
        data.put("total_count", total);
        data.put("offset", offset);
        data.put("returned_count", page.size());
        data.put("has_more", offset + page.size() < total);
        data.put("next_offset", offset + page.size() < total ? offset + page.size() : null);
        data.put("records", page);
        // Hutool 默认省略 null；显式保留 next_offset，确保空页与末页契约一致。
        return new cn.hutool.json.JSONObject(data, cn.hutool.json.JSONConfig.create().setIgnoreNullValue(false)).toString();
    }

    private static List<Map<String, Object>> sampleLogs() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            int phase = i % 4;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("event_timestamp", "2026-10-01T10:%02d:%02d+08:00".formatted(i / 60, i % 60));
            row.put("log_level", phase == 3 ? "ERROR" : phase == 2 ? "WARN" : "INFO");
            row.put("service_name", "payment-service");
            row.put("trace_id", i < 50 ? "demo-trace-001" : "demo-trace-002");
            row.put("log_message", switch (phase) {
                case 0 -> "Payment request accepted";
                case 1 -> "Calling account-service";
                case 2 -> "Account RPC slow; retry scheduled";
                default -> "TimeoutException: account-service exceeded 2000ms";
            });
            rows.add(row);
        }
        return rows;
    }
}
