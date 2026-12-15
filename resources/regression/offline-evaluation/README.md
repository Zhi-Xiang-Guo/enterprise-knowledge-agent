# Java 离线 RAG 评测

[面试口述与多轮实验](../../../docs/rag-evaluation-interview.md) · [Java 入口](../../../rag/src/test/java/com/nageoffer/ai/ragent/rag/eval/JavaEvaluationTest.java) · [裁判校准样本](calibration-qwen3-4b.json) · [迁移前的历史记录](RESULTS.md)

在 **仓库根目录**运行。JDK 17+ 和 Maven 即可，实测使用 JDK 21。所有评测逻辑位于 rag 模块的测试源码，默认构建不会触发模型调用。首次运行需能解析 Maven 依赖，缓存完备可加 `-o`。不需要 Python、Node、Git 归档、数据库或启动 Spring 服务。Java 直接生成可折叠的 HTML 和供管理台导入的 JSON。只有请求向量、生成或模型评审时才需要本机已安装相应模型的 Ollama 服务。

## 一次跑完内置实验

```sh
mvn -q -pl rag -am -Dspotless.skip=true -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=JavaEvaluationTest -Deval.action=demo -Deval.out=artifacts/demo test
```

打开 `resources/regression/offline-evaluation/artifacts/demo/index.html`，展开 `stress-01-7` 和 `price-2`。每次运行写入新目录，已有目录会被拒绝。省略 `eval.out` 时自动使用时间戳。输入输出相对路径以本 README 所在目录为基准，也可传绝对路径。报告包含原文和回答，适合本机查看。管理台可选导入 `report.json` 或由管理员配置 `RAGENT_EVAL_REPORT_FILE`，评测本身不依赖前端。

- `demo` 运行自建 102 题和跨块 16 题，分别比较标准分块、父子块、句子窗口、缩小 K 和限制来源文档数。边界题另做关闭重排、K=20 对照。默认不生成答案。
- `full` 在 demo 基础上跑 SciFact、NFCorpus、HotpotQA、SQuAD 2.0，共 941 道不同题。设置环境变量 `RAG4PRO_EVAL` 指向已有的 rag4pro/evaluation 目录，数据文件见 [public-lock.json](public-lock.json)。Java 直接读原始 Parquet、TSV、JSON、JSONL，核验文件摘要和样本数。公开问答使用限定候选段落，不能与开放域检索混报。
- `local` 运行一套，`-Deval.suite=stress|core|scifact|nfcorpus|hotpot|squad2`。前两套支持 `-Deval.mode=STANDARD|PARENT_CHILD|PARENT_CHILD_DOC3|SENTENCE_WINDOW`，其余用 DOCUMENT。可设置 `-Deval.k=10`（1–20）、`-Deval.rerank=false`、`-Deval.embedding=bge-m3:latest`。向量通道批量嵌入并在内存中精确计算余弦相似度，只建议对小语料开启。
- 采样用 `-Deval.limit=2` 或 `-Deval.ids=stress-01-7,stress-01-11`，二选一。只裁问题，保持候选语料。自建数据在 [indexing-evaluation](../indexing-evaluation) 下，读取冻结题集无需执行任何旧版脚本。

## 常见对照和回放

沿用上面 Maven 命令的模块、测试类与 test 目标，将 `-Deval.action=demo -Deval.out=artifacts/demo` 替换成下表参数。省略输出参数时在控制台末尾查看 `RAG report`。

