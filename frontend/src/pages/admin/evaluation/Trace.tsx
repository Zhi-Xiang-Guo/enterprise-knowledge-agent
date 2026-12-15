import { ChevronLeft, ChevronRight } from "lucide-react";
import { Dialog } from "./Dialog";
import {
  type Group,
  issueName,
  label,
  metricName,
  number,
  type Run,
  stageName,
  statusName
} from "./report";

type Props = {
  group: Group;
  a: Run;
  b?: Run;
  i: number;
  metric: string;
  close: () => void;
  prev?: () => void;
  next?: () => void;
};

function Result({
  run,
  side,
  i,
  metric,
  hasQuotes
}: {
  run: Run;
  side: string;
  i: number;
  metric: string;
  hasQuotes: boolean;
}) {
  const row = run.rows[i];
  return (
    <section className="ev-box">
      <h3>
        <span className={"ev-marker ev-" + side}>{side}</span>
        {label(run)}
      </h3>
      <p>
        {metricName(metric)} <strong>{number(row.metrics[metric])}</strong> · 运行
        {statusName(row.status)}
        {row.attempts && row.attempts > 1 && " · 共 " + row.attempts + " 次请求"}
      </p>
      {row.error && <p className="ev-fail">{row.error}</p>}
      {row.issues.length > 0 && (
        <ul className="ev-notice">
          {row.issues.map((v, j) => (
            <li key={j}>{issueName(v)}</li>
          ))}
        </ul>
      )}
      {!row.issues.length && row.status === "OK" && !!row.evidenceItems?.length && (
        <p className="ev-covered">
          最终上下文命中 {row.evidenceItems.filter(Boolean).length} / {row.evidenceItems.length}{" "}
          条引文
        </p>
      )}
      {row.answer != null && (
        <>
          <h4>实际回答</h4>
          <p>{row.answer || "（空答）"}</p>
        </>
      )}
      {row.draft != null && <p>草稿 {row.draft || "（空答）"}</p>}
      {row.cited && (
        <p>引用 {row.cited.map(([doc, no]) => doc + " [" + no + "]").join("、") || "无"}</p>
      )}
      {row.answerStatus === "NOT_REQUESTED" && <p className="ev-muted">本次未请求生成。</p>}
      <h4>检索阶段</h4>
      {row.stages.length ? (
        <table>
          <thead>
            <tr>
              <th>阶段</th>
              <th>块数</th>
              <th>{hasQuotes ? "命中证据编号" : "命中情况"}</th>
            </tr>
          </thead>
          <tbody>
            {row.stages.map((s, j) => (
              <tr key={j} title={s.name}>
                <td>
                  {s.sub > 0 && "子问题 " + (s.sub + 1) + " · "}
                  {stageName(s.name)}
                </td>
                <td>{s.n}</td>
                <td className={s.rate == null ? "" : s.rate === 1 ? "ev-positive" : "ev-warn"}>
                  {s.hits}
                </td>
              </tr>
            ))}
            {row.evidenceItems?.length ? (
              <tr>
                <td>最终上下文</td>
                <td>—</td>
                <td className={row.evidenceItems.every(Boolean) ? "ev-positive" : "ev-warn"}>
                  {row.evidenceItems.flatMap((ok, j) => (ok ? [j + 1] : [])).join(", ") || "无"}
                </td>
              </tr>
            ) : null}
          </tbody>
        </table>
      ) : (
        <p className="ev-muted">此记录没有阶段快照。</p>
      )}
      {row.ranking && <p>文档排名 {row.ranking.join(" → ") || "无命中"}</p>}
      {!!row.missingDocs?.length && <p className="ev-warn">未召回 {row.missingDocs.join("、")}</p>}
      {row.units && row.units.length > 0 && (
        <details>
          <summary>命中块与上下文块</summary>
          <pre>{row.units.join("\n")}</pre>
        </details>
      )}
      {row.context != null && (
        <details>
          <summary>最终上下文原文</summary>
          <pre>{row.context || "（空）"}</pre>
        </details>
      )}
      <details>
        <summary>全部逐题指标</summary>
        <dl>
          {Object.entries(row.metrics).map(([k, v]) => (
            <div key={k}>
              <dt>{metricName(k)}</dt>
              <dd>{number(v)}</dd>
            </div>
          ))}
        </dl>
      </details>
    </section>
  );
}

export function Trace({ group, a, b, i, metric, close, prev, next }: Props) {
  const q = group.cases[i];
  const beir = group.suite === "scifact" || group.suite === "nfcorpus";
  return (
    <Dialog title="逐题追溯" close={close}>
      <div className="ev-row ev-trace-head">
        <span className="ev-muted">
          {q.id} · {q.split}
        </span>
        <div className="ev-actions">
          <button disabled={!prev} onClick={prev}>
            <ChevronLeft size={14} />
            上一题
          </button>
          <button disabled={!next} onClick={next}>
            下一题
            <ChevronRight size={14} />
          </button>
        </div>
      </div>
      <div key={i}>
        <h3>{q.question}</h3>
        <p>
          <b>{beir ? "相关文档（等级）" : "参考答案"} </b>
          {q.gold || "无标注"}
        </p>
        {q.quotes.map((q, j) => (
          <p className="ev-quote" key={j}>
            <strong>证据 {j + 1} </strong>
            {q}
          </p>
        ))}
        <div className="ev-columns">
          <Result side="A" run={a} i={i} metric={metric} hasQuotes={!!q.quotes.length} />
          {b && <Result side="B" run={b} i={i} metric={metric} hasQuotes={!!q.quotes.length} />}
        </div>
      </div>
    </Dialog>
  );
}
