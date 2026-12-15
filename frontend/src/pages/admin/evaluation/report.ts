import { z } from "zod";

const text = z.string();
const strings = z.array(text);
const count = z.number().int().nonnegative();
const stats = z.record(text, z.object({ n: count, mean: z.number().nullable() }));
const stage = z.object({
  name: text,
  n: count,
  hits: text,
  sub: count,
  rate: z.number().min(0).max(1).optional()
});
const row = z.object({
  id: text,
  status: text,
  issues: strings,
  metrics: z.record(text, z.number().min(0).max(1.00000001)),
  stages: z.array(stage),
  answer: text.optional(),
  draft: text.optional(),
  answerStatus: text.optional(),
  error: text.optional(),
  cited: z.array(z.tuple([text, z.number()])).optional(),
  ranking: strings.optional(),
  context: text.optional(),
  units: strings.optional(),
  missingDocs: strings.optional(),
  evidenceItems: z.array(z.boolean()).optional(),
  attempts: count.optional()
});
const run = z.object({
  name: text,
  sha: text,
  source: z.enum(["ragent-java", "ragent-java+ollama", "ragent-snapshot", "rag4pro-history"]),
  created: text,
  primary: text,
  config: z.record(text, z.union([text, z.number(), z.boolean()])),
  metrics: stats,
  fixed: stats,
  rows: z.array(row)
});

export const suites = {
  stress: ["跨块边界", "合成手册，每题需要同时命中操作与恢复条件"],
  core: ["自建集", "精确引文仅统计有标注的可答题，答案要点单独计分"],
  scifact: ["SciFact", "整篇文档检索，按二元相关性计分"],
  nfcorpus: ["NFCorpus", "整篇文档检索，nDCG 使用线性增益"],
  hotpot: ["HotpotQA", "每题 10 个候选段落，支持句按标题和句子编号匹配"],
  squad2: ["SQuAD 2.0", "每题给定 1 个段落，正确拒答只统计无答案题"]
};
const group = z
  .object({
    suite: z.enum(Object.keys(suites) as (keyof typeof suites)[]),
    key: text,
    k: count,
    contract: count,
    gain: text.nullable(),
    split: text,
    documents: count.nullable(),
    version: count.nullable(),
    cases: z
      .array(
        z.object({ id: text.min(1), question: text, split: text, gold: text, quotes: strings })
      )
      .min(1),
    runs: z.array(run).min(1)
  })
  .refine(
    (g) =>
      new Set(g.cases.map((c) => c.id)).size === g.cases.length &&
      g.runs.every(
        (r) => r.rows.length === g.cases.length && r.rows.every((v, i) => v.id === g.cases[i].id)
      )
  );
const schema = z
  .object({ format: z.literal("ragent-evaluation/1"), groups: z.array(group).min(1) })
  .refine((data) => new Set(data.groups.map((g) => g.key)).size === data.groups.length);

export type Run = z.infer<typeof run>;
export type Observation = z.infer<typeof row>;
export type Group = z.infer<typeof group>;
export type Question = Group["cases"][number];

export function parseReport(raw: string) {
  const groups = schema.parse(JSON.parse(raw)).groups;
  const order = Object.keys(suites);
  const priority = ({ source, config }: Run) => {
    if (source === "rag4pro-history") return 10;
    if (source === "ragent-java+ollama") return config.mode === "DOCUMENT" ? -1 : 4;
    if (config.mode === "PARENT_CHILD") return 1;
    if (config.mode === "SENTENCE_WINDOW") return 2;
    return 0;
  };
  for (const g of groups) g.runs.sort((a, b) => priority(a) - priority(b));
  return groups.sort(
    (a, b) => order.indexOf(a.suite) - order.indexOf(b.suite) || b.cases.length - a.cases.length
  );
}

