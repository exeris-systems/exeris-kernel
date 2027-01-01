/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.core.transport.TransportScopes;
import eu.exeris.kernel.core.transport.scheduler.DrainCoordinator;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpResponseBodyEncoderRegistry;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** A request head that arrives after the drain has sealed is neither served nor read further. */
@DisplayName("Community HTTP: a request whose head arrives after the drain sealed")
class CommunityHttpRefusedRearmTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    @AfterAll
    static void closeAllocator() {
        ALLOCATOR.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "GET /a HTTP/1.1\r\nHost: x\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\nhalf"
    })
    @DisplayName("the connection is left after the read that brought the head")
    void notServedAndNotReadFurther(String request) {
        DrainCoordinator coordinator = new DrainCoordinator();
        AtomicInteger handled = new AtomicInteger();
        CommunityHttpRequestProcessor processor = new CommunityHttpRequestProcessor(
                ALLOCATOR, HttpResponseBodyEncoderRegistry.empty(), HttpConfig.defaultServer());

        try (DrainCoordinator.StreamWork work = coordinator.registerStream()) {
            SealingStream stream = new SealingStream(coordinator, request);
            ScopedValue.where(TransportScopes.STREAM_WORK, work)
                    .run(() -> processor.process(stream, exchange -> handled.incrementAndGet()));

            assertThat(handled).as("requests served").hasValue(0);
            assertThat(stream.reads).as("reads of the stream").isEqualTo(1);
            assertThat(stream.written).as("bytes answered").isZero();
        }
    }

    /** Delivers one request, sealing the drain while the connection waits for it. */
    private static final class SealingStream implements TransportStream {

        private final DrainCoordinator coordinator;
        private final byte[] request;
        private int reads;
        private int written;

        private SealingStream(DrainCoordinator coordinator, String request) {
            this.coordinator = coordinator;
            this.request = request.getBytes(StandardCharsets.US_ASCII);
        }

        @Override
        public int read(MemorySegment target, int maxBytes) {
            if (++reads > 1) {
                return -1;
            }
            assertThat(coordinator.sealIfIdle()).as("the waiting connection is idle").isTrue();
            MemorySegment.copy(MemorySegment.ofArray(request), 0, target, 0, request.length);
            return request.length;
        }

        @Override
        public void write(MemorySegment source, int length) {
            written += length;
        }

        @Override
        public void queueWrite(LoanedBuffer buffer, int length) {
            written += length;
            buffer.close();
        }

        @Override
        public long streamId() {
            return 1L;
        }

        @Override
        public boolean isBidirectional() {
            return true;
        }

        @Override
        public boolean isClientInitiated() {
            return true;
        }

        @Override
        public TransportConnection connection() {
            return null;
        }

        @Override
        public boolean hasPendingData() {
            return false;
        }

        @Override
        public void close() {
            // nothing held
        }
    }
}
