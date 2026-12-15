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
import com.nageoffer.ai.ragent.core.chunk.ChunkingService;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkBudget;
import com.nageoffer.ai.ragent.core.ingest.IndexingOptions;
import com.nageoffer.ai.ragent.core.ingest.IngestionSpec;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.support.IngestionSpecCodec;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ContextExpander;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.SentenceWindowContextExpander;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.StoredChunkLookup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.nageoffer.ai.ragent.rag.eval.OfflineKeywordIndex.COLLECTION;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.when;

/** Compiled only against the separate sentence-window snapshot. */
final class OfflineIndexing {
    private static final IngestionSpec SPEC = new IngestionSpec(3, null, new ChunkBudget(512, 64, 8),
            new IndexingOptions("SENTENCE_WINDOW", 2, 384));
    private static final IngestionSpecCodec CODEC = new IngestionSpecCodec(new ObjectMapper());

    static void index(OfflineRetrievalTest.Source doc, String mode, List<Block> blocks, ChunkingService chunker,
                      Map<String, KnowledgeChunkDO> rows) {
        if (!SPEC.indexing().mode().equals(mode)) throw new IllegalArgumentException(mode);
        var batch = chunker.chunkForIngestion(blocks, SPEC);
        if (batch.isEmpty()) throw new IllegalArgumentException("No sentences for " + doc.id());
        var sections = new LinkedHashMap<Object, String>();
        for (var chunk : batch) {
            String id = doc.id() + "/s" + chunk.index();
            String section = sections.computeIfAbsent(chunk.metadata().extras().get("section_id"),
                    key -> doc.id() + "/section" + sections.size());
            rows.put(id, KnowledgeChunkDO.builder().id(id).docId(doc.id()).kbId(COLLECTION).chunkType("SENTENCE")
                    .enabled(1).chunkIndex(chunk.index()).sectionId(section)
                    .content(chunk.content()).embeddingText(chunk.embeddingText()).build());
        }
    }

    static String spec() {
        return CODEC.write(SPEC);
    }

    static ContextExpander expander(StoredChunkLookup lookup, KnowledgeChunkMapper mapper, Map<String, KnowledgeChunkDO> rows) {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), ""),
                KnowledgeChunkDO.class);
        // The expander itself checks document, KB, section and window bounds on this superset.
        when(mapper.selectList(any())).thenReturn(List.copyOf(rows.values()));
        return new SentenceWindowContextExpander(lookup, mapper, CODEC);
    }
}
