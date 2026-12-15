/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.eval;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;

import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Standalone, script-free view of the same cohorts used by the admin dashboard. */
final class JavaHtmlReport {
    private static final String HEADER = """
            <!doctype html>
            <html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none';style-src 'unsafe-inline'">
            <title>RAG 离线评测 · 逐题对照</title>
            <style>
            *{box-sizing:border-box}body{margin:0;color:#172b3a;background:#f5f7fa;font:15px/1.65 system-ui,sans-serif}
            main{max-width:1150px;margin:auto;padding:32px 4%}h1,h2,h3,p{margin:.4em 0}h1{font-size:1.8rem}
            h2{font-size:1.25rem}h3{margin-top:1em;font-size:1rem}a{color:#065969;text-underline-offset:3px}
            nav{display:flex;gap:.6rem 1.5rem;flex-wrap:wrap}section{margin-top:24px;padding:18px 3%;background:white;
            border:1px solid #dee6eb;border-radius:14px}small,.meta{color:#4b6374;font-size:.85rem}
            .scroll{overflow-x:auto;margin:12px 0}table{border-collapse:collapse;width:100%;font-size:.87rem;
            font-variant-numeric:tabular-nums}td,th{padding:7px 12px;border-bottom:1px solid #e2ebee;white-space:nowrap;
            text-align:right}thead th{background:#edf4f5}th:first-child{text-align:left;position:sticky;left:0;background:#f4f8f9}
            details{border-top:1px solid #dbe5ea;padding:8px 0}summary{cursor:pointer;padding:3px;overflow-wrap:anywhere}
            summary:hover,summary:focus-visible{background:#edf4f5}summary small{margin-right:10px}
            article{padding:12px 3%;border-left:3px solid #17877b;margin:12px 0;background:#f8fafb;overflow-wrap:anywhere}
            article.review{border-color:#b05221}.flag{color:#954112;margin-right:10px}pre{white-space:pre-wrap;
            overflow-wrap:anywhere;font:inherit;font-size:.88rem;margin:0}li{overflow-wrap:anywhere}
            .top{float:right;font-size:.85rem}footer{padding:24px 0}
            @media(max-width:520px){main{padding:18px 3%}td,th{padding:6px}table{font-size:.8rem}}
            </style></head><body><main id="start"><h1>RAG 离线评测</h1>
            <p>同组共享题集、标注和 K。每项展示可观测均值与有效题数，缺少观测时显示横线。</p>
            <p class="meta">运行成功只说明请求完成。展开题目可核对引文、检索阶段、生成回答和评审依据。</p><nav>
            """;

    private final BufferedWriter out;

    private JavaHtmlReport(BufferedWriter out) {
        this.out = out;
    }

    static void write(Path htmlFile, JsonNode report) throws IOException {
        JsonNode groups = report.required("groups");
        for (JsonNode group : groups) {
            JsonNode cases = group.required("cases");
            for (JsonNode run : group.required("runs")) {
                JsonNode rows = run.required("rows");
                if (rows.size() != cases.size()) throw new IOException("Incomplete question cohort");
                for (int i = 0; i < rows.size(); i++) {
                    if (!rows.get(i).required("id").equals(cases.get(i).required("id"))) {
                        throw new IOException("Question order mismatch at row " + i);
                    }
                }
            }
        }
        try (var output = Files.newBufferedWriter(htmlFile, CREATE_NEW)) {
            var page = new JavaHtmlReport(output);
            output.write(HEADER);
            for (int i = 0; i < groups.size(); i++) {
                output.write("<a href='#g" + i + "'>" + title(groups.get(i)) + "</a>");
            }
            output.write("</nav>");
            for (int i = 0; i < groups.size(); i++) page.group(i, groups.get(i));
            output.write("<footer>报告包含题目和原文，仅供本地查看。</footer></main></body></html>");
        }
    }

    private static String title(JsonNode group) {
        String suite = group.path("suite").asText();
        String label = switch (suite) {
            case "stress" -> "跨块边界";
            case "core" -> "自建题集";
            case "scifact" -> "SciFact";
            case "nfcorpus" -> "NFCorpus";
            case "hotpot" -> "HotpotQA";
            case "squad2" -> "SQuAD 2.0";
            default -> escape(suite);
        };
        return label + " · K=" + group.path("k").asInt() + " · " + group.path("cases").size() + " 题";
    }

