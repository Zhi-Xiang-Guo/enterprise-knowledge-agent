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

import com.nageoffer.ai.ragent.core.chunk.ChunkingService;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ContextExpander;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ContextUnit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Test-only port of c99344c7. Scope-local IDs replace persistent section keys. */
final class OfflineWindows implements ContextExpander {
    private final Map<String, List<KnowledgeChunkDO>> bySection = new LinkedHashMap<>();
    private final Map<String, String> sectionOf = new LinkedHashMap<>();

    void index(String doc, List<Block> blocks, ChunkingService chunker, Map<String, KnowledgeChunkDO> rows) {
        var chunks = OfflineSentenceChunker.chunk(blocks, 384, chunker);
        if (chunks.isEmpty()) throw new IllegalArgumentException("Empty document " + doc);
        for (var chunk : chunks) {
            String id = doc + "/s" + chunk.index();
            String section = doc + "/" + chunk.metadata().extras().get("section_id");
            var row = KnowledgeChunkDO.builder().id(id).docId(doc).kbId(OfflineKeywordIndex.COLLECTION)
                    .chunkType("SENTENCE").enabled(1).chunkIndex(chunk.index())
                    .content(chunk.content()).embeddingText(chunk.embeddingText()).build();
            rows.put(id, row);
            bySection.computeIfAbsent(section, s -> new ArrayList<>()).add(row);
            sectionOf.put(id, section);
        }
    }

    private record Window(String section, int start, int end, List<RetrievedChunk> hits) {}

    public List<ContextUnit> expand(List<RetrievedChunk> hits) {
        var windows = new ArrayList<Window>();
        for (var hit : hits) {
            String section = sectionOf.get(hit.getId());
            int from = hit.getChunkIndex() - 2, to = hit.getChunkIndex() + 2;
            var sources = new ArrayList<RetrievedChunk>();
            // A hit can join two previously disjoint windows.
            for (var it = windows.iterator(); it.hasNext();) {
                var w = it.next();
                if (w.section.equals(section) && w.start <= to && from <= w.end) {
                    from = Math.min(from, w.start);
                    to = Math.max(to, w.end);
                    sources.addAll(w.hits);
                    it.remove();
                }
            }
            sources.add(hit);
            sources.sort(java.util.Comparator.comparingInt(hits::indexOf));
            windows.add(new Window(section, from, to, sources));
        }
        var units = new ArrayList<ContextUnit>();
        for (var w : windows) {
            var selected = bySection.get(w.section).stream()
                    .filter(r -> r.getChunkIndex() >= w.start && r.getChunkIndex() <= w.end).toList();
            int start = selected.get(0).getChunkIndex();
            var best = w.hits.get(0);
            var context = best.toBuilder().id("window:" + best.getDocId() + ":" + start).chunkIndex(start)
                    .text(selected.stream().map(KnowledgeChunkDO::getContent).collect(Collectors.joining("\n"))).build();
            units.add(new ContextUnit(context, w.hits.stream().map(RetrievedChunk::getId).toList(),
                    "EXPANDED_WINDOW", selected.get(0).getId(), start, selected.get(selected.size() - 1).getChunkIndex()));
        }
        return ContextUnit.orderByHits(units, hits);
    }
}
