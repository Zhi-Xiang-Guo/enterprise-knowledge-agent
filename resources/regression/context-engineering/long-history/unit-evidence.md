# 上下文工程 Java 定向自测记录

[返回第 41 轮实测](README.md) · [设计与阈值](../../../../docs/context-engineering/README.md)

2026-12-15 01:25:44 +08:00，`f526d170` 对应代码。JDK 21，编译目标 17。下文摘自本次 Surefire 输出，去掉绝对路径、线程、包名前缀和异常栈。测试耗时仅用于辨认本次运行。**214 个定向用例通过，0 个跳过**，包括已有用例和增量用例。RAG 模块 5 个均为对话记忆单测，Agent 模块 209 个。没有启动应用、数据库服务或本机模型。H2 进程内验证 SQL 语义，外部模型依赖由替身或已冻结的代理输出提供。

## 先复现，再修改

| 运行标识 | 当时的代码和测试条件 | 失败说明 | 首个修复 |
| --- | --- | --- | --- |
| baseline-red | 上游 `896390dc` 加 Workflow 游标回归用例 | 异常后仍执行了不应发生的写入 | `ae949709` |
| red-agent | 清理顺序和摘要替换改动前的 Agent 加防回归用例 | 可省的摘要仍被调用、材料中仍有旧正文或接受了更长的摘要 | `e809d170` |
| v2-red | `cb35aed2` 加 [两代压缩用例](../../../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextFocusedTest.java) | 最近 16 条只覆盖 21–36。第 3、4 条一起丢失，第 18 条不可见也没有屏蔽派生摘要 | `23b932f1` |
| v3-red | `bee5d3fc` 加 `9f8c11fe` 版 [选句测试](../../../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRankingTest.java) | 画册例中第 6 条被常见字面片段挤掉 | `9f8c11fe` |
| v3-red2 | `9f8c11fe` 增加两项选句边界测试 | 多次无关改口挤掉唯一相关的第 2 条 | `f526d170` |

要重现一项失败，可以在隔离检出的“当时代码”上只覆盖对应修复提交中的该测试类，用下方命令将 `-Dtest` 限定为这一个类。不同提交的测试数量和行号会变化。以下标识是从文件名提取的说明，右侧为实际的失败输出。

```text
baseline-red | [ERROR]   JdbcConversationMemorySummaryServiceTest.failedRefreshMustRetryTheSameRangeInsteadOfAdvancingOldText:187
baseline-red | [ERROR] Tests run: 4, Failures: 1, Errors: 0, Skipped: 0
red-agent | [ERROR]   AgentContextCompactionMiddlewareTest.clearingAloneAvoidsSummaryEvenWhenStartingAboveEightyPercent:67
red-agent | [ERROR]   AgentContextCompactionMiddlewareTest.compactsOnlyAfterClearingAndKeepsTheFrameworkPrefix:80
red-agent | [ERROR]   AgentContextCompactorTest.shouldKeepOriginalWhenReplacementIncludingHeaderIsLarger:204
red-agent | [ERROR] Tests run: 14, Failures: 3, Errors: 0, Skipped: 0
v2-red | [ERROR]   AgentContextFocusedTest.originalAndBriefCorrectionMustSurviveTwoCompactions:76
v2-red | [ERROR]   AgentContextFocusedTest.revokedSourceBlocksItsOlderNeighborsAndTheDerivedSummary:87
v2-red | [ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0
v3-red | [ERROR]   AgentContextRankingTest.rareConditionOutranksLaterGenericMatchesEvenWhenTheCorrectionIsNotAdjacent:45
v3-red | [ERROR] Tests run: 7, Failures: 1, Errors: 0, Skipped: 0
v3-red2 | [ERROR]   AgentContextRankingTest.unrelatedChangesCannotCrowdOutEveryMatchForTheQuestion:71
v3-red2 | [ERROR] Tests run: 9, Failures: 1, Errors: 0, Skipped: 0
```

`v2-red` 的两个断言分别找到了不该保留的旧摘要，以及没有找到应出现的两句原文。

```text
but found:
  ["工作计划沿用北窗。"]
--
but could not find:
  ["项目代号先用北窗，工单只起草。", "用南桥，继续等我确认。"]
```

## 程序到底做了什么

[42 轮测试](../../../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextSessionTest.java) 使用 100,000 字符配置、真实 AgentScope 中间件与内存状态存储。每轮清理 SDK 缓存再读，另做 JSON 往返校验。每次助手固定输出 3,500 个字，模拟摘要始终错误地写成横排。第 24、41 轮各压缩一次，累计覆盖 34 轮，在第 41 轮的模型输入中能看到第 6 轮的“竖排”。第 42 轮模拟第 20 条不可读，旧摘要与该缺口之前的材料均未回填。第 24 至 42 轮一共 19 次批量回查。测试检查模型收到什么，未让真实模型回答这 42 轮。

