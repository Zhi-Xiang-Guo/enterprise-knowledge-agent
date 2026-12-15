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
import com.nageoffer.ai.ragent.core.chunk.blockaware.*;
import com.nageoffer.ai.ragent.core.parser.MarkdownDocumentParser;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.retrieval.MultiChannelRetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.KbCollectionProvider;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.KeywordSearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.RetrievalScopeResolver;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.ContextExpander;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.StoredChunkLookup;
import com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor.DeduplicationPostProcessor;
import com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor.FusionPostProcessor;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static com.nageoffer.ai.ragent.rag.eval.OfflineKeywordIndex.COLLECTION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Opt-in file bridge for resources/regression/offline-evaluation. Each input line is an
 * independent search scope, with only documents and questions. No labels enter retrieval.
 */
@EnabledIfSystemProperty(named = "offline.eval.dir", matches = ".+")
class OfflineRetrievalTest {
    record Source(String id, String title, String text) {}
    record Query(String id, String question) {}
    record Scope(String mode, int topK, boolean rerank, List<Source> documents, List<Query> queries) {}

    private final ObjectMapper json = new ObjectMapper();
    private final MarkdownDocumentParser parser = new MarkdownDocumentParser();
    private final ChunkingService chunker = new ChunkingService(new BlockAwareChunkerDispatcher(
            new HeadingHandler(), new ChunkPacker(), List.of(new HeadingChunker(), new ParagraphChunker(),
            new TableChunker(), new HtmlTableChunker(), new ImageChunker(), new CodeChunker(), new ListChunker())));

    @Test
    void exportSnapshots() throws Exception {
        Path dir = Path.of(System.getProperty("offline.eval.dir"));
        try (var input = Files.newBufferedReader(dir.resolve("scopes.jsonl"));
             var output = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(
                     Files.newOutputStream(dir.resolve("responses.jsonl.gz"), StandardOpenOption.CREATE_NEW)), UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                runScope(json.readValue(line, Scope.class), output, null, 0);
            }
        }
    }

    void runScope(Scope scope, BufferedWriter output, String embeddingModel, int port) throws Exception {
        var rows = new LinkedHashMap<String, KnowledgeChunkDO>();
        var windows = new OfflineWindows();
        boolean markdown = !"DOCUMENT".equals(scope.mode());
        for (Source doc : scope.documents()) {
            if (markdown) {
                var blocks = parser.parseStructured(doc.text().getBytes(UTF_8), "text/markdown", Map.of()).blocks();
                if ("SENTENCE_WINDOW".equals(scope.mode())) windows.index(doc.id(), blocks, chunker, rows);
                else OfflineIndexing.index(doc, "PARENT_CHILD_DOC3".equals(scope.mode()) ? "PARENT_CHILD" : scope.mode(),
                        blocks, chunker, rows);
            } else {
                // BEIR scores documents. A QA paragraph is also one indivisible retrieval unit.
                String text = doc.title().isBlank() ? doc.text() : doc.title() + "\n" + doc.text();
                rows.put(doc.id(), KnowledgeChunkDO.builder().id(doc.id()).docId(doc.id()).kbId(COLLECTION)
                        .chunkIndex(0).content(text).embeddingText(text).enabled(1).build());
            }
        }
        long parents = rows.values().stream().filter(c -> "PARENT".equals(c.getChunkType())).count();
        try (var index = new OfflineKeywordIndex(rows, markdown)) {
            var dense = embeddingModel == null ? null : new OfflineDenseChannel(rows, embeddingModel, port);
            var engine = engine(scope, index, rows, windows, dense);
            for (Query query : scope.queries()) {
                index.beginQuery();
                long start = System.nanoTime();
                var result = engine.retrieve(List.of(new SubQuestionIntent(query.question(), List.of())), true);
                var response = EvalResponse.builder().finalContext(result.getKbContext())
                        .contextUnits(result.getContextUnits()).subQuestionResults(result.getSubQuestionResults())
                        .hasKb(result.hasKb()).latencyMs((System.nanoTime() - start) / 1_000_000).build();
                output.write(json.writeValueAsString(Map.of("id", query.id(), "response", response,
                        "verifiedEmpty", index.verifiedEmpty(), "searchable", rows.size() - parents, "parents", parents)));
                output.newLine();
            }
        }
    }

    private RetrievalEngine engine(Scope scope, OfflineKeywordIndex index, Map<String, KnowledgeChunkDO> rows,
                                   OfflineWindows windows, SearchChannel dense) {
        var props = new SearchChannelProperties();
        props.setDefaultTopK(scope.topK());
        props.setRecallBudget(20);
        props.getChannels().getKeyword().setEnabled(true);
        props.getFusion().setRerankCandidateLimit(scope.rerank() ? 20 : scope.topK());
        var flags = new RAGConfigProperties();
        flags.setRerankEnabled(scope.rerank());
        var collections = mock(KbCollectionProvider.class);
        when(collections.listActiveCollections()).thenReturn(List.of(COLLECTION));
        var channel = new KeywordSearchChannel(index, props, Runnable::run);
        List<SearchChannel> channels = dense == null ? List.of(channel) : List.of(channel, dense);
        var multi = new MultiChannelRetrievalEngine(channels, List.of(
                new DeduplicationPostProcessor(), new FusionPostProcessor(props),
                OfflineIndexing.reranker(index, flags, props)),
                new RetrievalScopeResolver(props, collections), Runnable::run, props);
        var templates = new PromptTemplateLoader(new DefaultResourceLoader());
        List<ContextExpander> expanders = switch (scope.mode()) {
            case "PARENT_CHILD" -> List.of(expander(rows));
            case "PARENT_CHILD_DOC3" -> List.of(limitDocuments(expander(rows), 3));
            case "SENTENCE_WINDOW" -> List.of(windows);
            default -> List.of();
        };
        return new RetrievalEngine(props, OfflineIndexing.formatter(templates, props), templates, multi, Runnable::run, expanders);
    }

    // Keep every high-ranking child from the first N distinct source documents, even nonadjacent hits.
    static ContextExpander limitDocuments(ContextExpander delegate, int count) {
        return hits -> {
            var allowed = hits.stream().map(h -> h.getDocId()).distinct().limit(count)
                    .collect(java.util.stream.Collectors.toSet());
            return delegate.expand(hits.stream().filter(h -> allowed.contains(h.getDocId())).toList());
        };
    }

    // Only the persistence boundary is stubbed. Validation, expansion and budget trimming run as usual.
    private ContextExpander expander(Map<String, KnowledgeChunkDO> rows) {
        var chunks = mock(KnowledgeChunkMapper.class);
        var docs = mock(KnowledgeDocumentMapper.class);
        var bases = mock(KnowledgeBaseMapper.class);
        when(chunks.selectByIds(any())).thenAnswer(call ->
                call.<Collection<String>>getArgument(0).stream().map(rows::get).toList());
        when(docs.selectByIds(any())).thenAnswer(call -> call.<Collection<String>>getArgument(0).stream()
                .map(id -> KnowledgeDocumentDO.builder().id(id).kbId(COLLECTION).enabled(1).docName(id)
                        .ingestionSpec(OfflineIndexing.spec()).build()).toList());
        when(bases.selectByIds(any())).thenReturn(List.of(
                KnowledgeBaseDO.builder().id(COLLECTION).collectionName(COLLECTION).build()));
        return OfflineIndexing.expander(new StoredChunkLookup(chunks, docs, bases), chunks, rows);
    }
}
