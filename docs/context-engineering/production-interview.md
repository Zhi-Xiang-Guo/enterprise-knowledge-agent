# 附录｜企业助手的上下文工程，部署后怎么验、出错怎么查

[回到设计](README.md) · [第 41 轮面试主线](mock-interview.md) · [长会话留出实验](../../resources/regression/context-engineering/long-history/README.md) · [组件回放记录](../../resources/regression/context-engineering/README.md)

**面试场景**　员工平时用北京时间看报表，今天要“按 UTC 核对 V3 手册，只给我看，别发出去”。几轮工具调用后他说“算了，以后别记我的时区”，随后刷新页面。另一台实例收到“那刚才那份按什么时间算？”你要能解释模型此刻能看见什么、数据库还留着什么，以及哪一步出了错会把旧偏好带回来。

**开场可以这样讲**　“我会先确认‘忘记’的范围。如果只是取消跨会话默认值，这份报表仍按用户本次明确指定的 UTC 核对。撤回范围不清楚就问一句。短期上下文按实际占用清理，保留最近原文和关键依据。摘要丢了条件，能按来源核对就核对，无法核对就澄清。长期默认值取消后，还得检查正在跑的请求、旧摘要和后台补写。只看记忆表少了一行，说明不了下一次模型请求里还有没有这句话。”

**练习边界**　以下十问是围绕 Ragent 编写的社招延伸题。基线指 `896390dc`，本分支指当前上下文工程改动。数值取仓库 [application.yaml](../../bootstrap/src/main/resources/application.yaml)，运行环境可能覆盖。标有“我会”的治理方案与故障演练均为建议，没有据此声称生产部署、压测或事故经历。先用 40 秒回答，再展开逐层追问。

**第一步先核实生效配置**　下面四项都在 `agent.memory` 下。仓库 YAML、未绑定配置的 [Java 对象](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryProperties.java) 和回放用例有差异。部署排查时先确认实际绑定值，避免拿缩小过的实验窗口推算服务触发频率。

| 设置 | 仓库 YAML | 直接构造 Java 对象 | 第 41 轮回放 |
| --- | ---: | ---: | ---: |
| `context-window-chars` | 100,000 | 1,200,000 | 8,000 |
| `recall-max-chars` | 1,200 | 0，关闭回查 | 1,200 |
| `recall-candidate-limit` | 48 | 48 | V1 取 16，V2 上限 48 |
| `recall-timeout-ms` | 800 | 800 | 800，模拟查询，未测 SQL 时延 |

## 1　才第 4 轮就爆窗口，第 11 轮反倒没压缩。是不是阈值写错了？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　先分引擎。Workflow 按历史轮数管理，Agent 的消息里有多次工具往返，四轮也能很长。本分支按十万字符的配置，超过五万先清理可重查的旧工具正文，再计算余量。假设九万降到七万二，就省下一次摘要调用。剩余严格超过八万、开启了摘要、末条是用户消息，还要能保留至少两万字符并切在用户轮起点，才生成候选摘要。

**追问一**　刚返回九万字符的检索结果，直接把它清掉，模型还能答什么？

**继续答**　裁剪保护本轮、未闭合调用组和更早最近两个完整组。白名单内的旧 `search_knowledge` 才能只换正文，调用与结果 ID 保持配对。末条为工具结果时也不触发前缀压缩。所以这一次大返回可能原样到模型。我会在工具出口按问题抽取必要字段，给结果加分页、版本和可重新取证的引用，避免无限回传。写操作的回执要单独保存，不能靠重做恢复。

**追问二**　前端顶多看见 64,000 字符，为什么还是超？

**继续答**　这是事件桥收集工具文本的上限。要在模型请求处核对实际输入，包括人设、工具定义、记忆块和输出预留。Java 的字符数只能用于触发策略。换成更小的模型前，我会按新模型重新估算完整输入，加一道发送前检查。

**演练与判分**　把同一大结果分别放在受保护的当前轮和可清理的旧轮。对比清理前后字符、摘要调用次数、模型实际输入和工具配对。能解释两个位置为何走不同分支，并指出当轮仍可能超限，才过关。

[阈值](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryProperties.java) · [清理规则](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextTrimmer.java) · [决策顺序](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactionMiddleware.java) · [展示上限](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentStreamEventBridge.java)

