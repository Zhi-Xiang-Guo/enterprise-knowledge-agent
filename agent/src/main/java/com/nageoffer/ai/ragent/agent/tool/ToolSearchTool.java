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

import com.nageoffer.ai.ragent.agent.trace.AgentToolBodyTracer;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.util.JsonUtils;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RequiredArgsConstructor
public final class ToolSearchTool implements AgentTool {
    public static final String TOOL_NAME = "search_tools";
    public static final String DISPLAY_NAME = "搜索可用工具";
    public static final String DISCOVERED_METADATA_KEY = "ragent_discovered_tools";
    public static final String DISCOVERED_ORDER_METADATA_KEY = "ragent_discovered_tool_order";
    private final AgentToolSearchService searchService;
    private final AgentSkillRegistry skillRegistry;
    private final int maxResults;

    @Override
    public String getName() { return TOOL_NAME; }

    @Override
    public String getDescription() {
        String groups = searchService.groupSummary(20);
        return "搜索办理业务所需的工具。业务工具默认隐藏；需要查询实时数据、日期、天气、订单或办理操作时，"
                + "先用业务关键词搜索；已知准确工具 ID 时优先传 select:<id>，多个 ID 用逗号分隔。"
                + "select: 只会加载准确匹配项，不做模糊扩展。命中工具的参数定义将在下一轮出现，再按定义调用，不要猜参数。"
                + "若结果标有 requiredSkills，请先 load_skill 加载其中一份手册。搜索不执行业务、不代替用户确认。"
                + "找不到可换关键词；知识库问题仍使用 search_knowledge。"
                + (groups.isEmpty() ? "" : "可搜索业务域：" + groups + "。");
    }

    @Override
    public Map<String, Object> getParameters() {
        return Map.of("type", "object", "properties", Map.of(
                "query", Map.of("type", "string", "description", "业务关键词，或 select:<准确工具ID>[,<准确工具ID>]",
                        "minLength", 1, "maxLength", 256),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", maxResults, "default", maxResults)),
                "required", List.of("query"), "additionalProperties", false);
    }

    @Override
    public boolean isReadOnly() { return true; }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return AgentToolBodyTracer.trace(this, param, () -> Mono.fromCallable(() -> execute(param))
                .subscribeOn(Schedulers.boundedElastic()));
    }

    private ToolResultBlock execute(ToolCallParam param) {
        Map<String, Object> input = param == null || param.getInput() == null ? Map.of() : param.getInput();
        Object raw = input.get("query");
        if (!(raw instanceof String query) || query.isBlank() || query.length() > 256) {
            return result(param, "query 必须是 1–256 字符的业务关键词或工具名", Map.of(), ToolResultState.ERROR);
        }
        int limit = maxResults;
        Object requested = input.get("limit");
        if (requested != null) {
            if (!(requested instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > maxResults) {
                return result(param, "limit 必须为 1–" + maxResults + " 的整数", Map.of(), ToolResultState.ERROR);
            }
            limit = ((Number) requested).intValue();
        }
        List<AgentToolSearchService.Match> matches = searchService.search(query, limit, skillRegistry.listEnabled(),
                param == null || param.getRuntimeContext() == null ? null : param.getRuntimeContext().getUserId());
        List<Map<String, Object>> summaries = matches.stream().map(match -> {
            var b = match.entry().binding();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("name", b.toolId());
            summary.put("displayName", b.displayName());
            summary.put("description", b.description().substring(0, Math.min(600, b.description().length())));
            summary.put("groups", match.entry().groups());
            summary.put("readOnly", b.readOnly());
            summary.put("requiresConfirmation", b.needsConfirm());
            summary.put("estimatedSchemaTokens", match.entry().schemaTokens());
            summary.put("requiredSkills", match.requiredSkills());
            return summary;
        }).toList();
        Map<String, String> versions = searchService.versions(matches.stream().map(m -> m.entry().binding().toolId()).toList());
        String output = JsonUtils.getJsonCodec().toJson(Map.of("tools", summaries, "message", matches.isEmpty()
                ? "没有找到匹配工具，请换用更具体的业务关键词或工具名。"
                : "符合技能前置条件的工具已可用，请在下一轮按参数定义调用。"));
        return result(param, output, discoveryMetadata(versions), ToolResultState.SUCCESS);
    }

    public static Map<String, Object> discoveryMetadata(Map<String, String> versions) {
        // PG jsonb 会重排对象键；数组保留排名，恢复后仍按搜索顺序披露。
        return Map.of(DISCOVERED_METADATA_KEY, versions,
                DISCOVERED_ORDER_METADATA_KEY, List.copyOf(versions.keySet()));
    }

    private static ToolResultBlock result(ToolCallParam param, String text, Map<String, Object> metadata, ToolResultState state) {
        String id = param == null || param.getToolUseBlock() == null ? null : param.getToolUseBlock().getId();
        return new ToolResultBlock(id, TOOL_NAME, List.of(TextBlock.builder().text(text).build()), metadata, state);
    }
}
