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

import java.util.List;

/** 检索元数据与远端执行 Schema 分离，发布后不可变。 */
public record ToolSearchMetadata(String displayName, String description, String domain,
                                 List<String> aliases, List<String> tags, Boolean readOnly) {
    public static final ToolSearchMetadata EMPTY = new ToolSearchMetadata(null, null, null, List.of(), List.of(), null);

    public ToolSearchMetadata {
        aliases = List.copyOf(aliases);
        tags = List.copyOf(tags);
    }

    static ToolSearchMetadata from(AgentMcpProperties.ToolMetadata value) {
        return value == null ? EMPTY : new ToolSearchMetadata(value.getDisplayName(), value.getDescription(),
                value.getDomain(), value.getAliases(), value.getTags(), value.getReadOnly());
    }
}
