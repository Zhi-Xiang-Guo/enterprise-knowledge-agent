import { createRoot } from "react-dom/client";
import { EvaluationPage } from "./EvaluationPage";

createRoot(document.getElementById("root")!).render(
  <EvaluationPage embedded={document.getElementById("report")!.textContent ?? ""} />
);
