import { Activity, BarChart3 } from "lucide-react";
import {
  Bar,
  BarChart,
  CartesianGrid,
  Line,
  LineChart,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis
} from "recharts";
import {
  change,
  delta,
  type Group,
  metricName,
  number,
  type Run,
  stageName,
  summary,
  tone
} from "./report";

type ChartRow = { name: string; A?: number; B?: number; n?: number };
type Props = { group: Group; a: Run; b?: Run; metric: string };

function stageRates(a: Run, b?: Run) {
  const points = new Map<string, { A: number; B: number; n: number }>();
  a.rows.forEach((row, i) => {
    const other = b?.rows[i];
    if (row.status !== "OK" || (other && other.status !== "OK")) return;
    for (const s of row.stages) {
      if (s.rate == null) continue;
      const right = other?.stages.find((t) => t.name === s.name && t.sub === s.sub);
      if (b && right?.rate == null) continue;
      const pair = points.get(s.name) ?? { A: 0, B: 0, n: 0 };
      pair.n++;
      pair.A += s.rate;
      pair.B += right?.rate ?? 0;
      points.set(s.name, pair);
    }
  });
  return Array.from(points, ([name, p]) => ({
    name: stageName(name),
    A: p.A / p.n,
    B: b ? p.B / p.n : undefined,
    n: p.n
  }));
}

function distribution(a: Run, b: Run | undefined, metric: string): ChartRow[] {
  const values = [0, 0.25, 0.5, 0.75, 1];
  const bins = values.map((v, i) => ({
    name: i ? "(" + values[i - 1] + ", " + v + "]" : "0",
    A: 0,
    B: 0
  }));
  a.rows.forEach((r, i) => {
    const other = b?.rows[i];
    if (b && delta(r, other, metric) == null) return;
    const x = r.metrics[metric],
      y = other?.metrics[metric];
    if (x != null) bins[Math.min(4, Math.ceil(4 * x))].A++;
    if (y != null) bins[Math.min(4, Math.ceil(4 * y))].B++;
  });
  return bins;
}

const pct = (x: number) => +(x * 100).toFixed(1) + "%";
function StageChart({ group, a, b, metric }: Props) {
  const points = stageRates(a, b);
  const line = points.length > 1;
  const title = {
    core: "各阶段引文覆盖率",
    stress: "各阶段引文覆盖率",
    hotpot: "各阶段支持句覆盖率",
    squad2: "各阶段片段命中率",
    scifact: "各阶段文档召回率",
    nfcorpus: "各阶段文档召回率"
  }[group.suite];
  const axes = (
    <>
      <CartesianGrid vertical={false} stroke="#e5eaf0" strokeDasharray="4 4" />
      <XAxis
        dataKey="name"
        axisLine={false}
        tickLine={false}
        tickMargin={9}
        fontSize={11}
        stroke="#64748b"
        minTickGap={4}
      />
      <YAxis
        axisLine={false}
        tickLine={false}
        width={42}
        tickMargin={8}
        fontSize={11}
        stroke="#64748b"
        allowDecimals={line}
        domain={line ? [0, 1] : [0, "auto"]}
        tickFormatter={line ? pct : undefined}
      />
      <Tooltip
        isAnimationActive={false}
        contentStyle={{ borderRadius: 10, borderColor: "#dbe3ee", fontSize: 12 }}
        formatter={(value) => (line ? pct(Number(value)) : value + " 题")}
        labelFormatter={(name, items) =>
          line ? String(name) + " · n=" + items[0]?.payload.n : String(name)
        }
      />
    </>
  );
  return (
    <section className="ev-panel ev-chart">
      <div className="ev-row">
        <h2>
          <Activity size={17} />
          {line ? title : metricName(metric) + " 分布"}
        </h2>
        <div className="ev-key">
          <i />A
          {b && (
            <>
              <i />B
            </>
          )}
        </div>
      </div>
      <div className="ev-plot">
        <ResponsiveContainer
          width="100%"
          height="100%"
          minWidth={0}
          initialDimension={{ width: 480, height: 182 }}
        >
          {line ? (
            <LineChart data={points} margin={{ top: 8, right: 31, bottom: 4, left: 0 }}>
              {axes}
              <Line
                dataKey="A"
                stroke="#4764dc"
                strokeWidth={2.6}
                dot={{ r: 3.5, fill: "white", strokeWidth: 2.5 }}
                isAnimationActive={false}
              />
              {b && (
                <Line
                  dataKey="B"
                  stroke="#00877a"
                  strokeWidth={2.6}
                  dot={{ r: 3.5, fill: "white", strokeWidth: 2.5 }}
                  isAnimationActive={false}
                />
              )}
            </LineChart>
          ) : (
            <BarChart
              data={distribution(a, b, metric)}
              margin={{ top: 8, right: 10, bottom: 4, left: 0 }}
            >
              {axes}
              <Bar
                dataKey="A"
                fill="#4764dc"
                maxBarSize={32}
                radius={[4, 4, 0, 0]}
                isAnimationActive={false}
              />
              {b && (
                <Bar
                  dataKey="B"
                  fill="#00877a"
                  maxBarSize={32}
                  radius={[4, 4, 0, 0]}
                  isAnimationActive={false}
                />
              )}
            </BarChart>
          )}
        </ResponsiveContainer>
      </div>
      <p className="ev-hint">
        {line
          ? "按成功且有记录的子问题取平均，统计各阶段全部候选。"
          : "按得分区间计数，0 分单列，缺测不计。无共同阶段曲线。"}
      </p>
    </section>
  );
}

export function Overview({
  group,
  a,
  b,
  metric,
  names,
  choose
}: Props & { names: string[]; choose: (key: string) => void }) {
  const visible = names.slice(0, 5);
  if (!visible.includes(metric)) visible[4] = metric;
  return (
    <div className="ev-panels">
      <section className="ev-panel ev-summary">
        <div className="ev-row">
          <h2>
            <BarChart3 size={17} />
            {b ? "指标对照" : "运行指标"}
          </h2>
          <span className="ev-muted">
            运行成功 A {a.rows.filter((r) => r.status === "OK").length}/{a.rows.length}
            {b && " · B " + b.rows.filter((r) => r.status === "OK").length + "/" + b.rows.length}
          </span>
        </div>
        <div className={"ev-numbers" + (b ? "" : " ev-one")}>
          <div className="ev-number-row">
            <span>指标</span>
            <span>分母</span>
            <span>A</span>
            {b && (
              <>
                <span>B</span>
                <span>B − A</span>
              </>
            )}
          </div>
          {visible.map((key) => {
            const s = summary(a, b, key);
            return (
              <button
                key={key}
                className="ev-number-row"
                aria-pressed={key === metric}
                onClick={() => choose(key)}
              >
                <span>{metricName(key)}</span>
                <span>{s.n}</span>
                <strong className="ev-a">{number(s.a)}</strong>
                {b && (
                  <>
                    <strong className="ev-b">{number(s.b)}</strong>
                    <strong className={tone(s.diff)}>{change(s.diff)}</strong>
                  </>
                )}
              </button>
            );
          })}
        </div>
        <p className="ev-hint">
          {b
            ? "仅统计双方成功且有得分的题。"
            : Object.keys(a.fixed).length
              ? "问答按固定样本计分，请求失败计零。"
              : "按各指标的有效观测计分。"}{" "}
          点击指标查看逐题得分。
        </p>
      </section>
      <StageChart group={group} a={a} b={b} metric={metric} />
    </div>
  );
}
