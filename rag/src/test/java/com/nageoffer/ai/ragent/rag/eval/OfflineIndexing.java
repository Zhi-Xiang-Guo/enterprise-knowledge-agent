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
import com.nageoffer.ai.ragent.core.chunk.model.Chunk;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkBudget;
import com.nageoffer.ai.ragent.core.ingest.IndexingOptions;
import com.nageoffer.ai.ragent.core.ingest.IngestionSpec;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.prompt.DefaultContextFormatter;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ContextExpander;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ParentChildContextExpander;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.StoredChunkLookup;
import com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor.RerankPostProcessor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.nageoffer.ai.ragent.rag.eval.OfflineKeywordIndex.COLLECTION;

/** Adapter for the checked-out parent/child branch. */
final class OfflineIndexing {
    static void index(OfflineRetrievalTest.Source doc, String mode, List<Block> blocks, ChunkingService chunker,
                      Map<String, KnowledgeChunkDO> rows) {
        var options = new IndexingOptions(mode, 2048, 384, 64);
        var batch = chunker.chunkForIngestion(blocks, new IngestionSpec(3, null, new ChunkBudget(512, 64, 8), options));
        if (batch.searchable().isEmpty()) throw new IllegalArgumentException("No chunks for " + doc.id());
        // Stabilize generated IDs across runs while preserving actual parent references.
        var parentIds = new LinkedHashMap<String, String>();
        for (Chunk parent : batch.parents()) {
            String id = doc.id() + "/p" + parent.index();
            parentIds.put(parent.chunkId(), id);
            rows.put(id, row(doc.id(), id, parent.index(), parent.content(), parent.embeddingText(), "PARENT", null));
        }
        for (Chunk chunk : batch.searchable()) {
            String id = doc.id() + "/c" + chunk.index();
            String parent = parentIds.get(chunk.metadata().extras().get("parent_id"));
            if (options.advanced() && parent == null) throw new IllegalStateException("Missing parent for " + id);
            rows.put(id, row(doc.id(), id, chunk.index(), chunk.content(), chunk.embeddingText(),
                    parent == null ? "STANDARD" : "CHILD", parent));
        }
    }

    private static KnowledgeChunkDO row(String doc, String id, int index, String body, String searchText,
                                 String type, String parent) {
        return KnowledgeChunkDO.builder().id(id).docId(doc).kbId(COLLECTION).chunkIndex(index).enabled(1)
                .content(body).embeddingText(searchText).chunkType(type).parentId(parent).build();
    }

    static RerankPostProcessor reranker(OfflineKeywordIndex index, RAGConfigProperties flags,
                                          SearchChannelProperties props) {
        return new RerankPostProcessor(index::rerank, flags, props);
    }

    static DefaultContextFormatter formatter(PromptTemplateLoader templates, SearchChannelProperties props) {
        return new DefaultContextFormatter(templates, props);
    }

    static String spec() {
        return null; // Parent expansion reads the stored parent ID directly.
    }

    static ContextExpander expander(StoredChunkLookup lookup, KnowledgeChunkMapper mapper, Map<String, KnowledgeChunkDO> rows) {
        return new ParentChildContextExpander(lookup, mapper);
    }
}
