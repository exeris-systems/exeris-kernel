/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.FlowEngineCapabilities;
import eu.exeris.kernel.spi.flow.FlowEngineConfig;
import eu.exeris.kernel.spi.flow.FlowScheduler;
import eu.exeris.kernel.spi.flow.IdempotencyGuard;
import eu.exeris.kernel.spi.flow.ChoreographyDecision;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowDefinition;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;
import eu.exeris.kernel.spi.flow.model.FlowOutcome;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.flow.model.FlowStepAction;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CoreFlowRuntime - rollback under store failures, errors and close()")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class CoreFlowRuntimeRollbackTest {

    private static final String PERSIST_FAILED = "eu.exeris.kernel.flow.SnapshotPersistFailed";

    private final List<String> compensated = new CopyOnWriteArrayList<>();
    private final AtomicReference<Thread> worker = new AtomicReference<>();
    private final CountDownLatch entered = new CountDownLatch(1);

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = FlowState.class, names = {"COMPENSATING", "FAILED_ROLLEDBACK"})
    @DisplayName("a refused rollback write is attempted twice and each refusal is reported")
    void refusedWriteIsRetriedAndReported(FlowState refused, @TempDir Path directory) throws Exception {
        FakeStore store = new FakeStore(refused, () -> new IllegalStateException("store down"));
        FlowContext context = context("rollback-report-" + refused);
        Path file = directory.resolve("rollback.jfr");

        try (Recording recording = new Recording(); CoreFlowEngine engine = started(store)) {
            recording.enable(PERSIST_FAILED);
            recording.start();
            schedule(engine, context, _ -> FlowOutcome.CONTINUE);
            join();
            recording.dump(file);
        }

        assertThat(compensated).containsExactly("b", "a");
        assertThat(persistFailures(file, context)).containsExactly(refused.name(), refused.name());
    }

    @Test
    @DisplayName("an Error from the store on the COMPENSATING write does not skip a compensation")
    void storeErrorDoesNotSkipCompensations() throws Exception {
        FakeStore store = new FakeStore(FlowState.COMPENSATING, () -> new NoClassDefFoundError("driver"));
        FlowContext context = context("rollback-store-error");

        try (CoreFlowEngine engine = started(store)) {
            schedule(engine, context, _ -> FlowOutcome.CONTINUE);
            join();

            assertThat(compensated).containsExactly("b", "a");
            assertThat(store.state(context)).isEqualTo(FlowState.FAILED_ROLLEDBACK);
            assertThat(engine.stats().failedFlows()).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "COMPENSATING write: {0}")
    @ValueSource(strings = {"refused", "error", "persistence off"})
    @DisplayName("close() lets a rollback without a COMPENSATING row run to its end")
    void rollbackWithoutARowFinishesDuringClose(String write) throws Exception {
        FakeStore store = "persistence off".equals(write) ? null : new FakeStore(FlowState.COMPENSATING,
                () -> "error".equals(write)
                        ? new NoClassDefFoundError("driver") : new IllegalStateException("store down"));
        FlowContext context = context("rollback-no-row-" + write);

        CoreFlowEngine engine = started(store);
        try {
            schedule(engine, context, _ -> {
                if (entered.getCount() == 0) {
                    return FlowOutcome.CONTINUE;
                }
                entered.countDown();
                return blockUntilInterrupted();
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            engine.close();
        }
        join();

        assertThat(compensated).as("nothing could finish it later, so b is repeated").containsExactly("b", "b", "a");
        if (store != null) {
            assertThat(store.state(context)).isEqualTo(FlowState.FAILED_ROLLEDBACK);
        }
    }

    @Test
    @DisplayName("a rollback without a COMPENSATING row hands no interrupt of the close to the next compensation")
    void interruptDoesNotReachTheNextCompensation() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        FlowContext context = context("rollback-restored-flag");

        try (CoreFlowEngine engine = started(null)) {
            engine.scheduler().schedule(engine.plans().compile(engine.plans().newDefinition("rollback")
                    .step("a", _ -> FlowOutcome.CONTINUE, _ -> {
                        interrupted.set(Thread.currentThread().isInterrupted());
                        order.add("a");
                        return FlowOutcome.CONTINUE;
                    })
                    .step("b", _ -> FlowOutcome.CONTINUE, _ -> {
                        worker.set(Thread.currentThread());
                        order.add("b");
                        entered.countDown();
                        try {
                            return blockUntilInterrupted();
                        } catch (IllegalStateException _) {
                            Thread.currentThread().interrupt();
                            return FlowOutcome.CONTINUE;
                        }
                    })
                    .step("boom", _ -> FlowOutcome.FAIL, null)
                    .build()), context);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        }
        join();

        assertThat(order).as("b returned, so it is not repeated").containsExactly("b", "a");
        assertThat(interrupted).as("the flag seen by a").hasValue(false);
    }

    @ParameterizedTest(name = "write attempt {0}")
    @ValueSource(ints = {1, 2})
    @DisplayName("close() during the COMPENSATING write compensates nothing and releases the claims")
    void closeDuringTheCompensatingWriteLeavesTheSagaToRecovery(int blockingAttempt) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        FakeStore store = new FakeStore(FlowState.COMPENSATING, () -> {
            if (attempts.incrementAndGet() < blockingAttempt) {
                return new IllegalStateException("store down");
            }
            entered.countDown();
            blockUntilInterrupted();
            return new IllegalStateException("unreachable");
        });
        AtomicInteger releases = new AtomicInteger();
        IdempotencyGuard guard = new ReleaseCountingGuard(releases);
        FlowContext context = context("rollback-close-in-write-" + blockingAttempt);

        CoreFlowEngine engine = started(store, guard);
        try {
            schedule(engine, context, _ -> FlowOutcome.CONTINUE);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            engine.close();
        }
        join();

        assertThat(compensated).isEmpty();
        assertThat(store.exists(context.instanceIdMost(), context.instanceIdLeast()))
                .as("the saga never had a row").isFalse();
        assertThat(releases).as("a kept claim would skip the step when it is run again").hasValue(1);
    }

    @ParameterizedTest(name = "the interrupted step ends with {0}")
    @ValueSource(strings = {"CONTINUE", "PARK", "FAIL", "an exception"})
    @DisplayName("close() releases the step claims, so a guard that outlives the engine skips nothing")
    void claimsOfAClosingRunAreReleased(String ending) throws Exception {
        FakeStore store = new FakeStore(null, () -> new IllegalStateException("never refused"));
        IdempotencyGuard durableGuard = new CoreIdempotencyGuard();
        FlowContext context = context("close-claims-" + ending);
        AtomicInteger runs = new AtomicInteger();
        FlowStepAction interrupted = _ -> {
            if (runs.incrementAndGet() > 1) {
                return FlowOutcome.CONTINUE;
            }
            entered.countDown();
            try {
                return blockUntilInterrupted();
            } catch (IllegalStateException e) {
                if ("an exception".equals(ending)) {
                    throw e;
                }
                return FlowOutcome.valueOf(ending);
            }
        };

        CoreFlowEngine closed = started(store, durableGuard);
        try {
            closed.scheduler().schedule(interruptible(closed, interrupted), context);
            assertThat(eventually(() -> closed.stats().parkedFlows() == 1 && closed.stats().activeFlows() == 0))
                    .isTrue();
            closed.scheduler().wake(context);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            closed.close();
        }
        assertThat(store.state(context)).as("the interrupted step left no row").isEqualTo(FlowState.PARKED);

        try (CoreFlowEngine restarted = started(store, durableGuard)) {
            interruptible(restarted, interrupted);
            restarted.scheduler().wake(context);
            assertThat(eventually(() -> store.state(context) == FlowState.COMPLETED)).isTrue();
        }
        assertThat(runs).as("no row says that the step had finished").hasValue(2);
    }

    @Test
    @DisplayName("close() releases the claims also when the step restored its interrupt flag")
    void interruptFlagDoesNotReachTheGuard() throws Exception {
        FakeStore store = new FakeStore(null, () -> new IllegalStateException("never refused"));
        IdempotencyGuard durableGuard = new FailingReleaseGuard(() -> Thread.currentThread().isInterrupted());
        FlowContext context = context("close-claims-flag");
        AtomicInteger runs = new AtomicInteger();
        FlowStepAction interrupted = _ -> {
            if (runs.incrementAndGet() > 1) {
                return FlowOutcome.CONTINUE;
            }
            entered.countDown();
            try {
                return blockUntilInterrupted();
            } finally {
                Thread.currentThread().interrupt();
            }
        };

        try (CoreFlowEngine closed = started(store, durableGuard)) {
            closed.scheduler().schedule(interruptible(closed, interrupted), context);
            assertThat(eventually(() -> closed.stats().parkedFlows() == 1 && closed.stats().activeFlows() == 0))
                    .isTrue();
            closed.scheduler().wake(context);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        }

        try (CoreFlowEngine restarted = started(store, durableGuard)) {
            interruptible(restarted, interrupted);
            restarted.scheduler().wake(context);
            assertThat(eventually(() -> store.state(context) == FlowState.COMPLETED)).isTrue();
        }
        assertThat(runs).as("the interrupted step ran again").hasValue(2);
    }

    @Test
    @DisplayName("a guard that cannot release is reported and does not decide how the run ends")
    void failingReleaseIsReported(@TempDir Path directory) throws Exception {
        FlowContext context = context("release-fails");
        AtomicReference<Throwable> escaped = new AtomicReference<>();
        Path file = directory.resolve("release.jfr");

        try (Recording recording = new Recording();
             CoreFlowEngine engine = started(new FakeStore(null, () -> null), new FailingReleaseGuard(() -> true))) {
            recording.enable("eu.exeris.kernel.flow.ClaimReleaseFailed");
            recording.start();
            engine.scheduler().schedule(plan(engine, "rollback", _ -> {
                Thread.currentThread().setUncaughtExceptionHandler((_, failure) -> escaped.set(failure));
                worker.set(Thread.currentThread());
                return FlowOutcome.CONTINUE;
            }, _ -> FlowOutcome.CONTINUE), context);
            join();
            recording.dump(file);

            assertThat(engine.stats().completedFlows()).isEqualTo(1);
        }

        assertThat(escaped).as("what ended the thread").hasValue(null);
        assertThat(RecordingFile.readAllEvents(file)).filteredOn(event ->
                "eu.exeris.kernel.flow.ClaimReleaseFailed".equals(event.getEventType().getName()))
                .singleElement().satisfies(event -> {
                    assertThat(event.getLong("instanceIdMost")).isEqualTo(context.instanceIdMost());
                    assertThat(event.getLong("instanceIdLeast")).isEqualTo(context.instanceIdLeast());
                    assertThat(event.getString("exceptionType")).isEqualTo(IllegalStateException.class.getName());
                });
    }

    @ParameterizedTest(name = "releases the guard refuses: {0}")
    @ValueSource(ints = {0, 1})
    @DisplayName("a step that throws an Error keeps no claim, so a new submission runs it again")
    void errorInAStepKeepsNoClaim(int refusals) throws Exception {
        FlowContext context = context("step-error-" + refusals);
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        IdempotencyGuard guard = new FailingReleaseGuard(() -> calls.incrementAndGet() <= refusals);

        try (CoreFlowEngine engine = started(null, guard)) {
            FlowExecutionPlan plan = plan(engine, "rollback", _ -> FlowOutcome.CONTINUE, _ -> {
                if (runs.incrementAndGet() > 1) {
                    return FlowOutcome.CONTINUE;
                }
                Thread.currentThread().setUncaughtExceptionHandler((_, _) -> { });
                worker.set(Thread.currentThread());
                throw new NoClassDefFoundError("step driver");
            });
            engine.scheduler().schedule(plan, context);
            join();
            engine.scheduler().schedule(plan, context);

            assertThat(eventually(() -> engine.stats().completedFlows() == 1)).isTrue();
            assertThat(runs).as("the step had not finished").hasValue(2);
        }
    }

    @Test
    @DisplayName("a choreography Start for a COMPENSATING row finishes the rollback and runs no step")
    void startFinishesAnInterruptedRollback() {
        FakeStore store = new FakeStore(null, () -> new IllegalStateException("never refused"));
        FlowContext context = context("rollback-start");
        Instant now = Instant.now();
        store.save(new FlowSnapshot(context.instanceIdMost(), context.instanceIdLeast(), "rollback",
                FlowDefinition.INITIAL_VERSION, 2, Optional.of("boom"), FlowState.COMPENSATING,
                now, now.plus(Duration.ofHours(1)), new int[] {0, 1}, new String[] {"a", "b"}, 2,
                new byte[0], FlowSnapshot.SCHEMA_VERSION_INITIAL));

        try (CoreFlowEngine engine = started(store)) {
            FlowExecutionPlan plan = engine.plans().compile(definition(engine, _ -> FlowOutcome.CONTINUE));
            FlowChoreographyBridge bridge = new FlowChoreographyBridge(
                    _ -> new ChoreographyDecision.Start(plan, context.instanceIdMost(), context.instanceIdLeast()),
                    engine.scheduler(), engine.runtime());
            bridge.handle(new EventDescriptor(1L, 2L, 3L, 4L, 0, 0, 0L), EventPayload.empty());

            assertThat(eventually(() -> store.state(context) == FlowState.FAILED_ROLLEDBACK)).isTrue();
            assertThat(compensated).containsExactly("b", "a");
            assertThat(engine.stats().stepExecutions()).as("steps run").isZero();
        }
    }

    @Test
    @DisplayName("an Error from a compensation, with a wake recorded meanwhile, runs no step forward")
    void wakeAfterACompensationErrorRunsNothing() throws Exception {
        FlowContext context = context("rollback-compensation-error");
        CountDownLatch woken = new CountDownLatch(1);

        try (CoreFlowEngine engine = started(null)) {
            schedule(engine, context, _ -> {
                entered.countDown();
                await(woken);
                throw new NoClassDefFoundError("compensation driver");
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            engine.scheduler().wake(context.instanceIdMost(), context.instanceIdLeast());
            woken.countDown();
            join();

            assertThat(engine.stats().stepExecutions()).as("a, b and boom").isEqualTo(3);
            assertThat(engine.stats().activeFlows()).as("no run was launched for the wake").isZero();
        }
    }

    @Test
    @DisplayName("a submission refused at capacity leaves the parked index and the live index as they were")
    void refusalAtCapacityLeavesTheIndicesAsTheyWere() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resumed = new CountDownLatch(1);
        FlowContext saga = context("capacity-saga");
        FlowContext refused = context("capacity-refused");

        try (CoreFlowEngine engine = started(null, 1)) {
            FlowExecutionPlan parking = plan(engine, "parking", _ -> FlowOutcome.PARK, _ -> {
                resumed.countDown();
                await(release);
                return FlowOutcome.CONTINUE;
            });
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            FlowExecutionPlan blocker = plan(engine, "blocker", _ -> {
                entered.countDown();
                await(releaseBlocker);
                return FlowOutcome.CONTINUE;
            }, _ -> FlowOutcome.CONTINUE);

            FlowScheduler scheduler = engine.scheduler();
            scheduler.schedule(parking, saga);
            assertThat(eventually(() -> engine.stats().parkedFlows() == 1 && engine.stats().activeFlows() == 0))
                    .isTrue();
            scheduler.schedule(blocker, context("capacity-blocker"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> scheduler.wake(saga)).isInstanceOf(FlowEngineException.class);
            assertThat(engine.stats().parkedFlows()).as("still parked, and counted").isEqualTo(1);

            assertThatThrownBy(() -> scheduler.schedule(blocker, refused))
                    .isInstanceOf(FlowEngineException.class);
            scheduler.park(refused);
            assertThat(engine.stats().parkedFlows()).as("a refused start left no instance to park").isEqualTo(1);

            releaseBlocker.countDown();
            assertThat(eventually(() -> engine.stats().activeFlows() == 0)).isTrue();
            scheduler.wake(saga);
            assertThat(resumed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.stats().parkedFlows()).as("a running saga is not parked").isZero();
            release.countDown();
        }
    }

    /** Parks, then runs the step under test; the last step keeps its CONTINUE from ending the saga. */
    private static FlowExecutionPlan interruptible(CoreFlowEngine engine, FlowStepAction step) {
        return engine.plans().compile(engine.plans().newDefinition("rollback")
                .step("await", _ -> FlowOutcome.PARK, null)
                .step("work", step, null)
                .step("after", _ -> FlowOutcome.CONTINUE, null)
                .build());
    }

    private static FlowExecutionPlan plan(CoreFlowEngine engine, String name,
                                          FlowStepAction first, FlowStepAction second) {
        return engine.plans().compile(engine.plans().newDefinition(name)
                .step("first", first, null)
                .step("second", second, null)
                .build());
    }

    /** Two compensated steps, then a failing one and one that must never run. */
    private FlowDefinition definition(CoreFlowEngine engine, FlowStepAction lastCompensation) {
        return engine.plans().newDefinition("rollback")
                .step("a", _ -> FlowOutcome.CONTINUE, _ -> {
                    compensated.add("a");
                    return FlowOutcome.CONTINUE;
                })
                .step("b", _ -> FlowOutcome.CONTINUE, ctx -> {
                    compensated.add("b");
                    return lastCompensation.execute(ctx);
                })
                .step("boom", _ -> {
                    worker.set(Thread.currentThread());
                    return FlowOutcome.FAIL;
                }, null)
                .step("ship", _ -> FlowOutcome.CONTINUE, null)
                .build();
    }

    private void schedule(CoreFlowEngine engine, FlowContext context, FlowStepAction lastCompensation) {
        engine.scheduler().schedule(engine.plans().compile(definition(engine, lastCompensation)), context);
    }

    private void join() throws InterruptedException {
        assertThat(eventually(() -> worker.get() != null)).as("the failing step ran").isTrue();
        assertThat(worker.get().join(Duration.ofSeconds(10))).as("the run ended").isTrue();
    }

    private static boolean eventually(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        return condition.getAsBoolean();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static FlowOutcome blockUntilInterrupted() {
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            throw new IllegalStateException("interrupted", e);
        }
        return FlowOutcome.CONTINUE;
    }

    private static List<String> persistFailures(Path file, FlowContext context) throws IOException {
        return RecordingFile.readAllEvents(file).stream()
                .filter(event -> event.getEventType().getName().equals(PERSIST_FAILED))
                .filter(event -> event.getLong("instanceIdMost") == context.instanceIdMost())
                .map((RecordedEvent event) -> event.getString("state"))
                .toList();
    }

    private static CoreFlowEngine started(FlowSnapshotStore store) {
        return started(store, FlowEngineConfig.defaults("defaults").maxConcurrentFlows());
    }

    private static CoreFlowEngine started(FlowSnapshotStore store, IdempotencyGuard guard) {
        return ScopedValue.where(KernelProviders.IDEMPOTENCY_GUARD, guard).call(() -> started(store));
    }

    private static CoreFlowEngine started(FlowSnapshotStore store, int maxConcurrentFlows) {
        FlowEngineConfig defaults = FlowEngineConfig.defaults("CoreFlowRuntimeRollbackTest");
        CoreFlowEngine engine = new CoreFlowEngine(
                new FlowEngineConfig(
                        defaults.engineName(), maxConcurrentFlows, defaults.timeoutDurationNanos(),
                        defaults.maxSteps(), defaults.maxTransitions(), defaults.maxExecutionPlans(),
                        defaults.schedulerQueueCapacity(), defaults.partitionName(), defaults.partitionBytes(),
                        store != null, defaults.compensationEnabled()),
                FlowEngineCapabilities.COMMUNITY.withProvider("core-flow-runtime-rollback-test"));
        if (store == null) {
            engine.start();
        } else {
            ScopedValue.where(KernelProviders.FLOW_SNAPSHOT_STORE, store).run(engine::start);
        }
        return engine;
    }

    private static FlowContext context(String name) {
        UUID id = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        return new HeapFlowContext(id.getMostSignificantBits(), id.getLeastSignificantBits(),
                "rollback", 0, FlowState.CREATED, 0L);
    }

    /** Keeps its claims across engines, and refuses to release them while the condition holds. */
    private record FailingReleaseGuard(BooleanSupplier failing, IdempotencyGuard delegate)
            implements IdempotencyGuard {

        FailingReleaseGuard(BooleanSupplier failing) {
            this(failing, new CoreIdempotencyGuard());
        }

        @Override
        public boolean tryClaimStep(long instanceIdMost, long instanceIdLeast, int stepIndex) {
            return delegate.tryClaimStep(instanceIdMost, instanceIdLeast, stepIndex);
        }

        @Override
        public void releaseInstance(long instanceIdMost, long instanceIdLeast) {
            if (failing.getAsBoolean()) {
                throw new IllegalStateException("guard store unavailable");
            }
            delegate.releaseInstance(instanceIdMost, instanceIdLeast);
        }
    }

    /** Grants every claim and counts the releases. */
    private record ReleaseCountingGuard(AtomicInteger releases) implements IdempotencyGuard {

        @Override
        public boolean tryClaimStep(long instanceIdMost, long instanceIdLeast, int stepIndex) {
            return true;
        }

        @Override
        public void releaseInstance(long instanceIdMost, long instanceIdLeast) {
            releases.incrementAndGet();
        }
    }

    /** Keeps the last accepted row per instance and fails every write of one state. */
    private static final class FakeStore implements FlowSnapshotStore {

        private final ConcurrentMap<UUID, FlowSnapshot> rows = new ConcurrentHashMap<>();
        private final FlowState refused;
        private final Supplier<Throwable> failure;

        FakeStore(FlowState refused, Supplier<Throwable> failure) {
            this.refused = refused;
            this.failure = failure;
        }

        FlowState state(FlowContext context) {
            return load(context.instanceIdMost(), context.instanceIdLeast()).orElseThrow().state();
        }

        @Override
        public void save(FlowSnapshot snapshot) {
            if (snapshot.state() == refused) {
                Throwable thrown = failure.get();
                if (thrown instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) thrown;
            }
            rows.put(new UUID(snapshot.instanceIdMost(), snapshot.instanceIdLeast()), snapshot);
        }

        @Override
        public Optional<FlowSnapshot> load(long instanceIdMost, long instanceIdLeast) {
            return Optional.ofNullable(rows.get(new UUID(instanceIdMost, instanceIdLeast)));
        }

        @Override
        public void delete(long instanceIdMost, long instanceIdLeast) {
            rows.remove(new UUID(instanceIdMost, instanceIdLeast));
        }

        @Override
        public boolean exists(long instanceIdMost, long instanceIdLeast) {
            return rows.containsKey(new UUID(instanceIdMost, instanceIdLeast));
        }
    }
}
