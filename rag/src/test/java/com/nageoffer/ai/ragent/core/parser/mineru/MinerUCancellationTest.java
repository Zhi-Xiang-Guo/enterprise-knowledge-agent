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

package com.nageoffer.ai.ragent.core.parser.mineru;

import com.nageoffer.ai.ragent.core.parser.model.ParsedDocument;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.redisson.api.RPermitExpirableSemaphore;
import org.redisson.api.RedissonClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MinerUCancellationTest {
    private final MinerUClient client = mock(MinerUClient.class);
    private final MinerUPollingExecutor polling = mock(MinerUPollingExecutor.class);
    private final MinerUResultUnpacker unpacker = mock(MinerUResultUnpacker.class);
    private final RedissonClient redis = mock(RedissonClient.class);
    private final RPermitExpirableSemaphore semaphore = mock(RPermitExpirableSemaphore.class);

    private MinerUDocumentParser parser(CompletableFuture<MinerUStatus> future) throws Exception {
        when(redis.getPermitExpirableSemaphore(anyString())).thenReturn(semaphore);
        when(semaphore.tryAcquire(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn("permit");
        when(semaphore.tryRelease("permit")).thenReturn(true);
        when(client.requestUpload(any())).thenReturn(new BatchUploadTicket("batch", "http://unused.invalid/upload"));
        when(polling.submitAndAwait(eq("batch"), any())).thenReturn(future);
        return new MinerUDocumentParser(client, polling, unpacker, new MinerUProperties(), redis);
    }

    @Test
    void interruptedWaitCancelsPollingBeforeReleasingPermit() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CompletableFuture<MinerUStatus> future = new CompletableFuture<>() {
            @Override
            public MinerUStatus get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
                waiting.countDown(); return super.get(timeout, unit);
            }
        };
        MinerUDocumentParser parser = parser(future);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        AtomicReference<Boolean> cancelledAtRelease = new AtomicReference<>();
        when(semaphore.tryRelease("permit")).thenAnswer(i -> { cancelledAtRelease.set(future.isCancelled()); return true; });
        Thread thread = new Thread(() -> {
            try { parser.parseStructured(new byte[]{1}, "application/pdf", Map.of()); }
            catch (Throwable e) { failure.set(e); interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        try {
            thread.start(); assertTrue(waiting.await(5, TimeUnit.SECONDS));
            thread.interrupt(); thread.join(2000);
            assertFalse(thread.isAlive());
            assertInstanceOf(ServiceException.class, failure.get());
            assertEquals(Boolean.TRUE, interrupted.get());
            assertTrue(future.isCancelled(), "调用方退出后必须停止后续轮询");
            assertEquals(Boolean.TRUE, cancelledAtRelease.get(), "释放许可前先清理轮询");
            verify(client, never()).downloadZip(anyString());
        } finally { thread.interrupt(); thread.join(2000); future.cancel(false); }
    }

    @Test
    void outerWaitTimeoutCancelsPolling() throws Exception {
        CompletableFuture<MinerUStatus> future = new CompletableFuture<>() {
            @Override public MinerUStatus get(long timeout, TimeUnit unit) throws TimeoutException {
                throw new TimeoutException("simulated outer wait timeout");
            }
        };
        MinerUDocumentParser parser = parser(future);
        assertThrows(ServiceException.class, () -> parser.parseStructured(new byte[]{1}, "application/pdf", Map.of()));
        assertTrue(future.isCancelled());
        verify(semaphore).tryRelease("permit");
        verify(client, never()).downloadZip(anyString());
    }

    @Test
    void completedResultStillDownloadsAndUnpacks() throws Exception {
        CompletableFuture<MinerUStatus> future = CompletableFuture.completedFuture(
                new MinerUStatus(MinerUTaskState.DONE, "http://unused.invalid/result", null));
        MinerUDocumentParser parser = parser(future);
        byte[] zip = {1};
        when(client.downloadZip(anyString())).thenReturn(zip);
        when(unpacker.unpack(eq(zip), anyString(), anyString())).thenReturn(ParsedDocument.of(List.of(), Map.of()));
        ParsedDocument result = parser.parseStructured(new byte[]{1}, "application/pdf", Map.of());
        assertEquals("batch", result.metadata().get(MinerUDocumentParser.META_BATCH_ID));
        assertFalse(future.isCancelled());
        verify(semaphore).tryRelease("permit");
        verify(client).downloadZip("http://unused.invalid/result");
    }
}
