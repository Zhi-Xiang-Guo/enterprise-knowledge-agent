# 离线评测记录 · 2026-12-12

> 公开版本将实验中的私有模型服务统一标为 gateway，部分本机路径也已替换。数据来自原实验环境。

[六套数据评测页](artifacts/2026-12-12/dashboard/index.html) · [复现步骤](README.md) · [分块对照](artifacts/2026-12-12/stress-compare/index.html) · [句子窗口回退题](artifacts/2026-12-12/core-window/index.html) · [NFCorpus 历史对照](artifacts/2026-12-12/nf-gateway-compare/index.html)

本机运行目录为 `artifacts/2026-12-12`。本页保留现场结论，完整逐题文件和 HTML 仅保存在本机。其他工作区用 `demo.sh` 生成自己的输出目录。

## 本次 Ragent 实测

按每套数据的题号去重，共 941 道题。实测在测试进程内执行 Java `KeywordSearchChannel → MultiChannelRetrievalEngine → RetrievalEngine`，使用真实去重、单通道候选截断、重排处理器、阶段快照、上下文扩展与渲染。使用内存 Lucene 9.12.3 BM25 和内存 Mapper 替身，关闭向量检索和查询改写。没有启动 Spring 服务、生产数据库或线上模型。

自建集调用原 Markdown 解析和 `ChunkingService`。STANDARD 与 PARENT_CHILD 基于 `5ee53037`，SENTENCE_WINDOW 取独立提交 `c99344c7`。召回 20 块，词法重排按 0.7 × 归一化 BM25 分加 0.3 × 查询词覆盖率取前 10 块，最终证据预算 8,192 个 Unicode 字符。这个轻量排序器未使用标注。句子窗口的存储替身提供本套所有句子，由原扩展器按库、文档、章节、窗口范围过滤，未验证 SQL 和事务。

| 策略 | 原集可检索块 | 原集完整引文 | 边界集文档 Recall@10 | 边界集完整引文 |
|---|---:|---:|---:|---:|
| 普通分块 | 144 | 98/98 | 1.0000 | 0/16 |
| 父子块 | 356 | 98/98 | 1.0000 | 16/16 |
| 句子窗口 | 1,975 | 96/98 | 1.0000 | 16/16 |

**先看 `stress-01-7`。** 两处必需引文分别说明要处理哪种异常，以及恢复前必须连续等待 33 分钟且待处理数量严格低于 150 条。普通分块的前 20 个候选同时包含两处原文，重排取前 10 个后丢了条件句。父子块命中子块后，扩展出的父块补齐了两处原文。这只说明此配置能复现跨块证据丢失。重排与截断在同一阶段，不能单凭快照断定改分算法是唯一原因。

句子窗口漏掉原集的 `cook-01-2` 和 `cook-19-2`，两题均找到了来源文档。精确引文指标对改写和跨句匹配较保守。另做了中文生成抽查，父子块原集 4 题、普通与父子块边界集各取前 4 题。Qwen3 在这 12 次请求中均返回空答，原集含 2 题应拒答。两组边界题的答案要点均为 0/4。未将证据覆盖当作回答准确率，也未据此推断完整自建集问答成绩。

### 公开检索与问答

公开检索按整篇建索引，文档向量数或分块数不参与分母。NFCorpus 有 15 道确认零命中的题，全部计入宏平均。

| 公开集 | 语料 | 查询 | nDCG@10 | Recall@10 | MRR@10 |
|---|---:|---:|---:|---:|---:|
| [SciFact](artifacts/2026-12-12/scifact/report.md) | 5,183 | 300 | 0.6877 | 0.8138 | 0.6541 |
| [NFCorpus](artifacts/2026-12-12/nfcorpus/report.md) | 3,633 | 323 | 0.3182 | 0.1522 | 0.5144 |

公开问答每题单独限制候选范围，最多返回 8 个段落。对本次 Java 输出的最终上下文再用本机 Ollama 0.40.3、`qwen3:4b`、temperature 0、seed 42、关闭思考的结构化短答提示生成。模型摘要以 `359d7dd4bcdab3d8` 开头。整理产物时逐题核对原始检索输入摘要和最终上下文一致，未将金标送入检索器或模型。生成与线上 `KnowledgeSearchFacade` 的提示不同。

