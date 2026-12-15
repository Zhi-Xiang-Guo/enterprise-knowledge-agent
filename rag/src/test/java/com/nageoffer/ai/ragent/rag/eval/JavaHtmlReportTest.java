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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaHtmlReportTest {
    private static final String REPORT = """
            {"groups":[{"suite":"stress","k":10,"cases":[{"id":"q","question":"Q & A","gold":"<b>金标</b>"}],
            "runs":[{"name":"A","rows":[{"id":"q","status":"OK","answer":"<script>alert(1)</script>",
            "judge":{"reason":"答案 < 150"},"issues":[],"stages":[{"name":"context:Expanded","hits":"1"}]}],
            "metrics":{"allEvidence":{"mean":0.5,"n":2}},"fixed":{"answerF1":{"mean":0.25,"n":4}}}]}]}
            """;

    @Test
    void escapesAnswersAndPreservesBothDenominators(@TempDir Path dir) throws IOException {
        var report = new ObjectMapper().readTree(REPORT);
        Path file = dir.resolve("report.html");
        JavaHtmlReport.write(file, report);
        String html = Files.readString(file);
        assertTrue(html.contains("Q &amp; A"));
        assertTrue(html.contains("&lt;b&gt;金标&lt;/b&gt;"));
        assertTrue(html.contains("答案 &lt; 150"));
        assertTrue(html.contains("context:Expanded"));
        assertTrue(html.contains("0.5000 (2)"));
        assertTrue(html.contains("固定 0.2500 (4)"));
        assertFalse(html.contains("<script"));
        assertThrows(FileAlreadyExistsException.class, () -> JavaHtmlReport.write(file, report));
    }

    @Test
    void rejectsMisalignedRowsBeforeWriting(@TempDir Path dir) throws IOException {
        var report = new ObjectMapper().readTree(REPORT.replace("\"q\",\"question\"", "\"x\",\"question\""));
        Path file = dir.resolve("bad.html");
        assertThrows(IOException.class, () -> JavaHtmlReport.write(file, report));
        assertFalse(Files.exists(file));
    }
}
