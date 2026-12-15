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

package com.nageoffer.ai.ragent.admin.controller;

import cn.dev33.satoken.stp.StpUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 仅允许管理员读取服务端指定的一份离线评测报告。原始运行目录和报告路径不对外开放。
 */
@RestController
public class OfflineEvaluationController {

    private final String reportFile;

    public OfflineEvaluationController(@Value("${ragent.eval.report.file:}") String reportFile) {
        this.reportFile = reportFile;
    }

    @GetMapping(value = "/admin/evaluation/report", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Resource> report() {
        StpUtil.checkRole("admin");
        if (reportFile.isBlank()) {
            return ResponseEntity.noContent().build();
        }
        Resource report = new FileSystemResource(reportFile);
        if (!report.isReadable()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(report);
    }
}
