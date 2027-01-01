/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.flow;

import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowDefinition;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;
import eu.exeris.kernel.spi.flow.model.FlowOutcome;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.time.TimeKernelProviders;
import eu.exeris.kernel.spi.time.TimeSource;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TCK: what a saga keeps when something interrupts it: a refused snapshot write, a restart, a
 * {@code close()} or a full engine.
 *
 * <h2>Contract</h2>
 * <ol>
 *   <li><b>Rollback</b> — within one run each owed compensation runs once, in reverse order, whether
 *       or not the snapshot store accepts a write.</li>
 *   <li><b>Restart</b> — a saga persisted as {@link FlowState#COMPENSATING} finishes its rollback and
 *       never executes a step again.</li>
 *   <li><b>Close</b> — {@link FlowEngine#close()} neither compensates the saga it interrupts nor ends
 *       it: a restart runs the interrupted step again.</li>
 *   <li><b>Capacity</b> — a wake that finds no free slot loses no saga. The engine may refuse it, to
 *       be sent again, or keep it; either way the saga passes no more parks than wakes were sent.</li>
 * </ol>
 *
 * <p>The cases over a {@link FaultInjectingFlowSnapshotStore} hold for an engine on a store without
 * durable execution, which is what that store reports whatever it wraps. An engine that owns its rows
 * through a lease waits for the store instead (ADR-116 obligation 3.6).
 *
 * @since 1.0
 * @see AbstractSagaRecoveryTck
 */
@DisplayName("Saga Rollback TCK")
public abstract class AbstractSagaRollbackTck {

    private static final int MAX_CONCURRENT = 64;
    private static final long JOIN_SECONDS = 5L;

    /**
     * Creates an unstarted engine over {@code store}, or with snapshot persistence off when
     * {@code store} is {@code null}. Compensation is enabled, and the engine reads the
     * {@link TimeSource} bound while it starts. The TCK calls {@code start()} and {@code close()}.
     *
     * @param store              the store the engine must use, or {@code null}
     * @param maxConcurrentFlows the admission limit
     * @return a new, unstarted engine
     */
    protected abstract FlowEngine createEngine(FlowSnapshotStore store, int maxConcurrentFlows);

    /**
     * Returns the store that outlives an engine: two engines created over it are the same deployment
     * before and after a restart.
     *
     * @return the same store on every call within one test
     */
    protected abstract FlowSnapshotStore snapshotStore();

    private FlowEngine engine;
    private final List<FlowEngine> extraEngines = new ArrayList<>();

    /** Creates the contract; each test creates and starts its own engine. */
    public AbstractSagaRollbackTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    @BeforeEach
    final void setUp() {
        engine = newEngine();
        engine.start();
    }

    @AfterEach
    final void tearDown() {
        try {
            if (engine != null) {
                engine.close();
            }
        } finally {
            extraEngines.forEach(FlowEngine::close);
            extraEngines.clear();
        }
    }

    private boolean snapshotExists(FlowContext ctx) {
        return snapshotStore().exists(ctx.instanceIdMost(), ctx.instanceIdLeast());
    }

    private Optional<FlowSnapshot> loadSnapshot(FlowContext ctx) {
        return snapshotStore().load(ctx.instanceIdMost(), ctx.instanceIdLeast());
    }

    private static boolean awaitCondition(BooleanSupplier condition, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(1_000_000L);
        }
        return false;
    }

    private FlowEngine newEngine() {
        return createEngine(snapshotStore(), MAX_CONCURRENT);
    }

    private FlowEngine started(FlowSnapshotStore store, int maxConcurrentFlows) {
        FlowEngine created = createEngine(store, maxConcurrentFlows);
        extraEngines.add(created);
        created.start();
        return created;
    }

    /** Records every thread that ran an action, so a case can join them all. */
    private static final class Workers {

        private final Set<Thread> seen = ConcurrentHashMap.newKeySet();

        void recordCurrent() {
            seen.add(Thread.currentThread());
        }

        void join() {
            for (Thread thread : seen) {
                try {
                    assertThat(thread.join(Duration.ofSeconds(JOIN_SECONDS)))
                            .as("flow worker ended").isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** Sends a wake the engine is free to refuse; {@code false} if it did. */
    private static boolean tryWake(FlowEngine target, FlowContext ctx) {
        try {
            target.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast());
            return true;
        } catch (FlowEngineException _) {
            return false;
        }
    }

    private static FlowContext newContext(String definition) {
        return TestFlowContexts.create(UUID.randomUUID().toString(), definition);
    }

    /** How the forward path of a rolled-back saga fails. */
    enum Trigger { FAIL_OUTCOME, THROWING_STEP, TIMEOUT }

    /** A rollback runs each owed compensation once, whatever the snapshot store does. */
    @Nested
    @DisplayName("Snapshot write failure during a rollback")
    class SnapshotWriteFailureDuringRollback {

        @ParameterizedTest(name = "{0}, {2} refused write(s) of {1}")
        @CsvSource({
                "FAIL_OUTCOME,  COMPENSATING,      0",
                "THROWING_STEP, COMPENSATING,      0",
                "TIMEOUT,       COMPENSATING,      0",
                "FAIL_OUTCOME,  COMPENSATING,      1",
                "THROWING_STEP, COMPENSATING,      1",
                "TIMEOUT,       COMPENSATING,      1",
                "FAIL_OUTCOME,  COMPENSATING,      100",
                "THROWING_STEP, COMPENSATING,      100",
                "TIMEOUT,       COMPENSATING,      100",
                "FAIL_OUTCOME,  FAILED_ROLLEDBACK, 1",
                "THROWING_STEP, FAILED_ROLLEDBACK, 1",
                "TIMEOUT,       FAILED_ROLLEDBACK, 1",
                "FAIL_OUTCOME,  FAILED_ROLLEDBACK, 100",
                "THROWING_STEP, FAILED_ROLLEDBACK, 100",
                "TIMEOUT,       FAILED_ROLLEDBACK, 100"
        })
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("each owed compensation runs exactly once")
        void compensationRunsExactlyOnce(Trigger trigger, FlowState failingState, int failures) {
            AtomicLongClock clock = new AtomicLongClock();
            FaultInjectingFlowSnapshotStore store =
                    new FaultInjectingFlowSnapshotStore(snapshotStore(), failingState, failures);
            FlowEngine faulty = createEngine(store, MAX_CONCURRENT);
            extraEngines.add(faulty);
            ScopedValue.where(TimeKernelProviders.TIME_SOURCE, clock).run(faulty::start);

            Workers workers = new Workers();
            List<String> compensations = new CopyOnWriteArrayList<>();
            FlowContext ctx = newContext("rollback-fault-saga");
            FlowDefinition def = faulty.plans().newDefinition("rollback-fault-saga")
                    .step("a", _ -> { workers.recordCurrent(); return FlowOutcome.CONTINUE; },
                            _ -> { compensations.add("a"); return FlowOutcome.CONTINUE; })
                    .step("b", _ -> {
                        if (trigger == Trigger.TIMEOUT) {
                            clock.advance(Duration.ofHours(1));
                        }
                        return FlowOutcome.CONTINUE;
                    }, _ -> { compensations.add("b"); return FlowOutcome.CONTINUE; })
                    .step("boom", _ -> {
                        if (trigger == Trigger.THROWING_STEP) {
                            throw new IllegalStateException("step failure");
                        }
                        return FlowOutcome.FAIL;
                    }, null)
                    .build();
            faulty.scheduler().schedule(faulty.plans().compile(def), ctx);
            assertThat(awaitCondition(() -> !workers.seen.isEmpty(), 5)).isTrue();
            workers.join();

            String observed = "trigger=" + trigger + " failingState=" + failingState
                    + " refusedWrites=" + store.refusedWrites() + " compensations=" + compensations
                    + " failedFlows=" + faulty.stats().failedFlows()
                    + " compensationsRun=" + faulty.stats().compensationsRun()
                    + " activeFlows=" + faulty.stats().activeFlows();
            assertThat(compensations).as(observed).containsExactly("b", "a");
            assertThat(faulty.stats().failedFlows()).as(observed).isEqualTo(1);
            if (failingState == FlowState.COMPENSATING || failures <= 1) {
                assertThat(loadSnapshot(ctx).map(FlowSnapshot::state)).as("row: " + observed)
                        .contains(FlowState.FAILED_ROLLEDBACK);
            }
        }
    }

    /** A clock the case advances, starting at the system clock. */
    private static final class AtomicLongClock implements TimeSource {

        private final AtomicLong offset = new AtomicLong();

        void advance(Duration by) {
            offset.addAndGet(by.toNanos());
        }

        @Override
        public long nanoTime() {
            return System.nanoTime() + offset.get();
        }

        @Override
        public Instant wallTime() {
            return Instant.now().plusNanos(offset.get());
        }
    }

    /** A saga persisted mid-rollback never resumes forward execution. */
    @Nested
    @DisplayName("Restart in the middle of a rollback")
    class RestartMidRollback {

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("scheduling a COMPENSATING row that no engine owns finishes the rollback and runs no step")
        void scheduleOnCompensatingRowNeverResumesForward() {
            Rollback rollback = new Rollback();
            rollback.release.countDown();
            snapshotStore().save(interruptedRollback(rollback.ctx));

            engine.scheduler().schedule(engine.plans().compile(rollback.definition(engine)), rollback.ctx);
            assertThat(awaitCondition(() -> loadSnapshot(rollback.ctx).orElseThrow().state().isTerminal(), 5))
                    .as("the rollback ends").isTrue();
            rollback.workers.join();

            assertThat(loadSnapshot(rollback.ctx).orElseThrow().state()).isEqualTo(FlowState.FAILED_ROLLEDBACK);
            assertThat(rollback.compensationStarts.get()).as("compensations").isEqualTo(1);
            assertThat(rollback.failingStepRuns.get()).as("runs of the step that had failed").isZero();
            assertThat(rollback.laterStepRuns.get()).as("steps run forward").isZero();
        }

        /** The row an engine left when it died after "charge" failed and before "reserve" was undone. */
        private FlowSnapshot interruptedRollback(FlowContext ctx) {
            Instant now = Instant.now();
            return new FlowSnapshot(ctx.instanceIdMost(), ctx.instanceIdLeast(), ctx.definitionName(),
                    FlowDefinition.INITIAL_VERSION, 1, Optional.of("charge"), FlowState.COMPENSATING,
                    now, now.plus(Duration.ofHours(1)), new int[] {0}, new String[] {"reserve"}, 1,
                    new byte[0], FlowSnapshot.SCHEMA_VERSION_INITIAL);
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("the parked-recovery path never runs a COMPENSATING row forward")
        void parkedRecoveryNeverRunsForward() {
            Rollback rollback = crashMidRollback();
            FlowEngine rebuilt = newEngine();
            extraEngines.add(rebuilt);
            rebuilt.start();
            rebuilt.plans().compile(rollback.definition(rebuilt));

            boolean looked = rebuilt.scheduler()
                    .lookupParked(rollback.ctx.instanceIdMost(), rollback.ctx.instanceIdLeast()).isPresent();
            Throwable refusal = Assertions.catchThrowable(() -> rebuilt.scheduler()
                    .wake(rollback.ctx.instanceIdMost(), rollback.ctx.instanceIdLeast()));
            boolean listed = snapshotStore().listParked().stream()
                    .anyMatch(row -> row.instanceIdMost() == rollback.ctx.instanceIdMost());
            String observed = "lookupParked=" + looked + " wake=" + refusal + " listed=" + listed
                    + " row=" + loadSnapshot(rollback.ctx).orElseThrow().state();
            assertThat(rollback.laterStepRuns.get()).as(observed).isZero();
            assertThat(rollback.failingStepRuns.get()).as(observed).isEqualTo(1);
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("a park or a wake of an instance that is rolling back neither re-parks it nor runs it forward")
        void parkAndWakeDuringRollbackAreNotHonoured() {
            Rollback rollback = crashMidRollback();

            engine.scheduler().park(rollback.ctx);
            FlowState afterPark = loadSnapshot(rollback.ctx).orElseThrow().state();
            tryWake(engine, rollback.ctx);
            rollback.release.countDown();
            rollback.workers.join();

            assertThat(afterPark).isEqualTo(FlowState.COMPENSATING);
            assertThat(loadSnapshot(rollback.ctx).orElseThrow().state()).isEqualTo(FlowState.FAILED_ROLLEDBACK);
            assertThat(rollback.laterStepRuns.get()).as("steps run forward").isZero();
            assertThat(rollback.compensationStarts.get()).as("compensations").isEqualTo(1);
        }

        private final class Rollback {

            private final FlowContext ctx = newContext("mid-rollback-saga");
            private final Workers workers = new Workers();
            private final AtomicInteger failingStepRuns = new AtomicInteger();
            private final AtomicInteger laterStepRuns = new AtomicInteger();
            private final AtomicInteger compensationStarts = new AtomicInteger();
            private final CountDownLatch inCompensation = new CountDownLatch(1);
            private final CountDownLatch release = new CountDownLatch(1);

            private FlowDefinition definition(FlowEngine target) {
                return target.plans().newDefinition("mid-rollback-saga")
                        .step("reserve", _ -> FlowOutcome.CONTINUE, _ -> {
                            workers.recordCurrent();
                            if (compensationStarts.incrementAndGet() == 1) {
                                inCompensation.countDown();
                                awaitLatch(release);
                            }
                            return FlowOutcome.CONTINUE;
                        })
                        .step("charge", _ -> {
                            workers.recordCurrent();
                            return failingStepRuns.incrementAndGet() == 1 ? FlowOutcome.FAIL : FlowOutcome.CONTINUE;
                        }, null)
                        .step("ship", _ -> {
                            workers.recordCurrent();
                            laterStepRuns.incrementAndGet();
                            return FlowOutcome.CONTINUE;
                        }, null)
                        .build();
            }
        }

        /** Leaves the first engine stuck inside a compensation: the row says COMPENSATING. */
        private Rollback crashMidRollback() {
            Rollback rollback = new Rollback();
            engine.scheduler().schedule(engine.plans().compile(rollback.definition(engine)), rollback.ctx);
            awaitLatch(rollback.inCompensation);
            assertThat(loadSnapshot(rollback.ctx).orElseThrow().state()).isEqualTo(FlowState.COMPENSATING);
            return rollback;
        }
    }

    /** A close is not a failure of the step it interrupts. */
    @Nested
    @DisplayName("close() while a resumed step is running")
    class CloseDuringRunningStep {

        @ParameterizedTest(name = "throws on interrupt: {0}")
        @ValueSource(booleans = {false, true})
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("nothing is compensated, and the saga can still be resumed")
        void interruptedStepIsNotCompensated(boolean throwsOnInterrupt) {
            InterruptedSaga saga = closeDuringShip(throwsOnInterrupt);

            FlowState row = loadSnapshot(saga.ctx).orElseThrow().state();
            assertThat(row.isTerminal() || row == FlowState.COMPENSATING)
                    .as("the row can be resumed: %s", row).isFalse();
            assertThat(saga.compensated.get()).as("compensations").isZero();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("a step that throws when interrupted runs again after a restart, and the saga completes")
        void interruptedStepRunsAgainAfterRestart() {
            InterruptedSaga saga = closeDuringShip(true);

            FlowEngine rebuilt = newEngine();
            extraEngines.add(rebuilt);
            rebuilt.start();
            FlowExecutionPlan plan = rebuilt.plans().compile(saga.definition(rebuilt, true));
            if (loadSnapshot(saga.ctx).orElseThrow().state() == FlowState.PARKED) {
                rebuilt.scheduler().wake(saga.ctx.instanceIdMost(), saga.ctx.instanceIdLeast());
            } else {
                rebuilt.scheduler().schedule(plan, saga.ctx);
            }

            assertThat(awaitCondition(() -> loadSnapshot(saga.ctx).orElseThrow().state()
                    == FlowState.COMPLETED, 5)).as("the saga completes").isTrue();
            saga.workers.join();
            assertThat(saga.shipRuns.get()).as("runs of the interrupted step").isEqualTo(2);
            assertThat(saga.compensated.get()).as("compensations").isZero();
        }

        private InterruptedSaga closeDuringShip(boolean throwsOnInterrupt) {
            InterruptedSaga saga = new InterruptedSaga();
            engine.scheduler().schedule(engine.plans().compile(saga.definition(engine, throwsOnInterrupt)), saga.ctx);
            assertThat(awaitCondition(() -> snapshotExists(saga.ctx)
                    && loadSnapshot(saga.ctx).orElseThrow().state() == FlowState.PARKED, 5)).isTrue();
            saga.workers.join();
            engine.scheduler().wake(saga.ctx);
            awaitLatch(saga.inShip);

            engine.close();
            engine = null;
            saga.workers.join();
            return saga;
        }

        /** Parks once, then blocks in "ship" the first time that step runs. */
        private final class InterruptedSaga {

            private final FlowContext ctx = newContext("close-saga");
            private final Workers workers = new Workers();
            private final CountDownLatch inShip = new CountDownLatch(1);
            private final AtomicInteger shipRuns = new AtomicInteger();
            private final AtomicInteger compensated = new AtomicInteger();

            private FlowDefinition definition(FlowEngine target, boolean throwsOnInterrupt) {
                return target.plans().newDefinition("close-saga")
                        .step("reserve", _ -> {
                            workers.recordCurrent();
                            return FlowOutcome.CONTINUE;
                        }, _ -> {
                            compensated.incrementAndGet();
                            return FlowOutcome.CONTINUE;
                        })
                        .step("await-payment", _ -> FlowOutcome.PARK, null)
                        .step("ship", _ -> ship(throwsOnInterrupt), null)
                        .build();
            }

            private FlowOutcome ship(boolean throwsOnInterrupt) {
                workers.recordCurrent();
                if (shipRuns.incrementAndGet() > 1) {
                    return FlowOutcome.CONTINUE;
                }
                inShip.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    if (throwsOnInterrupt) {
                        throw new IllegalStateException("interrupted", e);
                    }
                }
                return FlowOutcome.PARK;
            }
        }
    }

    /** A close in the middle of a rollback leaves the row COMPENSATING, and a restart finishes it. */
    @Nested
    @DisplayName("close() while a rollback is running")
    class CloseDuringRollback {

        @ParameterizedTest(name = "blocked in the compensation of {0}, throws on interrupt: {1}")
        @CsvSource({
                "book,    true,  COMPENSATING",
                "book,    false, COMPENSATING",
                "reserve, true,  COMPENSATING",
                "reserve, false, FAILED_ROLLEDBACK"
        })
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("no further compensation starts, and the rebuilt engine runs those still owed")
        void rollbackContinuesAfterRestart(String blockedIn, boolean throwsOnInterrupt, FlowState afterClose) {
            FlowContext ctx = newContext("close-rollback-saga");
            Workers workers = new Workers();
            CountDownLatch blocked = new CountDownLatch(1);
            AtomicInteger forward = new AtomicInteger();
            List<String> finished = new CopyOnWriteArrayList<>();
            FlowDefinition def = engine.plans().newDefinition("close-rollback-saga")
                    .step("reserve", _ -> { forward.incrementAndGet(); return FlowOutcome.CONTINUE; },
                            _ -> compensate("reserve", blockedIn, throwsOnInterrupt, blocked, workers, finished))
                    .step("book", _ -> { forward.incrementAndGet(); return FlowOutcome.CONTINUE; },
                            _ -> compensate("book", blockedIn, throwsOnInterrupt, blocked, workers, finished))
                    .step("boom", _ -> { forward.incrementAndGet(); return FlowOutcome.FAIL; }, null)
                    .step("ship", _ -> { forward.incrementAndGet(); return FlowOutcome.CONTINUE; }, null)
                    .build();
            engine.scheduler().schedule(engine.plans().compile(def), ctx);
            awaitLatch(blocked);

            engine.close();
            engine = null;
            workers.join();

            assertThat(loadSnapshot(ctx).orElseThrow().state()).as("row after close").isEqualTo(afterClose);
            if ("book".equals(blockedIn)) {
                assertThat(finished).as("the next compensation did not start").doesNotContain("reserve");
            }

            finished.clear();
            FlowEngine rebuilt = newEngine();
            extraEngines.add(rebuilt);
            rebuilt.start();
            rebuilt.scheduler().schedule(rebuilt.plans().compile(def), ctx);
            assertThat(awaitCondition(() -> loadSnapshot(ctx).orElseThrow().state()
                    == FlowState.FAILED_ROLLEDBACK, 5)).as("the rollback ends").isTrue();
            workers.join();

            if (afterClose == FlowState.FAILED_ROLLEDBACK) {
                assertThat(finished).as("nothing was owed").isEmpty();
            } else if ("book".equals(blockedIn) && throwsOnInterrupt) {
                assertThat(finished).as("book was not undone, so it runs again").containsExactly("book", "reserve");
            } else {
                // An engine that checkpoints each compensation does not repeat the one that finished.
                assertThat(finished).as("reserve is owed; repeating book is allowed")
                        .isIn(List.of("reserve"), List.of("book", "reserve"));
            }
            assertThat(forward.get()).as("steps run, none after the restart").isEqualTo(3);
        }

        private static FlowOutcome compensate(String name, String blockedIn, boolean throwsOnInterrupt,
                                              CountDownLatch blocked, Workers workers, List<String> finished) {
            workers.recordCurrent();
            if (name.equals(blockedIn) && blocked.getCount() > 0) {
                blocked.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    if (throwsOnInterrupt) {
                        throw new IllegalStateException("interrupted", e);
                    }
                }
            }
            finished.add(name);
            return FlowOutcome.CONTINUE;
        }
    }

    /** A wake that finds no free slot loses nothing, whether the engine refuses it or keeps it. */
    @Nested
    @DisplayName("Wake at maxConcurrentFlows")
    class WakeAtCapacity {

        /** Longer than the recovery interval of an engine that picks a kept wake up from its store. */
        private static final int KEPT_WAKE_SECONDS = 45;
        private static final int ROUNDS = 100;

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("control: with a free slot a parked saga without a durable row wakes")
        void freeSlotNoRow() {
            directWake(null, false);
        }

        @Test
        @Timeout(value = 90, unit = TimeUnit.SECONDS)
        @DisplayName("direct wake at capacity, durable row: the saga resumes exactly once")
        void directWakeWithRow() {
            directWake(snapshotStore(), true);
        }

        @Test
        @Timeout(value = 90, unit = TimeUnit.SECONDS)
        @DisplayName("direct wake at capacity, persistence off: the saga resumes exactly once")
        void directWakeWithoutRow() {
            directWake(null, true);
        }

        @Test
        @Timeout(value = 90, unit = TimeUnit.SECONDS)
        @DisplayName("direct wake at capacity, PARK write refused: the saga resumes exactly once")
        void directWakeWithRefusedParkWrite() {
            directWake(new FaultInjectingFlowSnapshotStore(snapshotStore(), FlowState.PARKED, 100), true);
        }

        private void directWake(FlowSnapshotStore store, boolean full) {
            FlowEngine small = started(store, 1);
            Workers parked = new Workers();
            Workers blockerWorkers = new Workers();
            Workers resumed = new Workers();
            AtomicInteger post = new AtomicInteger();
            CountDownLatch blockerIn = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FlowDefinition def = small.plans().newDefinition("capacity-saga")
                    .step("await", _ -> { parked.recordCurrent(); return FlowOutcome.PARK; }, null)
                    .step("post", _ -> { resumed.recordCurrent(); post.incrementAndGet(); return FlowOutcome.CONTINUE; }, null)
                    .build();
            FlowDefinition blocker = small.plans().newDefinition("blocker")
                    .step("hold", _ -> {
                        blockerWorkers.recordCurrent();
                        blockerIn.countDown();
                        awaitLatch(release);
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build();
            FlowExecutionPlan plan = small.plans().compile(def);
            FlowExecutionPlan blockerPlan = small.plans().compile(blocker);
            FlowContext ctx = newContext("capacity-saga");
            small.scheduler().schedule(plan, ctx);
            assertThat(awaitCondition(() -> !parked.seen.isEmpty(), 5)).isTrue();
            parked.join();

            boolean kept = false;
            if (full) {
                small.scheduler().schedule(blockerPlan, newContext("blocker"));
                awaitLatch(blockerIn);
                kept = tryWake(small, ctx);
                assertThat(post.get()).as("there is no slot to resume in").isZero();
                release.countDown();
                blockerWorkers.join();
            }
            if (!kept) {
                assertThat(tryWake(small, ctx)).as("the saga is still there to be woken").isTrue();
            }
            assertThat(awaitCondition(() -> post.get() == 1, KEPT_WAKE_SECONDS)).as("the saga resumes").isTrue();
            resumed.join();
            assertThat(awaitCondition(() -> small.stats().activeFlows() == 0, 5)).isTrue();
            assertThat(post.get()).as("resumed exactly once").isEqualTo(1);
        }

        /**
         * The case is a race between the draining run's re-launch and another wake, so it is repeated
         * for a number of rounds. An engine that keeps its wakes need not ever lose the race, so no
         * round is required to; a binding of an engine that can lose it pins that case itself.
         */
        @Test
        @Timeout(value = 60, unit = TimeUnit.SECONDS)
        @DisplayName("deferred wake that finds no slot, persistence off: the saga is not lost and passes no park for free")
        void deferredWakeWithoutRow() {
            deferred(null);
        }

        @Test
        @Timeout(value = 60, unit = TimeUnit.SECONDS)
        @DisplayName("deferred wake that finds no slot, durable row: the saga is not lost and passes no park for free")
        void deferredWakeWithRow() {
            deferred(snapshotStore());
        }

        private void deferred(FlowSnapshotStore store) {
            FlowEngine small = started(store, 1);
            int provoked = 0;
            for (int round = 0; round < ROUNDS && provoked < 5; round++) {
                DeferredRound current = new DeferredRound(small, round);
                if (current.deferredWakeFoundNoSlot()) {
                    provoked++;
                    current.assertNotLostAndNoParkPassedForFree();
                }
            }
        }
    }

    /**
     * One saga with three parks, and parked blockers whose wakes compete for the only slot while the
     * saga leaves its first run. A wake of a parked instance reads no store, so the blockers retry
     * fast enough to meet that moment whatever store is bound.
     */
    private static final class DeferredRound {

        private static final int BLOCKERS = 3;

        private final FlowEngine target;
        private final FlowContext ctx;
        private final FlowExecutionPlan saga;
        private final FlowExecutionPlan blocker;
        private final Workers first = new Workers();
        private final Workers again = new Workers();
        private final Workers other = new Workers();
        private final CountDownLatch inStep = new CountDownLatch(1);
        private final CountDownLatch leave = new CountDownLatch(1);
        private final CountDownLatch answeredOnce = new CountDownLatch(BLOCKERS);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger held = new AtomicInteger();
        private final AtomicInteger secondPark = new AtomicInteger();
        private final AtomicInteger thirdPark = new AtomicInteger();
        private final AtomicInteger post = new AtomicInteger();

        private DeferredRound(FlowEngine target, int round) {
            this.target = target;
            this.ctx = newContext("deferred-saga-" + round);
            this.saga = target.plans().compile(target.plans().newDefinition("deferred-saga-" + round)
                    .step("await-1", _ -> {
                        first.recordCurrent();
                        inStep.countDown();
                        awaitLatch(leave);
                        return FlowOutcome.PARK;
                    }, null)
                    .step("await-2", _ -> {
                        again.recordCurrent();
                        secondPark.incrementAndGet();
                        return FlowOutcome.PARK;
                    }, null)
                    .step("await-3", _ -> {
                        again.recordCurrent();
                        thirdPark.incrementAndGet();
                        return FlowOutcome.PARK;
                    }, null)
                    .step("post", _ -> {
                        again.recordCurrent();
                        post.incrementAndGet();
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build());
            this.blocker = target.plans().compile(target.plans().newDefinition("blocker-" + round)
                    .step("await", _ -> FlowOutcome.PARK, null)
                    .step("hold", _ -> {
                        other.recordCurrent();
                        held.incrementAndGet();
                        awaitLatch(release);
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build());
        }

        /** Wakes the saga inside its first step, then lets its re-launch race the blocker. */
        private boolean deferredWakeFoundNoSlot() {
            List<FlowContext> blockers = parkBlockers();
            scheduleWhenFree(saga, ctx);
            awaitLatch(inStep);
            target.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast());

            List<Thread> competitors = blockers.stream()
                    .map(parked -> Thread.ofPlatform().start(() -> wakeUntilAccepted(parked)))
                    .toList();
            awaitLatch(answeredOnce);
            leave.countDown();
            first.join();
            boolean noSlot = isParked() && secondPark.get() == 0;
            release.countDown();
            assertThat(awaitCondition(() -> competitors.stream().noneMatch(Thread::isAlive), 10)).isTrue();
            assertThat(awaitCondition(() -> held.get() == BLOCKERS, 10)).as("every blocker ran").isTrue();
            other.join();
            if (!noSlot) {
                awaitSecondPark();
            }
            return noSlot;
        }

        private List<FlowContext> parkBlockers() {
            List<FlowContext> blockers = new ArrayList<>();
            for (int index = 0; index < BLOCKERS; index++) {
                FlowContext parked = newContext("blocker");
                scheduleWhenFree(blocker, parked);
                blockers.add(parked);
            }
            awaitIdle();
            return blockers;
        }

        /** A wake an engine has kept may take the slot at any moment, so a refusal is not final. */
        private void scheduleWhenFree(FlowExecutionPlan plan, FlowContext context) {
            assertThat(awaitCondition(() -> {
                try {
                    target.scheduler().schedule(plan, context);
                    return true;
                } catch (FlowEngineException _) {
                    return false;
                }
            }, 10)).as("a slot is free in the end").isTrue();
        }

        private void wakeUntilAccepted(FlowContext parked) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean accepted = tryWake(target, parked);
            answeredOnce.countDown();
            while (!accepted && System.nanoTime() < deadline) {
                accepted = tryWake(target, parked);
            }
        }

        /** Two wakes were sent in all: the second park is reached, and the third is never passed. */
        private void assertNotLostAndNoParkPassedForFree() {
            awaitIdle();
            assertThat(tryWake(target, ctx)).as("the saga is still there to be woken").isTrue();
            awaitSecondPark();
            awaitIdle();
            assertThat(awaitCondition(this::isParked, 5)).as("it waits for a further wake").isTrue();
            assertThat(thirdPark.get()).as("visits to the third park").isLessThanOrEqualTo(1);
            assertThat(post.get()).as("steps past the third park").isZero();
        }

        private void awaitSecondPark() {
            assertThat(awaitCondition(() -> secondPark.get() == 1, 5)).as("the second park is reached").isTrue();
            again.join();
        }

        private void awaitIdle() {
            assertThat(awaitCondition(() -> target.stats().activeFlows() == 0, 5)).as("the slot is free").isTrue();
        }

        private boolean isParked() {
            return target.scheduler().lookupParked(ctx.instanceIdMost(), ctx.instanceIdLeast()).isPresent();
        }
    }
}
