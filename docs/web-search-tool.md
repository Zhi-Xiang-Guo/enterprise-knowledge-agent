# 原生联网搜索工具

## 设计选择

联网 Tool 可以直接实现为后端函数。MCP 是客户端与工具服务之间的协议，使用 MCP 并不意味着必须把工具交给第三方托管；企业也可以在自己的网络里部署 MCP Server。

| 方式 | 适用情况 | Ragent 中的实现 |
| --- | --- | --- |
| 应用内 Tool → 搜索 API | 一个应用使用搜索，希望自己控制参数、错误和追踪 | 本次新增的 `search_web` |
| 应用 → 自建 MCP Server → 搜索 API | 多个 Agent 或客户端共享工具，需要统一服务边界 | 现有 `youcom_search` 示例 |
| 应用内 Tool → 自建索引 | 只搜特定网站或要求自持索引，能承担采集、更新与排序维护 | 可以替换 `WebSearchClient` 实现 |

本版沿用项目已有的 You.com 搜索供应商，直接请求其 HTTP API。工具逻辑由 Ragent 自持，公开网页索引由供应商提供。全网搜索索引、网页浏览器与任意 URL 正文抓取不属于这一版的能力。

```mermaid
flowchart LR
    A[用户提问] --> B[AgentScope ReAct]
    B --> C[原生 search_web]
    C --> D[WebSearchClient]
    D --> E[You.com Search API]
    E --> F[标题、URL、摘录、日期]
    F --> B
    B --> G[带来源链接的回答]
```

## 启用

在启动 **bootstrap 后端进程** 的环境中设置：

```bash
export WEB_SEARCH_ENABLED=true
# 通过密钥管理或部署平台注入 YDC_API_KEY
```

必须同时配置非空 `YDC_API_KEY`；修改部署环境后重启后端。默认配置如下：

```yaml
agent:
  web-search:
    enabled: ${WEB_SEARCH_ENABLED:false}
    api-key: ${YDC_API_KEY:}
    api-url: https://ydc-index.io/v1/search
    timeout-seconds: 10
    max-concurrent-requests: 8
```

`search_web` 只在 `ragent.engine.type=agent` 下注册；不需要在意图树建 MCP 节点。关闭开关或缺少密钥时，工具不会出现在模型工具清单中。工具名称已保留，外部 MCP 工具不能覆盖它。

`rag.search.channels.web-search.enabled` 仍控制 RAG 管线中的联网召回，和本工具独立。只想让 Agent 按问题决定是否上网时，启用上述原生工具即可，保留 RAG 联网通道关闭。已有 `youcom_search` MCP 节点可以按业务需要移除，避免同时向模型暴露两个同类搜索工具。

`api-url` 由运维配置，不能由模型传入；可以指向实现相同 API 契约的企业出口代理。替换不同契约的供应商时，实现 `WebSearchClient`，替换当前 Spring Bean，工具层无需变化。

## 参数与结果

```json
{"query":"公开资料中的检索关键词","count":5,"freshness":"week"}
```

- `query`：必填，去掉两端空白后为 1–1000 字符。
- `count`：可选，默认 5，允许 1–10；最终网页和新闻合计不超过此值。
- `freshness`：可选，`day` / `week` / `month` / `year`。

结果包含 `query`、`retrievedAt`、`results`、`noResults`。每条资料包含 `title`、`url`、`snippet`、`publishedAt`、`sourceType`；发布日期可能为空，检索时间不等于发布时间。来源采用普通网页链接，由模型在答案中引用；不伪造本地知识库的文档 ID 或引用角标。

正文目前是搜索摘要，不保证覆盖原网页全文。结果按网页、新闻的顺序合并，去重并限制总条数，保留可解析的 HTTP(S) 来源，丢弃缺少来源、异常协议或包含用户名密码的链接。

## 执行边界

- 参数在 Tool 中校验，额外参数被拒绝。外部请求只发送关键词、数量和时效参数，不附加用户身份、会话或完整对话历史。
- 默认请求期限 10 秒；配置实际限制在 1–60 秒。单进程同时进行的请求默认最多 8 个，超出时立即返回繁忙。HTTP 客户端不自动重试；关闭重定向，避免凭据被转发到另一地址。
- 响应体最多读取 1 MiB；标题最多约 200 字符，摘录最多约 1200 字符，超长内容截断。这个限制也控制工具回灌模型的文本量。
- 无结果为 `SUCCESS + noResults=true`；HTTP 错误、超时、无效响应为 `ERROR`，不冒充无结果。错误不返回供应商正文、密钥或内部地址。
- Reactor 订阅取消会取消 HTTP 请求并释放并发额度。执行事实和追踪复用 `AgentToolBodyTracer`；技能遮蔽在请求前复查。
- 工具描述要求只发送公开关键词，结果明确标记为不可信资料。此约束是模型指令，不能替代企业的 DLP；租户配额、按用户授权和外发审计应按部署要求接入现有网关。当前并发限制是单进程限制，不是跨节点计费配额。

## 自测

离线集成测试使用本地 JDK HTTP Server，走真实 AgentScope Toolkit → 原生 Tool → HTTP → JSON 解析链路，无需搜索密钥或数据库：

```bash
mvn -pl agent -am test \
  -Dtest=WebSearchToolTest,YouComWebSearchClientTest,WebSearchWiringTest,AgentToolCatalogTest,ReActAgentProviderTest,AgentToolBodyTracerCoverageTest,KnowledgeSearchToolTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dspotless.skip=true
```

覆盖：Spring 配置绑定、启用条件、无 MCP 注册、目录指纹变化、保留名称、Schema 与参数校验、URL 编码、来源和日期映射、去重与截断、空结果、401/403/429/500/503、无效及过大响应、重定向、超时、并发上限、取消和追踪。

真实 API 冒烟需要显式选择，会发起一次真实搜索：

```bash
# YDC_API_KEY 已由环境注入
RAGENT_WEB_SEARCH_LIVE=true mvn -pl agent -am test \
  -Dtest=WebSearchToolLiveTest -Dsurefire.failIfNoSpecifiedTests=false -Dspotless.skip=true
```

还可以在启用后的 Agent 对话中输入“搜索 Model Context Protocol 官方文档，给出来源链接”，检查出现“联网搜索”工具卡片，工具成功后答案包含返回的 URL。失败时应明确说明未能获取搜索数据。

## 调研依据

- [开源项目源码对照与复用取舍](web-search-open-source-survey.md)：AgentScope Harness、LangChain4j、nanobot、DeepAgents、smolagents 和 Open WebUI 的实际接入路径。
- [MCP 架构](https://modelcontextprotocol.io/docs/learn/architecture)：协议区分 Host、Client、Server，可采用本地或远程传输，部署归属由应用决定。
- [You.com 搜索 API](https://you.com/docs/api-reference/search/v1-search)：`X-API-Key` 认证，`query`、`count`、`freshness` 请求参数；`count` 是每个 section 的上限，因此客户端额外限制合并后的总数。
- [You.com 搜索概览](https://you.com/docs/guides/search)：普通搜索返回结构化网页/新闻与摘录，全文提取属于额外能力；本版使用 GET `/v1/search` 的摘要模式。
