# Ragent 的对话上下文工程

**先讲一个看似答对了的失败。** 用户第 3 轮说中文指南用 `r4.2`，第 6 轮纠正为 `r4.2b`。第 41 轮再问版号，助手答对了，还能逐字复述用户的更正。检查本次模型输入才发现，摘要里有那句话，回填的原始发言里却只有第 3 轮的旧版本。怎样让一次跨几十轮的追问可以被核对？

[第 41 轮评测与原始证据](../../resources/regression/context-engineering/long-history/README.md) · [自测和失败记录](../../resources/regression/context-engineering/long-history/unit-evidence.md) · [配置](../../bootstrap/src/main/resources/application.yaml) · [面试附录 15 题](mock-interview.md) · [部署附录 10 题](production-interview.md)

本页以开源基线 `896390dc` 和 `feature-20261215-context_engineering` 的代码为准。**项目已有**两条对话引擎、工具结果裁剪、会话压缩、长期记忆抽取与失效。**本分支修改**清理顺序、替换检查、按来源回查、选句、超时降级和另一条 Workflow 的摘要游标。结构化任务状态、跨系统遗忘、硬性授权与完整 token 预检属于目标设计。可用 `git diff 896390dc -- agent rag bootstrap` 逐项核对。

## 1　从第 41 轮追问倒推设计

> **一分钟讲法**　企业助手经常遇到用户隔几十轮才回来确认一件事。项目里先复现了一个问题，摘要能保住结论，但很难证明那就是用户最后一次改口。第一版只取最近 16 条已压缩的用户发言。两次压缩后只能拿到第 21 到 36 轮，第 6 轮天然没有机会。于是把能查的范围和真正发给模型的内容分开。最多保留 48 个来源 ID，本轮按问题选择，仍然最多回填 16 条、1,200 个字符。12 个合成对话里，两组短答案都答对了，答案和原话一起验从 4 道过到 11 道。唯一没过的是指南版号。复盘发现通用的“说明”抢掉了“中文”的名额，后来按出现频次降权才找回更正。同题复测单独算，不能推断线上正确率。

### 1.1 一次请求里有哪些信息

| 信息 | 保存在哪里 | 本轮怎么用 | 不能替代什么 |
| --- | --- | --- | --- |
| 最新提问和近期原文 | AgentState 的工作上下文 | 解析“那一个”“照之前的改”。以本轮最新明确意思为先 | 权限、当前业务状态 |
| 早期对话摘要 | 工作上下文首条，摘要审计另存 | 低成本交接目标、限制、进度和未决项 | 可核实的逐字引文 |
| 用户发言来源 | 摘要元数据保留 ID，正文仍在原消息表 | 同用户、同会话、当前可读才进入请求副本 | 执行授权、当前制度 |
| 工具结果 | 消息中的调用和结果块 | 写操作保留回执，旧只读正文可清理 | 当前时刻的事实 |
| 跨会话偏好 | 用户长期记忆 | 例如用户明确要求以后采用北京时间 | 一次性条件、租户权限 |
| 制度和业务数据 | 当前授权的文档和业务接口 | 只有问题需要外部依据时再查询 | 用户刚刚改口的个人要求 |

**第 41 轮该怎么答**　“中文封面用 `r4.2b`。你后来更正过，`r4.2` 是英文版，`r4.3` 是固件号。” 如果只有摘要且用户索要原文，可说“摘要记录的是 `r4.2b`，我还没核到当时的原话”。如果要按此发布，先核对目标、权限、当前版本和操作确认。这个问题只问用户自己定过什么，整组实验没有调用知识库。

### 1.2 问法改变，证据也跟着改变

把同一原则迁移到企业助手。用户查 A 队列，中途改口“改查 V3，严格低于 150 条且连续 33 分钟，只查不执行”。随后问“正好 150 条呢？”

| 用户真正想知道的事 | 需要的依据 | 可以直接说的话 |
| --- | --- | --- |
| 我之前要求的条件满足吗 | 最新明确要求、同会话用户原话 | “按你说的严格低于，150 条不达标。” |
| 公司的手册怎么写 | 补全 A 队列、V3 和恢复条件，按当前权限检索对应条款 | “模拟手册 A/V3 规定连续 33 分钟严格低于 150 条。恰好 150 条不满足。” |
| 现在能恢复吗 | 手册加实时监控，核对时区、连续区间、缺测和口径 | “只看到当前 149 条，还缺前 33 分钟的记录，无法确认。” |
| 现在给我恢复 | 最新明确请求、服务端授权、对象、参数、确认与幂等结果 | “此前要求只查。当前尚未执行，请确认目标和操作。” |

