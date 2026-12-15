# 联网能力接入：开源实现对照

核查日期：2026-10-23。以下结论基于项目源码，链接固定到所查看的提交；描述的是具体实现路径，不代表项目只有这一种集成方式，也不代表企业市场使用比例。

## Ragent 自己实现了哪一层

当前调用链是 `AgentScope ReAct → search_web → WebSearchClient → You.com HTTP API`。

Ragent 自己实现工具声明、参数检查、HTTP 客户端、返回值转换，以及追踪、取消、并发和响应大小限制。网页索引、检索和排序由 You.com 提供。这里的“自实现”是工具适配层和供应商客户端，不是自建全网搜索引擎。

MCP 定义客户端如何发现和调用工具；工具实现者仍需编写业务逻辑。直接接 API、调用供应商 SDK、通过自建或第三方 MCP Server，都是可以选择的集成方式。MCP Server 也可以部署在企业自己的网络中。[协议架构](https://modelcontextprotocol.io/docs/learn/architecture)

## 实际源码对照

| 项目与核查位置 | 实际调用链 | 可借鉴的地方 |
| --- | --- | --- |
| [AgentScope Java Harness / WebTools](https://github.com/agentscope-ai/agentscope-java/blob/20dc107e4181efa52723bd7b697c5eb0617f667f/agentscope-harness/src/main/java/io/agentscope/harness/agent/tool/WebTools.java) | 内置 `@Tool web_search` → JDK HttpClient → Tavily POST API；另有 `web_fetch` | 同一框架的 Harness 模块已有现成联网工具；直接调用 API，无需 MCP |
| [LangChain4j / WebSearchTool](https://github.com/langchain4j/langchain4j/blob/8f32a2fd51e9455f4dcbc0ac0711afdb127802e2/langchain4j-core/src/main/java/dev/langchain4j/web/search/WebSearchTool.java) | `@Tool searchWeb` → `WebSearchEngine.search` → 格式化来源和内容 | 工具层与搜索供应商分离；使用该框架时可以复用成品工具 |
| [nanobot / web.py](https://github.com/HKUDS/nanobot/blob/a8873bb5657d20ef4278a0cfcb51fd18153cd0f3/nanobot/agent/tools/web.py) | 原生 `WebSearchTool` 按 provider 分发；Brave、Tavily、SearXNG 等路径用 httpx 请求；另有 `WebFetchTool` | 项目自己维护工具和供应商适配，是明确存在的实现方式 |
| [DeepAgents / deep_research 示例](https://github.com/langchain-ai/deepagents/blob/791897c594ba2e3a3f270580d3ae435b826d5b9a/examples/deep_research/research_agent/tools.py) | `@tool tavily_search` → `TavilyClient.search` → httpx 抓取结果页面 → Markdown | 使用供应商 SDK，研究示例还读取页面正文；这是示例，不是所有 DeepAgents 应用的默认行为 |
| [smolagents / default_tools.py](https://github.com/huggingface/smolagents/blob/13724b5b7efc5fe5edf6c962ed7c7e4837fb2073/src/smolagents/default_tools.py) | 内置工具封装搜索服务；`ApiWebSearchTool` 直接请求 API，`DuckDuckGoSearchTool` 使用 ddgs；另有 `VisitWebpageTool` | 框架提供工具实现，应用选择并注册；搜索和正文访问可分开 |
| [Open WebUI / searxng.py](https://github.com/open-webui/open-webui/blob/1caf22b5a87ffe8a389d95ebb8b0ba55df6c6b83/backend/open_webui/retrieval/web/searxng.py) | 后端 `search_searxng` → SearXNG HTTP JSON 接口 → 统一 SearchResult | 应用可以接自己部署的聚合搜索服务，不必通过 MCP |

LangChain4j 的 [SearchApiWebSearchEngine](https://github.com/langchain4j/langchain4j/blob/8f32a2fd51e9455f4dcbc0ac0711afdb127802e2/web-search-engines/langchain4j-web-search-engine-searchapi/src/main/java/dev/langchain4j/web/search/searchapi/SearchApiWebSearchEngine.java) 进一步展示了供应商实现：构造含查询和密钥的请求，调用 SearchApiClient，再映射结果。框架封装仍然需要底层搜索服务。

SearXNG 是元搜索引擎，聚合上游搜索服务。自建实例可以控制入口和配置，但不能据此推断查询不出网，或已经拥有自己的全网索引。[SearXNG 官方文档](https://docs.searxng.org/)

## 为什么本版保留自己的适配层

现有 `agent/pom.xml` 引入 AgentScope Core 和模型扩展，没有引入 Harness。项目使用 Core 2.0.2；本地该版本 Core JAR 未包含 WebSearch、WebFetch 或 WebTools 类。上表中的 Harness 源码是另一个模块的已核查提交，不能直接视作当前 Core 依赖已经提供的能力。

Harness 的 `WebTools.WebSearchTool` 是 public 类，原则上可以评估引入相容版本的 Harness 后注册使用；并非一定要更换整个 Agent。但所查实现固定请求 Tavily，并从环境读取 `TAVILY_API_KEY`，不能直接替换成本项目的 You.com 客户端。本次没有验证 Harness 依赖与项目版本的集成兼容性。

本版选择保留 `WebSearchClient` 接口和 You.com 实现，理由是沿用项目已有供应商，并接入现有工具目录、技能遮蔽、追踪、取消和并发限制。没有为了一个工具引入另一套 Agent 框架，也没有声称这是唯一方案。以后更换供应商可以新增接口实现；目前尚未提供多个 provider 的配置切换。

## 企业部署与能力边界

上述源码能证明直接 API、供应商 SDK 和框架内置封装均有实际项目采用，不能据此声称企业普遍只用某一种方式。针对本项目，可按实际需求选择：单应用先用原生工具；多个客户端需要统一发现和调用时，再将同一能力封装成企业自建 MCP 服务；需要统一出口和密钥管理时，在工具背后接企业网关。

当前版本返回标题、URL、搜索摘录和日期，尚不具备任意网页正文读取或浏览器操作。需要深入调研时，可另行增加受控 `fetch_webpage`，再做多轮检索与引用校验。不能把“返回搜索摘要”描述成已经完成全文调研能力。

部署与自测方式见 [原生联网搜索工具](web-search-tool.md)。本次验证为 53 项测试通过，1 项真实 API 冒烟因未配置密钥和显式运行标记而跳过，bootstrap 编译通过。原工作区存在无关未跟踪文件的编译错误，测试使用当前提交的干净副本叠加本次改动进行；未宣称整个混合工作区构建已通过。
