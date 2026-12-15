# Ragent 离线评测

先看 [实测与失败案例](RESULTS.md)。演示时在「跨块边界」打开 `stress-01-7`，检查普通分块与父子块的文档召回、重排后剩余的引文以及最终上下文。同一篇文档命中时，两条必需引文可能只剩一条。

## 打开评测页面

在仓库根目录运行。首次打包页面需要 Node.js 和前端依赖。下面的命令实跑自建集和边界集，生成一个可直接打开的 HTML。依赖齐备后可断网执行。

```sh
npm --prefix frontend ci
cd resources/regression/offline-evaluation
DASHBOARD=1 ./demo.sh artifacts/demo-ui
open artifacts/demo-ui/dashboard/index.html
```

已经有运行记录时，在本目录执行以下命令即可打包，无需重跑检索或模型。输入可以是一个或多个运行目录，也可以是包含它们的上一级目录。每次使用新的输出目录。

```sh
python3 -B bench.py dashboard artifacts/full --out artifacts/full/dashboard
python3 -B bench.py dashboard artifacts/full/stress artifacts/full/stress-pc --json-only --out artifacts/two-runs
```

管理后台的「RAG 评测」位于 `/admin/evaluation`。后台可配置 `ragent.eval.report.file` 或环境变量 `RAGENT_EVAL_REPORT_FILE`，指定一份后端进程可读的 `report.json`。Docker 中可只读挂载报告目录。管理员进入页面后自动加载该报告，文件路径由服务端指定。未配置时展示三种分块策略在 16 道合成边界题上的实测样本。

点击「导入报告」可临时切换到本机的 `report.json`，不会上传文件。只生成 JSON 时无需 Node.js。管理台与独立页共用 [React 页面](../../../frontend/src/pages/admin/evaluation/EvaluationPage.tsx)，刷新后回到初始报告。页面负责查看结果，发起新评测仍用命令行。

- 首先选择数据集和样本范围，再选择运行 A、B。选「不对照」查看 A 的单次成绩。自建集的少量生成抽查和全量检索分开计分。分组、搜索、提升、下降、待复核和运行异常只筛逐题列表。
- 点击一个指标再打开题目。图中统计成功且有快照的子问题在每个阶段的覆盖率，完整引文命中率另看最终上下文。只有历史排名时按得分区间展示分布。可以在 NFCorpus 选择两组 rag4pro 回放，或者在 SQuAD 2.0 按无答案题筛选误答。
- 打包时校验运行文件摘要，按 CLI 的配对规则分组。导入时检查格式、题号及顺序。报告可能包含原文、回答和引用，只供本地使用。`--compact` 省略最终上下文原文和块映射。完整请求和错误保留在原运行目录。

## 运行

在仓库根目录执行。默认只需要 Python 3.9+、JDK 17+、Maven 和本地依赖缓存。macOS 脚本会优先选 JDK 21。每次指定新目录，已有输出不会被覆盖。

```sh
cd resources/regression/offline-evaluation
./demo.sh artifacts/demo
open artifacts/demo/stress-compare/index.html
```

默认跑 102 道原题、16 道独立边界题，对照普通分块与父子块。加 `WINDOW=1` 会从本地固定 Git 对象 `c99344c7d497b5deecfd7c7b8214560e70f1b9a7` 临时导出句子窗口分支并编译，结束后自动清理。无需切换当前分支。Maven 默认使用 `-o`。新机器如缺少依赖，可先执行 `python3 -B bench.py local stress --limit 1 --fetch --out artifacts/warmup`。

公开集直接读取现有 rag4pro 评测目录。以下命令已在本机验证，其他机器可替换路径。NFCorpus、HotpotQA 读取 Parquet 需要 pyarrow，本次复用已安装的 21.0.0。

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export RAG4PRO_EVAL=../rag4pro/evaluation
export PYTHON="$RAG4PRO_EVAL/../.venv-eval/bin/python"
WINDOW=1 PUBLIC=1 ./demo.sh artifacts/full
```

这会额外跑四套公开集的 Java 检索和证据评估，重算 rag4pro 的历史结果。默认不调用模型。设置 `MODEL=qwen3:4b` 可追加两套公开问答的本地生成，需要已有 Ollama 服务和模型，端口由 `OLLAMA_PORT` 指定。模型只接收题目和该题本次实际渲染的上下文。

## 常用命令

以下命令均在本目录执行，假定已按上文生成 `artifacts/full`。纯回放、逐题查看、对照只需要 Python 标准库，可直接使用 `python3`。

```sh
# 小样本只裁问题，保留整套候选语料
"$PYTHON" -B bench.py local nfcorpus --limit 5 --out artifacts/nf5
"$PYTHON" -B bench.py local nfcorpus --limit 5 --no-rerank --out artifacts/nf5-bm25
python3 -B bench.py compare artifacts/nf5-bm25 artifacts/nf5 --out artifacts/nf5-diff

# 锁定上下文后，单独调用本机模型。Ollama 已在 11434 运行且模型已安装
python3 -B bench.py generate artifacts/full/hotpot --model qwen3:4b --out artifacts/hotpot-answers
python3 -B bench.py generate artifacts/full/squad2 --model qwen3:4b --out artifacts/squad-answers
python3 -B bench.py generate artifacts/full/core-pc --ids cook-01-1,synth-19-2,return-3,no-answer-1 --out artifacts/core4

