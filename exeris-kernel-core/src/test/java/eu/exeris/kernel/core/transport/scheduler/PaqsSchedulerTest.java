/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.scheduler;

import eu.exeris.kernel.spi.time.TimeKernelProviders;
import eu.exeris.kernel.spi.time.TimeSource;
import eu.exeris.kernel.core.memory.ResourceArbiter;
import eu.exeris.kernel.core.memory.ResourceArbiterTestHelper;
import eu.exeris.kernel.core.memory.WatermarkLevel;
import eu.exeris.kernel.core.memory.WatermarkManager;
import eu.exeris.kernel.core.transport.TransportScopes;
import eu.exeris.kernel.spi.exceptions.transport.TransportStreamClosedException;
import eu.exeris.kernel.spi.memory.AllocationHint;
import eu.exeris.kernel.spi.memory.LeakDetectionMode;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryStats;
import eu.exeris.kernel.spi.transport.StreamPriority;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportStream;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.foreign.MemorySegment;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L1 Unit Tests: {@link PaqsScheduler} — VT lifecycle, ScopedValue bindings,
 * admit/shed routing, null handling, counter cleanup on error.
 *
 * @since 0.5.0
 */
@DisplayName("L1: PaqsScheduler")
class PaqsSchedulerTest {

    private static final String ENGINE = "TestEngine";
    private static final long TIMEOUT_MS = 3_000L;

    // =========================================================================
    // Test infrastructure
    // =========================================================================

    private static MemoryAllocator stubAllocator(long allocated, long total) {
        return new MemoryAllocator() {
            @Override
            public MemoryStats stats() {
                return new MemoryStats(total, allocated, total - allocated,
                        0, 0, allocated, 0, 0, LeakDetectionMode.DISABLED);
            }

            @Override
            public LoanedBuffer allocate(AllocationHint h) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LoanedBuffer allocateNetwork(int b) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LoanedBuffer allocateCarrierSlab(int i) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LoanedBuffer allocateInfrastructure(long s) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void close() {
                // test stub — no off-heap resources to release
            }
        };
    }

    private static PaqsScheduler schedulerAtLevel(WatermarkLevel level,
                                                  java.util.function.Consumer<TransportStream> handlerBody) {
        long total = 1_000_000L;
        long allocated = utilizationForLevel(level, total);
        MemoryAllocator alloc = stubAllocator(allocated, total);
        WatermarkManager mgr = new WatermarkManager(alloc);
        mgr.refresh();
        ResourceArbiter arbiter = ResourceArbiterTestHelper.expiredGraceArbiter(mgr);
        AdmissionController controller = new AdmissionController(arbiter);
        StreamLoadShedder shedder = new StreamLoadShedder(ENGINE);
        return new PaqsScheduler(controller, shedder, handlerBody::accept,
                stream -> StreamPriority.NORMAL, ENGINE);
    }

    private static long utilizationForLevel(WatermarkLevel level, long total) {
        return switch (level) {
            case NORMAL -> (long) (total * 0.50);
            case WARNING -> (long) (total * 0.75);
            case CRITICAL -> (long) (total * 0.90);
            case SHEDDING -> (long) (total * 0.97);
        };
    }

    private static TransportStream stubStream(long id, AtomicBoolean closedFlag) {
        return stubStream(id, () -> closedFlag.set(true));
    }

    private static TransportStream stubStream(long id, Runnable closeHook) {
        return new TransportStream() {
            @Override
            public int read(MemorySegment target, int maxBytes) {
                return -1;
            }

            @Override
            public void write(MemorySegment source, int length) {
                // test stub — write direction not exercised in scheduler unit tests
            }

            @Override
            public void queueWrite(LoanedBuffer buffer, int length) {
                // test stub — async write path not exercised in scheduler unit tests
            }

            @Override
            public long streamId() {
                return id;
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
                closeHook.run();
            }
        };
    }

