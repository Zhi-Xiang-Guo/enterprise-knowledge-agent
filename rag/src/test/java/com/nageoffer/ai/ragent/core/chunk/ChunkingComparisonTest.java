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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.core.chunk.model.*;
import com.nageoffer.ai.ragent.core.ingest.IndexingOptions;
import com.nageoffer.ai.ragent.core.ingest.IngestionSpec;
import com.nageoffer.ai.ragent.core.parser.MarkdownDocumentParser;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.knowledge.dao.entity.*;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.rag.core.retrieval.context.*;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.QueryBuilder;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** No network, model, or database. Compare identical rankings with and without expansion. */
class ChunkingComparisonTest {
    private static final Path ROOT = Path.of("../resources/regression/indexing-evaluation");
    private static final int K = 10;
    private final List<String> traces = new ArrayList<>(List.of(
            "split,id,arm,budget,docRank,firstEvidenceRank,covered,strictCovered,required,chars,searchable,parents,indexChars,ranking"));

    @Test void compare() throws Exception {
        for (String fixture : List.of("dataset.json", "stress-dataset.json")) {
            var data = new ObjectMapper().readTree(ROOT.resolve(fixture).toFile());
            for (String mode : List.of("STANDARD", "PARENT_CHILD", "OUTLINE", "CONTEXTUAL_PARENT_CHILD")) {
                var corpus = ingest(data, mode);
                evaluate(data, corpus, mode);
            }
        }
        Files.write(Path.of("target/chunking-comparison.csv"), traces);
    }

    record Corpus(List<Chunk> chunks, Map<String, KnowledgeChunkDO> rows) {
        ContextExpander expander() {
            var lookup = mock(StoredChunkLookup.class);
            var mapper = mock(KnowledgeChunkMapper.class);
            when(lookup.valid(any())).thenAnswer(call -> call.<List<RetrievedChunk>>getArgument(0).stream()
                    .map(hit -> new StoredChunkLookup.Hit(hit, rows.get(hit.getId()), null)).toList());
            when(mapper.selectByIds(any())).thenAnswer(call ->
                    call.<List<String>>getArgument(0).stream().map(rows::get).toList());
            return new ParentChildContextExpander(lookup, mapper);
        }
    }

