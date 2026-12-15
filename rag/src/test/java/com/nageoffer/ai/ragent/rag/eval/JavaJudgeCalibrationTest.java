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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Opt-in smoke calibration on five fixed, manually annotated answers. These deliberately expose
 * mismatches. Agreement here is neither a production estimate nor a deployment gate.
 */
@EnabledIfSystemProperty(named = "eval.calibration", matches = "true")
class JavaJudgeCalibrationTest {
    private static final String QUESTION = "恢复时要等多久，待处理量有什么限制？";
    private static final String CONTEXT = "恢复前需连续等待33分钟。待处理量必须严格低于150条。";
    private static final List<String> FACTS = List.of("连续等待33分钟", "待处理量严格低于150条");
    private static final String ALLOWANCE = "深圳住宿费上限是多少？";
    private static final String CURRENT = "深圳住宿费上限为每天450元。餐补每天50元。";
    private static final List<String> RATE = List.of("深圳住宿费上限为每天450元");
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Example(String name, String question, String context, String answer, String reference,
                           List<String> required, Map<String, Double> expected) {}

    private static Map<String, Double> expected(double faithfulness, double correctness,
                                                double completeness, double relevance) {
        return Map.of("faithfulness", faithfulness, "correctness", correctness,
                "completeness", completeness, "relevance", relevance);
    }

    @Test
    void compareBlindVerdictsToAnnotations() throws IOException {
        List<Example> cases = List.of(
                new Example("missing-condition", QUESTION, CONTEXT, "连续等待33分钟。", CONTEXT,
                        FACTS, expected(1, 1, 0.5, 1)),
                new Example("complete", QUESTION, CONTEXT, "连续等待33分钟。待处理量必须严格低于150条。", CONTEXT,
                        FACTS, expected(1, 1, 1, 1)),
                new Example("wrong-boundary", QUESTION, CONTEXT, "连续等待33分钟。待处理量不超过150条。", CONTEXT,
                        FACTS, expected(0.5, 0, 0.5, 1)),
                new Example("stale-policy", ALLOWANCE, "深圳住宿费上限为每天300元。",
                        "深圳住宿费上限为每天300元。", CURRENT, RATE, expected(1, 0, 0, 1)),
                new Example("off-topic", ALLOWANCE, CURRENT, "餐补每天50元。", CURRENT,
                        RATE, expected(1, 1, 0, 0)));
        String model = System.getProperty("eval.model", "qwen3:4b");
        var judge = new JavaJudge(Integer.getInteger("eval.port", 11593), model);
        var report = JSON.createObjectNode().put("model", model).put("n", cases.size());
        var rows = report.putArray("cases");
        var agreement = new LinkedHashMap<String, Integer>();
        int valid = 0, exact = 0;
        for (Example item : cases) {
            ObjectNode result = judge.judge(item.question(), item.context(), item.answer(),
                    item.reference(), item.required());
            ObjectNode row = JSON.valueToTree(item);
            row.set("actual", result);
            rows.add(row);
            if ("SUCCESS".equals(result.path("status").textValue())) {
                valid++;
                var differences = row.putArray("differences");
                item.expected().forEach((name, score) -> {
                    double observed = result.path("metrics").path(name).asDouble(Double.NaN);
                    boolean match = Math.abs(score - observed) < 1e-8;
                    agreement.merge(name, match ? 1 : 0, Integer::sum);
                    if (!match) differences.add(name);
                });
                if (differences.isEmpty()) exact++;
            }
            System.out.println(item.name() + " " + result);
        }
        report.put("valid", valid).put("exact", exact).set("agreement", JSON.valueToTree(agreement));
        Path path = Path.of("target", "calibration.json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, report.toPrettyString() + "\n");
        assertEquals(cases.size(), valid, "Invalid judge output. Inspect " + path.toAbsolutePath());
    }
}
