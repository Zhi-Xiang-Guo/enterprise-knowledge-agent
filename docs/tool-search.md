# Tool Search：多 MCP 接入、目录同步与按需 Schema

本说明对应 `ragent` 的 Agent 引擎。目标是把多 MCP 服务返回的执行定义管理成可搜索、可刷新、按会话披露的工具目录，并跑通公开 GitHub 和 DeepWiki 的真实查询。

## 背景与解决的问题

MCP 的 `tools/list` 解决“服务有哪些工具”，`tools/call` 解决“怎样调用”。随着服务数量增加，Runtime 仍要决定：同名工具如何区分、哪些定义应该进入模型上下文、用户是否能使用工具、工具升级后旧确认是否仍然有效。

原来的实现已经支持 `search_tools`、延迟披露、技能门禁、确认续跑以及独立会话发现状态，但存在以下工程缺口：

| 原来的问题 | 本次实现 |
| --- | --- |
| 多服务工具按原名放进一个 Map，重名时先连接的服务胜出 | 新接入使用 `server__tool` 命名空间；歧义旧别名拒绝解析 |
| 获取 Agent 时先建立索引，再判断是否命中 Agent 缓存 | 先比较有效目录指纹与连接对象；未变更时复用整份目录、Schema 与索引 |
| 只在启动时发现工具 | 后台轮询、列表变化通知触发刷新，完整构建后一次发布 |
| 旧 Agent 只与自己的旧版本比较 | 代理还核对当前已发布的远端定义，失效或撤回时拒绝调用 |
| 直接展开整份 Schema 文本，并遍历所有工具计算分数 | 独立检索文档、倒排候选召回、分字段 BM25 加权 |
| 外部工具必须逐个建意图节点，且客户端不能配置认证头 | 可显式启用 `auto-discover`、工具白名单、HTTP headers 和完整端点 |
| 搜索与执行没有统一用户访问规则 | 使用 RuntimeContext 用户 ID 的访问白名单，搜索、披露、执行三处核验 |
| 只有本地模拟业务能演示 | 公开 GitHub REST API 的 MCP 适配器 + DeepWiki 远端 MCP，保留可复跑验收脚本 |

按需披露主要减少模型请求中的工具定义和选择干扰；它增加发现所需的模型轮次。没有用合成数据的 token 估算宣称真实用户成本或成功率提升，实际延迟另行记录。网关暂不可用，未完成整轮模型测试。MCP 接入与本地回归独立验证。

## 总体流程

```mermaid
flowchart TD
    A[启动 / 后台轮询 / tools list changed] --> B[MCP initialize + 分页 tools/list]
    B --> C[工具白名单、只读约束、命名空间、管理员元数据]
    C --> D[原子发布 MCP 目录快照]
    D --> E{有效定义或连接是否变化}
    E -->|否| F[复用 Catalog 与 Search Index]
    E -->|是| G[构建完整定义目录 + 版本 + 检索文档 + 倒排索引]
    G --> H[创建新的 Agent 与 Toolkit]
    F --> I[每轮 reasoning]
    H --> I
    S[(按用户及会话存储发现状态)] --> I
    I --> J[校验权限、定义版本、技能、数量与 token 预算]
    J --> K[模型看到常驻工具 + 本轮业务 Schema]
    K -->|search_tools| L[严格 ID / 名称别名 / BM25 → 权限过滤 → Top K]
    K -->|load_skill| M[加载手册及关联工具引用]
    L --> N[摘要正文 + 版本与顺序 metadata]
    M --> N
    N -->|下一轮合并可信证据| S
    K -->|业务调用| O[acting 重建允许集合、固定待确认版本]
    O --> P[按既有框架处理用户确认]
    P --> Q[Proxy 复查用户、当前定义、发现版本、技能、参数]
    Q -->|通过| R[使用远端原名 tools/call]
    R --> I
    Q -->|拒绝| I
```

`search_tools` 普通搜索仍会使符合条件的命中工具在下一轮可见，并没有强制增加独立 `select` 步骤。模型已知准确 ID 时，可以用 `select:<id>[,<id>]` 严格加载指定工具。

## 实现步骤与关键选择

### 1. 连接及同步：AgentMcpClients / HttpMcpClient