</details>

## 2　SSE 很快收到 `meta`，却等了一分钟都没正文。是模型慢，还是压缩慢？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　基线先发会话和任务 ID，再订阅 Agent 事件。压缩发生在正式推理前。摘要器收齐结果再返回，中间件等它结束才调用下一步。切到 `boundedElastic` 可以移走阻塞工作，用户仍然在等。我会分开量从请求到 `meta`、调度排队、摘要模型耗时、原话回查、主模型首个正文片段，避免把推理提示也算成正文。

**追问一**　SSE 配了 900 秒，摘要配置 120 秒，为什么测试网关设置 60 秒空闲超时后还是断？

**继续答**　三个时间限制作用的对象不同。只收到一帧后长期沉默，可能先触发网关空闲策略。我会比对服务端发送和客户端收到的时间，检查代理是否缓冲，按最短空闲限时安排可透传的保活帧。另设首字总预算，摘要只占其中一部分。后面的原话回查每次还可能等待 800 毫秒。这个超时只包住回查调用，和摘要的 120 秒、SSE 的 900 秒各自计时。保活能保连接，不能缩短用户等待。

**追问二**　摘要模型返回 429，主问答切个便宜模型就能继续吗？

**继续答**　Agent 摘要与主循环共用 `agent.chat`，Workflow 摘要走 `Tier.FAST`。前者可能和正文共用配额。异常、空正文、非 `stop` 都放弃候选摘要，本分支沿用已裁剪输入。若还超出候选模型窗口，我会限制本轮材料或请用户缩小任务。给正文预留并发，限制摘要尝试次数，避免两次调用同时反复重试。正常结束也不能证明摘要忠实。

**演练与判分**　在有安全切点的长历史上，分别注入摘要延迟、429 和 `finish_reason=length`，对照短会话。观察等待发生在哪一段、旧前缀是否被误换、正文模型是否被重复调用。能区分首帧、首字与正确降级才得分。

[发出 meta](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java) · [摘要超时与结果检查](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentConversationSummarizer.java) · [替换条件](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactor.java) · [Workflow 路由](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryService.java)

</details>

## 3　压缩后用户关页，又在另一台实例点停止。下一轮能从断点续答吗？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　我会先把连接、任务和会话拆开。基线里 SSE 超时、报错或完成时，未结算的任务走本机取消。用户点停止可以落到另一台实例，经 Redis 校验属主、写取消标记、广播给执行端。执行端本地中断和收尾。换实例后能读取已保存的会话状态，并不能据此承诺恢复同一条生成流。

**追问一**　用户拿到 `meta` 立刻停，任务还没注册呢？注册完广播又丢了呢？

**继续答**　注册时会复查之前写入的标记和发起者。已经注册的任务若漏掉广播，不能从这个注册检查推导出一定会停。我会在每次模型调用、工具调用前增加取消检查，并让用户能查任务终态。想支持断线续看，还要另外保存带序号的事件或阶段快照，按原任务鉴权补发，避免再次提交问题。

**追问二**　看见 `done` 就认定回答和上下文都保存了吗？

**继续答**　事件桥有 `finish`、`cancel`、`confirm` 三种终态路径，`finish` 也可能携带 `INTERRUPTED`。待确认的工具可能走确认分支。正常状态由框架保存，取消或错误时收尾按需尝试补存，再清缓存、放会话锁。消息、工作状态和压缩审计分别写入。进程突然退出可能只完成其中一项，不能按审计里最新摘要直接重建所有状态。

**演练与判分**　让 A 实例在压缩完成后断流，B 接收停止，再从 B 重开会话。核对任务属主、终态、消息 ID、存下来的摘要来源和待确认工具。另在保存前终止测试实例，对比优雅中断。能指出哪份数据缺失时必须先核实再继续，才过关。

[取消注册与广播](../../framework/src/main/java/com/nageoffer/ai/ragent/framework/web/StreamTaskManager.java) · [流收尾](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentStreamEventBridge.java) · [释放顺序](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java) · [状态存储](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/state/PgAgentStateStore.java)

</details>

