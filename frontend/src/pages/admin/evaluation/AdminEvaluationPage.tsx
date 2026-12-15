import { useEffect, useState } from "react";
import { api } from "@/services/api";
import { EvaluationPage } from "./EvaluationPage";
import { type Group, parseReport } from "./report";

export function AdminEvaluationPage() {
  const [report, setReport] = useState<Group[] | null>();
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let active = true;
    api
      .get<unknown, string>("/admin/evaluation/report", { responseType: "text" })
      .then((data) => {
        if (active) setReport(data ? parseReport(data) : null);
      })
      .catch(() => {
        if (active) {
          setReport(null);
          setFailed(true);
        }
      });
    return () => {
      active = false;
    };
  }, []);

  if (report === undefined) {
    return <p role="status">正在加载评测报告…</p>;
  }
  return (
    <>
      {failed && (
        <p role="alert" className="mb-4 text-sm text-amber-700">
          服务器报告加载失败，已切换到内置样本。可以手动导入 report.json。
        </p>
      )}
      <EvaluationPage serverReport={report} />
    </>
  );
}