const modes: Record<string, string> = {
  STANDARD: "普通分块",
  PARENT_CHILD: "父子块",
  PARENT_CHILD_DOC3: "父子块（最多 3 篇来源）",
  SENTENCE_WINDOW: "句子窗口",
  DOCUMENT: "BM25",
  baseline: "普通分块",
  "parent-child": "父子块",
  "sentence-window": "句子窗口"
};
export function label(r: Run) {
  const c = r.config;
  if (r.source === "rag4pro-history") {
    return ["rag4pro 回放", c.profile, c.strategy, c.retry && "含重试"].filter(Boolean).join(" · ");
  }
  const mode = String(c.mode ?? "");
  return [
    r.source === "ragent-snapshot" ? "Ragent 快照" : "Ragent",
    modes[mode] ?? mode,
    c.vector && "向量 + 关键词",
    c.judgeModel && "语义评审",
    c.model,
    c.rerank ? "词法重排" : c.rerank === false && "无重排"
  ]
    .filter(Boolean)
    .join(" · ");
}
const metricLabels: Record<string, string> = {
  faithfulness: "忠实度",
  correctness: "事实正确性",
  completeness: "回答完整性",
  relevance: "答案相关性",
  allEvidence: "完整引文命中率",
  evidenceCoverage: "平均引文覆盖率",
  answerCheckProxy: "答案要点通过率",
  answerF1: "答案 F1",
  answerEM: "答案 EM",
  correctRefusal: "正确拒答率",
  answered: "可答题应答率",
  answeredProxy: "应答率（规则）",
  correctRefusalProxy: "正确拒答率（规则）",
  evidenceContext: "上下文片段命中率",
  evidenceRetrieved: "检索片段命中率",
  quotedGoldSpan: "摘录片段命中率",
  spF1: "支持事实 F1",
  spEM: "支持事实 EM",
  jointF1: "联合 F1",
  jointEM: "联合 EM",
  draftF1: "草稿 F1",
  draftEM: "草稿 EM",
  contextComplete: "上下文支持句齐全率",
  bothArticles: "支持文章齐全率",
  retrievedComplete: "检索支持句齐全率",
  citedComplete: "引用齐全率",
  contextRecall: "上下文支持句召回率",
  retrievedRecall: "检索支持句召回率",
  citedRecall: "引用召回率"
};
export const metricName = (key: string) =>
  metricLabels[key] ??
  key
    .replace("ndcg@", "nDCG@")
    .replace("recall@", "Recall@")
    .replace("mrr@", "MRR@")
    .replace("map@", "MAP@")
    .replace("f1@", "检索 F1@")
    .replace("precision@", "P@")
    .replace("unionRecall@", "并集 Recall@");
export function metricList(g: Group, a: Run, b?: Run) {
  const order = [
    a.primary,
    "allEvidence",
    "evidenceCoverage",
    "answerF1",
    "answerEM",
    "correctRefusal",
    "evidenceContext",
    "contextComplete",
    "spF1",
    "jointF1",
    "answerCheckProxy",
    "recall@" + g.k,
    "mrr@" + g.k,
    "ndcg@" + g.k,
    "precision@" + g.k
  ];
  const names = [...new Set([...order, ...Object.keys(a.metrics), ...Object.keys(a.fixed)])];
  const has = (r: Run, k: string) => (r.fixed[k] ?? r.metrics[k])?.n > 0;
  const shared = names.filter((k) => has(a, k) && (!b || has(b, k)));
  return shared.length ? shared : [a.primary];
}
export const statusName = (s: string) =>
  (
    ({
      MISSING: "缺失",
      ERROR: "请求失败",
      INVALID: "格式错误",
      DEGRADED: "降级",
      ANSWER_ERROR: "生成失败",
      JUDGE_ERROR: "评审失败",
      OK: "成功"
    }) as Record<string, string>
  )[s] ?? s;
const stageLabels: Record<string, string> = {
  "channel:VECTOR": "向量召回",
  "channel:KEYWORD": "关键词召回",
  "post:Deduplication": "去重",
  "fusion:ranked": "融合排序",
  "post:Fusion": "融合后",
  "post:Rerank": "重排截断",
  "context:Expanded": "上下文扩展"
};
export const stageName = (stage: string) => stageLabels[stage] ?? stage;
const issues: Record<string, string> = {
  "retrieval:no_relevant_doc": "未召回相关文档",
  "answer:em_miss": "答案未完全匹配",
  "citations:mismatch": "引用与金标不符",
  "answer:should_refuse": "应拒答却作答",
  "answer:false_refusal": "可答题误拒",
  "answer:false_refusal_proxy": "疑似误拒",
  "answer:proxy_miss": "答案要点缺失",
  "retrieval:incomplete_support": "检索支持句不全",
  "context:incomplete_support": "上下文支持句不全",
  "citations:span_miss": "摘录未命中答案"
};
export const issueName = (key: string) =>
  issues[key] ??
  key
    .replace("retrieval:lost_at:", "文档丢失于 ")
    .replace(" 在此阶段丢失 · ", " 丢失于 ")
    .replace(/post:\w+|channel:\w+|context:Expanded|fusion:ranked/g, stageName);

export function delta(a: Observation, b: Observation | undefined, key: string) {
  if (a.status !== "OK" || b?.status !== "OK" || a.metrics[key] == null || b.metrics[key] == null)
    return;
  return b.metrics[key] - a.metrics[key];
}

export function summary(a: Run, b: Run | undefined, key: string) {
  if (!b) {
    const stat = a.fixed[key] ?? a.metrics[key];
    return { n: stat?.n ?? 0, a: stat?.mean ?? undefined, b: undefined, diff: undefined };
  }
  let n = 0,
    x = 0,
    y = 0;
  a.rows.forEach((row, i) => {
    if (delta(row, b.rows[i], key) != null) {
      n++;
      x += row.metrics[key];
      y += b.rows[i].metrics[key];
    }
  });
  return {
    n,
    a: n ? x / n : undefined,
    b: n ? y / n : undefined,
    diff: n ? (y - x) / n : undefined
  };
}
export const number = (n?: number) => (n == null ? "—" : n.toFixed(4));
export const change = (n?: number) => (n == null ? "—" : (n > 0 ? "+" : "") + number(n));
export const tone = (n?: number) => (n == null || !n ? "" : n > 0 ? "ev-positive" : "ev-negative");
