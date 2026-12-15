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

package com.nageoffer.ai.ragent.mcp.executor.common;

import cn.hutool.json.JSONUtil;
import com.nageoffer.ai.ragent.mcp.config.McpToolAnnotations;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults;
import com.nageoffer.ai.ragent.mcp.executor.McpToolSchema;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema.*;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static com.nageoffer.ai.ragent.mcp.executor.McpToolSchema.*;

/** 公开 GitHub REST API 的只读 MCP 适配器；不接收 token，不访问私有仓库。 */
@Component
public class GithubPublicMcpExecutor {
    private final HttpClient client;
    private final URI base;

    public GithubPublicMcpExecutor() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), URI.create("https://api.github.com"));
    }

    GithubPublicMcpExecutor(HttpClient client, URI base) { this.client = client; this.base = base; }

    @Bean
    public McpServerFeatures.SyncToolSpecification githubRepositoryTool() {
        return specification("get_repository", "实时查询 GitHub 公开仓库的介绍、语言、Stars、默认分支和更新时间。", repositorySchema().build());
    }

    @Bean
    public McpServerFeatures.SyncToolSpecification githubIssuesTool() {
        return specification("search_issues", "实时搜索指定 GitHub 公开仓库的 Issue（排除 Pull Request），可筛选状态、标签和标题正文关键词。",
                repositorySchema().optional(string("state", "Issue 状态").options(List.of("open", "closed", "all")).defaultTo("open"))
                        .optional(string("sort", "排序字段，默认按更新时间").options(List.of("updated", "created", "comments")).defaultTo("updated"))
                        .optional(string("direction", "排序方向，默认倒序").options(List.of("desc", "asc")).defaultTo("desc"))
                        .optional(string("label", "单个标签，例如 bug"))
                        .optional(string("query", "标题或正文关键词，只支持文字、数字、空格、下划线和短横线"))
                        .optional(integer("limit", "每页条数，1–20，默认 5").defaultTo(5))
                        .optional(integer("page", "页码，1–10，默认 1").defaultTo(1)).build());
    }

    private McpToolSchema repositorySchema() {
        return object().required(string("owner", "GitHub 仓库所有者，例如 modelcontextprotocol"))
                .required(string("repo", "仓库名称，例如 java-sdk"));
    }

    private McpServerFeatures.SyncToolSpecification specification(String name, String description, JsonSchema schema) {
        return McpServerFeatures.SyncToolSpecification.builder().tool(Tool.builder().name(name).description(description)
                .inputSchema(schema).annotations(McpToolAnnotations.READ_ONLY).build())
                .callHandler((exchange, request) -> handle(name, request)).build();
    }

    CallToolResult handle(String name, CallToolRequest request) {
        try {
            Map<String, Object> args = McpToolResults.args(request);
            String owner = repositoryPart(args, "owner"), repo = repositoryPart(args, "repo");
            String path;
            int page = 1, limit = 5;
            if ("get_repository".equals(name)) path = "/repos/" + owner + "/" + repo;
            else if ("search_issues".equals(name)) {
                String state = text(args, "state", "open");
                if (!Set.of("open", "closed", "all").contains(state)) throw new IllegalArgumentException("state 必须是 open、closed 或 all");
                String sort = text(args, "sort", "updated"), direction = text(args, "direction", "desc");
                if (!Set.of("updated", "created", "comments").contains(sort)) throw new IllegalArgumentException("不支持的排序字段");
                if (!Set.of("desc", "asc").contains(direction)) throw new IllegalArgumentException("不支持的排序方向");
                String query = text(args, "query", ""), label = text(args, "label", "");
                if (query.length() > 100 || !query.matches("[\\p{L}\\p{N} _-]*")) throw new IllegalArgumentException("query 包含不支持的字符或超过 100 字符");
                if (label.length() > 50 || label.contains("\"") || label.contains("\\") || label.contains("\n")) throw new IllegalArgumentException("label 不合法");
                page = integerArg(args, "page", 1, 10);
                limit = integerArg(args, "limit", 5, 20);
                String q = "repo:" + owner + "/" + repo + " is:issue"
                        + ("all".equals(state) ? "" : " state:" + state)
                        + (label.isBlank() ? "" : " label:\"" + label + "\"")
                        + (query.isBlank() ? "" : " " + query + " in:title,body");
                path = "/search/issues?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8)
                        + "&sort=" + sort + "&order=" + direction + "&per_page=" + limit + "&page=" + page;
            } else throw new IllegalArgumentException("不支持的工具");
            HttpRequest http = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(25))
                    .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "ragent-public-mcp").GET().build();
            HttpResponse<String> response = client.send(http, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                String detail = switch (response.statusCode()) {
                    case 403, 429 -> "GitHub 访问受限或达到匿名 API 限流，请稍后重试；reset=" + response.headers().firstValue("x-ratelimit-reset").orElse("unknown");
                    case 404 -> "公开仓库不存在或不可访问";
                    default -> "GitHub 请求失败，HTTP " + response.statusCode();
                };
                return McpToolResults.error(detail);
            }
            if (response.body().length() > 2_000_000) return McpToolResults.error("GitHub 响应过大，请缩小查询范围");
            var json = JSONUtil.parseObj(response.body());
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("source", "GitHub public REST API");
            result.put("retrievedAt", Instant.now().toString());
            result.put("repository", owner + "/" + repo);
            if ("get_repository".equals(name)) {
                for (String key : List.of("full_name", "html_url", "description", "language", "stargazers_count", "forks_count", "open_issues_count", "default_branch", "updated_at"))
                    result.put(key, json.get(key));
                result.put("note", "open_issues_count 包含 Pull Request，请使用 search_issues 查询纯 Issue");
            } else {
                List<Map<String, Object>> issues = new ArrayList<>();
                var items = json.getJSONArray("items");
                for (int i = 0; items != null && i < items.size(); i++) {
                    var issue = items.getJSONObject(i);
                    if (issue.containsKey("pull_request")) continue;
                    Map<String, Object> summary = new LinkedHashMap<>();
                    for (String key : List.of("number", "title", "html_url", "state", "created_at", "updated_at")) summary.put(key, issue.get(key));
                    issues.add(summary);
                }
                result.put("issues", issues);
                result.put("totalCount", json.getInt("total_count"));
                result.put("incompleteResults", json.getBool("incomplete_results", false));
                result.put("page", page);
                result.put("limit", limit);
            }
            return McpToolResults.success(JSONUtil.toJsonStr(result));
        } catch (IllegalArgumentException e) {
            return McpToolResults.error(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return McpToolResults.error("GitHub 查询已中断");
        } catch (Exception e) {
            return McpToolResults.error("GitHub 查询失败，请稍后重试（" + e.getClass().getSimpleName() + "）");
        }
    }

    private static String repositoryPart(Map<String, Object> args, String key) {
        String value = text(args, key, "");
        if (!value.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}")) throw new IllegalArgumentException(key + " 不是合法的仓库标识");
        return value;
    }

    private static String text(Map<String, Object> args, String key, String fallback) {
        Object value = args.get(key);
        if (value == null) return fallback;
        if (!(value instanceof String string)) throw new IllegalArgumentException(key + " 必须是字符串");
        return string.trim();
    }

    private static int integerArg(Map<String, Object> args, String key, int fallback, int maximum) {
        Object value = args.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue()
                || number.intValue() < 1 || number.intValue() > maximum) throw new IllegalArgumentException(key + " 超出允许范围");
        return number.intValue();
    }
}