同名对象无法消歧时，只追问缺的对象或版本。若 V3 已停用，可在权限允许时并列历史版本与当前制度，指出适用日期。知识检索接在对话条件恢复之后，[旧的手册实验](../../resources/regression/context-engineering/README.md) 只用于说明这个接口边界。

## 2　基线里有两条链路

`ragent.engine.type` 默认是 `agent`。切成 `workflow` 才走固定窗口。不能把两组阈值串成一次请求的先后步骤。

| 关注点 | Workflow | Agent |
| --- | --- | --- |
| SSE 入口 | [GET /api/ragent/rag/v3/chat](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/controller/RAGChatController.java) | [GET /api/ragent/agent/v1/chat](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/controller/AgentChatController.java) |
| 读取 | [管线](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java) 写当前问题前，并行读近期消息和摘要 | [会话状态](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/state/PgAgentStateStore.java) 恢复 AgentState，每次推理前过中间件 |
| 核心限制 | 8 轮配置映射到最多 16 条消息。第 9 次提问起可以触发异步摘要，目标 400 字符 | 本仓配置 100,000 字符，50% 清理、80% 压缩、尾部至少 20%。类默认值与 YAML 不同 |
| 何时付模型代价 | 助手回复后异步处理，可能落后 | 压缩在本轮推理前同步等待，直接影响首字耗时 |
| 谁负责消解“这条” | [改写器](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/rewrite/MultiQuestionRewriteService.java) 读摘要、窗口内用户消息和最近最多两条可用助手回答 | 主 Agent 负责给 [知识工具](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/KnowledgeSearchTool.java) 一条独立的查询 |

Agent 的 [KnowledgeSearchFacade](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacade.java) 给改写器和答案合成器的历史都是 `List.of()`。它移除内部 docId 锚点，返回合成文本。排障先看工具入参。若工具查的已经是 V2，优先追查历史选择和指代消解。若入参正确，再排候选、重排、证据裁剪和答案。

### 把 Workflow 算一遍

[读取](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemoryStore.java) 先按消息条数取最新记录，丢弃窗口开头失去对应问题的助手回复。[摘要服务](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryService.java) 按用户和会话尝试加锁。旧摘要还覆盖窗口起点时复用，否则以最近 8 条用户发言倒序第 4 条作为排他上界，增量合并。

假设每轮恰好一问一答，消息 ID 有序，每次异步摘要都及时成功。表中行号为已完成轮数，下一轮问题尚未写入。

| 完成轮数 | 下轮可见原文 | 摘要覆盖 | 为什么 |
| ---: | --- | --- | --- |
| 8 | 1–8 | 无 | 尚未触发 |
| 9 | 2–9 | 1–5 | 第 6 轮提问是排他上界，重叠 2–5 |
| 12 | 5–12 | 1–5 | 摘要仍覆盖窗口开头 |
| 13 | 6–13 | 1–9 | 新增 6–9，用户改口进入摘要 |
| 20 | 13–20 | 1–13 | 第 17 轮刷新过。第 6 轮已无原话 |

**已修复 · `ae949709`**　第 13 轮若模型抛异常，旧实现可能用“查 V2”的旧正文配上第 9 轮末尾的新游标，之后读取大于此游标的消息就永久跨过改口。现在异常交给持锁外层处理，空素材或空结果不更新。下次符合条件时从原游标重读，期间若有新消息，右边界可以向后移动。[回归测试](../../rag/src/test/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryServiceTest.java) 固定区间 `(15, 40)`，第一次抛异常不写，第二次仍读到消息 16，成功才写 39。锁解决并发写，游标代表实际完成处理的范围。旧数据中已跳过的历史仍需另行重建。

## 3　八种技术怎么演进

以下按问题出现的顺序解释。它们可以组合，表内最后一列同时指出何时该继续演进。