    // =========================================================================
    // Drain wait
    // =========================================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("close() parks while a stream is busy, and keeps the caller's interrupt status")
    void drainWaitParks() throws InterruptedException {
        AtomicBoolean release = new AtomicBoolean();
        PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.NORMAL, stream -> {
            while (!release.get()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        });
        scheduler.schedule(stubStream(7L, new AtomicBoolean()));
        AtomicBoolean interruptKept = new AtomicBoolean();
        Thread closer = Thread.ofPlatform().start(() -> {
            Thread.currentThread().interrupt();
            scheduler.close();
            interruptKept.set(Thread.currentThread().isInterrupted());
        });
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (closer.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            assertThat(closer.getState())
                    .as("a drain that has to wait must block, not spin or yield")
                    .isEqualTo(Thread.State.TIMED_WAITING);
        } finally {
            release.set(true);
            closer.join(TimeUnit.SECONDS.toMillis(10));
        }
        assertThat(closer.isAlive()).isFalse();
        assertThat(interruptKept).isTrue();
    }

    // =========================================================================
    // Construction guards
    // =========================================================================

    @Nested
    @DisplayName("Construction guards")
    class ConstructionGuards {

        @Test
        @DisplayName("null admissionController → NPE")
        void nullControllerThrows() {
            assertThatThrownBy(ConstructionGuards::buildWithNullController)
                    .isInstanceOf(NullPointerException.class);
        }

        @Test
        @DisplayName("null handler → NPE")
        void nullHandlerThrows() {
            WatermarkManager mgr = new WatermarkManager(stubAllocator(0, 1_000_000));
            ResourceArbiter arbiter = ResourceArbiterTestHelper.expiredGraceArbiter(mgr);
            assertThatThrownBy(() -> buildWithNullHandler(arbiter))
                    .isInstanceOf(NullPointerException.class);
        }

        @Test
        @DisplayName("blank engineName → IllegalArgumentException")
        void blankEngineNameThrows() {
            WatermarkManager mgr = new WatermarkManager(stubAllocator(0, 1_000_000));
            ResourceArbiter arbiter = ResourceArbiterTestHelper.expiredGraceArbiter(mgr);
            assertThatThrownBy(() -> buildWithBlankEngineName(arbiter))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        private static PaqsScheduler buildWithNullController() {
            return new PaqsScheduler(null, new StreamLoadShedder(ENGINE),
                    stream -> {}, s -> StreamPriority.NORMAL, ENGINE);
        }

        private static PaqsScheduler buildWithNullHandler(ResourceArbiter arbiter) {
            return new PaqsScheduler(new AdmissionController(arbiter), new StreamLoadShedder(ENGINE),
                    null, s -> StreamPriority.NORMAL, ENGINE);
        }

        private static PaqsScheduler buildWithBlankEngineName(ResourceArbiter arbiter) {
            return new PaqsScheduler(new AdmissionController(arbiter), new StreamLoadShedder(ENGINE),
                    stream -> {}, s -> StreamPriority.NORMAL, "");
        }
    }

    @Nested
    @DisplayName("Drain registration happens before the task runs")
    class DrainRegistrationTiming {

        /**
         * An admitted stream must count against the drain the moment {@code schedule()} returns.
         *
         * <p>Registering inside the spawned task instead leaves a window between admission and the
         * task being scheduled in which the stream is invisible: {@code sealIfIdle()} observes zero,
         * commits to teardown, and the connection that was just accepted is severed by it. The
         * backend below never runs the task, which is the window held open indefinitely.
         */
        @Test
        @DisplayName("an admitted stream is busy before its task starts, so the drain cannot seal past it")
        void admittedStreamCountsBeforeTaskRuns() {
            List<Runnable> unstarted = new ArrayList<>();
            PaqsScheduler scheduler = schedulerWithBackend((name, task) -> unstarted.add(task));

            scheduler.schedule(stubStream(1L, new AtomicBoolean()));

            assertThat(unstarted)
                    .withFailMessage("precondition: the task must not have run")
                    .hasSize(1);
            assertThat(scheduler.drainCoordinator().busyStreams())
                    .withFailMessage("the admitted stream is invisible to the drain until its task runs")
                    .isEqualTo(1);
            assertThat(scheduler.drainCoordinator().sealIfIdle())
                    .withFailMessage("the drain sealed past a stream that was already admitted")
                    .isFalse();
        }

        private PaqsScheduler schedulerWithBackend(StreamExecutionBackend backend) {
            MemoryAllocator alloc = stubAllocator(500_000L, 1_000_000L);
            WatermarkManager mgr = new WatermarkManager(alloc);
            mgr.refresh();
            ResourceArbiter arbiter = ResourceArbiterTestHelper.expiredGraceArbiter(mgr);
            return new PaqsScheduler(new AdmissionController(arbiter), new StreamLoadShedder(ENGINE),
                    stream -> {}, s -> StreamPriority.NORMAL, ENGINE, backend);
        }
    }