# 只重算历史预测，不重新检索或生成
"$PYTHON" -B bench.py history scifact --profile baseline --strategy rrf --out artifacts/sci-old
"$PYTHON" -B bench.py history hotpot --profile gateway --retry --out artifacts/hotpot-old
python3 -B bench.py replay artifacts/hotpot-old --out artifacts/replayed
python3 -B bench.py show artifacts/full/stress stress-01-7
python3 -B bench.py show artifacts/full/stress-pc stress-01-7 --raw
```

原来用 [indexing-evaluation/runner.py](../indexing-evaluation/README.md) 采集的 `/rag/eval` 响应也可导入。目录应含 `<mode>.jsonl` 和同一次入库的 `<mode>-ingestion.json` 或 `mapping.json`。支持 `baseline`、`parent-child`、`sentence-window`。默认按整套题检查缺失记录，小批采集可用 `--ids` 明确范围。

```sh
python3 -B bench.py indexing stress --folder /path/to/stress-results --mode parent-child --out artifacts/imported
```

## 金标和分母

| 输入 | 范围 | 计分约定 |
|---|---|---|
| core | 冻结的 45 文档、102 题，dev 20 / test 60 / regression 22 | 98 题有引文。复用原脚本检查来源文档、原文和最终上下文，全部命中才通过。78 题有答案要点，另有 4 道拒答题。20 道没有规则的可答题不进答案要点分母 |
| stress | 单独 8 篇合成手册、16 题 | 同时检查操作和恢复条件。作为边界复现集单列 |
| scifact | 5,183 文档、300 道 test | 二元文档 qrels。历史 baseline 是 11 月 24 日排名文件，test 是另一批 11 月 26 日结果 |
| nfcorpus | 3,633 文档、323 道 test | 分级 qrels，nDCG 按 trec_eval 的线性增益，历史可选 standard / lexical / dense / rrf |
| hotpot | distractor 验证集固定 100 题，每题仅 10 个候选段落 | 按标题和句子索引检查完整支持句。答案、引用、联合 EM/F1 分开。联合 F1 由答案与引用的精确率之积、召回率之积求调和平均。非法引用计假阳性 |
| squad2 | dev 50 个段落，各有一题可答、一题无答案，每题只搜给定段落 | 答案按标准化后的多个金标分别取最高 EM、F1。可答题看答案片段和是否误拒，无答案题单看正确拒答。历史的摘录命中来自保存的逐题标记 |

- 自建集和 BEIR 复用 [metrics.py](../retrieval-evaluation/metrics.py)，文档首次出现去重后计算 Precision、Recall、MRR、nDCG。默认 K=10，未标注按零增益且保留 ID。自建分级增益沿用指数公式。若接口拆成多子问题，仅统计各组前 K 的文档并集覆盖，保留各组名次。
- 公开 QA 默认 K=8，展示答案与草稿独立评估。固定分母 `fixed` 对请求失败计零，`metrics` 只对有观测的项求均值。未请求生成时不产生答案分数。自建答案正则只反映要点，空答拒答和自然语言拒答规则都属于代理指标。
- 每项保留 `mean` 和 `n`。缺题、报错、格式错误、降级阶段、生成失败分别标记。模型失败仍可保留已完成的检索指标。Java 索引确认零命中时计零分。无法确认的空结果保留降级标记。加 `--strict` 时有运行异常返回 2。
- 对照要求数据版本、题号、金标、顺序、K、指标版本相同。按双方均成功且指标均可算的题逐项配对，另报请求状态变化。主指标的 95% 区间使用逐题有放回重采样 2,000 次，seed 42。模板题或同段落题存在相关性，区间只作描述。
- `hotpot --profile gateway` 默认首轮，显式 `--retry` 才合并原 32 题复测，同时保留首轮记录。历史 SQuAD、Hotpot 的中间证据依赖当时保存的字段，缺失阶段不能反推。两批公开集采样及哈希见 [public-lock.json](public-lock.json)。

## 追溯与测试

`run.json` 保存来源、样本 ID、配置、数据与程序指纹。`cases.jsonl` 是逐题金标，`responses.jsonl.gz` 是未打分输入或原响应，`scores.jsonl` 保存阶段、名次、缺失证据与答案指标。失败和待复核项另存 `failures.jsonl`。先看 `report.md` 和 `summary.json`，再用 `show --raw` 查完整上下文。对照产出 `index.html`、`pairs.jsonl`、`comparison.json`、`report.md`。本地输出可能含原文、问题和回答，默认由 Git 忽略。

```sh
"$PYTHON" -B -m unittest -q test_bench
python3 -B -m unittest discover -s ../retrieval-evaluation
python3 -B -m unittest discover -s ../indexing-evaluation
node ../../../frontend/tests/evaluation.check.mjs
```

未设置 `RAG4PRO_EVAL` 时跳过历史实数核验。Java 实测从 [OfflineRetrievalTest](../../../rag/src/test/java/com/nageoffer/ai/ragent/rag/eval/OfflineRetrievalTest.java) 进入，检索组件的测试命令见 [本次结果](RESULTS.md)。
