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

import com.nageoffer.ai.ragent.core.chunk.blockaware.BlockAwareChunkerDispatcher;
import com.nageoffer.ai.ragent.core.chunk.model.Chunk;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkAssembler;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkBudget;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkDraft;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkMetadata;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkRole;
import com.nageoffer.ai.ragent.core.chunk.model.IngestionChunks;
import com.nageoffer.ai.ragent.core.chunk.text.TextSplitter;
import com.nageoffer.ai.ragent.core.ingest.IngestionSpec;
import com.nageoffer.ai.ragent.core.parser.BlockTextRenderer;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 分块入口：解析产出的 Block 列表 → 成品块
 * <p>
 * 标准模式按预算整篇或按 Block 分发。高级模式先按章节打包，再切子块。
 */
@Service
@RequiredArgsConstructor
public class ChunkingService {

    private final BlockAwareChunkerDispatcher blockAwareChunkerDispatcher;

    /**
     * 切分为块列表，序号从 0 单调递增，无可切内容时返回空列表
     *
     * @param budget 分块预算，整文档模式由 {@link ChunkBudget#isWholeDocument()} 表达
     */
    public List<Chunk> chunk(List<Block> blocks, ChunkBudget budget) {
        if (budget.isWholeDocument()) {
            return wholeDocument(blocks);
        }
        return blockAwareChunkerDispatcher.dispatch(blocks, budget);
    }

    public IngestionChunks chunkForIngestion(
            List<Block> blocks, IngestionSpec spec) {
        var options = spec.indexing();
        if (!options.advanced()) return new IngestionChunks(
                chunk(blocks, spec.budget()), List.of());
        List<Chunk> parents = new ArrayList<>();
        List<Chunk> children = new ArrayList<>();
        // Reuse the existing structure-aware dispatcher for parent section boundaries.
        for (Chunk source : blockAwareChunkerDispatcher.dispatch(blocks, new ChunkBudget(options.parentMaxChars(), 0,
                spec.budget().rowsPerChunk(), 1), true)) {
            String body = TextSplitter.normalize(source.content());
            if (body.lines().filter(line -> !line.isBlank()).allMatch(line -> line.strip().matches("#{1,6}\\s+.*")))
                continue; // Ancestor-only headings remain in descendant outline metadata.

            if (options.storeParents()) {
                parents.add(ChunkAssembler.assemble(source.chunkId(), parents.size(), ChunkDraft.of(body,
                        source.metadata().withExtras(Map.of("chunk_type", "PARENT")))));
            }
            ChunkRole role = options.contextual()
                    ? (options.storeParents() ? ChunkRole.CONTEXT_CHILD : ChunkRole.CONTEXTUAL)
                    : ChunkRole.CHILD;
            var metadata = source.metadata().withExtras(options.storeParents()
                    ? Map.of("chunk_type", role.name(), "parent_id", source.chunkId())
                    : Map.of("chunk_type", role.name()));
            SectionContext context = options.contextual() && options.contextCueChars() > 0
                    ? SectionContext.from(body) : null;
            for (String text : TextSplitter.split(body, options.childMaxChars(), options.childOverlapChars())) {
                String indexBody = context == null ? null : context.enrich(text, options.contextCueChars());
                children.add(ChunkAssembler.assemble(children.size(), ChunkDraft.of(text, indexBody, metadata)));
            }
        }
        return new IngestionChunks(children, parents);
    }

    private List<Chunk> wholeDocument(List<Block> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        String whole = BlockTextRenderer.render(blocks);
        if (!StringUtils.hasText(whole)) {
            return List.of();
        }
        ChunkMetadata metadata = ChunkMetadata.builder()
                .provenance(blocks.get(0).provenance())
                .build();
        return List.of(ChunkAssembler.assemble(0, ChunkDraft.of(whole, metadata)));
    }
}
