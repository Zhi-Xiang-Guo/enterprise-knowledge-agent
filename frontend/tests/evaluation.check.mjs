import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";

const root = fileURLToPath(new URL("../", import.meta.url));
const vite = await createServer({
  root,
  configFile: false,
  server: { middlewareMode: true, hmr: false },
  optimizeDeps: { noDiscovery: true }
});
try {
  const { parseReport, summary, metricList, delta } = await vite.ssrLoadModule(
    "/src/pages/admin/evaluation/report.ts"
  );
  const raw = await readFile(root + "src/pages/admin/evaluation/sample.json", "utf8");
  const [group] = parseReport(raw);
  const [base, parent] = group.runs;
  const key = "allEvidence";
  assert.equal(group.cases[0].id, "stress-01-7");
  assert.equal(metricList(group, base, parent)[0], key);
  assert.deepEqual(summary(base, parent, key), { n: 16, a: 0, b: 1, diff: 1 });
  assert.equal(summary(parent, base, key).diff, -1);
  assert.equal(summary(base, parent, "recall@10").diff, 0);
  assert.equal(base.rows[0].stages.find((s) => s.name === "post:Rerank").hits, "1");
  assert.deepEqual(parent.rows[0].evidenceItems, [true, true]);

  const edited = JSON.parse(raw);
  edited.groups[0].runs[1].rows.reverse();
  assert.throws(() => parseReport(JSON.stringify(edited)));
  assert.throws(() => parseReport('{"groups":[]}'));
  parent.rows[0].status = "ANSWER_ERROR";
  delete base.rows[1].metrics[key];
  assert.equal(delta(base.rows[0], parent.rows[0], key), undefined);
  assert.equal(summary(base, parent, key).n, 14);
  parent.fixed.answerF1 = { n: 16, mean: 0.25 };
  parent.metrics.answerF1 = { n: 8, mean: 0.5 };
  assert.equal(summary(parent, undefined, "answerF1").a, 0.25);
  console.log("Evaluation sample, paired scores, fixed denominator and report validation passed.");
} finally {
  await vite.close();
}