| 目的 | Maven 参数 |
|---|---|
| 复算存量结果，不重新检索或调用模型 | `-Deval.action=replay -Deval.input=artifacts/demo/stress` |
| 逐题配对，输出 paired/comparison.json、pairs.jsonl | `-Deval.action=compare -Deval.a=artifacts/demo/stress -Deval.b=artifacts/demo/stress-pc` |
| 只重建报告，接受运行目录或其直接父目录 | `-Deval.action=report -Deval.input=artifacts/demo` |
| 本机双通道 | `-Deval.action=local -Deval.suite=stress -Deval.embedding=bge-m3:latest -Deval.port=11434` |
| 固定检索上下文生成 | `-Deval.action=generate -Deval.input=artifacts/demo/stress-pc-k3 -Deval.model=qwen3:4b -Deval.limit=2 -Deval.out=artifacts/answers` |
| 只评审已有生成结果 | `-Deval.action=judge -Deval.input=artifacts/answers/result -Deval.model=qwen3:4b` |
| 历史 rag4pro 结果重新计分 | `-Deval.action=history -Deval.suite=nfcorpus -Deval.profile=local -Deval.strategy=rrf` |
| 导入已有的服务检索响应和文档映射 | `-Deval.action=snapshot -Deval.suite=core -Deval.input=/absolute/run -Deval.mode=baseline` |

`history` 读取 `RAG4PRO_EVAL` 下的 runs 或 baselines。SciFact 的 profile 为 baseline/test，策略为 standard/rrf。NFCorpus 支持 local/gateway 和 standard/lexical/dense/rrf。公开问答仅支持 rrf，HotpotQA 的 gateway 批次可显式加 `-Deval.retry=true` 合并原始复测。历史错误会保留。默认 strict=true，执行类动作有失败题时会先写报告再返回失败，预期含错误的历史回放可加 `-Deval.strict=false`。snapshot 需要同目录的 `<mode>.jsonl` 与 `<mode>-ingestion.json` 或 `mapping.json`，mode 取 baseline、parent-child、sentence-window。

## 指标与工程边界

1. 每个运行目录保存 `run.json`、`cases.jsonl`、`responses.jsonl.gz`、`scores.jsonl`、`failures.jsonl` 和 `summary.json`。run.json 最后写入，包含题号、配置、版本、代码及文件摘要。读取时核验核心文件摘要与题号。复测不改原始记录。
2. 文档首次出现去重后按 K 截断，未标注项按零增益处理。单题 RR、AP 分别以 mrr@K、map@K 保存，总表是跨题宏平均。每个指标同时输出均值与分母。公开问答 fixed 对适用但失败的项记零，metrics 只统计观测值。确认零命中计零，异常单报。
3. 比较要求金标、题号顺序、数据版本、K、计分版本和增益口径相同，仅对双方成功且都有分数的题配对。主指标按题重采样 2,000 次，种子 42。不同 K 分组展示，跨 K 只作描述。阶段 Recall@5/20 从各阶段当时还可见的文档列表计算，不会恢复已截断内容。
4. P50/P95 来自单次检索耗时，毫秒向下取整，含冷启动影响。平均上下文长度单位为 Unicode 码点。模型调用数、输入输出 tokens、总耗时统计生成和评审，独立于向量建库与检索。没有价格表，无法换算成线上金额。
5. 生成端只收到问题和最终上下文。评审先对照上下文判回答分句，再按参考答案和要点独立判正确性、完整性和切题性。优先使用 requiredFacts，边界题拆成两个条件，其他题缺细粒度标注时退回参考答案。分句无法保证每项只含一个事实。不可答题单独评拒答，空答无忠实度，模型异常不补满分。
6. 模型请求只向本机回环端口发送。使用已安装的本地模型，端口默认 11434。语义裁判只辅助复核，尤其要人工核验数值边界、否定和条件。示例使用相同模型生成和评审，存在同源偏差。

## 验证

```sh
mvn -q -pl rag -am -Dspotless.skip=true -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=EvaluationWorkflowTest,JavaDatasetTest,JavaHistoryTest,JavaHtmlReportTest,JavaJudgeTest,JavaScoringTest test
```

设置 `RAG4PRO_EVAL` 后包含公开题集读取测试。若有旧版运行，替换为 `-Dtest=JavaScoringParityTest -Deval.parity=/absolute/path/to/legacy-runs` 核对旧版逐题结果。单独运行 `-Dtest=JavaJudgeCalibrationTest -Deval.calibration=true -Deval.port=11434 -Deval.model=qwen3:4b` 做五题裁判校准，输出 `rag/target/calibration.json`。校准测试检查结果格式有效，判定与手工预期的一致性另报。
