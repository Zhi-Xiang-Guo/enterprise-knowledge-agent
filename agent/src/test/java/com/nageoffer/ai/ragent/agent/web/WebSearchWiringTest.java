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

package com.nageoffer.ai.ragent.agent.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryFlusher;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryProperties;
import com.nageoffer.ai.ragent.agent.tool.AgentMcpClients;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog;
import com.nageoffer.ai.ragent.rag.config.HttpClientConfig;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNodeRegistry;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptSlot;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import com.nageoffer.ai.ragent.rag.service.KnowledgeSearchFacade;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class WebSearchWiringTest {
    private final ApplicationContextRunner contexts = new ApplicationContextRunner()
            .withUserConfiguration(BindingConfiguration.class, HttpClientConfig.class,
                    WebSearchProperties.class, YouComWebSearchClient.class, AgentToolCatalog.class)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(KnowledgeSearchFacade.class, () -> mock(KnowledgeSearchFacade.class))
            .withBean(IntentNodeRegistry.class, () -> mock(IntentNodeRegistry.class))
            .withBean(AgentMcpClients.class, () -> mock(AgentMcpClients.class))
            .withBean(AgentMemoryProperties.class, AgentMemoryProperties::new)
            .withBean(AgentMemoryFlusher.class, () -> mock(AgentMemoryFlusher.class))
            .withBean(AgentSkillRegistry.class, () -> mock(AgentSkillRegistry.class));

    @Test
    void springBindsConfigurationAndRegistersNativeToolWithoutRemoteServer() {
        contexts.withPropertyValues("ragent.engine.type=agent", "agent.web-search.enabled=true",
                        "agent.web-search.api-key=test-secret", "agent.web-search.timeout-seconds=3")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(WebSearchClient.class);
                    assertThat(context.getBean(WebSearchProperties.class).getTimeoutSeconds()).isEqualTo(3);
                    var catalog = context.getBean(AgentToolCatalog.class);
                    var snapshot = catalog.resolve(Map.of(AgentPromptSlot.KNOWLEDGE_TOOL_DESCRIPTION.name(), "知识库"));
                    assertThat(catalog.buildToolkit(snapshot).getToolNames()).contains("search_web");
                });
    }

    @Test
    void disabledOrUnconfiguredSearchIsAbsentAndWorkflowDoesNotCreateClient() {
        for (String property : new String[]{"agent.web-search.api-key=test-secret", "agent.web-search.enabled=true"}) {
            contexts.withPropertyValues("ragent.engine.type=agent", property).run(context -> {
                var catalog = context.getBean(AgentToolCatalog.class);
                var snapshot = catalog.resolve(Map.of(AgentPromptSlot.KNOWLEDGE_TOOL_DESCRIPTION.name(), "知识库"));
                assertThat(catalog.buildToolkit(snapshot).getToolNames()).doesNotContain("search_web");
            });
        }
        contexts.withPropertyValues("ragent.engine.type=workflow").run(context ->
                assertThat(context).doesNotHaveBean(YouComWebSearchClient.class).doesNotHaveBean(AgentToolCatalog.class));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties
    static class BindingConfiguration { }
}