## 4　A 拿着会话锁生成旧摘要，B 已经写入用户更正。A 恢复后怎么防止覆盖？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　正常路径，基线先抢用户和会话组成的锁，再抢单用户的并发名额，仓库配置为五个。相同会话的第二次请求会被拒绝。题目成立需要先解释锁为什么失效。例如 A 长时间暂停导致续期失败，B 才拿到锁。当前状态表按用户、会话和状态键冲突更新整份 JSON，晚到的旧写入没有版本检查。

**追问一**　不是有看门狗吗？为什么加锁解锁还传 `taskId`？

**继续答**　[Redisson 的续期机制](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/) 依赖持有者能持续续约。这里加解锁可能跨线程，所以显式使用同一个任务编号作为 owner。这个编号能标识持有者，数据库却没有用它判断谁有最新写权限。

**追问二**　写之前再查一次锁够不够？

**继续答**　检查通过到提交之间仍可失锁。我会让每次接管在数据库里原子递增会话版本，保存时在同一事务锁定并核验当前版本，再更新关联状态。旧任务写入被拒就丢弃候选结果，重新加载。对请求重发还需客户端请求 ID 去重，外部有副作用的工具另设业务幂等键。

**演练与判分**　隔离测试中暂停 A 的续期，B 接管并写入“只看不发送”，再放行 A 的旧写入。基线应暴露无条件更新风险。改造后要求旧写入影响零行或事务回滚，重开仍见 B 的更正。能把会话互斥、过期写入和重复提交分别处理才得分。

[会话闸门](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentRunGate.java) · [当前状态写入 SQL](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/dao/mapper/AgentStateMapper.java)

</details>

## 5　Workflow 摘要报错后聊天还正常，过几轮才忘记改口。怎么证明漏在哪？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　我先查摘要覆盖到哪一条消息，再查改口是否还在近期窗口。假设每轮一问一答且异步任务及时完成，第九轮后摘要覆盖第一到第五轮，第十三轮后要并入第六到第九轮。基线遇到模型异常可能把旧正文和新游标一起写入。第六轮更正暂时还在原文里，一旦滑出窗口，摘要和下次增量查询都可能漏掉它。

**追问一**　新分支会自动补回漏掉的历史吗？

**继续答**　本分支在异常或空结果时放弃本次写入，下次符合条件时从上次成功游标起读。锁拿不到就跳过，右边界也可能继续向后移。这里靠后续助手消息触发，用户不再说话就可能一直没有重试。已错误推进的旧记录还要另找可信起点，从有权限保留的原文重建。

**追问二**　有按用户和会话加的锁，为什么还要做提交幂等？

**继续答**　并发互斥无法判断这份文本究竟消费了哪些原文。对重复调度和过期任务，我会把旧游标、目标边界、算法版本一起记下，生成放在事务外。提交时校验当前版本和旧游标，短事务内发布正文和覆盖范围。相同输入重试即使生成了不同措辞，也只接受一个版本。语义漏字另靠事实校验与回放发现。

**演练与判分**　仓库单测固定开区间 `(15, 40)`。第一次生成抛异常应无新记录，第二次仍含消息 16，成功才写 39。加一道变式，让窗口继续向后滑，仍要求不跨过 16。能从覆盖范围解释延迟暴露，且不把重试等同于历史修复，才过关。

[摘要增量与锁](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryService.java) · [失败重试用例](../../rag/src/test/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryServiceTest.java)

</details>

## 6　Workflow 摘要放到了异步线程池，为什么高峰期连写完一条助手消息都慢？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　从 `append` 看，先写消息，再调用 `compressIfNeeded` 提交任务。基线摘要池核心线程一个，队列两百，达到最大线程数且队列也满了，运行中的线程池会按 [CallerRunsPolicy](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/ThreadPoolExecutor.html) 让提交线程自己做。慢模型就可能拖住提交者。这个策略给上游施加背压，代价是响应尾延迟上升。

**追问一**　把队列扩大十倍行不行？

**继续答**　队列只吸收突发。假设每秒需要真正生成四份摘要，每份占用两秒，稳定处理平均需要八个并发，尚未留余量。模型限额只容许两个时，排队越久，摘要越容易落后于窗口。我会按用户和会话合并待办，只记录需要追到的最新位置，成功提交前不推进游标。让后台扫描补偿遗漏，另给交互问答预留并发。