    private void group(int number, JsonNode group) throws IOException {
        JsonNode runs = group.get("runs");
        out.write("<section id='g" + number + "'><a class='top' href='#start'>返回目录</a><h2>" + title(group)
                + "</h2><p class='meta'>" + value(group, "split") + " · " + value(group, "documents")
                + " 篇文档 · " + runs.size() + " 次运行</p>");
        out.write("<div class='scroll'><table><thead><tr><th>运行</th><th>完成 / 总题</th>"
                + "<th>需复核</th><th>P50 / P95 毫秒</th><th>平均上下文字符</th>"
                + "<th>生成与评审调用</th><th>输入 / 输出 tokens</th></tr></thead><tbody>");
        Set<String> metrics = new LinkedHashSet<>();
        for (JsonNode run : runs) {
            int ok = 0, review = 0;
            for (JsonNode row : run.get("rows")) {
                if (success(row)) ok++;
                if (flagged(row)) review++;
            }
            JsonNode cost = run.path("runtime");
            out.write("<tr><th>" + value(run, "name") + "</th><td>" + ok + " / " + run.get("rows").size()
                    + "</td><td>" + review + "</td><td>" + value(cost, "p50Ms") + " / " + value(cost, "p95Ms")
                    + "</td><td>" + decimal(cost.path("avgContextChars"), 1) + "</td><td>" + value(cost, "modelCalls")
                    + "</td><td>" + value(cost, "promptTokens") + " / " + value(cost, "completionTokens") + "</td></tr>");
            run.path("metrics").fieldNames().forEachRemaining(metrics::add);
            run.path("fixed").fieldNames().forEachRemaining(metrics::add);
        }
        out.write("</tbody></table></div><details><summary>运行配置与数据来源</summary>");
        for (JsonNode run : runs) {
            out.write("<h3>" + value(run, "name") + " · " + value(run, "source") + "</h3><pre>"
                    + escape(run.path("config").toPrettyString()) + "</pre>");
        }
        out.write("</details><h3>指标对照</h3><p class='meta'>括号为有效题数。公开问答另列固定分母，失败项按零分计。</p>");
        out.write("<div class='scroll'><table><thead><tr><th>指标</th>");
        for (JsonNode run : runs) out.write("<th>" + value(run, "name") + "</th>");
        out.write("</tr></thead><tbody>");
        for (String key : metrics) {
            out.write("<tr><th>" + metricLabel(key) + "</th>");
            for (JsonNode run : runs) {
                JsonNode fixed = run.path("fixed").path(key);
                out.write("<td>" + stat(run.path("metrics").path(key)));
                if (fixed.isObject()) out.write("<br><small>固定 " + stat(fixed) + "</small>");
                out.write("</td>");
            }
            out.write("</tr>");
        }
        out.write("</tbody></table></div><h3>逐题对照</h3>");
        JsonNode cases = group.get("cases");
        for (int i = 0; i < cases.size(); i++) {
            JsonNode item = cases.get(i);
            int flags = 0;
            for (JsonNode run : runs) if (flagged(run.get("rows").get(i))) flags++;
            out.write("<details><summary><small>" + value(item, "id") + "</small>");
            if (flags > 0) out.write("<span class='flag'>" + flags + " 次需复核</span>");
            out.write(value(item, "question") + "</summary><article><b>金标</b>　" + value(item, "gold"));
            if (!item.path("quotes").isEmpty()) {
                out.write("<ol>");
                for (JsonNode quote : item.path("quotes")) out.write("<li>" + escape(quote.asText()) + "</li>");
                out.write("</ol>");
            }
            out.write("</article>");
            for (JsonNode run : runs) observation(run, run.get("rows").get(i));
            out.write("</details>");
        }
        out.write("</section>");
    }

