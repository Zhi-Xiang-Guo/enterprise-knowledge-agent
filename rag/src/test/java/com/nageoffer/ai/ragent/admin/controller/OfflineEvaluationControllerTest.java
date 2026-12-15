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

import cn.dev33.satoken.exception.NotRoleException;
import cn.dev33.satoken.stp.StpLogic;
import cn.dev33.satoken.stp.StpUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@Isolated("StpUtil delegates to a process-wide StpLogic")
class OfflineEvaluationControllerTest {

    private final StpLogic auth = mock(StpLogic.class);
    private final StpLogic previous = StpUtil.getStpLogic();

    @BeforeEach
    void installAuth() {
        when(auth.getLoginType()).thenReturn(previous.getLoginType());
        StpUtil.setStpLogic(auth);
    }

    @AfterEach
    void restoreAuth() {
        StpUtil.setStpLogic(previous);
    }

    @Test
    void checksAdminRoleBeforeReadingReport(@TempDir Path temp) {
        doThrow(new NotRoleException("admin")).when(auth).checkRole("admin");
        var controller = new OfflineEvaluationController(temp.resolve("report.json").toString());
        assertThrows(NotRoleException.class, controller::report);
    }

    @Test
    void returnsNoContentOnlyForUnconfiguredReport(@TempDir Path temp) {
        assertEquals(HttpStatus.NO_CONTENT, new OfflineEvaluationController("").report().getStatusCode());
        var missing = new OfflineEvaluationController(temp.resolve("missing.json").toString());
        assertEquals(HttpStatus.NOT_FOUND, missing.report().getStatusCode());
    }

    @Test
    void servesOnlyTheConfiguredFileWithoutCaching(@TempDir Path temp) throws IOException {
        Path file = Files.writeString(temp.resolve("report.json"), "{}");
        var report = new OfflineEvaluationController(file.toString()).report();
        verify(auth).checkRole("admin");
        assertEquals(HttpStatus.OK, report.getStatusCode());
        assertEquals("no-store", report.getHeaders().getCacheControl());
        assertEquals(file.toFile(), report.getBody().getFile());
    }
}