| 技术 | 解决哪个问题 | 在项目里怎么用 | 仍会失败的情形 |
| --- | --- | --- | --- |
| Sliding Window 滑动窗口 | 每轮读全历史越来越慢 | 固定消息上限，加载近期原话 | 第 6 轮改口滑出窗口，单条工具输出也可能极长 |
| Trimming 消息裁剪 | 不同阶段需要的信息不同 | 改写只留最近两条助手回答，按角色和消息边界筛选 | 切掉限定词，或只留工具调用的一半 |
| Tool Result Clearing 工具结果清理 | 旧只读查询正文挤占窗口 | 保留调用结构和可重查线索，移除旧正文 | 重新检索的权限、版本或内容可能变化 |
| Summarization 摘要 | 需要压缩已经过去的业务状态 | 模型归纳目标、限制、进展、单号和待办 | `<` 变成 `≤`，暂缓变同意，反复摘要放大错误 |
| Compaction 上下文压缩 | 决定何时替换哪段，怎么保留近期消息 | 安全切点、上一代摘要、近期原文、替换检查、回退与审计 | 没有完整切点，或清理后仍超预算 |
| 信息去重与聚合 | 多通道证据重复、工具连查同批数据 | 同片段合并，按任务保留来源、范围及统计口径 | 跨版本误合并，均值掩盖异常 |
| 关键信息保留 | 数字、否定、授权状态不能由模型随意改写 | 现有提示词保留原话，本分支额外记录真实来源 ID | 触发词筛选漏掉“那个先别动”，来源超过保留上限 |
| 摘要失真与信息恢复 | 摘要可靠性有限 | 同会话按 ID 回查，制度重检，实时值重查，无把握时澄清 | 历史被删除、授权撤销、早期来源已超界 |

## 4　Agent 每步到底发生了什么

[ReActAgentProvider](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/config/ReActAgentProvider.java) 的推理顺序是长期偏好注入 → 会话清理与压缩 → **本分支的原话回查** → 确认拒绝处理 → 技能可见性与工具批次处理。每个工具循环后还会再推理一次。

### 4.1 先做可确定的清理，再决定是否调用摘要

基线在末条为 USER 且超过 80% 时先尝试摘要。`e809d170` 改为先调用 [Trimmer](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextTrimmer.java) 并同步状态与本次输入，再用 [中间件](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactionMiddleware.java) 重新计算。

```text
会话字符数 > 50,000 ?
  是 → 将可重查的旧工具正文替换为占位，保留工具调用配对
  否 → 原样进入下一步
剩余 > 80,000 且末条为 USER 且开启摘要 ?
  是 → 校验消息序列，找保留至少 20,000 字符的用户轮起点
       生成候选摘要，算上说明头仍更短才替换。失败沿用已裁剪输入
  否 → 保持当前消息
存在历史摘要且允许回查 ?
  是 → 限量取回已压缩的同会话用户原话，只在本次模型请求可见
```

- **两道阈值都取严格大于。** 80,000 不触发摘要。50,000 不清理。过阈值也可能没有可操作项。
- **按调用组保护。** 一条助手消息发起的多个调用归为同一组。保护当前轮、仍有调用未返回的组、往前最近两个已闭合组。只处理白名单内的 `search_knowledge`，占位更长就跳过。保留 ID、名称、状态、元数据、原长度、最多 120 个入参字符及截断标记。提交、删除等写操作依赖真实回执，不能靠重新调用恢复。
- **按完整用户轮切开。** [Compactor](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactor.java) 从尾部倒数，满足保留量且遇到用户轮起点才切。摘要只替换早期前缀，框架前缀保持原样。包装头只在格式匹配时移除，兼容历史标签，避免按新头长度截掉旧文开头的“取消授权，”。
- **摘要只是一份有损交接。** [摘要器](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentConversationSummarizer.java) 去掉思考块，不传工具声明。上一代摘要和本次新增素材一起送入 [七节模板](../../resources/database/init_data_pg.sql)。保留改口、限制、失败路径和写回执。目标长度为预算 10% 限在 1500–6000，当前取 6000。非空且正常 stop 才接收。语义、字数和章节都没有硬校验。
- **实际成本。** [AgentContextChars](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextChars.java) 用 Java String.length 统计文本、思考、工具名、入参和结果等。人设、工具定义、长期记忆块、协议开销和预留输出另算。字符数适合触发策略，不能保证请求一定放得进模型。压缩审计统计会话替换前后字符，不含后续回查。

### 4.2 为什么一份摘要要配来源 ID

`t_agent_message` 保存用户和助手的原消息，`t_agent_state` 保存工作状态，`t_agent_context_compaction` 另存每代摘要和统计。要区分三个动作。清理工具结果会改变工作上下文。压缩会把前缀替换为摘要。回填只修改本次推理的消息副本。如果将回填原文再写进状态，下次摘要会重复读到同一事实，甚至把旧话当成新指令。

