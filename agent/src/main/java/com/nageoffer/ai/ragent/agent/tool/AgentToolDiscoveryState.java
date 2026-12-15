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

import io.agentscope.core.state.State;

import java.util.*;

/**
 * 独立于聊天消息的会话级工具发现状态。完整 Schema 不落库，只保存工具名、定义版本和最近使用顺序。
 */
public final class AgentToolDiscoveryState implements State {
    private List<DiscoveredTool> tools = new ArrayList<>();
    private List<String> processedEvidenceIds = new ArrayList<>();

    public AgentToolDiscoveryState() {
    }

    public AgentToolDiscoveryState(List<DiscoveredTool> tools, List<String> processedEvidenceIds) {
        this.tools = new ArrayList<>(tools == null ? List.of() : tools);
        this.processedEvidenceIds = new ArrayList<>(processedEvidenceIds == null ? List.of() : processedEvidenceIds);
    }

    public List<DiscoveredTool> getTools() {
        return tools;
    }

    public void setTools(List<DiscoveredTool> tools) {
        this.tools = new ArrayList<>(tools == null ? List.of() : tools);
    }

    public List<String> getProcessedEvidenceIds() {
        return processedEvidenceIds;
    }

    public void setProcessedEvidenceIds(List<String> processedEvidenceIds) {
        this.processedEvidenceIds = new ArrayList<>(processedEvidenceIds == null ? List.of() : processedEvidenceIds);
    }

    /** 新发现放在前面；旧发现保留，供后续按本轮预算重新披露。 */
    public boolean merge(String evidenceId, Map<String, String> versions, Collection<String> order) {
        if (evidenceId == null || processedEvidenceIds.contains(evidenceId)) return false;
        LinkedHashMap<String, String> merged = new LinkedHashMap<>();
        for (String name : order) {
            String version = versions.get(name);
            if (version != null) merged.put(name, version);
        }
        tools.forEach(tool -> merged.putIfAbsent(tool.getName(), tool.getVersion()));
        tools = merged.entrySet().stream().map(entry -> new DiscoveredTool(entry.getKey(), entry.getValue())).toList();
        processedEvidenceIds.add(evidenceId);
        return true;
    }

    /** 已调用和待确认工具提升优先级，避免被本轮数量或 token 预算挤出。 */
    public boolean promote(Collection<String> names) {
        if (names == null || names.isEmpty()) return false;
        Set<String> requested = new LinkedHashSet<>(names);
        List<DiscoveredTool> promoted = tools.stream().filter(tool -> requested.contains(tool.getName())).toList();
        if (promoted.isEmpty()) return false;
        List<DiscoveredTool> reordered = new ArrayList<>(promoted);
        tools.stream().filter(tool -> !requested.contains(tool.getName())).forEach(reordered::add);
        if (reordered.equals(tools)) return false;
        tools = reordered;
        return true;
    }

    public static final class DiscoveredTool {
        private String name;
        private String version;

        public DiscoveredTool() {
        }

        public DiscoveredTool(String name, String version) {
            this.name = name;
            this.version = version;
        }

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getVersion() { return version; }
        public void setVersion(String version) { this.version = version; }

        @Override
        public boolean equals(Object other) {
            return other instanceof DiscoveredTool tool
                    && Objects.equals(name, tool.name) && Objects.equals(version, tool.version);
        }

        @Override
        public int hashCode() { return Objects.hash(name, version); }
    }
}
