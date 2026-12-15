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

package com.nageoffer.ai.ragent.rag.core.retrieval;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.config.ThreadPoolExecutorConfig;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.*;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class RetrievalSaturationTest {
    @Test
    void saturatedProductionPoolMustNotRunSearchOnCaller() throws Exception {
        Executor executor = new ThreadPoolExecutorConfig().ragRetrievalExecutor();
        ThreadPoolExecutor pool = (ThreadPoolExecutor) TtlExecutors.unwrap(executor);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        CountDownLatch occupied = new CountDownLatch(pool.getMaximumPoolSize());
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger searches = new AtomicInteger();
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
                executor.execute(() -> { occupied.countDown(); await(release); });
            }
            assertTrue(occupied.await(5, TimeUnit.SECONDS));
            SearchChannel blocked = channel("slow", SearchChannelType.VECTOR, () -> {
                searches.incrementAndGet(); await(release);
            });
            Future<KnowledgeRetrievalResult> future = caller.submit(() -> retrieve(executor, List.of(blocked)));
            assertTrue(future.get(1, TimeUnit.SECONDS).chunks().isEmpty());
            assertEquals(0, searches.get(), "饱和时不得在请求线程中执行检索");
        } finally {
            release.countDown(); caller.shutdown(); pool.shutdown();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectedChannelMustNotDiscardAnotherChannelsResult() {
        AtomicInteger submissions = new AtomicInteger();
        Executor rejectFirst = task -> {
            if (submissions.getAndIncrement() == 0) throw new RejectedExecutionException("full");
            task.run();
        };
        SearchChannel rejected = channel("rejected", SearchChannelType.VECTOR, () -> fail("rejected task ran"));
        SearchChannel fast = channel("fast", SearchChannelType.KEYWORD, () -> {});
        KnowledgeRetrievalResult result = retrieve(rejectFirst, List.of(rejected, fast));
        assertEquals(List.of("fast"), result.chunks().stream().map(RetrievedChunk::getId).toList());
    }

    @Test
    void shutdownPoolMustRejectInsteadOfSilentlyDroppingTasks() {
        Executor executor = new ThreadPoolExecutorConfig().ragRetrievalExecutor();
        ThreadPoolExecutor pool = (ThreadPoolExecutor) TtlExecutors.unwrap(executor);
        pool.shutdown();
        assertThrows(RejectedExecutionException.class,
                () -> executor.execute(() -> fail("shutdown task ran")));
    }

    private static KnowledgeRetrievalResult retrieve(Executor executor, List<SearchChannel> channels) {
        return retrieve(executor, channels, 100);
    }

    private static KnowledgeRetrievalResult retrieve(Executor executor, List<SearchChannel> channels, long timeout) {
        SearchChannelProperties properties = new SearchChannelProperties();
        properties.getChannels().setTimeoutMs(timeout);
        RetrievalScopeResolver resolver = mock(RetrievalScopeResolver.class);
        when(resolver.resolve(anyList())).thenReturn(RetrievalScope.global(0.3, List.of("kb")));
        return new MultiChannelRetrievalEngine(channels, List.of(), resolver, executor, properties)
                .retrieveKnowledgeChannels(new SubQuestionIntent("test", List.of()), RetrievalBudget.uniform(10));
    }

    private static SearchChannel channel(String id, SearchChannelType type, Runnable task) {
        return new SearchChannel() {
            public String getName() { return id; }
            public SearchChannelType getType() { return type; }
            public boolean isEnabled(SearchContext context) { return true; }
            public SearchChannelResult search(SearchContext context) {
                task.run();
                return SearchChannelResult.builder().channelType(type).channelName(id)
                        .chunks(List.of(RetrievedChunk.builder().id(id).text(id).score(1F).build())).build();
            }
        };
    }

    private static void await(CountDownLatch release) {
        try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
}
