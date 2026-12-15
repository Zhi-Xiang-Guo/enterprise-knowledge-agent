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

package com.nageoffer.ai.ragent.agent.tool;

import java.util.Set;

/** 使用服务端 RuntimeContext 的用户 ID；搜索、披露、执行复用同一规则。 */
public record ToolAccessPolicy(Set<String> allowedUserIds, boolean forwardUserIdentity) {
    public static final ToolAccessPolicy PUBLIC = new ToolAccessPolicy(Set.of());

    public ToolAccessPolicy(Set<String> allowedUserIds) { this(allowedUserIds, true); }

    public ToolAccessPolicy {
        // 版本哈希会序列化该集合，必须跨 JVM、跨配置顺序保持稳定。
        allowedUserIds = java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(allowedUserIds));
    }

    public boolean allows(String userId) {
        return allowedUserIds.isEmpty() || userId != null && allowedUserIds.contains(userId);
    }
}