- 支持 Streamable HTTP、完整 URL、认证 headers、连接及请求超时。
- 根地址自动补 `/mcp`，已有路径原样保留；兼容 GitHub 的 `/mcp/`、工具集及 readonly 路径。
- 连接仍复用 AgentScope 的包装器，补齐 SDK 分页游标处理；重复游标拒绝继续。
- `tools/list_changed` 通知调度后台同步，`refresh-seconds` 轮询兜底，避免请求线程访问远端工具目录。
- 成功获取一个服务的全部分页并规范化后才接纳该服务结果；单服务失败撤回它的工具，其他服务继续可用，后续周期重连。
- `volatile Snapshot` 一次替换；读请求捕获一份快照，不拼接新旧目录。刷新失败采用撤回策略，代价是短暂网络故障也会降低可用能力。

新工具 ID 使用模型接口普遍可接受的 `[a-zA-Z0-9_-]`，例如 `github_public__search_issues`。超过 64 字符或带特殊字符时使用规范化前缀与哈希后缀。服务名不允许 `__`，避免分隔符歧义。远端调用仍使用 `search_issues`。

旧意图节点中的 `leave_query` 等原始 ID 在唯一可解析时继续工作；歧义时必须改为带服务名的 ID。未显式启用自动导入的服务仍只挂载意图树配置过的工具。

### 2. 完整定义与检索定义分离

`AgentToolDefinitionCatalog` 保存输入/输出 Schema、有效只读和确认规则、业务域、定义版本及 token 估算。

`ToolSearchMetadata` 保存管理员配置的展示名、描述、业务域、别名、标签，以及经确认的只读提示补充。远端 JSON Schema 继续承担执行约束，中文别名负责弥补用户表达和英文工具定义之间的词面差异。

`ToolSearchDocument` 只提取字段名、描述、标题、枚举、示例等可检索内容，递归处理数组及组合 Schema，不把 `properties/type/required` 等结构关键字当业务能力。

| 字段 | BM25 分数字段权重 |
| --- | ---: |
| ID、远端名、展示名 | 8 |
| 别名 | 6 |
| 服务名、业务域 | 4 |
| 标签、意图名称/路径/示例 | 4 |
| 描述 | 2 |
| Schema 参数内容 | 1 |

各字段分别统计词频、文档频率、平均长度，计算 BM25 后加权相加。不是把字段权重直接当词频，也不是 Elasticsearch/Lucene 集群。先从倒排表求候选，再评分；常见词仍可能召回大部分目录。

分词包含 NFKC、小写、驼峰拆分、英文数字词、常见英文复数扩展及中文相邻双字，去掉少量停用词。它不具备向量语义检索能力；同义表达依赖别名、标签和意图示例。

### 3. 检索优先级

1. 校验 query 长度 1–256、limit 取值范围。
2. `select:` 严格按原始 ID 查找、去重，不存在项忽略，不做模糊兜底。
3. 准确 ID 优先，普通 ID 查询支持归一化匹配。
4. 精确展示名或别名，结果按 ID 稳定排列。
5. 倒排召回，按用户访问规则过滤，再 BM25 排序和 Top-K 截断。

所有分支都过滤权限。不给无权限工具占用 Top-K 后再删除，因此授权工具不会被前面的无权限候选挤掉。同分按 ID 排序。

搜索正文只返回有界摘要、业务域、读写属性、确认要求、Schema token 估算与关联技能。完整 Schema 从目录进入下一轮请求，避免在工具结果中重复发送。服务端 metadata 存放版本映射和独立顺序数组，避免 PG jsonb 重排键影响排名。

### 4. 缓存、版本与连接恢复

`AgentToolCatalog.resolve` 仍读取当前意图、提示词和技能开关，但只有有效配置或连接变化时才重新构建索引。`ReActAgentProvider` 复用 Catalog 返回的同一快照。

版本哈希包含有效工具定义、输入/输出 Schema、远端原名、服务名称、只读/确认规则、检索元数据和访问策略。输出 Schema 变化也会重建目录。

连接重建和定义变更是两件事：相同定义但连接已替换时，也要重建 Agent 代理，防止缓存继续引用已关闭的连接；定义版本保持稳定，允许原有发现证据在新连接上继续使用。