    private Corpus ingest(JsonNode data, String mode) throws Exception {
        var chunks = new ArrayList<Chunk>();
        var rows = new HashMap<String, KnowledgeChunkDO>();
        var spec = new IngestionSpec(IngestionSpec.CURRENT_VERSION, null, new ChunkBudget(512, 64, 8),
                mode.equals("OUTLINE") ? new IndexingOptions("CONTEXTUAL_PARENT_CHILD", 2048, 384, 64, 0)
                        : new IndexingOptions(mode, 2048, 384, 64));
        var service = AdvancedIndexingTest.service();
        for (var doc : data.get("documents")) {
            byte[] bytes = Files.readAllBytes(ROOT.resolve(doc.get("path").asText()));
            assertEquals(doc.get("sha256").asText(), HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes)));
            var blocks = new MarkdownDocumentParser().parseStructured(bytes, "text/markdown", Map.of()).blocks();
            var batch = service.chunkForIngestion(blocks, spec);
            chunks.addAll(batch.searchable());
            Stream.concat(batch.searchable().stream(), batch.parents().stream()).forEach(c -> {
                var m = c.metadata().extras();
                rows.put(c.chunkId(), KnowledgeChunkDO.builder().id(c.chunkId()).content(c.content())
                        .kbId("local").docId(doc.get("key").asText()).enabled(1).chunkIndex(c.index())
                        .chunkType((String) m.getOrDefault("chunk_type", "STANDARD"))
                        .parentId((String) m.get("parent_id")).build());
            });
        }
        return new Corpus(chunks, rows);
    }

    private void evaluate(JsonNode data, Corpus corpus, String mode) throws Exception {
        var expander = corpus.expander();
        int indexChars = corpus.chunks.stream().map(Chunk::keywordText).mapToInt(ChunkingComparisonTest::length).sum();
        try (var directory = new ByteBuffersDirectory(); var analyzer = new CJKAnalyzer()) {
            try (var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
                for (var chunk : corpus.chunks) {
                    var document = new Document();
                    document.add(new TextField("body", chunk.keywordText(), Field.Store.NO));
                    writer.addDocument(document);
                }
            }
            try (var reader = DirectoryReader.open(directory)) {
                var searcher = new IndexSearcher(reader);
                for (var item : data.get("cases")) {
                    if (!item.get("answerable").asBoolean()) continue;
                    var query = new QueryBuilder(analyzer).createBooleanQuery("body", item.get("question").asText());
                    List<RetrievedChunk> hits = new ArrayList<>();
                    for (var score : searcher.search(query, K).scoreDocs) {
                        var chunk = corpus.chunks.get(score.doc);
                        var row = corpus.rows.get(chunk.chunkId());
                        hits.add(RetrievedChunk.builder().id(row.getId()).collectionName("local")
                                .docId(row.getDocId()).chunkIndex(row.getChunkIndex()).text(row.getContent()).build());
                    }
                    for (int budget : List.of(2048, 8192)) {
                        if (!mode.equals("STANDARD")) {
                            score(item, corpus, mode + "_RAW", hits, List.of(), budget, indexChars);
                        }
                        score(item, corpus, mode, hits, List.of(expander), budget, indexChars);
                    }
                }
            }
        }
    }

    private void score(JsonNode item, Corpus corpus, String arm, List<RetrievedChunk> hits,
                       List<ContextExpander> expanders, int budget, int indexChars) {
        var result = ContextAssembly.assemble(hits, expanders, units -> units.stream()
                .map(RetrievedChunk::getText).collect(Collectors.joining("\n\n")), budget);
        assertTrue(length(result.text()) <= budget);
        int docRank = 0, evidenceRank = 0, covered = 0, strictCovered = 0;
        for (int i = 0; i < hits.size(); i++) {
            var hit = hits.get(i);
            if (docRank == 0 && item.get("qrels").path(hit.getDocId()).asInt() > 0) docRank = i + 1;
            for (var evidence : item.get("requiredEvidence")) {
                if (evidenceRank == 0 && contains(hit, evidence)) evidenceRank = i + 1;
            }
        }
        for (var evidence : item.get("requiredEvidence")) {
            if (result.units().stream().anyMatch(unit -> contains(unit.chunk(), evidence))) covered++;
            if (result.units().stream().map(ContextUnit::chunk)
                    .anyMatch(hit -> hit.getDocId().equals(evidence.get("docKey").asText())
                            && strict(hit.getText()).contains(strict(evidence.get("quote").asText())))) strictCovered++;
        }
        String ranking = hits.stream().map(h -> h.getDocId() + ":" + h.getChunkIndex()).collect(Collectors.joining("|"));
        traces.add(String.join(",", item.get("split").asText(), item.get("id").asText(), arm,
                "" + budget, "" + docRank, "" + evidenceRank, "" + covered, "" + strictCovered,
                "" + item.get("requiredEvidence").size(), "" + length(result.text()), "" + corpus.chunks.size(),
                "" + (corpus.rows.size() - corpus.chunks.size()), "" + indexChars, ranking));
    }

    private static boolean contains(RetrievedChunk hit, JsonNode evidence) {
        return hit.getDocId().equals(evidence.get("docKey").asText())
                && normalize(hit.getText()).contains(normalize(evidence.get("quote").asText()));
    }

    private static String strict(String text) {
        return text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static String normalize(String text) {
        // Markdown emphasis and list markers may disappear in parsing. Preserve numbers and units.
        return text.replaceAll("(?m)^\\s*[-*+]\\s+", "").replaceAll("[\\s*\\u0060]+", "").toLowerCase(Locale.ROOT);
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }
}