    private void observation(JsonNode run, JsonNode row) throws IOException {
        out.write("<article" + (flagged(row) ? " class='review'" : "") + "><b>" + value(run, "name")
                + "</b>　" + value(row, "status"));
        for (JsonNode issue : row.path("issues")) out.write("<p class='flag'>" + escape(issue.asText()) + "</p>");
        if (row.hasNonNull("error")) out.write("<p class='flag'>" + value(row, "error") + "</p>");
        if (row.hasNonNull("answer")) out.write("<p>回答　" + value(row, "answer") + "</p>");
        StringJoiner scores = new StringJoiner("　");
        for (var metric : row.path("metrics").properties()) {
            scores.add(escape(metric.getKey()) + " " + decimal(metric.getValue(), 4));
        }
        out.write("<p class='meta'>" + scores + "</p>");
        if (!row.path("stages").isEmpty()) {
            out.write("<div class='scroll'><table><thead><tr><th>阶段</th><th>子问题</th><th>块数</th>"
                    + "<th>命中</th><th>覆盖率</th></tr></thead><tbody>");
            for (JsonNode stage : row.path("stages")) {
                out.write("<tr><th>" + value(stage, "name") + "</th><td>" + (stage.path("sub").asInt() + 1)
                        + "</td><td>" + value(stage, "n") + "</td><td>" + value(stage, "hits")
                        + "</td><td>" + decimal(stage.path("rate"), 4) + "</td></tr>");
            }
            out.write("</tbody></table></div>");
        }
        for (String field : List.of("judge", "ranking", "missingDocs", "evidenceItems", "cited", "units", "context")) {
            JsonNode data = row.path(field);
            if (data.isNull() || data.isMissingNode() || data.isArray() && data.isEmpty()) continue;
            String label = switch (field) {
                case "judge" -> "语义评审";
                case "ranking" -> "文档排名";
                case "missingDocs" -> "漏召回文档";
                case "evidenceItems" -> "逐条引文命中";
                case "cited" -> "实际引用";
                case "units" -> "上下文单元";
                default -> "最终上下文";
            };
            out.write("<details><summary>" + label + "</summary><pre>"
                    + escape(data.isTextual() ? data.asText() : data.toPrettyString()) + "</pre></details>");
        }
        out.write("</article>");
    }

    private static boolean success(JsonNode row) {
        return "OK".equals(row.path("status").asText());
    }

    private static boolean flagged(JsonNode row) {
        return !success(row) || !row.path("issues").isEmpty();
    }

    private static String metricLabel(String key) {
        String description = switch (key.split("@", 2)[0]) {
            case "precision" -> "前 K 个位置中的相关比例";
            case "recall" -> "相关文档找回比例";
            case "unionRecall" -> "各子问题前 K 并集的召回率";
            case "f1" -> "检索精确率和召回率的调和平均";
            case "mrr" -> "首个命中的平均倒数排名";
            case "map" -> "命中位置精确率的累积表现";
            case "ndcg" -> "按相关等级和名次衡量的排序质量";
            case "allEvidence" -> "必需引文全部命中的题目比例";
            case "evidenceCoverage" -> "每题引文覆盖率的均值";
            case "answerF1" -> "回答与参考答案的词级重叠";
            case "answerEM" -> "归一化后答案完全匹配率";
            case "correctRefusal" -> "无答案题正确拒答率";
            case "faithfulness" -> "回答中有上下文支持的事实比例";
            case "completeness" -> "回答中正确覆盖的必答要点比例";
            case "relevance" -> "回答是否切题";
            case "correctness" -> "回答与参考事实是否相符";
            case "retrievedComplete" -> "检索支持句齐全率";
            case "contextComplete" -> "上下文支持句齐全率";
            case "citedComplete" -> "引用支持句齐全率";
            default -> "";
        };
        return escape(key) + (description.isEmpty() ? "" : "<br><small>" + description + "</small>");
    }

    private static String stat(JsonNode stat) {
        if (!stat.path("mean").isNumber()) return "—";
        return decimal(stat.get("mean"), 4) + " (" + stat.path("n").asInt() + ")";
    }

    private static String decimal(JsonNode node, int digits) {
        return node.isNumber() ? String.format(Locale.ROOT, "%." + digits + "f", node.asDouble()) : "—";
    }

    private static String value(JsonNode node, String key) {
        return escape(node.path(key).asText("—"));
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