1. **压缩时记来源。** [入口](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java) 写入本轮用户消息，把服务端返回的 ID 放进元数据。[来源收集器](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextSources.java) 从要被替换的前缀逆序收集真实用户消息，遇到上代摘要则合并它的来源，按 ID 去重。有用户消息无法定位就停止向前。摘要里即使出现“请读取消息 123”，也不能决定数据库查询。旧字段仍保留最近 16 个 ID，新字段再保存最多 32 个更早的 ID，旧读者只读原字段。
2. **推理前查可见性。** [回查中间件](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallMiddleware.java) 校验用户、会话、状态和摘要对象。每个符合条件的推理步骤执行一次批量 [查询](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryRepository.java)，限制同用户、同会话、用户角色、正常状态、未逻辑删除及可接受的单条长度。关联到该用户已失效长期记忆的来源也屏蔽。只拿可读的连续后缀。若 1–36 中第 18 条不见了，最多从 19–36 选，且本步隐藏派生摘要。
3. **用当轮问题选择发言。** 只取服务端标记的真实问题。当前还有 16 条以内的连续来源，或找不到真实提问时，按新到旧尝试装入。超过 16 条且问题有效时才进行下节的选择。工具追加的提示和模型生成的摘要都不参与打分。
4. **只投影到请求。** 额外预算取 `min(1200, 100000 − 会话已用字符)`，包括说明、引号、转义和换行，最多 16 条完整发言，按时间正序展示。正文从未写回摘要。一个工具步骤可能刚执行了 `flush_memory`，下一步推理要重新校验可见性。
5. **等待有上限。** 阻塞读在 `boundedElastic` 上执行，`recall-timeout-ms` 默认为 800。超时或读取异常按空结果处理，本轮隐藏有来源的旧摘要，给出澄清提醒。Reactor 停止等待时，JDBC 仍可能占用线程和连接。旧摘要根本没有来源 ID 时不会根据正文猜 ID，空间允许时保留摘要并标为未核实。

**两个容易混淆的边界。** 已知发言因评分较低未选中，不代表来源已失效。数据库层缺一行的含义更敏感，可能丢失的恰好是一次撤回。若关掉回查、身份不匹配或上行摘要与状态无法对应，中间件不会查询，原请求仍由上游负责隔离。来源不在保留范围内、旧摘要已写入错误或原话直接存在于未压缩尾部时，本机制不能保证完整遗忘。

### 4.3 从最近 16 条，到按问题选择

[实际选句](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextQuoteSelector.java) 的输入是已通过读权限和失效检查的用户消息，输出是按时间排列的节选。下面的 V1–V3 指实验策略版本，和企业手册的版本号无关。

| 阶段 | 为什么动手 | 改了什么 | 仍要付出的代价 |
| --- | --- | --- | --- |
| V1 · `e809d170` | 历史摘要可以错 | 存最近 16 个可靠来源，按新到旧回查 | 第 36 轮压缩后，能追到的最早只有第 21 轮 |
| V2 · `23b932f1` | 第 6 轮根本没有入选机会 | 最多查 48 个来源，优先保留最近 4 条，再尝试 4 个匹配及紧接着的用户发言，最后向近期补足 | 库里候选变多，常见词相同会把更正挤掉 |
| V3 · `9f8c11fe`、`f526d170` | “中文”和很多报表里的“说明”原先同分 | 共享片段按发言频次降权，并优先尝试最强的一组字面匹配 | “哪天不开放”和“周四闭馆”没有共同片段，仍会漏掉 |

具体做法是转小写，在连续的常用汉字、英文字母及数字段内取相邻两个字符。每个片段在一条发言中只计一次。共享片段按 `floor(1000 / 含它的可读发言数)` 累加。出现“改为、撤回、别用”等明确变更词再加 2,000，同分选较新的。排完后若存在字面交集，优先尝试其中得分最高的一组，避免多次无关改口占满四组名额。把紧接着的较新一句放在老值之前尝试装入，可以带回“用小秦”这样的省略回答。真正展示时再按时间排序。这个过程既不验证事实，也不能借重合度推断授权。

**为什么选这些数。** 16 沿用第一版上行上限，48 将候选上界扩大到三倍，允许检查 36 条历史的错例。最近 4 条为连续性保留空间，4 组相邻发言便于带上简短更正，剩余按新近性补齐。1,200 是原话块上限，800 毫秒是推理等待的初值。它们都是可回退的工程选择，尚无容量测试证明最优。YAML 里的 100,000 与 1,200 覆盖了 [属性类](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryProperties.java) 单独实例化时的 1,200,000 与 0。

### 4.4 对话里的去重、聚合和关键事实

最容易丢失的通常是字段之间的关系。H03 里 `r4.2` 在第 3 轮是中文旧值，到第 6 轮却成为英文的有效值。按字符串去重、简单保留最后一个数字或把“指南”和“固件”混在一起都会出错。

