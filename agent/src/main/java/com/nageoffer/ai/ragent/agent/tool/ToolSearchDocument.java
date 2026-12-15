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

import java.util.*;

/** 执行定义先转换为检索字段，不把 JSON Schema 结构关键字当成业务文本。 */
public record ToolSearchDocument(String toolId, Map<Field, String> fields) {
    public enum Field {
        NAME(8), ALIAS(6), DOMAIN(4), TAG(4), DESCRIPTION(2), ARGUMENT(1);
        final double boost;
        Field(double boost) { this.boost = boost; }
    }

    public ToolSearchDocument { fields = Map.copyOf(fields); }

    static ToolSearchDocument from(AgentToolDefinitionCatalog.Entry entry, String keywords) {
        var binding = entry.binding();
        var metadata = binding.remote().metadata();
        Map<Field, String> fields = new EnumMap<>(Field.class);
        fields.put(Field.NAME, binding.toolId() + " " + binding.displayName() + " " + binding.remote().definition().name());
        fields.put(Field.ALIAS, String.join(" ", metadata.aliases()));
        fields.put(Field.DOMAIN, binding.remote().client().getName() + " " + String.join(" ", entry.groups()));
        fields.put(Field.TAG, String.join(" ", metadata.tags()) + " " + keywords);
        fields.put(Field.DESCRIPTION, binding.description());
        StringBuilder arguments = new StringBuilder();
        schemaText(binding.inputSchema(), arguments);
        schemaText(binding.remote().definition().outputSchema(), arguments);
        fields.put(Field.ARGUMENT, arguments.toString());
        return new ToolSearchDocument(binding.toolId(), fields);
    }

    private static void schemaText(Object value, StringBuilder output) {
        if (!(value instanceof Map<?, ?> map)) return;
        for (String label : List.of("title", "description", "enum", "const", "examples")) {
            Object text = map.get(label);
            if (text != null) output.append(' ').append(text);
        }
        if (map.get("properties") instanceof Map<?, ?> properties) properties.forEach((name, definition) -> {
            output.append(' ').append(name);
            schemaText(definition, output);
        });
        for (String child : List.of("items", "additionalProperties", "contains", "not", "if", "then", "else"))
            schemaText(map.get(child), output);
        for (String child : List.of("allOf", "anyOf", "oneOf", "prefixItems"))
            if (map.get(child) instanceof Collection<?> values) values.forEach(v -> schemaText(v, output));
        for (String child : List.of("$defs", "definitions"))
            if (map.get(child) instanceof Map<?, ?> definitions) definitions.values().forEach(v -> schemaText(v, output));
    }
}