| 任务 | 范围 | 实测结果 |
|---|---|---|
| [HotpotQA](artifacts/2026-12-12/hotpot-qa/report.md) | 固定 100 题，每题给定 10 段 | 上下文支持句齐全 88/100，引用齐全 23/100。答案 EM 54%，F1 0.6958。支持事实 F1 0.5811，联合 F1 0.4250 |
| [SQuAD 2.0](artifacts/2026-12-12/squad2-qa/report.md) | 固定 100 题，每题给定 1 段 | 可答题证据命中 50/50，可答题 F1 0.9048。无答案题正确拒答 8/50。全体 EM 49%，F1 0.5324 |

**两道失败样本**可用下面的命令直接打开。HotpotQA 这道题答对 Pittsburgh，引用却没有覆盖两条金标事实。SQuAD 这道题把“按党派立场投票”反过来提问，原段落不支持，模型仍答 whips。

```sh
d=artifacts/2026-12-12
python3 -B bench.py show "$d/hotpot-qa" 5a7c4a6455429907fabeef53
python3 -B bench.py show "$d/squad2-qa" 5ad0313b77cf76001a686dd3
```

## rag4pro 既有结果回放

以下均由 11 月的历史预测重新计分，未调用旧服务。历史问答输出是原文长摘录，同时保存内部草稿。与本次短答案比较时，模型、提示、检索和输出形式均有变化，不能将差异归因于单一检索策略。

| 数据和配置 | 回放结果 |
|---|---|
| SciFact，11 月 24 日 baseline | 300 题 standard / RRF 的 nDCG@10 为 0.6965 / 0.7371，文件只含排名和 qrels |
| SciFact，11 月 26 日 test | 另一批 300 题为 0.6490 / 0.6987，和 baseline 分开保留 |
| NFCorpus，11 月 26 日 | 本地模型 RRF 为 0.3418。另一配置 standard / RRF 为 0.3478 / 0.3713，逐题 117 升、131 平、75 降 |
| HotpotQA，gateway | 首轮 68/100 成功。32 题复测恢复 21 题，剩余 11 个错误按零分计入固定分母。展示答案 F1 0.1260，草稿 F1 0.6329，支持事实 F1 0.4998 |
| SQuAD 2.0 | local 有 37 个请求失败。gateway 成功 100/100，正确拒答 34/50，可答题摘录含答案 49/50。配对比较只用共同成功的 63 题 |

[旧版 Ragent Docker 报告](../../../docs/indexing-evaluation-report.md) 采用向量检索、模型精排和在线生成。旧报告指向的本机原始响应目录已不存在，未对它宣称逐题复算。此次单独跑了词法实验，边界语料范围、模型和检索均有差异。

## 验证范围

本机使用 JDK 21、Maven 3.9.16、Python 3.9 和 pyarrow 21。离线重放 32 组共 5,673 条记录，逐组比对 `scores.jsonl`、`failures.jsonl` 和 `summary.json` 字节一致。多策略下同题会重复出现。Python 38 项、Java 相关测试 40 项通过。未跑整仓外部系统集成测试。

评测页包含 10 组 Ragent Java 离线检索、5 组追加本地生成、17 组 rag4pro 历史回放。导出后逐组核对指标和分母。另比对已有的 13 组命令行对照，94 项配对指标的均值、分母和升平降数量均与页面计算一致。本次验证页面入口时，重新跑了普通分块和父子块两种策略的 102 道自建题、16 道边界题，四组指标均与原记录一致。公开集用已保存结果验证页面，没有重复调用模型。

React 页面通过类型检查、变更文件 ESLint 检查、生产构建和计分逻辑测试。浏览器断网测试包含六套数据切换、失败筛选、配对分母、题目追溯、导入错误处理、桌面与窄屏布局。接入本机 Docker 管理台后，验证过未登录拦截、真实管理员会话、侧栏跳转、自动加载完整报告、逐题查看和刷新。接口返回内容与导出文件逐字节一致。

另在本机 Docker 的两份海棠站示例文档上，验证了 Elasticsearch 9.4.2、IK 和 pgvector 双路召回。一次访客提问触发两次 ES 检索，日志显示两路各召回 2 块并进入融合与重排。不同知识库过滤条件下 ES 返回 0 块。这项运行检查独立于上述离线成绩，未用 ES 重跑六套题。

从仓库根目录运行本次 Java 回归测试。

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -o -q -pl rag -am -Dspotless.skip=true -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=AdvancedIndexingTest,ContextAssemblyTest,ParentChildContextExpanderTest,StoredChunkLookupTest,MultiChannelRetrievalEngineTest,RetrievalEngineTest,RetrievalStageSnapshotTest,EvalAnswerSynthesisTest,EvalControllerTest,EvalIngestionControllerTest,KeywordSearchChannelTest,DeduplicationPostProcessorTest test
```