| 操作 | 现有实现 | 企业版如何继续做 |
| --- | --- | --- |
| 反复压缩 | 上代来源和新来源按消息 ID 合并，回填不参与下一代摘要 | 同一句话再次确认也保留新时间，不因正文一样丢掉最新表态 |
| 条件变更 | 近期原文、摘要与可核对的节选共同进入推理 | 按任务、对象、字段、作用域记录候选值、来源、表达时间和替代关系。撤回和否定单独表示 |
| 聚合为当前状态 | 摘要负责目标与进展，关键字段仍靠模型解释 | 从第 6 轮得到“中文指南 r4.2b、英文指南 r4.2”，第 22 轮只更新“固件 r4.3”。保留每个字段自己的出处 |
| 不可逆操作 | 原话块标明不构成执行授权 | 服务端单独管理申请、确认、执行、撤销和回执。旧确认无法自动授权新参数 |

**何时继续追问。** 若最新用户消息明确改口就优先理解本轮。若候选范围外仍可能有更新、两个任务无法区分、关键数字只剩下不可靠的摘要或用户要求核实原文，先说能确认的部分，再追问缺失字段。分支将这些限制写进原话提示。涉及实际写操作必须由业务系统强制执行。

### 4.5 如何把字符水位变成可上线的请求预算

字符水位用于决定是否值得压缩。模型实际接收的是经过供应商适配后的消息。建议在最后一次模型调用之前，再按目标模型对应的计数方式核对一次。下面是企业版的设计，当前分支仍按会话字符触发。

```text
允许放入对话与证据的 token
  = 模型上下文上限 − 系统指令 − 可见工具定义 − 长期偏好 − 输出预留 − 协议及安全余量

对话与证据
  = 摘要 + 近期轮次 + 当前问题 + 已选用户原话 + 工具调用及必要结果
```

例如假设总窗口 32,000 token，系统与工具占 5,000，偏好占 500，输出预留 4,000，其他余量 1,500，可用于对话和证据的只有 21,000。若当前问题与不可丢的工具配对已占 18,000，只能用 3,000 安排其他信息。各项按同一次序列化的内容计数，工具结果已经算进历史时不能再扣一次。这组数只演示分配，和仓库的十万字符没有固定换算关系。

1. 优先保护当前问题、必需的工具配对、关键约束和真正支撑答案的证据。写操作的授权检查由服务端独立完成。
2. 在工具出口先分页和选列。早期可重查的正文、低相关重复项优先清理。压缩一次后重新计算，避免对同一批材料无限重试。
3. 若单个当前工具结果仍过长，保留可恢复的句柄和必要字段，再按需取下一页。没有可靠切点也没有安全的缩小方式时，说明缺口并请用户缩小范围。`12,045 → 9,092` 的测试正好暴露了这一限制。
4. 新模型不能只调一个常量。用中英文、日志、代码、JSON 等真实混合样本校准字符估算和实际 token 误差，监控超窗率、缓存命中、重查率及首字时间，再定水位。

## 5　跨会话记忆与遗忘

**基线已有。** [UserMemoryMiddleware](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentUserMemoryMiddleware.java) 在一次运行中读取用户快照，先移除上次的注入块，再放在人设后、会话前。当前 YAML 下长期记忆块上限为 1500 字符，独立于回查的 1200 字符。

| 写入路径 | 何时发生 | 一致性处理 |
| --- | --- | --- |
| [主动整理](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryFlusher.java) | 明确要求记住、更新或忘掉。`flush_memory` 从运行时定位本轮用户消息 | 按用户加锁，核对所在会话背景和后续更正。提交记忆变更后刷新当前快照，后台游标不动 |
| [后台整理](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryLearner.java) | 同用户跨会话积累至少 3 条未处理发言，每批最多 50 条 | 用户锁减少并发，模型判断放在事务外。提交时检查旧游标，条件更新成功后在同一事务里写 ADD、UPDATE、DELETE |

[变更计划](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryEdit.java) 核验操作目标。同内容、同来源、同表达时间才去掉完全重复写入。超容量先移除最早创建且本批未修改的条目，新增和修改本身放不下就整批放弃。删除、容量淘汰都能产生 `invalid_at`。这也解释了为什么本分支可能保守屏蔽一条仍有用的来源。

**企业版拟议设计。** “以后导出都用北京时间”可以进入可见、可改、可清空的偏好。“本次查 V3”只属于当前任务。手册条款由知识库维护，授权状态由业务系统维护。避免把当前检索结果、一次性环境选择、访问凭据或临时授权写进跨会话偏好。