Proxy 在调用前核对当前已发布的远端定义。该检查覆盖 Runtime 已获知的变化；刷新间隔内未获知的变化、校验后远端瞬时变更、实现改了但 Schema 没变，仍无法由本地哈希证明。MCP 调用本身没有附带服务端强制的 expected-version 条件，不宣称消除了所有 TOCTOU 风险。

### 5. 会话状态、技能与预算

- 使用现有 `AgentStateStore` 和 `t_agent_state`，状态键 `ragent_tool_discovery_v1`，按用户及会话隔离。
- 只保存工具 ID、版本、排名和处理过的证据 ID；不持久化完整 Schema。
- 只接受成功且未裁剪的 `search_tools` / `load_skill` TOOL 结果 metadata；用户文本和业务输出不能自授资格。
- 已合并的发现事实不依赖聊天历史；会话压缩不会删除它们。技能是否已加载仍依赖手册是否在上下文中，手册被压缩移除后要重新加载。
- 最近发现、正在调用和待确认工具提高优先级。默认最多披露 8 个业务工具、8000 估算 tokens；搜索默认 Top 5。
- 首个合格工具超预算时仍单独披露，避免永远不可达。预算是软上限，且不包含常驻工具、聊天内容和模型其他输入。
- 估算使用序列化字符数除以 4，不是供应商 tokenizer 的精确计费。

### 6. 执行控制与确认续跑

`ToolAccessPolicy` 使用可信 RuntimeContext 的 userId，支持按 MCP 服务配置用户 ID 白名单。该策略在搜索、Schema 披露和 Proxy 调用前重复检查。关闭 Tool Search 只恢复全量 Schema 披露，不会关闭用户访问、技能和确认版本检查；数量/token 工作集预算只在搜索模式启用。它是服务级访问控制，不是完整的按角色、OAuth scope、仓库或资源粒度授权系统。远端凭证权限和业务服务自己的权限校验仍然生效。

用户确认由已有 AgentScope 流程处理。工具批把调用 ID 对应的定义版本固定在 assistant 服务端 metadata 中，恢复时即使没有新的 reasoning 也重建允许集合。旧批准不能执行新定义，待确认调用不因为普通可见数量预算而失去资格，但仍需通过权限和技能门禁。

执行前还用 AgentScope 的 Schema 校验器验证参数；无效参数不发送到 MCP。失败调用不会自动重试写操作。这里没有提供外部副作用的幂等保证。

对外 MCP 默认不发送内部 userId metadata；只有内部业务服务显式配置 `forward-user-identity: true`。headers 中的凭证不进入工具摘要或定义版本，配置日志也不打印它们。

## 实际接入

启用 `mcp-public` 配置，见 [application-mcp-public.yaml](../bootstrap/src/main/resources/application-mcp-public.yaml)。本地 Compose 已启用该配置。

| 服务 | 运行位置 | 实际能力 | 凭证 |
| --- | --- | --- | --- |
| `default` | 本地 Ragent MCP Server | 原有业务工具，保持意图树挂载 | 原有内部身份 metadata |
| `github_public` | 本地 Ragent MCP Server → GitHub 公共 REST API | 公开仓库概况、限定仓库的 Issue 搜索 | 无，受 GitHub 匿名 API 限流约束 |
| `deepwiki` | `https://mcp.deepwiki.com/mcp` | 文档目录、文档内容、源码问答 | 公开仓库无需登录 |
| `github` | GitHub 官方远端 MCP | 仓库搜索、Issue 搜索、文件内容 | 独立 token；默认关闭，未冒充完成鉴权验收 |

GitHub 公共适配器是本仓实现的 MCP Server 工具，数据实时来自 GitHub，不是本地模拟数据，也不是 GitHub 官方 MCP。它不接受或发送 GitHub token，只能查询公共信息；搜索强制 `is:issue` 排除 PR，限定 owner/repo，可按状态、标签、关键词和页码查询，并选择排序字段及方向。仓库 `open_issues_count` 包含 PR，返回中明确说明。

GitHub 官方远端配置的 URL、认证头及只读工具集已准备好。需要启用时，在部署环境配置 `GITHUB_MCP_TOKEN` 和 `GITHUB_MCP_ENABLED=true`。不把 token 写进 YAML 或版本库。当前未提供凭证，因此官方鉴权路径不能算作已实测。

