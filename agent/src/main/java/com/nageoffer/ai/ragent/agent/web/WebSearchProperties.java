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

import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 原生联网工具的独立开关；与 RAG 多通道召回的开关互不影响。 */
@Getter
@Setter
@Component
@ConditionalOnAgentEngine
@ConfigurationProperties(prefix = "agent.web-search")
public class WebSearchProperties {
    private boolean enabled = false;
    private String apiKey = "";
    private String apiUrl = "https://ydc-index.io/v1/search";
    private int timeoutSeconds = 10;
    private int maxConcurrentRequests = 8;
}
