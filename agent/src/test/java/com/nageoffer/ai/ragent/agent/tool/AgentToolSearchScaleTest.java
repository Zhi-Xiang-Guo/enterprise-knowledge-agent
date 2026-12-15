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

import com.nageoffer.ai.ragent.agent.tool.AgentMcpClients.RemoteTool;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentToolSearchScaleTest {

    @Test
    void retrievesFromOneThousandToolsWithinACompactSchemaBudget() {
        McpClientWrapper client = mock(McpClientWrapper.class);
        when(client.getName()).thenReturn("scale-fixture");
        List<McpToolBinding> bindings = new ArrayList<>();
        Map<String, String> keywords = new HashMap<>();
        Map<String, List<String>> groups = new HashMap<>();
        for (int i = 0; i < 1000; i++) {
            String id = "service_operation_%04d".formatted(i);
            String description = i == 998 ? "invoice refund payment reversal"
                    : i == 999 ? "customer profile account owner" : "generic business operation";
            bindings.add(binding(client, id, description, "schema_code_" + i));
            keywords.put(id, "example request capability_" + i);
            groups.put(id, List.of("domain-" + i / 100));
        }
        AgentToolSearchService directory = new AgentToolSearchService(bindings, keywords, groups);

        long started = System.nanoTime();
        int hits = 0;
        for (int i = 0; i < 100; i++) {
            String expected = "service_operation_%04d".formatted(i);
            List<String> found = directory.search("schema code " + i, 5, List.of()).stream()
                    .map(match -> match.entry().binding().toolId()).toList();
            if (found.contains(expected)) hits++;
        }
        Duration searchTime = Duration.ofNanos(System.nanoTime() - started);
        double recallAtFive = hits / 100.0;

        List<String> multiTool = directory.search("refund invoice and customer profile", 5, List.of()).stream()
                .map(match -> match.entry().binding().toolId()).toList();
        List<AgentToolSearchService.Match> selected = directory.search("schema code 42", 5, List.of());
        int catalogTokens = directory.entries().values().stream()
                .mapToInt(AgentToolDefinitionCatalog.Entry::schemaTokens).sum();
        int loadedTokens = selected.stream().mapToInt(match -> match.entry().schemaTokens()).sum();

        assertThat(recallAtFive).isEqualTo(1.0);
        assertThat(multiTool).contains("service_operation_0998", "service_operation_0999");
        assertThat(loadedTokens * 20).isLessThan(catalogTokens);
        assertThat(searchTime).isLessThan(Duration.ofSeconds(5));
        assertThat(directory.groups()).hasSize(10);
        assertThat(directory.search("schema code 42", 5, List.of()))
                .extracting(match -> match.entry().binding().toolId())
                .containsExactlyElementsOf(selected.stream().map(match -> match.entry().binding().toolId()).toList());

        System.out.printf(Locale.ROOT,
                "TOOL_SEARCH_SCALE tools=1000 recall_at_5=%.2f multi_tool_recall=1.00 catalog_schema_tokens=%d loaded_schema_tokens=%d search_100_ms=%d%n",
                recallAtFive, catalogTokens, loadedTokens, searchTime.toMillis());
    }

    @Test
    void constructsAndSearchesCatalogWithoutExternalServices() {
        assertThatCode(() -> {
            McpClientWrapper client = mock(McpClientWrapper.class);
            when(client.getName()).thenReturn("scale-fixture");
            List<McpToolBinding> bindings = IntStream.range(0, 1000)
                    .mapToObj(i -> binding(client, "tool_" + i, "operation " + i, "argument_" + i)).toList();
            new AgentToolSearchService(bindings, Map.of()).search("operation 777", 5, List.of());
        }).doesNotThrowAnyException();
    }

    private static McpToolBinding binding(McpClientWrapper client, String id,
                                          String description, String schemaField) {
        JsonSchema input = new JsonSchema("object", Map.of(schemaField,
                Map.of("type", "string", "description", "identifier for " + schemaField)),
                List.of(schemaField), false, null, null);
        Tool definition = Tool.builder().name(id).description(description).inputSchema(input)
                .annotations(new ToolAnnotations(null, true, null, null, null, null)).build();
        return McpToolBinding.of(id, id, description, false, new RemoteTool(definition, client));
    }
}
