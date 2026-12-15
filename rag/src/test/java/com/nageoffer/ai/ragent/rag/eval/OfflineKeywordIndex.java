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

import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.rag.core.keyword.KeywordRetrieverService;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.ByteBuffersDirectory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One isolated scope per index. No query labels, ES connection or external model. */
final class OfflineKeywordIndex implements KeywordRetrieverService, AutoCloseable {
    static final String COLLECTION = "offline";
    private final ByteBuffersDirectory directory = new ByteBuffersDirectory();
    private final Analyzer analyzer;
    private final Map<String, KnowledgeChunkDO> rows;
    private final IndexSearcher searcher;
    private boolean verifiedEmpty;

    OfflineKeywordIndex(Map<String, KnowledgeChunkDO> rows, boolean chinese) throws IOException {
        this.rows = rows;
        analyzer = chinese ? new CJKAnalyzer() : new EnglishAnalyzer();
        try (var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
            for (var row : rows.values()) {
                if ("PARENT".equals(row.getChunkType())) continue;
                var doc = new Document();
                doc.add(new StoredField("id", row.getId()));
                doc.add(new TextField("body", row.getEmbeddingText(), Field.Store.NO));
                writer.addDocument(doc);
            }
        }
        searcher = new IndexSearcher(DirectoryReader.open(directory));
    }

    private Set<String> terms(String text) {
        try (var stream = analyzer.tokenStream("body", text)) {
            Set<String> result = new LinkedHashSet<>();
            var token = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) result.add(token.toString());
            stream.end();
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public List<RetrievedChunk> search(String question, List<String> collections, int topK) {
        if (!collections.equals(List.of(COLLECTION))) throw new IllegalArgumentException("Unexpected scope");
        var query = new BooleanQuery.Builder();
        for (String word : terms(question)) {
            query.add(new TermQuery(new Term("body", word)), BooleanClause.Occur.SHOULD);
        }
        try {
            var found = new ArrayList<RetrievedChunk>();
            var fields = searcher.storedFields();
            for (var hit : searcher.search(query.build(), topK).scoreDocs) {
                var row = rows.get(fields.document(hit.doc).get("id"));
                found.add(RetrievedChunk.builder().collectionName(COLLECTION).docId(row.getDocId())
                        .id(row.getId()).chunkIndex(row.getChunkIndex()).text(row.getContent())
                        .score(hit.score).build());
            }
            verifiedEmpty = found.isEmpty();
            return found;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Single-threaded harness. A caught channel exception must never look like a confirmed zero-hit query.
    void beginQuery() { verifiedEmpty = false; }
    boolean verifiedEmpty() { return verifiedEmpty; }

    /** Optional deterministic lexical rescoring, independent of judgments. This is not a cross-encoder. */
    List<RetrievedChunk> rerank(String question, List<RetrievedChunk> candidates, int topK) {
        var query = terms(question);
        float best = candidates.get(0).getScore();
        return candidates.stream().map(hit -> {
            var matched = terms(hit.getText());
            matched.retainAll(query);
            float coverage = (float) matched.size() / Math.max(1, query.size());
            float score = 0.7f * hit.getScore() / best + 0.3f * coverage;
            return hit.toBuilder().rerankScore(score).build();
        }).sorted(Comparator.comparing(RetrievedChunk::getRerankScore).reversed()).limit(topK).toList();
    }

    @Override
    public void close() throws IOException {
        searcher.getIndexReader().close();
        directory.close();
        analyzer.close();
    }
}
