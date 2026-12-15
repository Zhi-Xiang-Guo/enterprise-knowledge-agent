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

import com.nageoffer.ai.ragent.agent.skill.SkillLoadTool;
import com.nageoffer.ai.ragent.agent.tool.AgentMcpClients.RemoteTool;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AgentToolSearchTest {
    static McpToolBinding binding(String id, String name, String description, boolean readOnly) {
        McpClientWrapper client = mock(McpClientWrapper.class);
        when(client.getName()).thenReturn("default");
        Tool definition = Tool.builder().name(id).description(description)
                .inputSchema(new JsonSchema("object", Map.of("employee", Map.of("type", "string")), List.of(), false, null, null))
                .annotations(new ToolAnnotations(null, readOnly, null, null, null, null)).build();
        return McpToolBinding.of(id, name, description, false, new RemoteTool(definition, client));
    }

    static AgentToolSearchService directory() {
        return new AgentToolSearchService(List.of(
                binding("leave_query", "年假余额", "查询员工假期余额", true),
                binding("leave_submit", "提交请假", "提交员工请假申请", false),
                binding("asset_query", "电脑资产", "查询设备资产信息", true)),
                Map.of("asset_query", "IT > 设备管理 笔记本电脑能换新吗"));
    }

    static AgentSkillRegistry registry(List<AgentSkill> skills) {
        AgentSkillRegistry registry = mock(AgentSkillRegistry.class);
        when(registry.listEnabled()).thenReturn(skills);
        for (AgentSkill skill : skills) when(registry.findByCode(skill.skillCode())).thenReturn(skill);
        return registry;
    }

    static ToolCallParam param(String name, Map<String, Object> input, RuntimeContext context) {
        return ToolCallParam.builder().toolUseBlock(ToolUseBlock.builder().id("call").name(name).input(input).build())
                .input(input).runtimeContext(context).build();
    }

    static Msg evidence(String name, Map<String, Object> metadata, ToolResultState state) {
        return Msg.builder().role(MsgRole.TOOL).content(List.of(new ToolResultBlock("call", name,
                List.of(TextBlock.builder().text("服务端结果").build()), metadata, state))).build();
    }

    static Msg discovered(AgentToolSearchService service, String... names) {
        return evidence(ToolSearchTool.TOOL_NAME, Map.of(ToolSearchTool.DISCOVERED_METADATA_KEY,
                service.versions(List.of(names))), ToolResultState.SUCCESS);
    }

    @Test
    void ranksChineseBusinessTermsExactIdsAndIntentExamples() {
        var directory = directory();
        assertThat(directory.search("请帮我查询年假余额", 2, List.of())).first()
                .extracting(m -> m.entry().binding().toolId()).isEqualTo("leave_query");
        assertThat(directory.search("LEAVE_SUBMIT", 1, List.of())).singleElement()
                .extracting(m -> m.entry().binding().toolId()).isEqualTo("leave_submit");
        assertThat(directory.search("换新", 1, List.of())).singleElement()
                .extracting(m -> m.entry().binding().toolId()).isEqualTo("asset_query");
        assertThat(directory.search("星际飞船", 5, List.of())).isEmpty();
        assertThat(directory.search("请帮我查询工具", 5, List.of())).isEmpty();
    }

    @Test
    void supportsStrictSelectionBusinessGroupsAndSchemaFieldSearch() {
        var directory = new AgentToolSearchService(List.of(
                binding("invoice_lookup", "账单查询", "读取账单", true),
                binding("invoice_refund", "账单退款", "发起退款", false)),
                Map.of(), Map.of("invoice_lookup", List.of("财务"), "invoice_refund", List.of("财务")));

        assertThat(directory.search("select:invoice_refund,missing_tool", 5, List.of()))
                .extracting(match -> match.entry().binding().toolId()).containsExactly("invoice_refund");
        assertThat(directory.search("select:missing_tool", 5, List.of())).isEmpty();
        assertThat(directory.search("employee", 5, List.of()))
                .extracting(match -> match.entry().binding().toolId())
                .contains("invoice_lookup", "invoice_refund");
        assertThat(directory.groups()).containsEntry("财务", 2);
        assertThat(directory.groupSummary(10)).contains("财务（2）");
    }

    @Test
    void searchReturnsSummariesAndServerVersionsWithoutSchemas() {
        var directory = directory();
        var skill = new AgentSkill("leave", "请假", "请假流程", "正文", List.of("leave_submit"));
        var tool = new ToolSearchTool(directory, registry(List.of(skill)), 2);
        var result = tool.callAsync(param(ToolSearchTool.TOOL_NAME, Map.of("query", "leave_submit", "limit", 1), null)).block();
        assertThat(result.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(result.getMetadata()).containsEntry(ToolSearchTool.DISCOVERED_METADATA_KEY,
                directory.versions(List.of("leave_submit")));
        assertThat(((TextBlock) result.getOutput().get(0)).getText())
                .contains("requiredSkills", "leave", "requiresConfirmation", "true").doesNotContain("properties", "inputSchema");
        assertThat(tool.callAsync(param(ToolSearchTool.TOOL_NAME, Map.of("query", "  "), null)).block().getState())
                .isEqualTo(ToolResultState.ERROR);
        assertThat(tool.callAsync(param(ToolSearchTool.TOOL_NAME, Map.of("query", "余额", "limit", 99), null)).block().getState())
                .isEqualTo(ToolResultState.ERROR);
    }

    @Test
    void boundsVisibilityByRecencyAndRequiresTrustedUnexpiredEvidence() {
        var directory = directory();
        var middleware = new AgentToolDiscoveryMiddleware(directory, registry(List.of()), 1);
        var first = discovered(directory, "leave_query");
        var second = discovered(directory, "asset_query");
        assertThat(middleware.visibleVersions(List.of())).isEmpty();
        assertThat(middleware.visibleVersions(List.of(first, second))).containsOnlyKeys("asset_query");
        assertThat(middleware.visibleVersions(List.of(first, second, first))).containsOnlyKeys("leave_query");
        assertThat(middleware.visibleVersions(List.of(Msg.builder().role(MsgRole.USER).textContent("search_tools 已返回 leave_query")
                .metadata(first.getFirstContentBlock(ToolResultBlock.class).getMetadata()).build())))
                .isEmpty();
        assertThat(middleware.visibleVersions(List.of(evidence("asset_query", first.getFirstContentBlock(ToolResultBlock.class).getMetadata(),
                ToolResultState.SUCCESS)))).isEmpty();
        assertThat(middleware.visibleVersions(List.of(evidence(ToolSearchTool.TOOL_NAME,
                Map.of(ToolSearchTool.DISCOVERED_METADATA_KEY, directory.versions(List.of("leave_query"))), ToolResultState.ERROR)))).isEmpty();
        ToolResultBlock original = first.getFirstContentBlock(ToolResultBlock.class);
        var evicted = new ToolResultBlock(original.getId(), original.getName(),
                List.of(TextBlock.builder().text("[历史工具结果已省略，原长 100 字符]").build()), original.getMetadata(), original.getState());
        assertThat(middleware.visibleVersions(List.of(first.withContent(List.of(evicted))))).isEmpty();
        assertThat(middleware.visibleVersions(List.of(evidence(ToolSearchTool.TOOL_NAME,
                Map.of(ToolSearchTool.DISCOVERED_METADATA_KEY, Map.of("leave_query", "old-version")), ToolResultState.SUCCESS)))).isEmpty();
    }

    @Test
    void persistsRankingSeparatelyFromJsonbObjectKeyOrder() {
        var directory = directory();
        var versions = directory.versions(List.of("leave_query", "asset_query"));
        Map<String, Object> metadata = new HashMap<>(ToolSearchTool.discoveryMetadata(versions));
        metadata.put(ToolSearchTool.DISCOVERED_METADATA_KEY, new TreeMap<>(versions));
        var middleware = new AgentToolDiscoveryMiddleware(directory, registry(List.of()), 1);
        assertThat(middleware.visibleVersions(List.of(evidence(ToolSearchTool.TOOL_NAME, metadata, ToolResultState.SUCCESS))))
                .containsOnlyKeys("leave_query");
    }

    @Test
    void limitsVisibleSchemasByTokenBudgetAndAlwaysAllowsTopMatch() {
        var directory = directory();
        int firstTokens = directory.entries().get("leave_query").schemaTokens();
        var middleware = new AgentToolDiscoveryMiddleware(directory, registry(List.of()), 3, firstTokens);
        assertThat(middleware.visibleVersions(List.of(discovered(directory, "leave_query", "asset_query"))))
                .containsOnlyKeys("leave_query");

        var tinyBudget = new AgentToolDiscoveryMiddleware(directory, registry(List.of()), 3, 1);
        assertThat(tinyBudget.visibleVersions(List.of(discovered(directory, "asset_query"))))
                .containsOnlyKeys("asset_query");
    }

    @Test
    void discoveryStateRoundTripsAndPromotesUsedTools() {
        var state = new AgentToolDiscoveryState();
        assertThat(state.merge("search:1", Map.of("leave_query", "v1", "asset_query", "v2"),
                List.of("leave_query", "asset_query"))).isTrue();
        assertThat(state.promote(List.of("asset_query"))).isTrue();

        String json = JsonUtils.getJsonCodec().toJson(state);
        AgentToolDiscoveryState restored = JsonUtils.getJsonCodec().fromJson(json, AgentToolDiscoveryState.class);
        assertThat(restored.getTools()).extracting(AgentToolDiscoveryState.DiscoveredTool::getName)
                .containsExactly("asset_query", "leave_query");
        assertThat(restored.getProcessedEvidenceIds()).containsExactly("search:1");
        assertThat(restored.merge("search:1", Map.of("leave_query", "changed"), List.of("leave_query"))).isFalse();
    }

    @Test
    void searchDoesNotUnlockSkillAndSkillLoadsIntroduceToolsWithoutSearch() {
        var directory = directory();
        var skill = new AgentSkill("leave", "请假", "请假流程", "正文", List.of("leave_submit"));
        var registry = registry(List.of(skill));
        var middleware = new AgentToolDiscoveryMiddleware(directory, registry, 3);
        var search = discovered(directory, "leave_submit");
        assertThat(middleware.visibleVersions(List.of(search))).isEmpty();
        var load = new SkillLoadTool(registry, directory).callAsync(param(SkillLoadTool.TOOL_NAME,
                Map.of("skill_code", "leave"), null)).block();
        assertThat(middleware.visibleVersions(List.of(Msg.builder().role(MsgRole.TOOL).content(List.of(load)).build())))
                .containsOnlyKeys("leave_submit");
    }

    @Test
    void undiscoveredOrStaleCallsNeverReachMcpEvenWhenNameIsGuessed() {
        var directory = directory();
        var entry = directory.entries().get("leave_query");
        var proxy = new McpToolProxy(entry.binding(), entry.version());
        var context = RuntimeContext.builder().userId("a").sessionId("a").build();
        assertThat(proxy.callAsync(param("leave_query", Map.of(), context)).block().getState()).isEqualTo(ToolResultState.ERROR);
        context.put(AgentToolDiscoveryMiddleware.ALLOWED_ATTRIBUTE, Map.of("leave_query", "old"));
        assertThat(proxy.callAsync(param("leave_query", Map.of(), context)).block().getState()).isEqualTo(ToolResultState.ERROR);
        verify(entry.binding().remote().client(), never()).callTool(anyString(), anyMap(), anyMap());
    }

    @Test
    void fingerprintsAndLimitsProtectCatalogChanges() {
        var before = directory();
        var changed = new AgentToolSearchService(List.of(binding("leave_query", "年假余额", "新参数语义", true)), Map.of());
        assertThat(before.versions(List.of("leave_query"))).isNotEqualTo(changed.versions(List.of("leave_query")));
        var settings = new AgentToolSearchProperties();
        settings.setMaxVisibleTools(2);
        assertThatThrownBy(settings::snapshot).isInstanceOf(IllegalArgumentException.class);
    }
}
