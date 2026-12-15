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

import com.nageoffer.ai.ragent.agent.memory.AgentContextTrimmer;
import com.nageoffer.ai.ragent.agent.skill.SkillLoadTool;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.*;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.function.Function;

/**
 * Schema 按会话披露。可信工具结果合并进独立会话状态，聊天压缩不丢发现事实，也不修改共享 Toolkit。
 * 每轮按最近使用、技能门禁、数量与 token 预算重算工作集；版本变化后旧发现自动失效。
 */
public final class AgentToolDiscoveryMiddleware implements MiddlewareBase {
    public static final String ALLOWED_ATTRIBUTE = "ragent_discovered_tool_versions";
    public static final String CALL_VERSIONS_METADATA = "ragent_call_tool_versions";
    static final String DISCOVERY_STATE_KEY = "ragent_tool_discovery_v1";
    private final AgentToolSearchService searchService;
    private final AgentSkillRegistry skillRegistry;
    private final int maxVisibleTools;
    private final int maxSchemaTokens;
    private final boolean discoveryEnabled;

    public AgentToolDiscoveryMiddleware(AgentToolSearchService searchService,
                                        AgentSkillRegistry skillRegistry, int maxVisibleTools) {
        this(searchService, skillRegistry, maxVisibleTools, Integer.MAX_VALUE);
    }

    public AgentToolDiscoveryMiddleware(AgentToolSearchService searchService,
                                        AgentSkillRegistry skillRegistry,
                                        int maxVisibleTools, int maxSchemaTokens) {
        this(searchService, skillRegistry, maxVisibleTools, maxSchemaTokens, true);
    }

    public AgentToolDiscoveryMiddleware(AgentToolSearchService searchService, AgentSkillRegistry skillRegistry,
                                        int maxVisibleTools, int maxSchemaTokens, boolean discoveryEnabled) {
        this.discoveryEnabled = discoveryEnabled;
        this.searchService = searchService;
        this.skillRegistry = skillRegistry;
        this.maxVisibleTools = maxVisibleTools;
        this.maxSchemaTokens = maxSchemaTokens;
    }