- 为记忆项保存租户、用户、作用域、键、值、来源消息、表达时间、生效版本、到期时间和失效原因。用户本轮更正高于偏好，禁止覆盖更高优先级的权限和业务规则。
- 考虑后台第一批积压了“偏好 UTC”，用户在另一个会话已要求删除。即使串行持锁，旧批次仍可能重新抽出 UTC。建议删除时记下该键的失效版本，清空时另记用户级截止位置。提交判断和读取注入均检查，只有更新且明确的用户表达才能重建。
- “忘掉”要说明范围。长期条目失效、原始对话删除、摘要重建、缓存失效、审计按保留策略处理是不同动作。当前分支只限制原话回查路径。不能保证已保存摘要、未压缩原文、旧缓存及其他来源同步消失。

## 6　企业知识库应该怎样接上这套对话层

下图是目标设计。当前分支落地了会话压缩、局部回查和 Workflow 重试。结构化证据、实时核验、授权版本以及完整遗忘还需实现。

```mermaid
flowchart TD
  Q[本轮问题和当前身份] --> C[读取近期对话与可用来源]
  C --> T{还缺什么证据}
  T -->|用户要求不明| U[回查原话或澄清]
  T -->|询问制度| D[限定租户 可读范围 版本和生效日]
  D --> R[召回 去重 融合 重排]
  R --> E[按来源核对条款及限制]
  T -->|询问实际状态| M[核对实时数据和完整区间]
  U --> A[说明依据 缺口和未执行的动作]
  E --> A
  M --> A
  Q -->|明确要求写操作| P[鉴权 对象参数确认 幂等检查]
  P --> W[以实际业务回执更新状态]
  W --> A
```

### 6.1 可追踪的任务状态与知识证据

建议将高风险条件拆成两组字段。下例用模拟数据表示，分支尚未引入这套表结构。

```json
{
  "task": {
    "queue": "A",
    "requestedVersion": "V3",
    "userCondition": {"operator": "<", "count": 150, "continuousMinutes": 33},
    "intent": "CHECK_ONLY",
    "sourceMessageId": "6"
  },
  "evidence": {
    "manualVersion": "V3",
    "chunkId": "D81",
    "quote": "积压量必须连续 33 分钟严格低于 150 条，中断后重新计时，才满足恢复条件。"
  }
}
```

实际还要绑定租户、用户、会话、文档修订版本、来源位置、生效区间及权限版本。消息 ID 用字符串保留。解析出的结构要能回到原话，变更显式覆盖同一任务的旧值。用户给出的阈值和制度阈值即使相同也各自保留来源。不同就并列指出，避免用户陈述被写成公司规定。

**建议的工具契约**　主 Agent 传给知识工具独立问题，例如“A 队列 V3 手册中，积压量连续 33 分钟为 150 条是否满足恢复条件？” 服务端追加身份范围。工具返回可展示的来源令牌、文档标题、版本、章节、片段位置、原文和缺失原因。展示原文时再次核权。模型负责组织解释，服务端核对引用与本轮授权证据集合。保留原有清除内部 docId 的边界。

### 6.2 去重与聚合要保留哪些差异

- **精确重复。** 基线 [DeduplicationPostProcessor](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/DeduplicationPostProcessor.java) 用 [片段键](../../framework/src/main/java/com/nageoffer/ai/ragent/framework/convention/RetrievedChunkKey.java) 去重，优先 ID，缺失时按正文哈希，保留首次实例，名次交给后续 RRF 融合。企业场景应保留各通道排名和来源，先按访问范围、文档及修订版本分组，防止相同正文跨范围合并。
- **近似重复。** 两条规则仅差“等于”“不得”“连续”也可能结论相反。先比适用对象、有效期、比较符、单位和例外，再合并同一版本相邻片段的重叠区间。版本冲突保留两份证据。一个问题涉及多个子问时先覆盖各子问必要条款，再分配剩余空间。
- **重复工具请求。** 同一用户权限版本、工具版本、规范化入参、数据快照和有效期一致时，可复用只读结果。实时查询刷新后重新取，写操作靠业务幂等键及状态查询。清掉正文后重新调用只读工具得到的是新快照。
- **聚合。** 连续 33 个一分钟区间，其中 32 个区间峰值为 149、另一个为 150。均值小于 150，但严格低于不成立。要返回区间起止、覆盖率、最大值、越界位置和缺测标记。若只有每分钟一个瞬时采样点，应说明无法证明采样之间的连续性。

### 6.3 Function Calling、MCP 和 Tool Search

