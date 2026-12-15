import { useState } from "react";
import { ChevronDown, ChevronLeft, ChevronRight, ListFilter, Search } from "lucide-react";
import {
  change,
  delta,
  type Group,
  issueName,
  metricName,
  number,
  type Observation,
  type Run,
  statusName,
  summary,
  tone
} from "./report";
import { Trace } from "./Trace";

const pageSize = 10;
const splitLabels: Record<string, string> = {
  unanswerable: "无答案题",
  answerable: "可答题",
  bridge: "桥接题",
  comparison: "比较题",
  test: "测试集",
  dev: "开发集",
  regression: "回归集"
};
const binary = new Set([
  "allEvidence",
  "answerEM",
  "correctRefusal",
  "retrievedComplete",
  "contextComplete",
  "citedComplete",
  "evidenceContext",
  "quotedGoldSpan",
  "evidenceRetrieved"
]);
const filters = {
  all: "全部",
  up: "提升",
  down: "下降",
  same: "持平",
  quality: "待复核",
  failed: "运行异常",
  missing: "未配对"
};
type Filter = keyof typeof filters;

function signal(row: Observation) {
  if (row.status !== "OK") return <span className="ev-fail">{statusName(row.status)}</span>;
  if (!row.issues.length) return <span className="ev-ok">无标记</span>;
  return (
    <span className="ev-warn" title={row.issues.map(issueName).join("、")}>
      {issueName(row.issues[0])}
      {row.issues.length > 1 && " +" + (row.issues.length - 1)}
    </span>
  );
}

export function Questions({
  group,
  a,
  b,
  metric
}: {
  group: Group;
  a: Run;
  b?: Run;
  metric: string;
}) {
  const [filter, setFilter] = useState<Filter>("all");
  const [search, setSearch] = useState("");
  const [split, setSplit] = useState("");
  const splits = Array.from(new Set(group.cases.map((q) => q.split)));
  const selected = summary(a, b, metric);
  const [page, setPage] = useState(0);
  const [id, setId] = useState<number>();
  const needle = search.trim().toLowerCase();
  const rows = group.cases
    .map((q, i) => {
      const l = a.rows[i],
        r = b?.rows[i],
        diff = delta(l, r, metric);
      const flags: Filter[] = ["all"];
      if (b) flags.push(diff == null ? "missing" : diff > 0 ? "up" : diff < 0 ? "down" : "same");
      if (l.status !== "OK" || (r && r.status !== "OK")) flags.push("failed");
      if (l.issues.length || r?.issues.length) flags.push("quality");
      return { q, i, l, r, diff, flags };
    })
    .filter(({ q }) => !split || q.split === split)
    .filter(
      ({ q, l, r }) =>
        !needle ||
        [
          q.id,
          q.question,
          q.split,
          l.answer,
          r?.answer,
          l.error,
          r?.error,
          statusName(l.status),
          r && statusName(r.status),
          ...l.issues,
          ...(r?.issues ?? []),
          ...[...l.issues, ...(r?.issues ?? [])].map(issueName)
        ]
          .join(" ")
          .toLowerCase()
          .includes(needle)
    );
  const results = rows.filter((row) => row.flags.includes(filter));
  const total = Math.max(1, Math.ceil(results.length / pageSize));
  const active = results.findIndex((item) => item.i === id);
  const options: Filter[] = b
    ? ["all", "up", "same", "down", "missing", "quality", "failed"]
    : ["all", "quality", "failed"];

  return (
    <section className="ev-panel ev-cases">
      <div className="ev-row ev-case-head">
        <h2>
          <ListFilter size={17} />
          逐题追溯{" "}
          <span>
            {metricName(metric)}
            {binary.has(metric) && selected.n > 0 && selected.a != null && (
              <>
                {" · 总计 A " + Math.round(selected.a * selected.n) + "/" + selected.n}
                {selected.b != null &&
                  " · B " + Math.round(selected.b * selected.n) + "/" + selected.n}
              </>
            )}
          </span>
        </h2>
        <label className="ev-search">
          <Search size={15} />
          <input
            type="search"
            placeholder="搜索题号、问题或失败原因"
            aria-label="搜索题目"
            value={search}
            onChange={(e) => {
              setSearch(e.target.value);
              setPage(0);
            }}
          />
        </label>
      </div>
      <div className="ev-filters">
        {splits.length > 1 && (
          <label className="ev-select">
            <select
              aria-label="题目分组"
              value={split}
              onChange={(e) => {
                setSplit(e.target.value);
                setPage(0);
              }}
            >
              <option value="">全部分组</option>
              {splits.map((s) => (
                <option key={s} value={s}>
                  {splitLabels[s] ?? s}
                </option>
              ))}
            </select>
            <ChevronDown size={14} />
          </label>
        )}
        {options.map((opt) => {
          const n = rows.filter((row) => row.flags.includes(opt)).length;
          if (opt === "missing" && !n && filter !== opt) return null;
          return (
            <button
              key={opt}
              aria-pressed={opt === filter}
              onClick={() => {
                setFilter(opt);
                setPage(0);
              }}
            >
              {filters[opt]} <b>{n}</b>
            </button>
          );
        })}
      </div>
      <div className={"ev-list" + (!b ? " ev-single" : "")}>
        <div className="ev-line ev-headings">
          <span>问题 / 题号</span>
          <span>A 得分</span>
          {b && (
            <>
              <span>B 得分</span>
              <span>变化</span>
            </>
          )}
          <span>{b ? "A 标记" : "质量标记"}</span>
          {b && <span>B 标记</span>}
          <span />
        </div>
        {results.slice(page * pageSize, (page + 1) * pageSize).map(({ i, q, l, r, diff }) => (
          <button
            key={q.id}
            className="ev-line"
            onClick={() => setId(i)}
            aria-label={"查看 " + q.id}
          >
            <span className="ev-question">
              <span title={q.question}>{q.question}</span>
              <small>
                {q.id} · {q.split}
              </small>
            </span>
            <strong className="ev-a">{number(l.metrics[metric])}</strong>
            {r && (
              <>
                <strong className="ev-b">{number(r.metrics[metric])}</strong>
                <strong className={tone(diff)}>{change(diff)}</strong>
              </>
            )}
            <span>{signal(l)}</span>
            {r && <span>{signal(r)}</span>}
            <ChevronRight size={15} />
          </button>
        ))}
      </div>
      {!results.length && (
        <div className="ev-empty">
          没有匹配的题目{" "}
          <button
            className="ev-text"
            onClick={() => {
              setSearch("");
              setSplit("");
              setFilter("all");
              setPage(0);
            }}
          >
            清除筛选
          </button>
        </div>
      )}
      <div className="ev-row ev-pagination">
        <span className="ev-muted">
          共 {results.length} 题 · {b ? "任一侧有质量标记即待复核" : "质量标记与运行异常分开统计"}
        </span>
        <div>
          <button disabled={!page} aria-label="上一页" onClick={() => setPage(page - 1)}>
            <ChevronLeft size={16} />
          </button>
          {page + 1} / {total}
          <button
            disabled={page + 1 >= total}
            aria-label="下一页"
            onClick={() => setPage(page + 1)}
          >
            <ChevronRight size={16} />
          </button>
        </div>
      </div>
      {id != null && (
        <Trace
          group={group}
          a={a}
          b={b}
          i={id}
          metric={metric}
          close={() => setId(undefined)}
          prev={active > 0 ? () => setId(results[active - 1].i) : undefined}
          next={active < results.length - 1 ? () => setId(results[active + 1].i) : undefined}
        />
      )}
    </section>
  );
}
