// Build the same React screen without an HTTP server, SPA router or login dependency.
import { readFile, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { build } from "vite";

const filename = process.argv[2];
const text = await readFile(filename, "utf8");
const built = await build({
  configFile: false,
  logLevel: "warn",
  esbuild: { jsx: "automatic" },
  define: { "process.env.NODE_ENV": '"production"' },
  build: {
    write: false,
    lib: {
      entry: "src/pages/admin/evaluation/standalone.tsx",
      formats: ["iife"],
      name: "RagentEvaluation"
    }
  }
});
const { output } = Array.isArray(built) ? built[0] : built;
const script = output.find((item) => item.type === "chunk" && item.isEntry).code;
const style = output.find((item) => item.fileName.endsWith(".css")).source;
const page = [
  '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">',
  '<meta name="viewport" content="width=device-width, initial-scale=1">',
  "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'\">",
  "<title>RAG 离线评测 · Ragent</title><style>body{margin:0;background:#f5f7fa}",
  style,
  '</style></head><body><div id="root"></div>',
  '<script type="application/json" id="report">',
  text.replaceAll("<", "\\u003c"),
  "</script><script>",
  script.replace(/<\/script/gi, "<\\/script"),
  "</script></body></html>"
];
await writeFile(join(dirname(filename), "index.html"), page.join(""), { flag: "wx" });
