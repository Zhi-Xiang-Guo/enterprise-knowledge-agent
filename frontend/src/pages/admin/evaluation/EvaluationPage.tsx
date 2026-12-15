import { useRef, useState } from "react";
import {
  ArrowLeftRight,
  ChartNoAxesCombined,
  ChevronDown,
  FileUp,
  RotateCcw,
  SlidersHorizontal,
  X
} from "lucide-react";
import { type Group, label, metricList, metricName, parseReport, type Run, suites } from "./report";
import { Overview } from "./Overview";
import { Questions } from "./Questions";
import { Dialog } from "./Dialog";
import sample from "./sample.json?raw";
import "./evaluation.css";

function RunPicker({
  runs,
  side,
  value,
  onSelect,
  locked
}: {
  runs: Run[];
  locked?: number;
  side: "A" | "B";
  value: number;
  onSelect: (index: number) => void;
}) {
  return (
    <label className="ev-picker">
      <span className={"ev-marker ev-" + side}>{side}</span>
      <select
        aria-label={side === "A" ? "基线运行" : "对照运行"}
        value={value}
        onChange={(e) => onSelect(Number(e.target.value))}
      >
        {side === "B" && <option value="-1">不对照 · 仅查看 A</option>}
        {runs.map((r, i) => (
          <option key={i} value={i} disabled={i === locked}>
            {label(r)}
            {runs.some((other) => other !== r && label(other) === label(r))
              ? " · " + r.name + " · " + r.sha.slice(0, 6)
              : ""}
          </option>
        ))}
      </select>
      <ChevronDown size={15} />
    </label>
  );
}

function Configuration({
  group,
  a,
  b,
  close
}: {
  group: Group;
  a: Run;
  b?: Run;
  close: () => void;
}) {
  return (
    <Dialog title="运行配置" close={close}>
      <p>
        {suites[group.suite][0]} · {group.cases.length} 题 · {group.split} · K = {group.k}
        {group.documents && " · " + group.documents + " 篇文档"}
        {group.version && " · 数据 v" + group.version} · 计分 v{group.contract}
        {group.gain && " · 增益 " + group.gain}
      </p>
      <p className="ev-muted">配对指纹 {group.key}</p>
      <p>仅在数据版本、题号顺序、金标、K、增益与计分版本一致时开放对照。运行时间为离线计分时间。</p>
      <div className="ev-columns">
        {[a, b].map(
          (r, i) =>
            r && (
              <section className="ev-box" key={i}>
                <h3>
                  <span className={"ev-marker ev-" + (i ? "B" : "A")}>{i ? "B" : "A"}</span>
                  {label(r)}
                </h3>
                <p>
                  {r.name} · {r.source}
                </p>
                <p>
                  {new Date(r.created).toLocaleString("zh-CN")} · 成功{" "}
                  {r.rows.filter((row) => row.status === "OK").length} / {r.rows.length}
                </p>
                <dl>
                  {Object.entries(r.config).map(([k, v]) => (
                    <div key={k}>
                      <dt>{k}</dt>
                      <dd>{String(v)}</dd>
                    </div>
                  ))}
                </dl>
                <p className="ev-muted">run.json SHA-256 {r.sha}</p>
              </section>
            )
        )}
      </div>
      <p className="ev-muted">
        对照差值为 B − A。运行成功与证据、答案质量分别统计。未采集和不适用项显示为「—」。
      </p>
    </Dialog>
  );
}

function Experiment({
  group,
  groups,
  select
}: {
  group: Group;
  groups: Group[];
  select: (g: Group) => void;
}) {
  const { runs, suite, cases } = group;
  const custom = suite === "stress" || suite === "core";
  const [[left, right], setPair] = useState([
    0,
    custom && runs.length > 1 && runs[1].source === runs[0].source ? 1 : -1
  ]);
  const a = runs[left],
    b = runs[right];
  const [details, setDetails] = useState(false);
  const [choice, setChoice] = useState("");
  const names = metricList(group, a, b);
  const metric = names.includes(choice) ? choice : names[0];
  function pair(x: number, y: number) {
    setChoice("");
    setPair([x, y]);
  }
  return (
    <>
      <section className="ev-settings">
        <div className="ev-row">
          {groups.length > 1 ? (
            <label className="ev-select">
              <select
                aria-label="样本范围"
                value={group.key}
                onChange={(e) => select(groups.find((g) => g.key === e.target.value)!)}
              >
                {groups.map((g) => (
                  <option key={g.key} value={g.key}>
                    {g.cases.length} 题 · K={g.k} ·{" "}
                    {g.runs.every((r) => r.config.model) ? "问答" : "检索"} {g.key.slice(0, 6)}
                  </option>
                ))}
              </select>
              <ChevronDown size={15} />
            </label>
          ) : (
            <strong>
              {cases.length} 题 · K={group.k}
            </strong>
          )}
          <span className="ev-muted">{suites[suite][1]}</span>
          <button className="ev-text" onClick={() => setDetails(true)}>
            <SlidersHorizontal size={15} />
            运行配置
          </button>
        </div>
        <div className="ev-pickers">
          <RunPicker
            side="A"
            runs={runs}
            value={left}
            onSelect={(n) => pair(n, n === right ? left : right)}
          />
          <button
            className="ev-swap"
            disabled={!b}
            aria-label="交换运行"
            title="交换运行"
            onClick={() => pair(right, left)}
          >
            <ArrowLeftRight size={16} />
          </button>
          <RunPicker
            side="B"
            runs={runs}
            value={right}
            onSelect={(n) => pair(left, n)}
            locked={left}
          />
          <label className="ev-select ev-metric">
            指标
            <select
              aria-label="对照指标"
              value={metric}
              onChange={(e) => setChoice(e.target.value)}
            >
              {names.map((k) => (
                <option key={k} value={k}>
                  {metricName(k)}
                </option>
              ))}
            </select>
            <ChevronDown size={15} />
          </label>
        </div>
        {b && a.source !== b.source && (
          <p className="ev-notice">
            跨来源对照中，检索实现、模型或答案形式可能同时变化，差值无法归因于单一策略。
          </p>
        )}
      </section>
      <Overview group={group} a={a} b={b} names={names} metric={metric} choose={setChoice} />
      <Questions key={[left, right, metric].join("/")} group={group} a={a} b={b} metric={metric} />
      {details && <Configuration group={group} a={a} b={b} close={() => setDetails(false)} />}
    </>
  );
}

