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

import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;

import java.util.*;

/** Tool Search 业务服务：处理精确选择、BM25 查询和技能提示，再由 Catalog 取回完整定义。 */
public final class AgentToolSearchService {
    private static final String SELECT_PREFIX = "select:";

    private final AgentToolDefinitionCatalog catalog;
    private final AgentToolSearchIndex index;
    private final Map<String, List<String>> exactNames;
    private final Map<String, String> exactIds;

    public AgentToolSearchService(List<McpToolBinding> bindings, Map<String, String> keywords) {
        this(bindings, keywords, Map.of());
    }

    public AgentToolSearchService(List<McpToolBinding> bindings, Map<String, String> keywords,
                                  Map<String, List<String>> toolGroups) {
        this.catalog = new AgentToolDefinitionCatalog(bindings, toolGroups);
        this.index = new AgentToolSearchIndex(catalog, keywords);
        Map<String, String> idsByName = new HashMap<>();
        Map<String, List<String>> names = new HashMap<>();
        for (var entry : catalog.entries().values()) {
            var binding = entry.binding();
            idsByName.put(AgentToolSearchIndex.normalize(binding.toolId()), binding.toolId());
            List<String> aliases = new ArrayList<>(binding.remote().metadata().aliases());
            aliases.add(binding.displayName());
            aliases.add(binding.toolId());
            for (String alias : aliases) names.computeIfAbsent(AgentToolSearchIndex.normalize(alias),
                    ignored -> new ArrayList<>()).add(binding.toolId());
        }
        Map<String, List<String>> frozen = new HashMap<>();
        names.forEach((name, ids) -> frozen.put(name, ids.stream().distinct().sorted().toList()));
        exactNames = Map.copyOf(frozen);
        exactIds = Map.copyOf(idsByName);
    }

    public Map<String, AgentToolDefinitionCatalog.Entry> entries() { return catalog.entries(); }

    public Map<String, Integer> groups() { return catalog.groups(); }

    public String groupSummary(int limit) { return catalog.groupSummary(limit); }

    public Map<String, String> versions(Collection<String> names) { return catalog.versions(names); }

    /** 普通查询使用 BM25；准确 ID/展示名只返回精确项；select: 支持逗号分隔的严格批量加载。 */
    public List<Match> search(String query, int limit, List<AgentSkill> skills) {
        return search(query, limit, skills, null);
    }

    public List<Match> search(String query, int limit, List<AgentSkill> skills, String userId) {
        String trimmed = query.trim();
        String normalized = AgentToolSearchIndex.normalize(trimmed);
        if (normalized.startsWith(SELECT_PREFIX)) {
            return select(Arrays.asList(trimmed.substring(SELECT_PREFIX.length()).split(",")), limit, skills, userId);
        }
        if (catalog.get(trimmed) != null) return select(List.of(trimmed), limit, skills, userId);
        if (exactIds.containsKey(normalized)) return select(List.of(exactIds.get(normalized)), limit, skills, userId);
        List<String> exact = exactNames.get(normalized);
        if (exact != null) return select(exact, limit, skills, userId);
        return index.search(trimmed, limit, id -> catalog.get(id).binding().remote().policy().allows(userId)).stream()
                .map(hit -> match(catalog.get(hit.toolId()), hit.score(), skills)).toList();
    }

    private List<Match> select(Collection<String> ids, int limit, List<AgentSkill> skills, String userId) {
        return ids.stream().map(String::trim).distinct().map(catalog::get).filter(Objects::nonNull)
                .filter(entry -> entry.binding().remote().policy().allows(userId)).limit(limit)
                .map(entry -> match(entry, 10000, skills)).toList();
    }

    private Match match(AgentToolDefinitionCatalog.Entry entry, double score, List<AgentSkill> skills) {
        List<String> required = skills.stream()
                .filter(skill -> skill.toolIds().contains(entry.binding().toolId()))
                .map(AgentSkill::skillCode).toList();
        return new Match(entry, score, required);
    }

    public record Match(AgentToolDefinitionCatalog.Entry entry, double score, List<String> requiredSkills) { }
}
