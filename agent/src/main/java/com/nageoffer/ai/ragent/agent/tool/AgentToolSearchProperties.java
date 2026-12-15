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

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 工具搜索只控制模型的 Schema 披露，不延迟 MCP 连接。 */
@Data
@Configuration
@ConfigurationProperties(prefix = "agent.tool-search")
public class AgentToolSearchProperties {
    private boolean enabled = true;
    private int maxResults = 5;
    private int maxVisibleTools = 8;
    private int maxSchemaTokens = 8000;

    public Settings snapshot() {
        if (maxVisibleTools < 1 || maxVisibleTools > 64 || maxResults < 1 || maxResults > maxVisibleTools
                || maxSchemaTokens < 256 || maxSchemaTokens > 65536) {
            throw new IllegalArgumentException(
                    "tool-search 要求 1 <= max-results <= max-visible-tools <= 64，256 <= max-schema-tokens <= 65536");
        }
        return new Settings(enabled, maxResults, maxVisibleTools, maxSchemaTokens);
    }

    public record Settings(boolean enabled, int maxResults, int maxVisibleTools, int maxSchemaTokens) { }
}