function Workspace({ groups }: { groups: Group[] }) {
  const [key, setKey] = useState(groups[0].key);
  const group = groups.find((g) => g.key === key) ?? groups[0];
  const datasets = [...new Set(groups.map((g) => g.suite))];
  return (
    <>
      <nav aria-label="数据集" className="ev-tabs">
        {datasets.map((key) => {
          const first = groups.find((g) => g.suite === key)!;
          return (
            <button
              aria-current={group.suite === key ? "page" : undefined}
              key={key}
              onClick={() => setKey(first.key)}
            >
              {suites[key][0]} <span>{first.cases.length}</span>
            </button>
          );
        })}
      </nav>
      <Experiment
        key={group.key}
        group={group}
        groups={groups.filter((g) => g.suite === group.suite)}
        select={(g) => setKey(g.key)}
      />
    </>
  );
}

export function EvaluationPage({
  embedded,
  serverReport
}: {
  embedded?: string;
  serverReport?: Group[] | null;
}) {
  const input = useRef<HTMLInputElement>(null);
  const [initial] = useState(() => serverReport ?? parseReport(embedded ?? sample));
  const [groups, setGroups] = useState(initial);
  const [revision, setRevision] = useState(0);
  const [error, setError] = useState(false);
  const [busy, setBusy] = useState(false);
  async function load(file: File) {
    setBusy(true);
    try {
      setGroups(parseReport(await file.text()));
      setRevision((v) => v + 1);
      setError(false);
    } catch {
      setError(true);
    } finally {
      setBusy(false);
    }
  }
  return (
    <main className={"ev-root" + (embedded ? " ev-standalone" : "")}>
      <header className="ev-header">
        <div className="ev-brand">
          <ChartNoAxesCombined size={24} />
        </div>
        <div>
          <h1>RAG 离线评测</h1>
          <div className="ev-muted">
            {groups !== initial || embedded
              ? "本地报告"
              : serverReport
                ? "离线运行记录"
                : "内置实测样本"}{" "}
            · {new Set(groups.map((g) => g.suite)).size} 个数据集 ·{" "}
            {groups.reduce((n, g) => n + g.runs.length, 0)} 次运行
          </div>
        </div>
        <div className="ev-actions">
          {groups !== initial && (
            <button
              className="ev-text"
              onClick={() => {
                setGroups(initial);
                setRevision((v) => v + 1);
                setError(false);
              }}
            >
              <RotateCcw size={14} />
              恢复初始报告
            </button>
          )}
          <input
            ref={input}
            type="file"
            accept=".json,application/json"
            hidden
            aria-label="选择评测文件"
            onChange={(e) => {
              const f = e.target.files?.[0];
              if (f) void load(f);
              e.target.value = "";
            }}
          />
          <button
            className="ev-primary"
            disabled={busy}
            title="选择 JavaEvaluationTest 导出的 report.json，文件只在本机读取"
            onClick={() => input.current?.click()}
          >
            <FileUp size={16} />
            {busy ? "读取中…" : "导入报告"}
          </button>
        </div>
      </header>
      {error && (
        <div className="ev-notice ev-row" role="alert">
          报告格式或题号顺序不匹配，请选择 JavaEvaluationTest 导出的 report.json。
          <button onClick={() => setError(false)} aria-label="关闭提示">
            <X size={16} />
          </button>
        </div>
      )}
      <Workspace key={revision} groups={groups} />
      <footer>
        导入的文件仅在当前浏览器读取。使用 JavaEvaluationTest 导出新的 report.json
        后，可在此切换报告。
      </footer>
    </main>
  );
}