    @Override
    public int order() { return 0; }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
                                       Function<ReasoningInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            AgentToolDiscoveryState discovery = loadState(agent, context);
            boolean changed = mergeEvidence(discovery, input.messages(), false);
            if (changed) saveState(agent, context, discovery);
            Map<String, String> visible = visibleVersions(discovery, input.messages(), userId(context, agent));
            context.put(ALLOWED_ATTRIBUTE, visible);
            List<ToolSchema> tools = input.tools().stream()
                    .filter(t -> !searchService.entries().containsKey(t.getName()) || visible.containsKey(t.getName()))
                    .toList();
            return next.apply(new ReasoningInput(input.messages(), tools, input.options()));
        });
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext context, ActingInput input,
                                    Function<ActingInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            // 确认续跑可能直接 acting，不能依赖前一段请求的 RuntimeContext。
            AgentState state = RuntimeContext.resolveAgentState(context, agent);
            List<Msg> messages = state == null ? List.of() : state.getContext();
            AgentToolDiscoveryState discovery = loadState(agent, context);
            boolean changed = mergeEvidence(discovery, messages, false);
            Map<String, String> visible = new LinkedHashMap<>(visibleVersions(discovery, messages, userId(context, agent)));
            Map<String, String> pinned = pendingVersions(messages);
            for (ToolUseBlock call : input.toolCalls()) {
                var entry = searchService.entries().get(call.getName());
                if (entry != null && pinned.containsKey(call.getId())) {
                    // 固定待确认定义；目录重建后不允许以新 Schema 执行旧批准。
                    if (!entry.version().equals(pinned.get(call.getId()))) visible.remove(call.getName());
                    else if (entry.binding().remote().policy().allows(userId(context, agent)) && skillAllows(call.getName(), messages)) visible.put(call.getName(), entry.version());
                }
            }
            changed |= discovery.promote(input.toolCalls().stream().map(ToolUseBlock::getName).toList());
            if (changed) saveState(agent, context, discovery);
            context.put(ALLOWED_ATTRIBUTE, Map.copyOf(visible));
            stampCalls(state, input.toolCalls(), visible, pinned);
            return next.apply(input);
        });
    }

    Map<String, String> visibleVersions(List<Msg> messages) {
        AgentToolDiscoveryState transientState = new AgentToolDiscoveryState();
        mergeEvidence(transientState, messages, true);
        return visibleVersions(transientState, messages, null);
    }

    private Map<String, String> visibleVersions(AgentToolDiscoveryState discovery, List<Msg> messages, String userId) {
        List<AgentSkill> skills = skillRegistry.listEnabled();
        Set<String> loaded = loadedSkills(messages);
        Map<String, String> visible = new LinkedHashMap<>();
        int tokens = 0;
        List<AgentToolDiscoveryState.DiscoveredTool> candidates = discoveryEnabled ? discovery.getTools()
                : searchService.entries().values().stream().map(entry -> new AgentToolDiscoveryState.DiscoveredTool(
                        entry.binding().toolId(), entry.version())).toList();
        for (AgentToolDiscoveryState.DiscoveredTool discovered : candidates) {
            var entry = searchService.entries().get(discovered.getName());
            if (entry == null || !entry.binding().remote().policy().allows(userId) || !entry.version().equals(discovered.getVersion())
                    || !skillAllows(discovered.getName(), skills, loaded)) continue;
            if (discoveryEnabled && visible.size() >= maxVisibleTools) break;
            if (discoveryEnabled && !visible.isEmpty() && tokens + entry.schemaTokens() > maxSchemaTokens) continue;
            visible.put(discovered.getName(), discovered.getVersion());
            tokens += entry.schemaTokens();
        }
        return Collections.unmodifiableMap(visible);
    }

    private boolean mergeEvidence(AgentToolDiscoveryState state, List<Msg> messages, boolean syntheticIds) {
        boolean changed = false;
        int sequence = 0;
        for (Msg msg : messages) {
            if (msg.getRole() != MsgRole.TOOL) continue;
            for (ToolResultBlock result : msg.getContentBlocks(ToolResultBlock.class)) {
                sequence++;
                if (!usable(result) || !(ToolSearchTool.TOOL_NAME.equals(result.getName())
                        || SkillLoadTool.TOOL_NAME.equals(result.getName()))) continue;
                Object raw = result.getMetadata().get(ToolSearchTool.DISCOVERED_METADATA_KEY);
                if (!(raw instanceof Map<?, ?> versionsRaw)) continue;
                Map<String, String> versions = new LinkedHashMap<>();
                versionsRaw.forEach((name, version) -> {
                    if (name instanceof String key && version instanceof String value) versions.put(key, value);
                });
                Object orderRaw = result.getMetadata().get(ToolSearchTool.DISCOVERED_ORDER_METADATA_KEY);
                Collection<String> order = orderRaw instanceof List<?> list
                        ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                        : versions.keySet();
                String evidenceId = syntheticIds ? "transient-" + sequence
                        : result.getId() == null ? null : result.getName() + ":" + result.getId();
                changed |= state.merge(evidenceId, versions, order);
            }
        }
        return changed;
    }

    private AgentToolDiscoveryState loadState(Agent agent, RuntimeContext context) {
        if (!(agent instanceof ReActAgent reactAgent)) return new AgentToolDiscoveryState();
        return reactAgent.getStateStore().get(userId(context, agent), sessionId(context, agent),
                DISCOVERY_STATE_KEY, AgentToolDiscoveryState.class).orElseGet(AgentToolDiscoveryState::new);
    }

    private void saveState(Agent agent, RuntimeContext context, AgentToolDiscoveryState state) {
        if (agent instanceof ReActAgent reactAgent) {
            reactAgent.getStateStore().save(userId(context, agent), sessionId(context, agent), DISCOVERY_STATE_KEY, state);
        }
    }

    private String userId(RuntimeContext context, Agent agent) {
        AgentState state = RuntimeContext.resolveAgentState(context, agent);
        return context.getUserId() != null ? context.getUserId() : state == null ? null : state.getUserId();
    }

    private String sessionId(RuntimeContext context, Agent agent) {
        AgentState state = RuntimeContext.resolveAgentState(context, agent);
        return context.getSessionId() != null ? context.getSessionId() : state == null ? null : state.getSessionId();
    }

    private boolean skillAllows(String name, List<Msg> messages) {
        return skillAllows(name, skillRegistry.listEnabled(), loadedSkills(messages));
    }

    private static boolean skillAllows(String name, List<AgentSkill> skills, Set<String> loaded) {
        List<AgentSkill> gates = skills.stream().filter(s -> s.toolIds().contains(name)).toList();
        return gates.isEmpty() || gates.stream().anyMatch(s -> loaded.contains(s.skillCode()));
    }

    private static Set<String> loadedSkills(List<Msg> messages) {
        Set<String> loaded = new HashSet<>();
        messages.stream().filter(m -> m.getRole() == MsgRole.TOOL)
                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                .filter(r -> usable(r) && SkillLoadTool.TOOL_NAME.equals(r.getName()))
                .forEach(r -> {
                    Object code = r.getMetadata().get(SkillLoadTool.LOADED_SKILL_METADATA_KEY);
                    if (code instanceof String value) loaded.add(value);
                });
        return loaded;
    }

    private static boolean usable(ToolResultBlock result) {
        return result.getState() == ToolResultState.SUCCESS && !AgentContextTrimmer.isEvicted(result);
    }

    private static Map<String, String> pendingVersions(List<Msg> messages) {
        Map<String, String> result = new HashMap<>();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (message.getRole() != MsgRole.ASSISTANT) continue;
            Object raw = message.getMetadata().get(CALL_VERSIONS_METADATA);
            if (raw instanceof Map<?, ?> versions) versions.forEach((id, version) -> {
                if (id instanceof String key && version instanceof String value) result.put(key, value);
            });
            break;
        }
        return result;
    }

    private static void stampCalls(AgentState state, List<ToolUseBlock> calls,
                                    Map<String, String> visible, Map<String, String> previous) {
        if (state == null) return;
        List<Msg> messages = state.contextMutable();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (message.getRole() != MsgRole.ASSISTANT) continue;
            Map<String, String> versions = new LinkedHashMap<>(previous);
            calls.forEach(call -> {
                if (visible.containsKey(call.getName())) versions.putIfAbsent(call.getId(), visible.get(call.getName()));
            });
            Map<String, Object> metadata = new LinkedHashMap<>(message.getMetadata());
            metadata.put(CALL_VERSIONS_METADATA, versions);
            messages.set(i, message.withMetadata(metadata));
            break;
        }
    }
}
