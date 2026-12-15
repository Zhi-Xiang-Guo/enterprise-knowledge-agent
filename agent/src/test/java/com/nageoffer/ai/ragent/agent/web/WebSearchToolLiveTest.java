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
import com.nageoffer.ai.ragent.agent.tool.WebSearchTool;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.ToolCallParam;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 显式选择后发起一次真实搜索；不打印凭据或供应商响应。 */
@EnabledIfEnvironmentVariable(named = "RAGENT_WEB_SEARCH_LIVE", matches = "true")
class WebSearchToolLiveTest {
    @Test
    void nativeToolReturnsRealSources() {
        String key = System.getenv("YDC_API_KEY");
        assertThat(key).as("YDC_API_KEY 必须通过运行环境注入").isNotBlank();
        WebSearchProperties properties = new WebSearchProperties();
        properties.setEnabled(true);
        properties.setApiKey(key);
        OkHttpClient http = new OkHttpClient();
        try {
            WebSearchTool tool = new WebSearchTool(new YouComWebSearchClient(properties, http, new ObjectMapper()));
            var result = tool.callAsync(ToolCallParam.builder()
                    .input(Map.of("query", "Model Context Protocol official documentation", "count", 3)).build())
                    .block(Duration.ofSeconds(15));
            assertThat(result.getState()).isEqualTo(ToolResultState.SUCCESS);
            assertThat(((TextBlock) result.getOutput().get(0)).getText())
                    .contains("https://", "\"noResults\":false");
        } finally {
            http.dispatcher().cancelAll();
            http.dispatcher().executorService().shutdownNow();
            http.connectionPool().evictAll();
        }
    }
}
