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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MCP 客户端配置属性
 */
@Data
@ConfigurationProperties(prefix = "agent.mcp")
public class AgentMcpProperties {

    /**
     * MCP Server 列表
     */
    private List<ServerConfig> servers = new ArrayList<>();
    /** 后台刷新；0 关闭轮询。请求线程只读快照。 */
    private long refreshSeconds = 60;

    @Data
    public static class ServerConfig {

        /**
         * 服务名称
         */
        private String name;

        /**
         * 服务地址
         */
        private String url;
        private boolean enabled = true;
        /** 显式导入远端工具；默认仍只导入意图树配置的工具。 */
        private boolean autoDiscover;
        private int timeoutSeconds = 30;
        @lombok.ToString.Exclude
        private Map<String, String> headers = Map.of();
        private List<String> includeTools = List.of();
        private List<String> excludeTools = List.of();
        private boolean readOnly;
        private boolean forwardUserIdentity;
        /** 空集合表示所有已进入 Agent 的用户；非空时匿名请求一律拒绝。 */
        private List<String> allowedUserIds = List.of();
        private Map<String, ToolMetadata> tools = Map.of();
    }

    @Data
    public static class ToolMetadata {
        private String displayName;
        private String description;
        private String domain;
        private List<String> aliases = List.of();
        private List<String> tags = List.of();
        /** 仅管理员为已核实的服务补充缺失提示，不由模型传入。 */
        private Boolean readOnly;
    }
}