    // =========================================================================
    // Happy path — stream is admitted, VT runs, counter resets
    // =========================================================================

    @Nested
    @DisplayName("Admitted stream lifecycle")
    class AdmittedStreamLifecycle {

        @Test
        @DisplayName("handler is invoked for admitted stream")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void handlerInvokedForAdmittedStream() throws InterruptedException {
            CountDownLatch handlerRan = new CountDownLatch(1);
            PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.NORMAL, stream -> handlerRan.countDown());

            scheduler.schedule(stubStream(1L, new AtomicBoolean()));

            assertThat(handlerRan.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
        }

        @Test
        @DisplayName("active stream count returns to zero after stream completes")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void activeCountReturnsToZeroAfterCompletion() throws InterruptedException {
            CountDownLatch handlerDone = new CountDownLatch(1);
            AdmissionController controller = buildController(WatermarkLevel.NORMAL);
            PaqsScheduler sut = new PaqsScheduler(controller, new StreamLoadShedder(ENGINE),
                    stream -> handlerDone.countDown(), s -> StreamPriority.HIGH, ENGINE);

            sut.schedule(stubStream(7L, new AtomicBoolean()));
            assertThat(handlerDone.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();

            CountDownLatch counterZero = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> awaitCounterZero(controller, counterZero));
            assertThat(counterZero.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(controller.activeStreamCount()).isZero();
        }

        @Test
        @DisplayName("ScopedValues are bound in stream handler")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void scopedValuesBoundInHandler() throws InterruptedException {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<StreamPriority> capturedPriority = new AtomicReference<>();
            AtomicReference<Long> capturedStreamId = new AtomicReference<>();

            AdmissionController controller = buildController(WatermarkLevel.NORMAL);
            eu.exeris.kernel.spi.transport.StreamHandler capturingHandler =
                    stream -> captureScopedValuesAndSignal(capturedPriority, capturedStreamId, latch);
            PaqsScheduler sut = new PaqsScheduler(controller, new StreamLoadShedder(ENGINE),
                    capturingHandler, s -> StreamPriority.HIGH, ENGINE);

            sut.schedule(stubStream(55L, new AtomicBoolean()));
            assertThat(latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();

            assertThat(capturedPriority.get()).isEqualTo(StreamPriority.HIGH);
            assertThat(capturedStreamId.get()).isEqualTo(55L);
        }

        private void captureScopedValuesAndSignal(AtomicReference<StreamPriority> capturedPriority,
                                                   AtomicReference<Long> capturedStreamId,
                                                   CountDownLatch latch) {
            capturedPriority.set(TransportScopes.STREAM_PRIORITY.get());
            capturedStreamId.set(TransportScopes.STREAM_ID.get());
            latch.countDown();
        }
    }

    // =========================================================================
    // Load shedding — stream is not admitted
    // =========================================================================

    @Nested
    @DisplayName("Shed stream lifecycle")
    class ShedStreamLifecycle {

        @Test
        @DisplayName("stream.close() called when shed by memory pressure")
        void streamClosedWhenShed() {
            AtomicBoolean closed = new AtomicBoolean(false);
            PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.SHEDDING, stream -> {
                // no-op handler — test verifies stream.close() is called during shedding
            });

            scheduler.schedule(stubStream(100L, closed));

            assertThat(closed).isTrue();
        }

        @Test
        @DisplayName("handler never invoked when stream is shed")
        @Timeout(value = 1_000L, unit = TimeUnit.MILLISECONDS)
        void handlerNotInvokedWhenShed() throws InterruptedException {
            CountDownLatch handlerLatch = new CountDownLatch(1);
            PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.SHEDDING,
                    stream -> handlerLatch.countDown());

            scheduler.schedule(stubStream(200L, new AtomicBoolean()));

            assertThat(handlerLatch.await(200, TimeUnit.MILLISECONDS))
                    .as("handler must never be invoked for a shed stream")
                    .isFalse();
        }

        @Test
        @DisplayName("shed count increments when stream is shed")
        void shedCountIncrements() {
            PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.SHEDDING, stream -> {
                // no-op handler — test verifies shed counter is incremented
            });
            for (int i = 0; i < 3; i++) {
                scheduler.schedule(stubStream(i, new AtomicBoolean()));
            }
            assertThat(scheduler.loadShedder().shedCount()).isEqualTo(3L);
        }