来源：[GitHub 官方 MCP 配置](https://github.com/github/github-mcp-server/blob/main/docs/server-configuration.md)、[GitHub Issue API](https://docs.github.com/en/rest/issues/issues)、[DeepWiki 官方入口](https://mcp.deepwiki.com/)、[MCP tools 规范](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)。

## 验证与复现

JDK 17 下运行 Agent 与 MCP Server 的测试，不把需要完整应用装配的其他 RAG 集成测试混入通过结论：

```sh
mvn -pl agent,mcp-server -am test \
  '-Dtest=com/nageoffer/ai/ragent/agent/**/*Test,com/nageoffer/ai/ragent/mcp/**/*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false
```

本地服务启动后：

```sh
python3 resources/regression/external-mcp/smoke.py
```

脚本先执行真实的 `initialize → tools/list → tools/call`，然后登录本地应用，通过真实模型和 Agent SSE 验证 GitHub 搜索调用、DeepWiki 搜索调用、同会话复用。原始数据、SSE、耗时及 PASS/FAIL 汇总保存在忽略目录，摘要在 [真实 MCP 验收记录](../resources/regression/external-mcp/README.md)。

原有模拟业务的技能、确认恢复和会话隔离回归仍见 [工具搜索回归](../resources/regression/tool-search/README.md)。

## 面试表达

我们在 Agent Runtime 中把 MCP 接入、工具目录、检索和上下文披露分开。后台同步多个服务的工具定义，规范化成带服务命名空间的不可变快照；完整 Schema 留在目录，别名、描述和参数字段进入本地倒排索引。模型通过 search_tools 按需发现工具，下一轮只披露通过权限、技能、版本和预算检查的 Schema。执行前代理再次检查当前定义和访问资格，并复用已有用户确认流程。验证不仅覆盖合成工具规模，还包含 GitHub 公共数据和 DeepWiki 的真实 MCP 与模型调用链。

需要明确的取舍是：主动搜索增加一轮推理；BM25 依赖词面与人工元数据；后台刷新存在观察窗口；当前白名单不是资源级授权；token 是估算值，合成集召回不等于真实任务成功率。

### 面试追问与回答边界

| 追问 | 回答要点 |
| --- | --- |
| MCP 已有 tools/list，为什么还需要 Tool Search？ | tools/list 是协议层能力枚举；Runtime 还要处理命名冲突、权限、检索排名、会话发现和模型上下文预算。完整目录保存在服务端，每轮只披露需要的定义。 |
| 为什么不用向量检索？ | 当前先解决准确 ID、工具名、参数名和中英文别名召回，BM25 本地可复现、无需 embedding 服务。词面不重合的表达仍是短板；是否增加向量召回应由真实任务集的漏召回与延迟数据决定。 |
| 倒排索引就一定更快吗？ | 稀有词只评分少量候选；高频词可能命中整个目录。建立索引也有成本，所以复用未变化的目录。合成测试不能证明生产性能优势。 |
| 搜索时过滤权限，为什么执行前还查？ | 搜索与调用之间可能发生撤权、目录变更或确认恢复；模型也可能直接生成工具调用。发现资格不是权限授权。关闭搜索仍保留权限与确认版本检查。 |
| 工具更新后，用户之前的批准怎么办？ | 待确认调用固定定义版本；恢复时检查当前版本，不匹配则拒绝旧批准。远端实现变了但 Schema 没变仍无法检测，这需要服务端版本契约或更强的执行约束。 |
| 刷新失败为什么撤回工具，不保留旧目录？ | 选择拒绝继续使用无法确认状态的服务；单服务失败不会清空其他服务。代价是网络抖动降低可用性，后续可以按只读/写工具分别设计有时限的旧缓存策略。 |
| 压缩历史后为什么还能调用？ | 已接受的发现证据存入独立会话状态，重新校验版本后恢复；完整 Schema 从当前目录获取。技能手册若已不在上下文，仍要求重新加载。 |
| 怎么证明这次接入是真的？ | 保留 initialize、tools/list、tools/call 原始结果，以及早期真实模型的搜索与调用记录。GitHub 公共适配器调用真实 REST API；DeepWiki 是实际远端 MCP。最新整轮 Gateway 验收按用户要求暂不执行，不用历史成功替代最新整轮结论。 |