头两行来自上述十万字符测试。后六行来自 8,000 字符及单独收缩校验的构造场景。两次 10,014 → 7,061 分别对应摘要失败和成功。切点记录的是列表下标，含助手发言或摘要。

```text
上下文压缩完成, 切点: 34, 消息数: 47 -> 14, 总字符: 80763 -> 21162
上下文压缩完成, 切点: 35, 消息数: 48 -> 14, 总字符: 80855 -> 21168
上下文裁剪完成, 总字符: 10014 -> 7061, 命中消息: 1, 工具结果: 1
上下文裁剪完成, 总字符: 10014 -> 7061, 命中消息: 1, 工具结果: 1
上下文压缩完成, 切点: 8, 消息数: 11 -> 4, 总字符: 7061 -> 1806
上下文裁剪完成, 总字符: 7214 -> 2261, 命中消息: 1, 工具结果: 1
上下文裁剪完成, 总字符: 12045 -> 9092, 命中消息: 1, 工具结果: 1
上下文压缩跳过, 替换后未缩短, 总字符: 1606 -> 1678
```

[位置扫描与预算检查](../../../../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentContextRankingTest.java) 固定 64 个已压缩来源，把一条带“青芒会签人”的旧指定和紧接着的“用小秦”逐位移动，起点从 1 到 63。只看最近 16 条时，成对可见的起点为 49–63，共 15 个。最多回查 48 条并按问题选时，为 17–63，共 47 个。再逐一移除更正，旧指定不得越过缺口。另用固定随机种子生成 300 个预算和缺口组合，检查转义、表情、整句、去重和时间顺序。**这些是单测内部的循环，不加到 214 或开放题的样本量上。**

## 离线复核

依赖已缓存时，在仓库根目录执行。不要启用 `ragent.context.capture`，默认不会请求代理。只测试某个问题时可以把选择器换成测试类名。

```bash
mvn -o -B -ntp -Dspotless.skip=true -Dspotless.apply.skip=true -pl agent -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=AgentContext*Test,AgentConversationSummarizerTest,JdbcConversationMemory*Test,AgentChatServiceImplTest,ReActAgentProviderTest,AgentMemoryEditTest,AgentMemoryFlusherTest,AgentMemoryJudgeTest,AgentMemoryLearnerTest,AgentMemoryRepositoryCommitTest,AgentMemoryRepositoryContextTest,MemoryFlushToolTest' test
```

```text
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.446 s -- JdbcConversationMemorySummaryServiceTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.040 s -- JdbcConversationMemoryStoreTest
[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.720 s -- AgentContextReplayTest
[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.018 s -- AgentContextTrimmerTest
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.108 s -- AgentMemoryRepositoryContextTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.276 s -- AgentContextLongHistoryTest
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.069 s -- AgentConversationSummarizerTest
[INFO] Tests run: 17, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.118 s -- AgentMemoryJudgeTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.111 s -- AgentContextSessionTest
[INFO] Tests run: 10, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.094 s -- AgentMemoryFlusherTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.352 s -- AgentContextRecallDatabaseTest
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.012 s -- AgentMemoryEditTest
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.005 s -- AgentContextCompactionMiddlewareTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.186 s -- AgentContextAutoReplayTest
[INFO] Tests run: 11, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.117 s -- AgentContextRecallMiddlewareTest
[INFO] Tests run: 8, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.009 s -- AgentMemoryLearnerTest
[INFO] Tests run: 11, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.008 s -- AgentContextCompactorTest
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.006 s -- AgentMemoryRepositoryCommitTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.004 s -- AgentContextFocusedTest
[INFO] Tests run: 9, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.040 s -- AgentContextRankingTest
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.314 s -- ReActAgentProviderTest
[INFO] Tests run: 45, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.572 s -- AgentChatServiceImplTest
[INFO] Tests run: 29, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.083 s -- MemoryFlushToolTest
[INFO] Tests run: 209, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

可用以下 SHA-256 核对三个主要单测的版本。

```text
0751a3e9a4707bda75c3e2e0027788bd7741f01af17b693aba22a07794a9b5d1  AgentContextFocusedTest.java
f65c0683885deb01c26204edc5f9d4e26f0676a050cdbbeae5b7355f5ae8a334  AgentContextRankingTest.java
c7bf9b109ec77a62fd03d1a9988e7e8ae6f9a0b4f4052b7357c4781e756abde4  AgentContextSessionTest.java
```

**未覆盖与已有失败**　这是定向测试。之前的完整测试在 RAG 模块遇到 15 个 Spring 上下文错误，干净基线也遇到 15 个，首个缺失依赖为 `DashboardService`。另行筛选 `*Test` 发现 `AgentRunGateTest.shouldValidateTimeoutAgainstTaskRetention` 在基线单类也失败。此次未重跑依赖应用环境的套件，没有做 PostgreSQL 实例压测、真实权限联调或部署。