        @Test
        @DisplayName("active count is NOT incremented when stream is shed")
        void activeCountNotIncrementedOnShed() {
            PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.SHEDDING, stream -> {
                // no-op handler — test verifies counter invariant during shedding
            });
            scheduler.schedule(stubStream(300L, new AtomicBoolean()));
            assertThat(scheduler.admissionController().activeStreamCount()).isZero();
        }
    }

    // =========================================================================
    // Handler exception — active count is still decremented
    // =========================================================================

    @Nested
    @DisplayName("Handler exception resilience")
    class HandlerExceptionResilience {

        @Test
        @DisplayName("active count returns to zero even when handler throws")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void activeCountReturnsToZeroAfterHandlerException() throws InterruptedException {
            CountDownLatch errorLatch = new CountDownLatch(1);
            AdmissionController controller = buildController(WatermarkLevel.NORMAL);
            eu.exeris.kernel.spi.transport.StreamHandler failingHandler =
                    stream -> signalAndFail(errorLatch);
            PaqsScheduler sut = new PaqsScheduler(controller, new StreamLoadShedder(ENGINE),
                    failingHandler, s -> StreamPriority.NORMAL, ENGINE);

            sut.schedule(stubStream(400L, new AtomicBoolean()));
            assertThat(errorLatch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();

            CountDownLatch counterZero = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> awaitCounterZero(controller, counterZero));
            assertThat(counterZero.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(controller.activeStreamCount()).isZero();
        }

        @Test
        @DisplayName("scheduler cleanup closes failing stream exactly once")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void schedulerCleanupClosesFailingStreamExactlyOnce() throws InterruptedException {
            CountDownLatch handlerRan = new CountDownLatch(1);
            AtomicInteger closeCalls = new AtomicInteger();
            AdmissionController controller = buildController(WatermarkLevel.NORMAL);
            PaqsScheduler sut = new PaqsScheduler(controller, new StreamLoadShedder(ENGINE),
                    stream -> {
                        handlerRan.countDown();
                        throw new IllegalStateException("boom");
                    }, s -> StreamPriority.NORMAL, ENGINE);

            sut.schedule(stubStream(401L, closeCalls::incrementAndGet));

            assertThat(handlerRan.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
            CountDownLatch counterZero = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> awaitCounterZero(controller, counterZero));
            assertThat(counterZero.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(closeCalls.get()).isEqualTo(1);
        }

        private static void signalAndFail(CountDownLatch latch) {
            latch.countDown();
            throw new RuntimeException("simulated handler failure");
        }
    }

    // =========================================================================
    // Handler failure log record
    // =========================================================================

    @Nested
    @DisplayName("Handler failure log record")
    class HandlerFailureLog {

        private static final String SECRET = "tenant-secret-4f9a";

        /** Error type distinct from every JDK one, so the class name in the record is unambiguous. */
        private static final class HandlerAssertionError extends AssertionError {
            private static final long serialVersionUID = 1L;

            HandlerAssertionError(String message) {
                super(message);
            }
        }

        private List<String> capture(Runnable action, List<Level> levels) {
            Logger logger = Logger.getLogger(PaqsScheduler.class.getName());
            List<LogRecord> records = new CopyOnWriteArrayList<>();
            Handler handler = new Handler() {
                @Override public void publish(LogRecord r) { records.add(r); }
                @Override public void flush() { /* in memory */ }
                @Override public void close() { /* in memory */ }
            };
            SimpleFormatter formatter = new SimpleFormatter();
            logger.addHandler(handler);
            try {
                action.run();
            } finally {
                logger.removeHandler(handler);
            }
            List<String> messages = new ArrayList<>();
            for (LogRecord r : records) {
                levels.add(r.getLevel());
                messages.add(formatter.formatMessage(r));
            }
            return messages;
        }

        private PaqsScheduler synchronousScheduler(eu.exeris.kernel.spi.transport.StreamHandler handler) {
            return new PaqsScheduler(buildController(WatermarkLevel.NORMAL), new StreamLoadShedder(ENGINE),
                    handler, s -> StreamPriority.NORMAL, ENGINE, (name, task) -> task.run());
        }

        @Test
        @DisplayName("an isolated handler exception logs one WARNING with stream id, engine and class, not the message")
        void isolatedExceptionLogsFieldsWithoutMessage() {
            PaqsScheduler sut = synchronousScheduler(stream -> {
                throw new IllegalStateException(SECRET);
            });
            List<Level> levels = new ArrayList<>();

            List<String> messages = capture(() -> sut.schedule(stubStream(4242L, new AtomicBoolean())), levels);

            assertThat(levels).containsExactly(Level.WARNING);
            assertThat(messages).singleElement().satisfies(m -> assertThat(m)
                    .contains("4242", ENGINE, "java.lang.IllegalStateException")
                    .doesNotContain(SECRET));
        }

        @Test
        @DisplayName("a handler Error logs one ERROR with stream id, engine and class, and is rethrown")
        void errorLogsFieldsAndIsRethrown() {
            PaqsScheduler sut = synchronousScheduler(stream -> {
                throw new HandlerAssertionError(SECRET);
            });
            List<Level> levels = new ArrayList<>();
            AtomicReference<Throwable> thrown = new AtomicReference<>();

            List<String> messages = capture(() -> {
                try {
                    sut.schedule(stubStream(4343L, new AtomicBoolean()));
                } catch (Throwable t) { //NOPMD AvoidCatchingThrowable — records what escaped
                    thrown.set(t);
                }
            }, levels);

            assertThat(thrown.get()).isInstanceOf(HandlerAssertionError.class);
            assertThat(levels).containsExactly(Level.SEVERE);
            assertThat(messages).singleElement().satisfies(m -> assertThat(m)
                    .contains("4343", ENGINE, HandlerAssertionError.class.getName())
                    .doesNotContain(SECRET));
        }
    }

    // =========================================================================
    // Closed-stream signal classification
    // =========================================================================

    @Nested
    @DisplayName("Closed-stream signal classification")
    class PeerClosedClassification {

        private static final String LIFECYCLE_EVENT = "eu.exeris.kernel.core.transport.StreamLifecycle";
        private static final String FAILURE_EVENT = "eu.exeris.kernel.core.transport.PaqsHandlerFailure";

        /** What one scheduled stream left behind: log records, JFR events and the close count. */
        private record Observed(List<Level> levels, List<String> messages,
                                List<RecordedEvent> lifecycle, List<RecordedEvent> failures,
                                int closeCalls) { }

        private TransportConnection connection(boolean open) {
            return (TransportConnection) Proxy.newProxyInstance(
                    TransportConnection.class.getClassLoader(), new Class<?>[] {TransportConnection.class},
                    (proxy, method, args) -> {
                        if ("isOpen".equals(method.getName())) {
                            return open;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        private TransportStream writeThrowingStream(long id, Supplier<RuntimeException> onWrite,
                                                    boolean connectionOpen, AtomicInteger closeCalls) {
            TransportConnection connection = connection(connectionOpen);
            return new TransportStream() {
                @Override public int read(MemorySegment target, int maxBytes) { return -1; }
                @Override public void write(MemorySegment source, int length) { throw onWrite.get(); }
                @Override public void queueWrite(LoanedBuffer buffer, int length) { throw onWrite.get(); }
                @Override public long streamId() { return id; }
                @Override public boolean isBidirectional() { return true; }
                @Override public boolean isClientInitiated() { return true; }
                @Override public TransportConnection connection() { return connection; }
                @Override public boolean hasPendingData() { return false; }
                @Override public void close() { closeCalls.incrementAndGet(); }
            };
        }

        private Observed run(long id, TransportStream stream, AtomicInteger closeCalls,
                             eu.exeris.kernel.spi.transport.StreamHandler handler) throws InterruptedException {
            PaqsScheduler sut = new PaqsScheduler(buildController(WatermarkLevel.NORMAL),
                    new StreamLoadShedder(ENGINE), handler, s -> StreamPriority.NORMAL, ENGINE,
                    (name, task) -> task.run());
            Queue<RecordedEvent> events = new ConcurrentLinkedQueue<>();
            Logger logger = Logger.getLogger(PaqsScheduler.class.getName());
            List<LogRecord> records = new CopyOnWriteArrayList<>();
            Handler logHandler = new Handler() {
                @Override public void publish(LogRecord r) { records.add(r); }
                @Override public void flush() { /* in memory */ }
                @Override public void close() { /* in memory */ }
            };
            // Level.ALL makes System.Logger DEBUG (JUL FINE) loggable, so an absent DEBUG record is a
            // measured absence, not a level that was never going to fire.
            Level savedLevel = logger.getLevel();
            try (RecordingStream rs = new RecordingStream()) {
                rs.enable(LIFECYCLE_EVENT);
                rs.enable(FAILURE_EVENT);
                rs.onEvent(LIFECYCLE_EVENT, e -> addIfFor(events, e, id));
                rs.onEvent(FAILURE_EVENT, e -> addIfFor(events, e, id));
                AtomicReference<CountDownLatch> flushed = new AtomicReference<>(new CountDownLatch(1));
                rs.onFlush(() -> flushed.get().countDown());
                rs.startAsync();
                assertThat(flushed.get().await(10, TimeUnit.SECONDS))
                        .as("the recording stream must be live before the stream is scheduled").isTrue();

                logger.setLevel(Level.ALL);
                logger.addHandler(logHandler);
                try {
                    sut.schedule(stream);
                } finally {
                    logger.removeHandler(logHandler);
                    logger.setLevel(savedLevel);
                }

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline
                        && events.stream().noneMatch(e -> LIFECYCLE_EVENT.equals(e.getEventType().getName()))) {
                    LockSupport.parkNanos(5_000_000L);
                }
                // Both events are committed on this thread, the failure first, so one further flush
                // cannot leave a failure event undelivered.
                flushed.set(new CountDownLatch(1));
                assertThat(flushed.get().await(10, TimeUnit.SECONDS))
                        .as("a flush after the lifecycle event").isTrue();
            }
            SimpleFormatter formatter = new SimpleFormatter();
            List<Level> levels = new ArrayList<>();
            List<String> messages = new ArrayList<>();
            for (LogRecord r : records) {
                levels.add(r.getLevel());
                messages.add(formatter.formatMessage(r));
            }
            List<RecordedEvent> lifecycle = new ArrayList<>();
            List<RecordedEvent> failures = new ArrayList<>();
            for (RecordedEvent e : events) {
                (LIFECYCLE_EVENT.equals(e.getEventType().getName()) ? lifecycle : failures).add(e);
            }
            return new Observed(levels, messages, lifecycle, failures, closeCalls.get());
        }

        private static void addIfFor(Queue<RecordedEvent> events, RecordedEvent e, long id) {
            if (e.getLong("streamId") == id) {
                events.add(e);
            }
        }

        @Test
        @DisplayName("a handler ending with the peer-closed signal is PEER_CLOSED, logs DEBUG and emits no failure event")
        @Timeout(value = 20, unit = TimeUnit.SECONDS)
        void peerClosedSignalIsQuiet() throws InterruptedException {
            AtomicInteger closes = new AtomicInteger();
            // The connection reports open while the stream throws the signal: classification is by
            // the thrown type, not by state.
            TransportStream stream = writeThrowingStream(8801L, TransportStreamClosedException::peerClosed,
                    true, closes);

            Observed seen = run(8801L, stream, closes, s -> s.write(MemorySegment.NULL, 0));

            assertThat(seen.lifecycle()).singleElement()
                    .satisfies(e -> assertThat(e.getString("outcome")).isEqualTo("PEER_CLOSED"));
            assertThat(seen.failures()).isEmpty();
            assertThat(seen.levels()).containsExactly(Level.FINE);
            assertThat(seen.messages()).singleElement()
                    .satisfies(m -> assertThat(m).contains("8801", ENGINE));
            assertThat(seen.closeCalls()).isEqualTo(1);
        }

        @Test
        @DisplayName("a handler failure after the peer closed is still a failure")
        @Timeout(value = 20, unit = TimeUnit.SECONDS)
        void failureAfterPeerClosedIsStillAFailure() throws InterruptedException {
            AtomicInteger closes = new AtomicInteger();
            TransportStream stream = writeThrowingStream(8802L, TransportStreamClosedException::peerClosed,
                    false, closes);

            Observed seen = run(8802L, stream, closes, s -> {
                try {
                    s.write(MemorySegment.NULL, 0);
                } catch (TransportStreamClosedException closed) {
                    throw new IllegalArgumentException("handler-bug");
                }
            });

            assertThat(seen.lifecycle()).singleElement()
                    .satisfies(e -> assertThat(e.getString("outcome")).isEqualTo("ERROR"));
            assertThat(seen.failures()).singleElement().satisfies(e -> assertThat(e.getString("exceptionClass"))
                    .isEqualTo("java.lang.IllegalArgumentException"));
            assertThat(seen.levels()).containsExactly(Level.WARNING);
            assertThat(seen.messages()).singleElement().satisfies(m -> assertThat(m)
                    .contains("8802", ENGINE, "java.lang.IllegalArgumentException"));
        }

        @Test
        @DisplayName("a failure that wraps the peer-closed signal is still a failure")
        @Timeout(value = 20, unit = TimeUnit.SECONDS)
        void wrappedPeerClosedSignalIsStillAFailure() throws InterruptedException {
            AtomicInteger closes = new AtomicInteger();
            TransportStream stream = writeThrowingStream(8803L, TransportStreamClosedException::peerClosed,
                    true, closes);

            Observed seen = run(8803L, stream, closes, s -> {
                try {
                    s.write(MemorySegment.NULL, 0);
                } catch (TransportStreamClosedException closed) {
                    throw new IllegalStateException("wrapper", closed);
                }
            });

            assertThat(seen.lifecycle()).singleElement()
                    .satisfies(e -> assertThat(e.getString("outcome")).isEqualTo("ERROR"));
            assertThat(seen.failures()).singleElement().satisfies(e -> assertThat(e.getString("exceptionClass"))
                    .isEqualTo("java.lang.IllegalStateException"));
            assertThat(seen.levels()).containsExactly(Level.WARNING);
        }

        @Test
        @DisplayName("a locally closed signal is still a failure")
        @Timeout(value = 20, unit = TimeUnit.SECONDS)
        void locallyClosedSignalIsStillAFailure() throws InterruptedException {
            AtomicInteger closes = new AtomicInteger();
            TransportStream stream = writeThrowingStream(8804L, TransportStreamClosedException::locallyClosed,
                    true, closes);

            Observed seen = run(8804L, stream, closes, s -> s.write(MemorySegment.NULL, 0));

            assertThat(seen.lifecycle()).singleElement()
                    .satisfies(e -> assertThat(e.getString("outcome")).isEqualTo("ERROR"));
            assertThat(seen.failures()).singleElement().satisfies(e -> assertThat(e.getString("exceptionClass"))
                    .isEqualTo(TransportStreamClosedException.class.getName()));
            assertThat(seen.levels()).containsExactly(Level.WARNING);
        }
    }

    // =========================================================================
    // Null stream guard
    // =========================================================================

    @Nested
    @DisplayName("Null stream guard")
    class NullStreamGuard {

        @Test
        @DisplayName("schedule(null) → NullPointerException")
        void nullStreamThrows() {
            PaqsScheduler scheduler = schedulerAtLevel(WatermarkLevel.NORMAL, stream -> {
                // no-op handler — test verifies null guard before handler is reached
            });
            assertThatThrownBy(() -> scheduler.schedule(null))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    // =========================================================================
    // Null priority extractor fallback
    // =========================================================================

    @Nested
    @DisplayName("Priority extractor returns null — falls back to NORMAL")
    class NullPriorityFallback {

        @Test
        @DisplayName("null extractor result → NORMAL priority, handler invoked")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void nullPriorityFallsBackToNormal() throws InterruptedException {
            CountDownLatch latch = new CountDownLatch(1);
            AdmissionController controller = buildController(WatermarkLevel.NORMAL);
            PaqsScheduler sut = new PaqsScheduler(controller, new StreamLoadShedder(ENGINE),
                    stream -> latch.countDown(), stream -> null, ENGINE);

            sut.schedule(stubStream(999L, new AtomicBoolean()));
            assertThat(latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
        }
    }

    // =========================================================================
    // Custom execution backend seam
    // =========================================================================

    @Nested
    @DisplayName("Custom execution backend")
    class CustomExecutionBackend {

        @Test
        @DisplayName("custom backend is invoked with correct thread name and task runs")
        @Timeout(value = TIMEOUT_MS, unit = TimeUnit.MILLISECONDS)
        void customBackendIsInvoked() throws InterruptedException {
            CountDownLatch backendInvoked = new CountDownLatch(1);
            CountDownLatch taskRan = new CountDownLatch(1);
            AtomicReference<String> capturedThreadName = new AtomicReference<>();

            StreamExecutionBackend customBackend = (threadName, task) -> {
                capturedThreadName.set(threadName);
                backendInvoked.countDown();
                task.run();
            };

            AdmissionController controller = buildController(WatermarkLevel.NORMAL);
            PaqsScheduler sut = new PaqsScheduler(
                    controller,
                    new StreamLoadShedder(ENGINE),
                    stream -> taskRan.countDown(),
                    s -> StreamPriority.HIGH,
                    ENGINE,
                    customBackend);

            sut.schedule(stubStream(77L, new AtomicBoolean()));

            assertThat(backendInvoked.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    .as("custom backend must be invoked").isTrue();
            assertThat(taskRan.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    .as("stream handler must be invoked").isTrue();
            assertThat(capturedThreadName.get())
                    .as("thread name must have expected format")
                    .isEqualTo("paqs/" + ENGINE + "/HIGH/77");
        }
    }

    @Nested
    @DisplayName("the window between the drain beginning and the seal")
    class SettleWindow {

        private static final long PAST_THE_WINDOW_NANOS = 1_000_000_000L;

        @Test
        @DisplayName("a stream that takes up work in the window is still waited for")
        void reArmInTheWindowIsHonoured() throws InterruptedException {
            AtomicReference<DrainCoordinator.StreamWork> work = new AtomicReference<>();
            CountDownLatch parked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<Boolean> rearmed = new AtomicReference<>();
            AtomicInteger reads = new AtomicInteger();
            // The second read ends the first park, on the closing thread and before the seal.
            TimeSource source = source(() -> {
                if (reads.incrementAndGet() == 1) {
                    return 0L;
                }
                rearmed.set(work.get().markBusy());
                release.countDown();
                return PAST_THE_WINDOW_NANOS;
            });
            PaqsScheduler sut = ScopedValue.where(TimeKernelProviders.TIME_SOURCE, source).call(
                    () -> schedulerAtLevel(WatermarkLevel.NORMAL, stream -> {
                        work.set(TransportScopes.STREAM_WORK.get());
                        work.get().markIdle();
                        parked.countDown();
                        awaitQuietly(release);
                    }));
            sut.schedule(stubStream(1L, new AtomicBoolean()));
            assertThat(parked.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();

            sut.close();
            release.countDown();

            assertThat(rearmed.get()).as("markBusy() in the window").isTrue();
        }

        @Test
        @DisplayName("a clock that does not move ends the window after one park")
        void heldClockDoesNotHoldTheStop() throws InterruptedException {
            CountDownLatch done = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            PaqsScheduler sut = ScopedValue.where(TimeKernelProviders.TIME_SOURCE, source(() -> 0L)).call(
                    () -> schedulerAtLevel(WatermarkLevel.NORMAL, stream -> {
                        TransportScopes.STREAM_WORK.get().markIdle();
                        done.countDown();
                        awaitQuietly(release);
                    }));
            sut.schedule(stubStream(1L, new AtomicBoolean()));
            assertThat(done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();

            sut.close();
            release.countDown();

            assertThat(sut.drainCoordinator().isSealed()).isTrue();
        }

        @Test
        @DisplayName("with no stream open there is no window")
        void nothingOpenSkipsTheWindow() {
            AtomicInteger reads = new AtomicInteger();
            PaqsScheduler sut = ScopedValue.where(TimeKernelProviders.TIME_SOURCE,
                            source(() -> reads.incrementAndGet()))
                    .call(() -> schedulerAtLevel(WatermarkLevel.NORMAL, stream -> { }));

            sut.close();

            assertThat(reads).hasValue(0);
        }

        private static void awaitQuietly(CountDownLatch latch) {
            try {
                latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private static TimeSource source(java.util.function.LongSupplier nanos) {
            return new TimeSource() {
                @Override
                public long nanoTime() {
                    return nanos.getAsLong();
                }

                @Override
                public java.time.Instant wallTime() {
                    return java.time.Instant.EPOCH;
                }
            };
        }
    }

    private static AdmissionController buildController(WatermarkLevel level) {
        long total = 1_000_000L;
        long allocated = utilizationForLevel(level, total);
        WatermarkManager mgr = new WatermarkManager(stubAllocator(allocated, total));
        mgr.refresh();
        return new AdmissionController(ResourceArbiterTestHelper.expiredGraceArbiter(mgr));
    }

    private static void awaitCounterZero(AdmissionController controller, CountDownLatch latch) {
        while (controller.activeStreamCount() > 0) {
            Thread.onSpinWait();
        }
        latch.countDown();
    }
}