**追问二**　摘要写入和历史读取分池了，首字为什么也会慢？

**继续答**　读取时摘要、近期历史并行查，`allOf(...).join()` 等两个都结束。共用数据库连接时仍会互相影响。摘要异常可退到近期历史，历史为空时组装逻辑会返回空列表，即使摘要单独读到了也一样。面对“刚才那份呢”，我会暴露缺失状态并澄清，不能把加载失败当新会话。

**演练与判分**　多会话同时触发慢摘要，分别记录队列等待、实际执行线程、数据库连接等待和摘要覆盖落后轮数。再单独让历史查询失败，检查最终输入。能说清为什么线程池满会影响上下文正确性，还能用不同信号区分模型慢与等连接，才得分。

[线程池配置](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/config/ThreadPoolExecutorConfig.java) · [加载与追加](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/DefaultConversationMemoryService.java) · [异步提交](../../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryService.java)

</details>

## 7　每次最多回填 16 条，等 800 毫秒就返回，数据库怎么还会被打满？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　当前按最多 48 个已压缩的用户来源 ID 批量查询。只有选出的整条原话进入请求，最多 16 条，含说明、引号、转义和换行合计最多 1,200 个 UTF-16 代码单元，还受窗口剩余量限制。每个满足条件的推理步骤都重新查。假设每秒二十个请求，每个四步符合条件，就是每秒八十次查询，最多涉及 3,840 个候选 ID。查询次数、返回行数和实际上行量要分开看。

**追问一**　Reactor 已经超时了，数据库连接一定释放了吗？

**继续答**　回查在 `boundedElastic` 上执行，外层 `timeout` 限制本步等待，含调度排队。超时或报错转为空结果，当前步隐藏有来源的摘要，继续走降级输入。已经发出的 JDBC 查询可能仍在执行。仓库 Hikari 的 `connection-timeout` 为 5,000 毫秒，约束获取连接，查询执行另算。我会分别设置查询时限、回查并发上限，监测连接借出时长、池内等待和超时后仍在执行的 SQL。整轮缓存正文会漏掉工具刚做的撤回，复用前必须能重新确认有效性。

**追问二**　加了索引怎么证明有效？旧库直接跑脚本吗？