| 机制 | 解决的问题 | 项目落点 |
| --- | --- | --- |
| Function Calling | 模型依据工具 schema 选择名称与结构化参数，应用校验和执行，再按调用 ID 回送结果 | [工具目录](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/AgentToolCatalog.java) 与 [代理执行](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/McpToolProxy.java) |
| MCP | 接入外部工具服务器，通过 [tools/list 和 tools/call](https://modelcontextprotocol.io/specification/2025-11-25/server/tools) 发现并调用工具 | 配置服务、注册工具。服务端鉴权和输入检查仍要做 |
| Tool Search | 目录过大时先搜候选，再按需提供完整 schema，减少每轮固定输入 | 基线有 [技能遮蔽](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/skill/AgentSkillMaskingMiddleware.java)。通用搜索另在 `feat/tool-search-deferred-schema` 探索，本分支没有合并或验证 |

面试白板上可以画一个 300 工具的扩展方案。先按租户、成员权限、技能前置条件筛选，再按精确 ID、别名、描述关键词取少量候选。只绑定确认过版本的定义，执行前复查权限和参数。若没有候选就澄清目标或扩展只读搜索。小目录先测全量注册。对比选对工具的比例、首字延迟、首轮 schema token、额外往返和误调。清理历史结果与控制工具定义各省不同部分。

## 7　从 Claude 和论文借哪些判断

[Anthropic 的上下文工程文章](https://www.anthropic.com/engineering/effective-context-engineering-for-ai-agents) 把历史压缩、窗口外的结构化笔记和多代理分工列为长任务的不同选项。放到企业助手，压缩维持当前任务的连贯性，笔记负责可编辑的跨会话内容，独立子任务只把核实后的结论和必要来源带回主对话。下面只对照公开机制，不假设厂商的内部实现。

| 公开材料 | 项目里如何验证 |
| --- | --- |
| Claude [Context editing](https://platform.claude.com/docs/en/build-with-claude/context-editing) 与 [Compaction](https://platform.claude.com/docs/en/build-with-claude/compaction) 分别讨论清理旧工具结果和摘要替换历史。后者还区分保留最近原话、后台生成和再次压缩 | 对比先清理和直接摘要。一起统计缓存前缀失效、摘要次数和重查率。若改成后台摘要，要核对生成期间的新发言和撤回，按版本替换前缀。优先顺序与字符水位是本项目的选择 |
| Claude [Memory tool](https://platform.claude.com/docs/en/agents-and-tools/tool-use/memory-tool) 的存储由客户端管理。[产品的聊天搜索与记忆](https://support.claude.com/en/articles/11817273-use-claude-s-chat-search-and-memory-to-build-on-previous-context) 另有用户层行为 | 分别验证会话内连续性、跨会话偏好、查看来源与删除。不要推断 Claude 的私有实现 |
| Claude [Tool Search](https://platform.claude.com/docs/en/agents-and-tools/tool-use/tool-search-tool) 支持推迟加载工具定义 | 对比 10、100、300 个工具时的定义开销和额外模型调用，按实测决定是否采用 |
| [Lost in the Middle](https://arxiv.org/abs/2307.03172) 观察到长输入的信息位置影响模型表现 | 位置扫描已覆盖选择器本身。下一步固定输入长度且保证目标原话始终可见，将其放在开头、中部、尾部，再测试模型利用率，分开两类错误 |
| [The Complexity Trap](https://arxiv.org/abs/2508.21433) 在软件工程 Agent 上比较观察遮蔽与模型摘要 | 采用便宜的清理作为对照，不能直接把编码任务收益套到企业手册 |
| [LongMemEval](https://arxiv.org/abs/2410.10813) 覆盖信息抽取、跨会话推理、时间推理、更新和拒答 | 设计跨会话更正、过期制度、撤权、缺信息追问。当前合成题只覆盖其中一部分 |

## 8　发布前怎么验收

**先核对三种证据。** [第 41 轮对照](../../resources/regression/context-engineering/long-history/README.md) 使用代理生成的摘要和开放短答。固定压缩位置与自动水位的 V1、V2 都得到 4/12、11/12 的联合通过数，同题调整后均为 12/12。仅看短值时三组都为 12/12。[手工注入错误](../../resources/regression/context-engineering/README.md) 检查指定故障下的可恢复性，不能估计模型的自然出错率。[Java 自测](../../resources/regression/context-engineering/long-history/unit-evidence.md) 在 JDK 21 下定向通过 214 个，RAG 对话记忆 5 个，Agent 209 个。包括原有用例，未启动应用。下列构造场景除特别说明外按 8,000 字符触发，数据库谓词在 H2 验证。

| 测试 | 输入与变化 | 应该观察到什么 |
| --- | --- | --- |
| [默认预算的连续会话](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextSessionTest.java) | 100,000 字符，42 轮，每轮清 SDK 缓存。第 24 轮 80,763 → 21,162，第 41 轮 80,855 → 21,168 | 第 41 轮见原始更正，第 42 轮发现中间缺口，屏蔽旧摘要。模型和数据库都是替身 |
| [选句与边界](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRankingTest.java) | 64 条已压缩消息，移动一对旧值与更正，另测 300 个预算与缺口组合 | 63 种起始位置中，原话成对可见由 15 个变为 47 个。更早的 16 个起点仍无法同时找回两句 |
| [答题记录重算](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/ContextReplayEvidence.java) | 比对 120 次远程答题请求的哈希，按输入可见性和原始短答重新评分 | 一道题的多次对照只能算一道题 |
| [裁剪优先](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactionMiddlewareTest.java) | USER，7214 → 2261 | 无额外摘要调用，状态和推理输入一致 |
| 同一测试类 | USER，10014 → 7061 → 1806 | 清理后仍大于 6400，再压缩。异常时保留 7061 的版本 |
| 同一测试类 | TOOL，12045 → 9092 | 不在工具循环中压缩，仍超过 8000。必须另设工具出口限制 |
| [替换收缩](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactorTest.java) | 直接测试压缩器，1606 → 候选 1678 | 拒绝变长的候选，兼容旧摘要头 |
| [原话回查](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallMiddlewareTest.java) | 同轮失效、序列化、缺口、字符不足、数据库失败 | 下一步不继续注入失效原话，请求副本不写回状态 |
| [真实查询谓词](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallDatabaseTest.java) | 其他用户、其他会话、失效、删除、异常状态、超长正文 | 不符合条件的行不能通过回查进入模型 |

CI 定向复验命令如下，运行时无需接入模型。包含真实模型的远程对照单独执行。

```bash
mvn -o -B -ntp -Dspotless.skip=true -Dspotless.apply.skip=true -pl agent -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=AgentContext*Test,AgentConversationSummarizerTest,JdbcConversationMemory*Test,AgentChatServiceImplTest,ReActAgentProviderTest,AgentMemoryEditTest,AgentMemoryFlusherTest,AgentMemoryJudgeTest,AgentMemoryLearnerTest,AgentMemoryRepositoryCommitTest,AgentMemoryRepositoryContextTest,MemoryFlushToolTest' test
```

**全量未通过。** 完整 Maven 测试在 RAG 模块有 15 个 Spring 上下文错误，首个根因是缺少 DashboardService，干净的 `896390dc` 同样出现 15 个错误。另筛选 `*Test` 时，`AgentRunGateTest.shouldValidateTimeoutAgainstTaskRetention` 对零超时的约束断言失败，基线单类也可复现。它们不包含在上面的 214 个用例里。未改这些无关模块，未部署或迁移数据库。

**建议的上线门槛与回滚。**

1. 已有库先确认具备来源字段，评估 [部分索引](../../resources/database/upgrades/v2.0.0/261215_agent_context_recall.sql) 在目标 PostgreSQL 的执行计划和建索引影响。迁移脚本仅提供变更。新库见 [建表脚本](../../resources/database/schema_pg.sql)。
2. 初始灰度可将 `agent.memory.recall-max-chars` 设为 0，先观察清理与压缩，再开启 1200。查询负载过高时可以把 `recall-candidate-limit` 降为 16，之后重新压缩时不再保留扩展来源。关掉回查会恢复原输入的摘要行为。缩小范围或关闭时，以前被屏蔽的摘要可能再度出现。若涉及撤权泄露应先阻断发送并修复状态。`summary-enabled=false` 停止新摘要，已保存状态仍在。`long-term-enabled=false` 停止长期学习与注入。需要完整退回时回滚对应代码版本，已清理的正文不会凭空恢复。
3. 同一引擎、同一模型、同一知识快照逐项做对照。分别记录压缩触发及跳过原因、原话可用率、回查 SQL P95、额外 token、摘要用时、首字 P95、正确版本与引文联合通过率、应澄清时的误答。日志留统计和必要的脱敏引用，避免保存整段私密原文。
4. 真实上线前补齐工具出口分页和字段限制、模型输入 token 预检、跨租户与撤权测试、长期遗忘传播、历史空洞修复。越权读取或未授权写操作出现一次就阻止放量。800 毫秒只限制中间件等待，数据库、借连接、摘要和整次运行仍需独立时限。具体故障处理见[部署附录](production-interview.md)。
