/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.events;

import eu.exeris.kernel.core.events.isolation.CoreIsolationKeyRegistry;
import eu.exeris.kernel.core.events.projection.Projection;
import eu.exeris.kernel.core.events.projection.ProjectionEngine;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventRegistry;
import eu.exeris.kernel.spi.events.EventHandler;
import eu.exeris.kernel.spi.events.EventTypeSpec;
import eu.exeris.kernel.spi.events.IsolationKeySpec;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.events.EventBusException;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit: {@link InMemoryEventBus} + {@link ProjectionEngine} — RAII, routing, projections.
 *
 * @since 0.5.0
 */
@DisplayName("InMemoryEventBus — routing, RAII, ScopedValue, projections")
class InMemoryEventBusTest {

    private static final String TYPE_ORDER = "OrderPlaced";
    private static final int    ORD_ORDER  = 200;

    /** Subscribers in the mid-fan-out failure case: enough that the failing retain is not the last. */
    private static final int SUBSCRIBER_COUNT = 4;
    /** 1-based ordinal of the retain that throws — the third of the three the bus issues for N=4. */
    private static final int FAILING_RETAIN = 3;

    private InMemoryEventBusTestFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new InMemoryEventBusTestFixture();
        fixture.registry().register(EventTypeSpec.of(TYPE_ORDER, ORD_ORDER));
        fixture.start();
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    // ── Routing ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Publish to unregistered ordinal immediately closes payload (N=0)")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void noHandlersClosesPayloadImmediately() throws InterruptedException {
        AtomicInteger closed = new AtomicInteger(0);
        CountDownLatch latch = new CountDownLatch(1);
        EventPayload tracking = trackingPayload(closed, latch);

        // Ordinal 999 has no subscribers
        fixture.bus().publish(descriptor(999), tracking);

        assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(closed.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Subscribe to unregistered type throws EX-EVENT-6011 carrying the type name")
    void subscribeToUnregisteredTypeThrows() {
        InMemoryEventBus bus = fixture.bus();
        EventHandler handler = (d, p) -> p.close();

        EventBusException ex = assertThrows(EventBusException.class,
                () -> bus.subscribe("UNKNOWN_TYPE", handler));

        assertThat(ex.errorCode()).isEqualTo(KernelErrorCodes.EX_EVENT_6011);
        assertThat(ex.rawArgs()).containsExactly("UNKNOWN_TYPE");
    }

    @Test
    @DisplayName("publishAndAwait: failing handlers raise one EX-EVENT-6010 after every handler ran")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void handlerFailuresRaiseHandlersFailed() {
        InMemoryEventBus bus = fixture.bus();
        IllegalStateException first  = new IllegalStateException("first handler failed");
        IllegalArgumentException third = new IllegalArgumentException("third handler failed");
        AtomicInteger secondRan = new AtomicInteger(0);

        bus.subscribe(TYPE_ORDER, (d, p) -> {
            try (p) {
                throw first;
            }
        });
        bus.subscribe(TYPE_ORDER, (d, p) -> {
            try (p) {
                secondRan.incrementAndGet();
            }
        });
        bus.subscribe(TYPE_ORDER, (d, p) -> {
            try (p) {
                throw third;
            }
        });
        EventDescriptor descriptor = descriptor(ORD_ORDER);
        EventPayload payload = EventPayload.empty();

        EventBusException ex = assertThrows(EventBusException.class,
                () -> bus.publishAndAwait(descriptor, payload));

        assertThat(ex.errorCode()).isEqualTo(KernelErrorCodes.EX_EVENT_6010);
        assertThat(ex.rawArgs())
                .as("[eventTypeOrdinal, failedHandlerCount] — two of the three handlers threw")
                .containsExactly(ORD_ORDER, 2);
        assertThat(ex.getSuppressed())
                .as("each handler's failure is attached, in subscription order")
                .containsExactly(first, third);
        assertThat(ex.getCause()).isNull();
        assertThat(secondRan.get())
                .as("the event was delivered: a failing handler does not stop its successors")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("N=3 broadcast: retain called 2 times, all 3 handlers close payload")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void broadcastRaiiProtocol() throws InterruptedException {
        AtomicInteger retains = new AtomicInteger(0);
        AtomicInteger closes  = new AtomicInteger(0);
        CountDownLatch allDone = new CountDownLatch(3);

        EventPayload tracking = new EventPayload() {
            @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
            @Override public int length() { return 0; }
            @Override public int refCount() { return Integer.MAX_VALUE; }
            @Override public boolean isAlive() { return true; }
            @Override public void retain() { retains.incrementAndGet(); }
            @Override public void close() { closes.incrementAndGet(); allDone.countDown(); }
        };

        for (int i = 0; i < 3; i++) {
            fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
                try (p) { /* process */ }
            });
        }

        fixture.bus().publish(descriptor(ORD_ORDER), tracking);
        assertThat(allDone.await(4, TimeUnit.SECONDS)).isTrue();

        assertThat(retains.get()).isEqualTo(2);
        assertThat(closes.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("an Error escaping a handler still balances every retain — publishAndAwait")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void errorEscapingHandlerDoesNotLeakPayloadRefcount() {
        AtomicInteger retains = new AtomicInteger(0);
        AtomicInteger closes  = new AtomicInteger(0);

        // Counts retain/close rather than allocating off-heap under PARANOID leak detection. The
        // claim is about the REFCOUNT balance across N wrappers, and a fake payload states that
        // directly; a LeakDetectedError would report the same fact one indirection away, and only
        // for the subset of payloads backed by a LoanedBuffer.
        EventPayload tracking = new EventPayload() {
            @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
            @Override public int length() { return 0; }
            @Override public int refCount() { return Integer.MAX_VALUE; }
            @Override public boolean isAlive() { return true; }
            @Override public void retain() { retains.incrementAndGet(); }
            @Override public void close() { closes.incrementAndGet(); }
        };

        // The FIRST of three handlers throws, so two wrappers are still unreached when the stack
        // unwinds. An Error, not a RuntimeException: the loop collects those per handler, and it
        // was the types it did NOT collect that escaped past it.
        fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
            throw new StackOverflowError("handler blew up");
        });
        fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
            try (p) { /* never reached */ }
        });
        fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
            try (p) { /* never reached */ }
        });

        assertThatThrownBy(() -> fixture.bus().publishAndAwait(descriptor(ORD_ORDER), tracking))
                .as("the Error must still reach the publisher — releasing the wrappers is not the "
                    + "same as swallowing what caused the unwind")
                .isInstanceOf(StackOverflowError.class);

        assertThat(closes.get())
                .as("N=3, so the bus retains twice and owes three closes. An unwind that left the "
                    + "two unreached wrappers open, releasing only the throwing handler's own, would "
                    + "pin the payload's segment for the process's life")
                .isEqualTo(retains.get() + 1);
        assertThat(closes.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("a retain failing mid-fan-out releases what was already retained — publish")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void retainFailingMidFanOutDoesNotLeakPayloadRefcount() {
        AtomicInteger retains = new AtomicInteger(0);
        AtomicInteger closes  = new AtomicInteger(0);

        // retain() throwing is not a contrived fixture: EventPayload specifies IllegalStateException
        // once the payload is fully released, so a racing release reaches exactly this state. The
        // THIRD retain fails, which is the interesting index — refs are already outstanding and no
        // handler thread has been started to own any of them.
        EventPayload tracking = new EventPayload() {
            @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
            @Override public int length() { return 0; }
            @Override public int refCount() { return Integer.MAX_VALUE; }
            @Override public boolean isAlive() { return true; }
            @Override public void retain() {
                if (retains.incrementAndGet() == FAILING_RETAIN) {
                    throw new IllegalStateException("payload already fully released");
                }
            }
            @Override public void close() { closes.incrementAndGet(); }
        };

        for (int i = 0; i < SUBSCRIBER_COUNT; i++) {
            fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
                try (p) { /* never reached — the fan-out fails before any thread starts */ }
            });
        }

        assertThatThrownBy(() -> fixture.bus().publish(descriptor(ORD_ORDER), tracking))
                .as("publish is fire-and-forget, but a failure BEFORE any handler thread exists "
                    + "still belongs to the caller — swallowing it would hide the release too")
                .isInstanceOf(IllegalStateException.class);

        assertThat(closes.get())
                .as("two retains succeeded before the third threw, so three refs were outstanding "
                    + "(the caller's plus those two) with no handler thread to own any of them. "
                    + "A fan-out that left all three would pin the payload's segment for the life "
                    + "of the process")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("publishAndAwait blocks until handler completes")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void publishAndAwaitBlocks() throws InterruptedException {
        AtomicInteger seq = new AtomicInteger(0);

        fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
            try (p) {
                java.util.concurrent.locks.LockSupport.parkNanos(30_000_000L);
                seq.set(1);
            }
        });

        fixture.bus().publishAndAwait(descriptor(ORD_ORDER), EventPayload.empty());
        assertThat(seq.get()).isEqualTo(1);
    }

    // ── Projections ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("Projection folds events into cumulative state")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void projectionFoldsState() throws InterruptedException {
        ProjectionEngine engine = new ProjectionEngine(fixture.bus(), fixture.registry());

        Projection<Integer> counter = engine.register(
                "order-count", TYPE_ORDER, 0,
                (state, d, p) -> state + 1);

        CountDownLatch latch = new CountDownLatch(3);
        fixture.bus().subscribe(TYPE_ORDER, (d, p) -> { try (p) { latch.countDown(); } });

        for (int i = 0; i < 3; i++) {
            fixture.bus().publish(descriptor(ORD_ORDER), EventPayload.empty());
        }

        assertThat(latch.await(4, TimeUnit.SECONDS)).isTrue();
        settleWindow(50_000_000L); // 50 ms — let projection VTs complete (bounded against spurious wake-ups)

        assertThat(counter.state()).isEqualTo(3);
        engine.close();
    }

    @Test
    @DisplayName("Projection.close() unsubscribes — no further state updates")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void projectionCloseUnsubscribes() throws InterruptedException {
        ProjectionEngine engine = new ProjectionEngine(fixture.bus(), fixture.registry());
        CountDownLatch firstEvent = new CountDownLatch(1);

        Projection<Integer> counter = engine.register(
                "count2", TYPE_ORDER, 0,
                (state, d, p) -> { firstEvent.countDown(); return state + 1; });

        fixture.bus().publish(descriptor(ORD_ORDER), EventPayload.empty());
        assertThat(firstEvent.await(3, TimeUnit.SECONDS)).isTrue();
        settleWindow(30_000_000L); // 30 ms — settle window before unregister (bounded against spurious wake-ups)

        engine.unregister("count2");

        fixture.bus().publish(descriptor(ORD_ORDER), EventPayload.empty());
        settleWindow(100_000_000L); // 100 ms — confirm no further state updates after unregister

        assertThat(counter.state()).isEqualTo(1);
        engine.close();
    }

    // ── Isolation scoping (ADR-101) ──────────────────────────────────────────

    @Nested
    @DisplayName("Isolation scoping — routing by isolation ordinal, ref-count, subscribeScoped refusals")
    class IsolationScoping {

        private static final String TENANT_A = "tenant-a";
        private static final String TENANT_B = "tenant-b";
        private static final int    ORD_A    = 101;
        private static final int    ORD_B    = 102;

        private final InMemoryEventBus bus;

        IsolationScoping() {
            EventRegistry types = new MinimalTestRegistry();
            types.register(EventTypeSpec.of(TYPE_ORDER, ORD_ORDER));
            CoreIsolationKeyRegistry keys = new CoreIsolationKeyRegistry();
            keys.register(IsolationKeySpec.of(TENANT_A, ORD_A));
            keys.register(IsolationKeySpec.of(TENANT_B, ORD_B));
            this.bus = new InMemoryEventBus(types, keys);
        }

        private ScopedValue.Carrier asTenant(String tenant) {
            return ScopedValue.where(KernelProviders.STORAGE_CONTEXT, ImmutableStorageContext.shared(tenant));
        }

        @Test
        @DisplayName("an unscoped subscriber receives every publication, whatever its isolation ordinal")
        void unscopedSubscriberReceivesEverything() throws InterruptedException {
            AtomicInteger received = new AtomicInteger(0);
            bus.subscribe(TYPE_ORDER, (d, p) -> {
                try (p) {
                    received.incrementAndGet();
                }
            });

            bus.publishAndAwait(descriptor(ORD_ORDER, 0), EventPayload.empty());
            bus.publishAndAwait(descriptor(ORD_ORDER, ORD_A), EventPayload.empty());
            bus.publishAndAwait(descriptor(ORD_ORDER, ORD_B), EventPayload.empty());

            assertThat(received.get()).isEqualTo(3);
        }

        @Test
        @DisplayName("a scoped subscriber receives only its own ordinal, and never an unscoped publication")
        void scopedSubscriberReceivesOnlyItsOwn() throws Exception {
            List<Integer> seenByA = new ArrayList<>();
            List<Integer> seenByB = new ArrayList<>();
            asTenant(TENANT_A).call(() -> bus.subscribeScoped(TYPE_ORDER, (d, p) -> {
                try (p) {
                    seenByA.add(d.isolationOrdinal());
                }
            }));
            asTenant(TENANT_B).call(() -> bus.subscribeScoped(TYPE_ORDER, (d, p) -> {
                try (p) {
                    seenByB.add(d.isolationOrdinal());
                }
            }));

            bus.publishAndAwait(descriptor(ORD_ORDER, ORD_A), EventPayload.empty());
            bus.publishAndAwait(descriptor(ORD_ORDER, ORD_B), EventPayload.empty());
            bus.publishAndAwait(descriptor(ORD_ORDER, 0), EventPayload.empty());

            assertThat(seenByA).as("tenant A sees only its own ordinal").containsExactly(ORD_A);
            assertThat(seenByB).as("tenant B sees only its own ordinal").containsExactly(ORD_B);
        }

        @Test
        @DisplayName("publishAndAwait on a partial match: refs are retained for the matched slots only, and balanced")
        void publishAndAwaitRefCountBalancedOnPartialMatch() throws InterruptedException {
            bus.subscribe(TYPE_ORDER, (d, p) -> {
                try (p) {
                    // unscoped: matches everything
                }
            });
            scopedSubscriber(TENANT_A, ORD_A);

            AtomicInteger retains = new AtomicInteger(0);
            AtomicInteger closes  = new AtomicInteger(0);
            bus.publishAndAwait(descriptor(ORD_ORDER, ORD_B), countingPayload(retains, closes, null));
            assertThat(retains.get()).as("only the unscoped slot matches tenant B's ordinal").isZero();
            assertThat(closes.get()).as("the one matched slot closes the single reference").isEqualTo(1);

            retains.set(0);
            closes.set(0);
            bus.publishAndAwait(descriptor(ORD_ORDER, ORD_A), countingPayload(retains, closes, null));
            assertThat(retains.get()).as("two slots match tenant A's ordinal: one extra retain").isEqualTo(1);
            assertThat(closes.get()).as("each matched slot closes its own reference").isEqualTo(2);
        }

        @Test
        @DisplayName("publish on a partial match: refs are retained for the matched slots only, and balanced")
        @Timeout(value = 5, unit = TimeUnit.SECONDS)
        void publishRefCountBalancedOnPartialMatch() throws InterruptedException {
            bus.subscribe(TYPE_ORDER, (d, p) -> {
                try (p) {
                    // unscoped: matches everything
                }
            });
            scopedSubscriber(TENANT_A, ORD_A);

            AtomicInteger retains = new AtomicInteger(0);
            AtomicInteger closes  = new AtomicInteger(0);
            CountDownLatch done   = new CountDownLatch(2);
            bus.publish(descriptor(ORD_ORDER, ORD_A), countingPayload(retains, closes, done));

            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(retains.get()).isEqualTo(1);
            assertThat(closes.get()).isEqualTo(2);
        }

        @Test
        @DisplayName("publish with no matching slot closes the payload once and reaches no handler")
        void publishWithNoMatchClosesOnce() {
            scopedSubscriber(TENANT_A, ORD_A);

            AtomicInteger retains = new AtomicInteger(0);
            AtomicInteger closes  = new AtomicInteger(0);
            bus.publish(descriptor(ORD_ORDER, ORD_B), countingPayload(retains, closes, null));

            assertThat(retains.get()).isZero();
            assertThat(closes.get()).as("the payload is closed exactly once when nothing matches").isEqualTo(1);
        }

        @Test
        @DisplayName("subscribeScoped with no bound storage context throws EX-EVENT-6011 carrying [eventType]")
        void subscribeScopedWithoutContextRefused() {
            assertRefusedWith6011(() -> bus.subscribeScoped(TYPE_ORDER, (d, p) -> p.close()));
        }

        @Test
        @DisplayName("subscribeScoped under system scope (empty key) throws EX-EVENT-6011")
        void subscribeScopedUnderSystemScopeRefused() {
            assertRefusedWith6011(() -> ScopedValue.where(KernelProviders.STORAGE_CONTEXT,
                    ImmutableStorageContext.system()).call(() ->
                    bus.subscribeScoped(TYPE_ORDER, (d, p) -> p.close())));
        }

        @Test
        @DisplayName("subscribeScoped under an unregistered key throws EX-EVENT-6011")
        void subscribeScopedUnderUnregisteredKeyRefused() {
            assertRefusedWith6011(() -> asTenant("tenant-z").call(() ->
                    bus.subscribeScoped(TYPE_ORDER, (d, p) -> p.close())));
        }

        @Test
        @DisplayName("a bus built without an isolation registry refuses every scoped subscription")
        void busWithoutIsolationRegistryRefusesScoped() {
            EventRegistry types = new MinimalTestRegistry();
            types.register(EventTypeSpec.of(TYPE_ORDER, ORD_ORDER));
            InMemoryEventBus unscopedOnly = new InMemoryEventBus(types);

            assertThatThrownBy(() -> asTenant(TENANT_A).call(() ->
                    unscopedOnly.subscribeScoped(TYPE_ORDER, (d, p) -> p.close())))
                    .isInstanceOfSatisfying(EventBusException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo(KernelErrorCodes.EX_EVENT_6011);
                        assertThat(ex.rawArgs()).containsExactly(TYPE_ORDER);
                    });
        }

        private void scopedSubscriber(String tenant, int ordinal) {
            try {
                asTenant(tenant).call(() -> bus.subscribeScoped(TYPE_ORDER, (d, p) -> {
                    try (p) {
                        // scoped to this tenant's ordinal
                    }
                }));
            } catch (Exception e) {
                throw new IllegalStateException("scoped subscriber for ordinal " + ordinal + " not registered", e);
            }
        }

        private void assertRefusedWith6011(org.junit.jupiter.api.function.ThrowingSupplier<?> action) {
            assertThatThrownBy(action::get)
                    .isInstanceOfSatisfying(EventBusException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo(KernelErrorCodes.EX_EVENT_6011);
                        assertThat(ex.rawArgs()).containsExactly(TYPE_ORDER);
                    });
        }

        private EventPayload countingPayload(AtomicInteger retains, AtomicInteger closes, CountDownLatch done) {
            return new EventPayload() {
                @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
                @Override public int length() { return 0; }
                @Override public int refCount() { return 1; }
                @Override public boolean isAlive() { return true; }
                @Override public void retain() { retains.incrementAndGet(); }
                @Override public void close() {
                    closes.incrementAndGet();
                    if (done != null) {
                        done.countDown();
                    }
                }
            };
        }

        private EventDescriptor descriptor(int ordinal, int isolationOrdinal) {
            return EventDescriptor.of(1L, 2L, 3L, 4L, ordinal, EventDescriptor.FLAG_ASYNC,
                    System.currentTimeMillis(), isolationOrdinal);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * Bounded settle window. A straight-line {@link LockSupport#parkNanos(long)} call may return
     * early on a spurious wake-up or interrupt and shorten the wait, which would cause the next
     * assertion to fire before background virtual threads complete. Spinning until a nanoTime
     * deadline guarantees the full duration regardless of how many times {@code parkNanos}
     * returns.
     */
    private static void settleWindow(long nanos) {
        long deadline = System.nanoTime() + nanos;
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0L) {
            LockSupport.parkNanos(remaining);
        }
    }

    @Test
    @DisplayName("the payload a handler receives from publishAndAwait reports the published context")
    void trackedPayloadForwardsTraceContext() throws InterruptedException {
        TraceContext context = new TraceContext(1L, 2L, 3L, 0, "", 0L, 0L);
        EventPayload traced = new EventPayload() {
            @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
            @Override public int length() { return 0; }
            @Override public int refCount() { return 1; }
            @Override public boolean isAlive() { return true; }
            @Override public void retain() { /* test stub — ref-count not tracked in this fixture */ }
            @Override public void close() { /* test stub — nothing to release */ }
            @Override public Optional<TraceContext> traceContext() { return Optional.of(context); }
        };
        List<Optional<TraceContext>> seen = new ArrayList<>();
        fixture.bus().subscribe(TYPE_ORDER, (d, p) -> {
            try (p) { seen.add(p.traceContext()); }
        });

        fixture.bus().publishAndAwait(descriptor(ORD_ORDER), traced);

        assertThat(seen).containsExactly(Optional.of(context));
    }

    private static EventDescriptor descriptor(int ordinal) {
        return new EventDescriptor(1L, 2L, 3L, 4L, ordinal, EventDescriptor.FLAG_ASYNC,
                System.currentTimeMillis());
    }

    private static EventPayload trackingPayload(AtomicInteger closes, CountDownLatch latch) {
        return new EventPayload() {
            @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
            @Override public int length() { return 0; }
            @Override public int refCount() { return 1; }
            @Override public boolean isAlive() { return true; }
            @Override public void retain() { /* test stub — ref-count not tracked in this fixture */ }
            @Override public void close() { closes.incrementAndGet(); latch.countDown(); }
        };
    }

    // ── Test fixture ─────────────────────────────────────────────────────────

    /**
     * Minimal in-test registry — avoids cross-module dependency on community from core tests.
     */
    private static final class InMemoryEventBusTestFixture {
        private final EventRegistry reg = new MinimalTestRegistry();
        private final InMemoryEventBus bus = new InMemoryEventBus(reg);

        void start() { /* test fixture — no lifecycle startup needed */ }
        void close() { /* test fixture — no resource cleanup needed */ }
        InMemoryEventBus bus() { return bus; }
        EventRegistry registry() { return reg; }
    }

    private static final class MinimalTestRegistry implements EventRegistry {
        private final java.util.concurrent.ConcurrentHashMap<String, EventTypeSpec> byName =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void register(EventTypeSpec spec) {
            byName.putIfAbsent(spec.name(), spec);
        }

        @Override
        public EventTypeSpec resolve(String eventType) {
            return byName.get(eventType);
        }

        @Override
        public java.util.Set<String> registeredTypes() {
            return java.util.Set.copyOf(byName.keySet());
        }

        @Override
        public int size() {
            return byName.size();
        }
    }
}


