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

package com.nageoffer.ai.ragent.core.chunk;

import java.util.List;
import java.util.regex.Pattern;

/** Extract short topic cues once per parent. No generated text or query-dependent input. */
record SectionContext(List<String> cues) {
    private static final Pattern CLAUSE = Pattern.compile("[，。；！？,;!?]|\\.\\s");
    private static final int MAX_CUE = 32;

    static SectionContext from(String section) {
        return new SectionContext(section.lines().map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.startsWith("|"))
                .map(line -> CLAUSE.split(line, 2)[0].strip())
                .filter(cue -> !cue.isEmpty() && cue.codePointCount(0, cue.length()) <= MAX_CUE)
                .distinct().limit(8).toList());
    }

    String enrich(String child, int budget) {
        StringBuilder prefix = new StringBuilder();
        int remaining = budget;
        for (String cue : cues) {
            int cost = cue.codePointCount(0, cue.length()) + 1;
            if (cost <= remaining && !child.contains(cue)) {
                prefix.append(cue).append('\n');
                remaining -= cost;
            }
        }
        return prefix.append(child).toString();
    }
}
