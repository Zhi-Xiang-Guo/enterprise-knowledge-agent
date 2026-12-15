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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nageoffer.ai.ragent.rag.eval.OfflineRetrievalTest.Source;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.api.ReadSupport;
import org.apache.parquet.hadoop.example.GroupReadSupport;
import org.apache.parquet.io.LocalInputFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;

import static com.nageoffer.ai.ragent.rag.eval.JavaDataset.check;

/** Read only local files with the pinned BEIR and HotpotQA schemas. No cluster or external process. */
final class JavaDatasetParquet {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private JavaDatasetParquet() {}

    private static ParquetReader<Group> reader(Path file) throws IOException {
        return new ParquetReader.Builder<Group>(new LocalInputFile(file), new PlainParquetConfiguration()) {
            @Override
            protected ReadSupport<Group> getReadSupport() {
                return new GroupReadSupport();
            }
        }.build();
    }

    static void nfCorpus(Path folder, List<Source> corpus, List<JsonNode> cases) throws IOException {
        try (var input = reader(folder.resolve("nfcorpus-corpus.parquet"))) {
            Group row;
            while ((row = input.read()) != null) {
                corpus.add(new Source(row.getString("_id", 0), row.getString("title", 0), row.getString("text", 0)));
            }
        }
        Map<String, String> queries = new HashMap<>();
        try (var input = reader(folder.resolve("nfcorpus-queries.parquet"))) {
            Group row;
            while ((row = input.read()) != null) {
                String id = row.getString("_id", 0);
                check(queries.put(id, row.getString("text", 0)) == null, "Duplicate query ID: " + id);
            }
        }
        Map<String, ObjectNode> judgments = new TreeMap<>();
        try (var input = Files.newBufferedReader(folder.resolve("nfcorpus-test.tsv"))) {
            check("query-id\tcorpus-id\tscore".equals(input.readLine()), "Invalid NFCorpus header");
            String line;
            while ((line = input.readLine()) != null) {
                String[] fields = line.split("\t", -1);
                check(fields.length == 3 && queries.containsKey(fields[0]), "Invalid NFCorpus judgment: " + line);
                ObjectNode rels = judgments.computeIfAbsent(fields[0], ignored -> JSON.objectNode());
                check(!rels.has(fields[1]), "Duplicate NFCorpus judgment: " + line);
                rels.put(fields[1], Integer.parseInt(fields[2]));
            }
        }
        judgments.forEach((id, rels) -> cases.add(JSON.objectNode().put("id", id)
                .put("question", queries.get(id)).set("qrels", rels)));
    }

    static void hotpot(Path folder, Map<String, List<Source>> paragraphs, List<JsonNode> cases) throws IOException {
        // Preserve the hash order across the entire dev set, retaining only the first 100 rows.
        TreeMap<String, Group> selected = new TreeMap<>();
        try (var input = reader(folder.resolve("hotpot-dev-distractor.parquet"))) {
            Group row;
            while ((row = input.read()) != null) {
                String order = JavaDataset.hash("evidence-rag-hotpotqa-v1/" + row.getString("id", 0));
                selected.put(order, row);
                if (selected.size() > 100) selected.pollLastEntry();
            }
        }
        for (Group row : selected.values()) {
            String id = row.getString("id", 0);
            ObjectNode item = JSON.objectNode().put("id", id).put("question", row.getString("question", 0))
                    .put("split", row.getString("type", 0)).put("answer", row.getString("answer", 0));
            ObjectNode sources = item.putObject("sources");
            List<Source> docs = new ArrayList<>();
            Set<String> unique = new HashSet<>();
            Group context = row.getGroup("context", 0);
            Group titles = context.getGroup("title", 0);
            Group sentences = context.getGroup("sentences", 0);
            check(size(titles) == 10 && size(sentences) == 10, "Invalid HotpotQA candidate set: " + id);
            for (int i = 0; i < size(titles); i++) {
                String title = element(titles, i);
                check(unique.add(title), "Repeated HotpotQA title: " + id);
                String key = "D" + i;
                var texts = sources.putObject(key).put("title", title).putArray("sentences");
                Group paragraph = sentences.getGroup("list", i).getGroup("element", 0);
                StringJoiner body = new StringJoiner("\n");
                for (int j = 0; j < size(paragraph); j++) {
                    String sentence = element(paragraph, j);
                    texts.add(sentence);
                    if (!sentence.isBlank()) body.add("[" + key + "." + j + "] " + sentence.strip());
                }
                docs.add(new Source(key, title, body.toString()));
            }
            Group facts = row.getGroup("supporting_facts", 0);
            Group names = facts.getGroup("title", 0);
            Group indices = facts.getGroup("sent_id", 0);
            check(size(names) == size(indices), "Invalid HotpotQA facts: " + id);
            var supporting = item.putArray("supporting_facts");
            for (int i = 0; i < size(names); i++) {
                supporting.addArray().add(element(names, i)).add(indices.getGroup("list", i).getInteger("element", 0));
            }
            paragraphs.put(id, List.copyOf(docs));
            cases.add(item);
        }
    }

    private static String element(Group list, int index) {
        return list.getGroup("list", index).getString("element", 0);
    }

    private static int size(Group list) {
        return list.getFieldRepetitionCount("list");
    }
}
