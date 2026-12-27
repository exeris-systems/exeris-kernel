/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events;

import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventEngine;
import eu.exeris.kernel.spi.events.EventEngineConfig;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventTypeSpec;
import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.foreign.MemorySegment;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Community event loop — trace context")
class CommunityEventLoopTraceContextTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("the payload a batch processor receives reports the queued payload's context")
    void batchPayloadForwardsTraceContext() throws Exception {
        TraceContext context = new TraceContext(1L, 2L, 3L, 0, "", 0L, 0L);
        AtomicReference<Optional<TraceContext>> seen = new AtomicReference<>();
        CountDownLatch delivered = new CountDownLatch(1);
        try (EventEngine engine =
                     new CommunityEventProvider().createEngine(EventEngineConfig.communityDefaults())) {
            int ordinal = 1;
            engine.registry().register(EventTypeSpec.of("trace.context", ordinal));
            engine.loop().registerProcessor("trace.context",
                    (descriptors, payloads) -> {
                        seen.set(payloads.getFirst().traceContext());
                        delivered.countDown();
                    });
            engine.queue().push(new EventDescriptor(1L, 2L, 3L, 4L, ordinal,
                    EventDescriptor.FLAG_ASYNC, System.currentTimeMillis()), new TracedPayload(context));
            engine.loop().start();

            assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(seen.get()).contains(context);
        }
    }

    private record TracedPayload(TraceContext context) implements EventPayload {
        @Override public MemorySegment segment() { return MemorySegment.NULL; }
        @Override public int length() { return 0; }
        @Override public int refCount() { return 1; }
        @Override public boolean isAlive() { return true; }
        @Override public void retain() { /* test stub — ref-count not tracked */ }
        @Override public void close() { /* test stub — nothing to release */ }
        @Override public Optional<TraceContext> traceContext() { return Optional.of(context); }
    }
}
