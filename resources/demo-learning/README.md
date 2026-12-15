# RAG + MCP 本地学习演示

2026-09-29 已在本机 Docker 环境跑通。入口：<http://localhost:5173>。

本次工作是基于 ragent 现有能力配置数据、知识库、意图和 MCP 工具，并验证链路；不是从零开发 RAG 框架或 MCP 服务。企业制度与员工记录均为模拟业务。所有新增脚本和说明集中在本目录，没有修改应用源码或重启服务。

## 已导入的数据

| 知识库 | 内容 | 可检索文档 | 分块 |
|---|---|---:|---:|
| 学习演示-All-in-RAG | 第四章 11–15 节、PDF 文字提取版 | 6 | 59 |
| 学习演示-企业制度 | 人事制度、IT 资产管理、IT 支持 | 3 | 28 |
| 合计 | | 9 | 87 |

All-in-RAG 固定版本：`583a61b09869bc3afc4552289171f6ec188f2c76`。

- [教程来源](https://github.com/datawhalechina/all-in-rag/tree/583a61b09869bc3afc4552289171f6ec188f2c76/docs/chapter4)：混合检索、查询构造、Text2SQL、查询重写、高级检索。教程声明 CC BY-NC-SA 4.0。
- [PDF 来源](https://github.com/datawhalechina/all-in-rag/blob/583a61b09869bc3afc4552289171f6ec188f2c76/data/C2/pdf/rag.pdf)：5 页百度百科“检索增强生成”打印资料，不是 RAG 原始论文。保留原始署名，不将第三方 PDF 自动视为教程作者原创。
- 企业制度取自本仓库 `resources/initializer/enterprise-knowledge-base/docs/knowledge/group`，副本首部标注了模拟用途。
- `data/manifest.json` 保存来源、版本和 SHA-256；`data/`、`results/` 均被本目录 `.gitignore` 忽略，下载内容不随演示脚本提交。

原生 PDF 上传后，MinerU 因未配置 `MINERU_API_KEY` 解析失败。原 PDF 已禁用检索并保留失败记录；使用本地 pypdf 按页提取文字，转为 `rag_pdf_extracted.md` 后成功导入。它有文字层，本次没有验证扫描件 OCR、图片理解或复杂表格。后续重跑脚本时，如存在提取版，会直接禁用原 PDF 并跳过原生解析。

## 直接体验

首页新增了 6 个示例问题。先使用新会话，避免历史上下文影响工具选择。

1. 年假工具：`这是学习演示。请调用工具查询张三2026年的年假余额，明确标注模拟数据，简要回答。`
2. 文档与工具组合：`学习演示：请查询张三的笔记本电脑换新资格，并结合IT资产管理制度说明换新流程。标注模拟数据，简要回答。`
3. 教程：`根据All-in-RAG资料，RRF和Rerank有什么区别？请简要回答并引用来源。`
4. PDF：`根据检索增强生成概述PDF，RAG包含哪三个主要过程？请简要说明并引用来源。`

当前默认聊天引擎是 AgentScope ReAct。下面的文档问答验收使用 Workflow 接口，工具问答使用 Agent 接口，两条路径分别验证，不混淆结果。

## 已验证的结果

| 用例 | 证据 | 实际结果 | 本次完整耗时 |
|---|---|---|---:|
| Workflow：分数不可直接相加、RRF 融合 | `results/rag-rrf.json`、`rag-rrf-trace.json` | 正常完成，引用 11、15 节；Trace 的改写、意图、检索成功，服务日志确认 Rerank 执行 | 29.00 秒 |
| Workflow：PDF 中 RAG 三过程 | `results/rag-pdf.json` | 正常完成，回答“检索、增强、生成”，引用 PDF 提取文档 | 13.08 秒 |
| MCP 协议直连 | `results/mcp-catalog.json`、`mcp-direct.json` | 初始化、发现工具、调用三个查询工具均成功 | 未作为性能指标 |
| Agent：年假余额 | `results/agent-leave.json` | 自动调用 `leave_query`，工具成功，回答可用 6 天并标注模拟数据 | 53.77 秒 |
| Agent：电脑换新 + 制度 | `results/agent-asset-policy.json` | 同一轮选择 `asset_query` 与 `search_knowledge`，两者均成功；回答电脑已使用 4 年 5 个月、达到 4 年门槛，并结合审批与归还制度 | 78.20 秒 |

这些是少量冒烟测试，不是准确率评测、并发压测或 P95 指标。对组合问题人工核对后，核心事实与制度一致，但模型把资产编号标成了 SN，步骤列表也没有严格按办理时间排序；上线前需要针对这些细节建立验收标准。

## 一次问题究竟怎么走

离线导入：文档 → 解析文字 → 分块 → Embedding → pgvector；元数据记录原文档与分块关系。

在线以“张三的电脑能换吗，怎么换”为例：

```mermaid
flowchart TD
    U[用户问题] --> A[Agent 根据工具说明选择能力]
    A --> M[asset_query：MCP 资产查询]
    A --> K[search_knowledge：知识库工具]
    M --> S[MCP 服务返回模拟资产记录]
    K --> R[问题重写与拆分 → 意图/知识库路由]
    R --> V[向量召回 → 去重 → 候选截断 → Rerank]
    V --> C[根据制度形成知识库回答]
    S --> F[Agent 合并工具结果]
    C --> F
    F --> O[流式回答：满足年限条件，但还需核对条件并审批]
```

本项目的 `search_knowledge` 会返回知识库回答文本，Agent 再组织最终答案，因此存在额外模型调用。组合用例中知识库工具约 70 秒、资产工具约 11 毫秒，不能因为总耗时长就判断“MCP 很慢”。知识库意图识别、Embedding 和生成都是可分别定位的耗时点。

重写、分发、重排分别解决不同问题：

| 环节 | 解决什么 | 示例 |
|---|---|---|
| 查询重写 | 将口语、省略和指代转为便于检索的问题 | 上文问电脑，接着问“几年能换” → “笔记本电脑达到几年可申请换新” |
| 分发/路由 | 决定查哪个知识库或调用哪个能力 | “换新制度”查企业知识库；“张三电脑用了多久”查资产工具 |
| 召回 | 快速找出可能相关的块 | 本机实际使用 pgvector 向量检索 |
| Rerank | 对已召回的问题与片段重新计算相关性并排序 | 换新资格条款排在一般 IT 支持内容前面 |
| RRF | 多条召回列表按排名融合 | 向量与 BM25 两路候选合并；本机当前没有启用 BM25，未完成这项双路验证 |

多轮重写的例子用于解释设计，本次未执行该多轮用例。导入 Text2SQL 教程仅代表能问答其内容，不代表系统已经接通 SQL 查询功能。

## MCP 是哪一层

MCP 是应用接入工具的协议。模型通过工具名、说明和参数 schema 选择调用；应用中的 MCP 客户端负责通信，服务端执行具体业务代码并返回结果。它本身不是检索算法，也不会自动解决业务权限。

实际协议顺序：`initialize` → `notifications/initialized` → `tools/list` → `tools/call`。本机使用 Streamable HTTP，地址为 `http://127.0.0.1:9099/mcp`；客户端在 Docker 内使用已配置的容器服务地址。

服务端发现 24 个工具，本次只新增启用了 3 个查询工具的意图配置：

| 工具 | 用途 | 数据性质 |
|---|---|---|
| `current_date` | 当前日期、时区 | 系统时间 |
| `leave_query` | 员工年假额度、余额和记录 | 内置模拟数据 |
| `asset_query` | 个人资产、服役时长和换新年限 | 内置模拟数据 |

Agent 实际可用的 MCP 工具，是“意图树配置”与“服务端发现工具”的交集。知识库的 `search_knowledge` 是本地工具，不应把所有工具调用都叫 MCP。年假和资产这两个场景没有接真实 HR/资产系统，也没有提交请假或换新申请。

代码阅读顺序（路径相对仓库根目录）：

1. `agent/.../controller/AgentChatController.java`、`service/impl/AgentChatServiceImpl.java`：聊天入口、运行与 SSE 生命周期。
2. `agent/.../tool/AgentMcpClients.java`：连接服务、初始化、发现工具。
3. `agent/.../tool/AgentToolCatalog.java`：合并意图配置和服务端工具，组成模型能使用的工具列表。
4. `agent/.../tool/McpToolProxy.java`：将 Agent 的工具调用转交给 MCP 客户端。
5. `mcp-server/.../executor/enterprise/AssetMcpExecutor.java`、`LeaveMcpExecutor.java`：业务参数与模拟记录查询。
6. `agent/.../tool/KnowledgeSearchTool.java`、`rag/.../service/KnowledgeSearchFacade.java`：检索工具及知识库回答。
7. `rag/.../core/rewrite/MultiQuestionRewriteService.java`、`core/retrieval/postprocessor/RerankPostProcessor.java`：重写、拆分与精排。

其中 `agent/...` 表示 `agent/src/main/java/com/nageoffer/ai/ragent/agent`，`rag/...` 表示 `rag/src/main/java/com/nageoffer/ai/ragent/rag`，`mcp-server/...` 表示 `mcp-server/src/main/java/com/nageoffer/ai/ragent/mcp`。

## 如何复现

在仓库根目录执行。需现有后端、数据库、对象存储、消息队列和 MCP 服务可用，Embedding/聊天/Rerank 已配置。脚本默认连接本机 9090，使用本地演示 admin 账号；可通过环境变量 `RAGENT_URL`、`RAGENT_USER`、`RAGENT_PASSWORD` 覆盖，令牌只在内存中使用。

```bash
python3 resources/demo-learning/demo.py prepare
```

PDF 提取需要安装了 pypdf 的 Python；当前机器可用：

```bash
~/.cache/codex-runtimes/codex-primary-runtime/dependencies/python/bin/python3 resources/demo-learning/demo.py pdf_fallback
python3 resources/demo-learning/demo.py setup
python3 resources/demo-learning/demo.py status
python3 resources/demo-learning/demo.py samples
python3 resources/demo-learning/mcp_probe.py
```

`setup` 仅按集合名、意图编码、文档名新增缺失项；不会清空库，不会覆盖已有文档或修改已有意图。不支持以同名上传更新内容。分块异步执行，需等待 `status` 显示 9 个成功文档后再问答。旧环境中首次测试的原 PDF 失败状态会保留，提取版成功即可。

```bash
python3 resources/demo-learning/demo.py chat --workflow --name replay-pdf --question '请仅依据 rag_pdf_extracted.md 说明RAG包含哪三个主要过程，并引用来源。'
python3 resources/demo-learning/demo.py chat --name replay-asset --question '学习演示：请查询张三的笔记本电脑换新资格，并结合IT资产管理制度说明换新流程。标注模拟数据，简要回答。'
```

每次验证保存 SSE 事件，正常结束和工具失败会做基础检查；具体答案是否正确仍需按原文与工具结果核对。新验证使用不同的 `--name` 可保留旧证据。

## 面试怎么讲

项目名可用“基于 RAG 与 MCP 的企业知识助手（个人学习项目）”。现阶段可如实描述：

> 基于开源 ragent 搭建企业知识助手演示环境，整理 All-in-RAG 教程与模拟企业制度，完成文档分块、向量索引和检索问答验证；配置年假、资产及日期 MCP 查询工具，验证 Agent 在同一问题中结合知识库与业务工具回答，并保存链路日志用于定位问题。

不要把原框架已有实现写成自己从零研发，也不要把这里的模拟业务说成真实公司上线成果。等自己能独立复现、修改并解释后，再将对应部分列为个人工作。

1–2 年面试需要讲清楚的重点：

- 为什么需要 RAG：业务知识更新、来源可追溯、上下文受限；个人余额还要访问业务工具，不能靠静态文档猜。
- 为什么分块：检索粒度、上下文预算与条款完整性的权衡；本次 maxChars=1024、overlapChars=128 是演示配置，未证明最优。
- 向量召回与 Rerank 的差别：前者筛候选，后者对候选精排；精排成本决定不直接处理全库。
- MCP 与普通 HTTP API 的关系：服务发现和工具 schema 统一，业务仍由服务代码或其下游 API 完成。
- 模型怎么选工具：说明与 schema 进入模型上下文，模型输出结构化调用，应用校验/执行后把结果送回模型。
- 如何定位答错：依次核对原文、解析文本、分块、路由、召回、重排、上下文、工具结果和最终回答，避免只调提示词。
- 如何评测：预先标注问题、期望知识库/工具、证据块、关键事实；分开统计召回、工具选择/参数、答案事实和耗时。当前没有准确率结论。

当前遗留的可做改进：启用 BM25 后做双路与向量单路对照；抑制低分补充库候选；让 Agent 保留结构化来源引用；增加无答案、多轮指代、工具参数缺失/超时的评测；接真实业务时落实身份与数据权限。

特别注意：Workflow 测试返回了结构化 `sources`，但本次 Agent 组合回答仅文字提及制度，没有同等的引用元数据；不要宣称 Agent 全链路引用已完成。PDF 原生解析、OCR、Text2SQL 执行也不在已跑通范围内。