**继续答**　消息用主键集合定位，还要排除关联到失效记忆的来源。本分支为这条反查提供了按用户和来源、仅覆盖失效行的部分索引。先确认已有来源列，在代表性数据上比较执行计划、实际行数和缓冲区读取。脚本用普通建索引，繁忙库要评估写阻塞。若另行采用 [PostgreSQL 并发建索引](https://www.postgresql.org/docs/current/sql-createindex.html)，需在事务块外运行并核对索引有效性。

**演练与判分**　固定外部请求数，把回查从一步增加到四步，测试库中让一次查询慢过 800 毫秒。对比应用开始降级、数据库结束查询和连接归还三个时间点，再插入同轮撤回。H2 用例只验证过滤条件。能判断瓶颈在排队、借连接还是查询，并验证回查失败不会重复触发下游模型调用，才过关。

[来源列表](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextSources.java) · [逐步回查](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallMiddleware.java) · [查询条件](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryRepository.java) · [增量索引](../../resources/database/upgrades/v2.0.0/261215_agent_context_recall.sql) · [过滤用例](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallDatabaseTest.java)

</details>

## 8　前后两条能查到，中间那句“改为 UTC”查不到。还能把早先的北京时间给模型吗？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　不能通过这次回查把旧值补回去。设三条依次是“用北京时间”“改为 UTC”“还是那份表”。中间缺行可能是删除、失效或超长。本分支先从最新向前划出连续可读范围，遇缺口就停。范围内超过 16 条且有当前问题时才尝试按追问挑选，相关性再高也不能跨越缺口。这一步最多补最后一句，同时遮住缺行所关联的整份摘要。如果剩余内容不能确定时区，助手应追问。

**追问一**　模型在摘要里写了另一个用户的消息编号，能诱导回查吗？

**继续答**　来源 ID 来自服务端保存用户消息后写入的元数据，摘要正文不能指定查询对象。SQL 同时限制当前用户、会话、角色、正常状态、逻辑删除和失效来源。运行时身份与状态不匹配时，中间件跳过回查，原输入仍继续向下传。因此我会在状态加载和模型发送前检查归属，企业多租户还要补租户隔离，工具访问文档也要按当前权限重验。

**追问二**　数据库宕了、字符不足、旧摘要没编号，三个场景都直接保留旧摘要吗？

**继续答**　有来源但查询异常时，本步用无法核实的提醒替换摘要。剩余预算连说明也放不下时，同样以提醒替换。旧摘要无来源时，空间允许则保留正文并附提醒，无法反推出可信 ID。如果来源行都存在，只是受排序或预算影响选了一部分，摘要仍可能保留。[第 41 轮 V2 留出回放](../../resources/regression/context-engineering/long-history/results.json) 的 H03 就出现了旧值入选、更正落选。摘要含更正，短值答对却缺少原始依据。V3 在同题开发回放中已补回该句。这些都是本次请求的投影，不会清除库内旧摘要。

**演练与判分**　混入同用户其他会话、其他用户、已删除、已失效和超长行，分别在两次工具之间撤回、重新加载后再问。检查实际发给模型的副本和持久化状态。能指出哪条旧值仍可能从最近原文、长期快照或无来源摘要进入，才得分。

[选取与缺口](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextQuoteSelector.java) · [跨代撤回用例](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextFocusedTest.java) · [回查投影](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallMiddleware.java) · [SQL 过滤](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryRepository.java) · [同轮撤回与旧摘要用例](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRecallMiddlewareTest.java)

</details>

## 9　用户已经说“以后别记时区”，为什么后台跑完又有了默认值？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　先看用户要取消跨会话偏好，还是同时撤销这次报表条件。基线长期记忆按用户处理，主动整理能修改或失效条目，后台则从跨会话游标之后取至少三条、每批最多五十条。主动整理不推进后台游标。即使两次写入完全串行，排在前面的旧材料仍可能被后续一批重新学到。

**追问一**　明明有用户锁和事务，后台还能重复消费？

**继续答**　用户锁减少同时判断的机会。模型判断在事务外。后台提交时按预期旧游标做条件更新，命中才在同一事务内写变更，中途抛错整批回滚。两个任务从同一旧游标出发，只有一个能推进。主动整理没有改变这个游标，因此后台仍可能从旧材料得出已经过时的结论。提交结果未知时先重读游标和条目，避免盲目重放。

**追问二**　删掉一行就够了吗？换成“以后默认 UTC”有什么区别？

**继续答**　基线删除会写 `invalid_at`，更新则原行改正文并换来源。单纯换来源未必给旧原话留下失效记录。`flush_memory` 提交后会尝试刷新本次运行的快照，刷新失败或另一个会话仍在运行时，旧值可能继续可见。我会为用户偏好键保留撤回或更新版本，写入和读取都校验表达先后，拒绝旧批次重新生效。用户要求删除对话时，还要盘点消息、工作状态、摘要及审计副本，另走删除流程。一次性 UTC 要求不应自动改成默认值。

**演练与判分**　准备超过五十条待处理发言，把旧偏好放第一批，撤回放下一批并先主动整理。让后台判断替身故意提议旧偏好，检查下一次注入。再在游标更新后让写条目失败，检查事务回滚。能分别解释旧材料复活和重复提交，才过关。

[后台判断](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryLearner.java) · [游标条件](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/dao/mapper/AgentMemoryCursorMapper.java) · [提交事务](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryRepository.java) · [失效与改写](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/dao/mapper/AgentMemoryMapper.java) · [快照注入](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentUserMemoryMiddleware.java) · [主动刷新](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/MemoryFlushTool.java)

</details>

## 10　灰度用户说“限制条件不见了”。把开关拨回去能恢复昨天的上下文吗？

<details>
<summary>展开回答和两层追问</summary>

**我会答**　先暂停扩量，按会话查上一次成功保存的状态版本、摘要格式、来源数量和本次回查结果。基线按固定长度去掉摘要头，遇到较短的历史包装可能连开头的“取消授权，”一起切掉。本分支按完整标记识别已知包装，未知格式尽量保留。已经在旧摘要里丢掉的内容，要回到仍可合法使用的原始消息核对。

**追问一**　新旧实例轮流处理同一用户，如何安排发布？

**继续答**　本分支将最近 16 个来源保留在原字段 `ragent_compacted_user_ids`，更早最多 32 个另写 `ragent_compacted_older_ids`。前一版回查能读最近 16 个。新版只有在近期字段正好 16 个且扩展字段有效、互不重复时才拼接。无来源的老摘要无法凭空补齐。我会先演练新写旧读、旧写新读、再次压缩，初期按用户固定分组，影子回放禁用真实写工具。

**追问二**　三种故障各关哪个开关？怎么决定停止灰度？

**继续答**　回查压力大，可先把 `recall-candidate-limit` 降到 16，恢复最近优先。但更早失效的来源可能不再检查，下一次压缩也可能丢掉扩展来源。将 `recall-max-chars` 设为 0 会透传原输入，旧摘要也可能再次可见。若已出现撤回信息泄露，先隔离状态并阻断继续发送。摘要过载可关 `summary-enabled`，清理仍在。长期学习异常可关 `long-term-enabled`，已有条目保留。回退版本无法还原已裁掉的工具正文。

**演练与判分**　准备旧短头、旧长头、未知格式和新带来源摘要。让 36 条候选中的第 18 条失效。48 上限能发现缺口，降到 16 后只检查第 21 至 36 条，要检查旧摘要是否重新可见。再跨实例保存、压缩、切回 48，检查扩展 ID 是否还在。分组比较首字 P95、回查失败率和“版本、证据、结论都正确”的比例。出现越权原话、已撤回要求继续执行或旧任务覆盖新状态，立即停灰度。只记录必要的版本、数量、耗时和原因，不把原话放进指标标签。仓库配置关闭 trace，但启用前仍需复查内容采集配置。能把性能回退、信息隔离与状态修复分开处理，才得分。

[两代字段](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextSources.java) · [旧包装兼容](../../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactor.java) · [再压缩测试](../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextCompactorTest.java) · [开关和采集配置](../../bootstrap/src/main/resources/application.yaml) · [评测口径](../../resources/regression/context-engineering/README.md)

</details>

## 公开面经提供了哪些追问方向

以下是牛客作者的个人自述，未独立核验身份、面试过程或企业题库。日期按帖页显示，缺年份的保留月日。表内概括原帖话题。上文中的项目故障、代码路径、答案与判分均为自行设计的延伸练习。

| 原帖与页面日期 | 可确认的招聘信息 | 原帖话题与延伸方向 |
| --- | --- | --- |
| [字节面试复盘](https://www.nowcoder.com/feed/main/detail/a178a280a49f4d2aa68f3e6caf760edd) · [牛客同帖正文](https://api-cdn.nowcoder.com/feed/main/detail/a178a280a49f4d2aa68f3e6caf760edd?sourceSSR=dynamic) · 08-06 | 作者自述字节二面，未说明校招或社招 | 开头提到超窗、原文保留和偏好失效。后文属于作者复习思路。对应第 1、8、9 问 |
| [字节跳动 Agent 研发一面](https://www.nowcoder.com/feed/main/detail/0b91e9f5fbba4af4865c6fadc9a790e8) · 10-14 | 明示 27 届校招秋招，面试日 10-13 | 流式协议选型、长期记忆加载、长窗口下的记忆分工。对应第 1、2 问 |
| [影刀 AI 前端一面](https://www.nowcoder.com/discuss/868928829648031744) · 04-01 已编辑 | 带社招标签，作者自述四年前端经验 | 生成中刷新、切换会话和停止输出。对应第 3 问 |
| [滴滴日常实习](https://www.nowcoder.com/feed/main/detail/f7b4320cc85449a39450b21b557aa189?sourceSSR=dynamic) · 08-17 | 日常实习，正文记一面 08-12、二面 08-13 | 超长输入、锁续期、调用者执行拒绝策略和慢查询。对应第 4、6、7 问 |
| [阿里云 AI Coding 岗面经](https://www.nowcoder.com/feed/main/detail/d9c2d15c31ce4496abae2d38095bc330) · 04-15 | 有实习经历追问，招聘批次未注明 | 部署与扩展、Redis、RAG 对照评估和失败案例。对应第 5、7、10 问 |
