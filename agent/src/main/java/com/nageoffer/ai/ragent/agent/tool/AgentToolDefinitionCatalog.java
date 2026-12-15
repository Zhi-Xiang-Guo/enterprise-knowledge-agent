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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 完整工具定义的不可变快照。搜索索引只保存 toolId，通过本目录取回 Schema。 */
public final class AgentToolDefinitionCatalog {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build();

    private final Map<String, Entry> entries;
    private final Map<String, Integer> groups;

    public AgentToolDefinitionCatalog(List<McpToolBinding> bindings, Map<String, List<String>> toolGroups) {
        Map<String, Entry> resolved = new LinkedHashMap<>();
        Map<String, Integer> groupCounts = new TreeMap<>();
        for (McpToolBinding binding : bindings) {
            List<String> entryGroups = toolGroups.getOrDefault(binding.toolId(), List.of()).stream()
                    .filter(Objects::nonNull).map(String::trim).filter(value -> !value.isEmpty())
                    .distinct().sorted().toList();
            entryGroups.forEach(group -> groupCounts.merge(group, 1, Integer::sum));
            resolved.put(binding.toolId(), new Entry(binding, version(binding), entryGroups,
                    estimateSchemaTokens(binding)));
        }
        entries = Collections.unmodifiableMap(resolved);
        groups = Collections.unmodifiableMap(groupCounts);
    }

    public Map<String, Entry> entries() { return entries; }

    public Entry get(String toolId) { return entries.get(toolId); }

    public Map<String, String> versions(Collection<String> names) {
        Map<String, String> result = new LinkedHashMap<>();
        names.forEach(name -> {
            Entry entry = entries.get(name);
            if (entry != null) result.put(name, entry.version());
        });
        return result;
    }

    public Map<String, Integer> groups() { return groups; }

    public String groupSummary(int limit) {
        if (groups.isEmpty()) return "";
        return groups.entrySet().stream().limit(limit)
                .map(entry -> entry.getKey() + "（" + entry.getValue() + "）")
                .reduce((left, right) -> left + "、" + right).orElse("");
    }

    private static int estimateSchemaTokens(McpToolBinding binding) {
        try {
            int chars = JSON.writeValueAsString(List.of(binding.toolId(), binding.displayName(), binding.description(),
                    binding.inputSchema(), binding.remote().definition().outputSchema() == null
                            ? Map.of() : binding.remote().definition().outputSchema())).length();
            return Math.max(1, (chars + 3) / 4);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法估算工具 Schema token", e);
        }
    }

    private static String version(McpToolBinding binding) {
        try {
            byte[] value = JSON.writeValueAsBytes(List.of(binding.fingerprint(), binding.remote().client().getName(),
                    binding.remote().definition().outputSchema() == null
                            ? Map.of() : binding.remote().definition().outputSchema()));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法生成工具定义指纹", e);
        }
    }

    public record Entry(McpToolBinding binding, String version, List<String> groups, int schemaTokens) { }
}
