/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.flow;

import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowDefinition;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;
import eu.exeris.kernel.spi.flow.model.FlowOutcome;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.flow.model.FlowStepAction;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: Abstract base for Flow / Saga recovery verification.
 *
 * <h2>Contract</h2>
 * <p>Verifies that the {@link FlowEngine} correctly resumes or compensates a saga
 * after a catastrophic failure, and that replayed flows never trigger duplicate
 * business actions.
 *
 * <h2>SPI used — nothing invented</h2>
 * <ul>
 *   <li>{@link FlowEngine} — start / close / plans() / scheduler()</li>
 *   <li>{@link FlowSnapshotStore} — save / load / exists (checkpoint persistence)</li>
 *   <li>{@link FlowContext} — instanceIdMost / instanceIdLeast / currentStep / state</li>
 *   <li>{@link FlowState} — RUNNING / PARKED / COMPENSATING / FAILED_ROLLEDBACK</li>
 *   <li>{@link FlowOutcome} — CONTINUE / PARK / FAIL</li>
 * </ul>
 *
 * <h2>Scenarios</h2>
 * <ol>
 *   <li><b>Mid-Saga Kill</b> — engine is force-closed while a flow is PARKED; after rebuild
 *       the snapshot must exist and the flow must resume from the checkpoint step.</li>
 *   <li><b>Idempotency</b> — re-scheduling a COMPLETED flow context must not re-execute
 *       the business step.</li>
 *   <li><b>Compensation</b> — a step returning {@link FlowOutcome#FAIL} must drive the
 *       engine to execute compensation actions in reverse step order.</li>
 *   <li><b>Finished instance across a restart</b> — a completed instance is neither run again
 *       nor offered as parked by an engine rebuilt on the same store.</li>
 * </ol>
 *
 * <p>A binding of this suite also binds {@link AbstractSagaRollbackTck}, which holds the engine to what
 * happens when a store refuses a write, a close or a restart interrupts a rollback, or a wake finds no
 * free slot. Nothing here fails when that binding is missing.
 *
 * <h2>Usage</h2>
 * {@snippet lang="java" :
 * class CommunityFlowSagaRecoveryTest extends AbstractSagaRecoveryTck {
 *     @Override protected FlowEngine  createEngine()  { return provider.createEngine(cfg); }
 *     @Override protected FlowEngine  rebuildEngine() { return provider.createEngine(cfg); }
 *     @Override protected FlowSnapshotStore snapshotStore() { return sharedStore; }
 * }
 * }
 *
 * @since 0.5
 * @see AbstractFlowEngineTck
 * @see AbstractFlowSchedulerTck
 */
@DisplayName("Saga Recovery TCK")
public abstract class AbstractSagaRecoveryTck {

    // =========================================================================
    // Template methods
    // =========================================================================

    /**
     * Creates an unstarted fresh {@link FlowEngine} (first boot). The TCK calls {@code start()}.
     *
     * @return a new, unstarted engine instance
     */
    protected abstract FlowEngine createEngine();

    /**
     * Creates an unstarted second {@link FlowEngine} backed by the <em>same</em>
     * {@link FlowSnapshotStore} — simulates JVM restart without snapshot loss.
     * The TCK calls {@code start()} after this method returns.
     *
     * @return a new, unstarted engine instance sharing the same snapshot store
     */
    protected abstract FlowEngine rebuildEngine();

    /**
     * Returns the {@link FlowSnapshotStore} shared between both engine instances.
     * Must be the same store used by both {@link #createEngine()} and {@link #rebuildEngine()}.
     *
     * @return the store shared by {@link #createEngine()} and {@link #rebuildEngine()}
     */
    protected abstract FlowSnapshotStore snapshotStore();

    /**
     * Creates an unstarted {@link FlowEngine} whose terminal-state catalogue is bounded at
     * {@code terminalCatalogMaxSize} entries, with snapshot persistence on and backed by the
     * <em>same</em> {@link FlowSnapshotStore} as {@link #createEngine()}. The TCK calls
     * {@code start()}.
     *
     * <p>Every binding MUST override this: a bounded catalogue is the one mode in which the durable
     * row, not memory, answers a resubmit of a finished instance, and a binding that cannot be
     * configured with a bound has no way to show that it honours that. The default throws instead of
     * skipping, because a skipped case reports green.
     *
     * @param terminalCatalogMaxSize the catalogue bound; always positive
     * @return a new, unstarted engine sharing the snapshot store
     * @throws UnsupportedOperationException from the default; a binding overrides this method
     * @since 0.13
     */
    protected FlowEngine createBoundedEngine(int terminalCatalogMaxSize) {
        throw new UnsupportedOperationException(
                "AbstractSagaRecoveryTck.createBoundedEngine(" + terminalCatalogMaxSize + ") must be "
                + "overridden: a binding is obliged to supply an engine with a bounded terminal "
                + "catalogue over the shared snapshot store, so that the bounded-mode idempotency "
                + "fence is verified rather than skipped.");
    }

    /**
     * Number of concurrent flow instances driven through the restart-under-load
     * scenario ({@link RestartUnderLoad}). Mirrors
     * {@code AbstractFlowSchedulerTck.avalancheScheduleCount()} so bindings can tune N.
     *
     * <p>The default ({@code 16}) MUST stay deterministic on a 2-vCPU runner — larger N
     * is a benchmark, not a contract gate. Enterprise ring-buffer-bounded bindings may
     * override down, never up for the always-on unit lane.
     *
     * @return the number of concurrent instances the restart-under-load scenario drives
     */
    protected int restartLoadCount() { return 16; }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    private FlowEngine engine;

    /**
     * Creates the contract; subclasses supply the engines and shared store via
     * {@link #createEngine()}, {@link #rebuildEngine()} and {@link #snapshotStore()}.
     *
     * <p>The {@code engine} field starts unset — {@link #setUp()} creates and starts it before
     * each test.
     */
    public AbstractSagaRecoveryTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    @BeforeEach
    final void setUp() {
        engine = createEngine();
        engine.start();
    }

    @AfterEach
    final void tearDown() {
        if (engine != null) engine.close();
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private boolean snapshotExists(FlowContext ctx) {
        return snapshotStore().exists(ctx.instanceIdMost(), ctx.instanceIdLeast());
    }

    private Optional<FlowSnapshot> loadSnapshot(FlowContext ctx) {
        return snapshotStore().load(ctx.instanceIdMost(), ctx.instanceIdLeast());
    }

    private static final long JOIN_SECONDS = 5L;

    /**
     * Records the thread that ran a step. That thread ends only after the run's bookkeeping,
     * including the durable write a transition makes, so joining it orders the assertions after
     * the write without polling.
     */
    private static final class WorkerProbe {

        private final AtomicReference<Thread> worker = new AtomicReference<>();
        private final CountDownLatch entered = new CountDownLatch(1);

        /* default */ void record() {
            worker.set(Thread.currentThread());
            entered.countDown();
        }

        /* default */ void awaitWorkerExit() throws InterruptedException {
            assertThat(entered.await(JOIN_SECONDS, TimeUnit.SECONDS)).as("the step ran").isTrue();
            assertThat(worker.get().join(java.time.Duration.ofSeconds(JOIN_SECONDS)))
                    .as("the worker that ran the step has ended").isTrue();
        }
    }

    private boolean awaitCondition(BooleanSupplier condition, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            LockSupport.parkNanos(1_000_000L);
        }
        return false;
    }

    // =========================================================================
    // Test 1 — Mid-Saga Kill
    // =========================================================================

    @Nested
    @DisplayName("Mid-Saga Kill — engine restarts from FlowSnapshotStore checkpoint")
    class MidSagaKillTest {

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise mid-saga engine restart from checkpoint.
         */
        MidSagaKillTest() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("PARKED flow snapshot survives engine force-close; resumes from checkpoint step")
        void sagaResumesFromCheckpointAfterRebuild() {
            AtomicInteger step0Exec = new AtomicInteger();
            AtomicInteger step2Exec = new AtomicInteger();

            FlowStepAction step0 = _ -> { step0Exec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction step1 = _ -> FlowOutcome.PARK;
            FlowStepAction step2 = _ -> { step2Exec.incrementAndGet(); return FlowOutcome.CONTINUE; };

            FlowDefinition def = engine.plans().newDefinition("kill-resume-saga")
                    .step("validate", step0, null)
                    .step("pay",      step1, null)
                    .step("ship",     step2, null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "kill-resume-saga");

            engine.scheduler().schedule(plan, ctx);

            // Wait for PARK — FlowSnapshotStore.save() must be called on PARK transition
            assertThat(awaitCondition(() -> snapshotExists(ctx), 5))
                    .as("FlowSnapshotStore MUST contain a checkpoint after PARK transition")
                    .isTrue();

            // Force-close — simulate JVM kill (no graceful drain)
            engine.close();
            engine = null;

            // Snapshot must still be in the store (durable)
            assertThat(snapshotExists(ctx))
                    .as("Checkpoint MUST remain in FlowSnapshotStore after engine force-close")
                    .isTrue();

            Optional<FlowSnapshot> snap = loadSnapshot(ctx);
            assertThat(snap).as("Checkpoint must be loadable after engine rebuild").isPresent();
            assertThat(snap.get().currentStep()).as("Checkpoint must be at step index 1 (pay)").isEqualTo(1);
            assertThat(snap.get().state()).as("Checkpoint state must be PARKED").isEqualTo(FlowState.PARKED);

            // Rebuild and wake — re-compile definition on rebuilt engine (simulates app restart re-registration)
            engine = rebuildEngine();
            engine.start();
            engine.plans().compile(def);
            engine.scheduler().wake(ctx);

            // step2 must execute; step0 must NOT re-execute (already completed before kill)
            assertThat(awaitCondition(() -> step2Exec.get() >= 1, 5))
                    .as("step2 (ship) MUST execute after wake from checkpoint").isTrue();

            assertThat(step0Exec.get())
                    .as("step0 (validate) MUST NOT re-execute after resume — idempotency guard")
                    .isEqualTo(1);
        }
    }

    // =========================================================================
    // Definition changed under a parked saga — fail-closed SCHEMA_MISMATCH
    // =========================================================================

    @Nested
    @DisplayName("Definition changed under a parked saga — fail-closed SCHEMA_MISMATCH")
    class SchemaMismatchOnResume {

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise the fail-closed SCHEMA_MISMATCH refusal.
         */
        SchemaMismatchOnResume() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("a parked resume step the redeployed definition removed fails closed"
                + " (EX-FLOW-7002 / SCHEMA_MISMATCH), never silent stale-index replay")
        void redeployedDefinitionMissingParkedStepFailsClosed() {
            AtomicInteger anyStepReexec = new AtomicInteger();

            FlowStepAction validate = _ -> { anyStepReexec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction pay      = _ -> { anyStepReexec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction ship     = _ -> FlowOutcome.PARK;

            // v1: 3 steps; parks on the last step (index 2, "ship").
            FlowDefinition v1 = engine.plans().newDefinition("schema-mismatch-saga")
                    .step("validate", validate, null)
                    .step("pay",      pay,      null)
                    .step("ship",     ship,     null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(v1);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "schema-mismatch-saga");
            engine.scheduler().schedule(plan, ctx);

            assertThat(awaitCondition(() -> snapshotExists(ctx), 5))
                    .as("saga MUST park (checkpoint persisted) before the redeploy").isTrue();
            Optional<FlowSnapshot> snap = loadSnapshot(ctx);
            assertThat(snap).isPresent();
            assertThat(snap.get().currentStep())
                    .as("parked at the last step index (2, ship)").isEqualTo(2);
            int reexecBaseline = anyStepReexec.get();

            // Force-close, rebuild, and re-register a SHORTER definition — "ship" removed (stepCount 2).
            engine.close();
            engine = rebuildEngine();
            engine.start();
            FlowDefinition v2 = engine.plans().newDefinition("schema-mismatch-saga")
                    .step("validate", validate, null)
                    .step("pay",      pay,      null)
                    .transition(0, 1)
                    .build();
            engine.plans().compile(v2);

            // Resume MUST fail closed — persisted step 2 no longer exists in v2 (stepCount 2) — and MUST
            // be synchronous (before any VT launch / step replay), so no stale-index step ever runs.
            assertThatThrownBy(() -> engine.scheduler().wake(ctx))
                    .as("version-blind resume MUST fail closed, never replay the stale step index")
                    .isInstanceOf(FlowEngineException.class)
                    .satisfies(thrown -> {
                        FlowEngineException ex = (FlowEngineException) thrown;
                        assertThat(ex.errorCode())
                                .as("carries EX-FLOW-7002").isEqualTo(KernelErrorCodes.EX_FLOW_7002);
                        assertThat(ex.rawArgs()[1])
                                .as("phase=SCHEMA_MISMATCH").isEqualTo("SCHEMA_MISMATCH");
                        assertThat(ex.rawArgs()[2])
                                .as("reason=STEP_OUT_OF_RANGE (stable tooling key)").isEqualTo("STEP_OUT_OF_RANGE");
                        assertThat(ex.rawArgs()[3])
                                .as("contextValue = the out-of-range persisted step").isEqualTo(2);
                    });

            assertThat(anyStepReexec.get())
                    .as("fail-closed: NO step re-executes on the rejected resume")
                    .isEqualTo(reexecBaseline);
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("a same-arity reorder fails closed (reason=STEP_IDENTITY_MISMATCH) — the case the bounds guard cannot see")
        void redeployedDefinitionReorderingStepsFailsClosed() {
            AtomicInteger anyStepReexec = new AtomicInteger();

            FlowStepAction validate = _ -> { anyStepReexec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction pay      = _ -> { anyStepReexec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction ship     = _ -> FlowOutcome.PARK;

            FlowDefinition v1 = engine.plans().newDefinition("reorder-mismatch-saga")
                    .step("validate", validate, null)
                    .step("pay",      pay,      null)
                    .step("ship",     ship,     null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(v1);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "reorder-mismatch-saga");
            engine.scheduler().schedule(plan, ctx);

            assertThat(awaitCondition(() -> snapshotExists(ctx), 5))
                    .as("saga MUST park before the redeploy").isTrue();
            Optional<FlowSnapshot> snap = loadSnapshot(ctx);
            assertThat(snap).isPresent();
            assertThat(snap.get().currentStepName())
                    .as("the snapshot must record WHICH step it parked at, not only where — without "
                            + "this the reorder below is undetectable (ADR-062)")
                    .contains("ship");
            int reexecBaseline = anyStepReexec.get();

            // Redeploy with the SAME step count and a different order. Index 2 stays in range, so the
            // bounds guard passes it; only the identity check can tell that index 2 is now "pay".
            engine.close();
            engine = rebuildEngine();
            engine.start();
            FlowDefinition v2 = engine.plans().newDefinition("reorder-mismatch-saga")
                    .step("validate", validate, null)
                    .step("ship",     ship,     null)
                    .step("pay",      pay,      null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();
            engine.plans().compile(v2);

            assertThatThrownBy(() -> engine.scheduler().wake(ctx))
                    .as("a same-arity reorder MUST fail closed — the index is still valid, which is "
                            + "exactly why replaying it would bind the saga to the wrong step")
                    .isInstanceOf(FlowEngineException.class)
                    .satisfies(thrown -> {
                        FlowEngineException ex = (FlowEngineException) thrown;
                        assertThat(ex.errorCode()).isEqualTo(KernelErrorCodes.EX_FLOW_7002);
                        assertThat(ex.rawArgs()[1]).isEqualTo("SCHEMA_MISMATCH");
                        assertThat(ex.rawArgs()[2])
                                .as("a distinct reason from STEP_OUT_OF_RANGE: the step did not vanish, "
                                        + "the step at that position became something else")
                                .isEqualTo("STEP_IDENTITY_MISMATCH");
                        assertThat(ex.rawArgs()[3])
                                .as("contextValue = the persisted step index").isEqualTo(2);
                    });

            assertThat(anyStepReexec.get())
                    .as("fail-closed: NO step re-executes on the rejected resume")
                    .isEqualTo(reexecBaseline);
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("a snapshot with no recorded identity fails closed (reason=STEP_IDENTITY_ABSENT)"
                + " — a pre-0.11 row is not resumed by position")
        void snapshotWithoutRecordedIdentityFailsClosed() {
            AtomicInteger anyStepReexec = new AtomicInteger();

            FlowStepAction validate = _ -> { anyStepReexec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction pay      = _ -> { anyStepReexec.incrementAndGet(); return FlowOutcome.CONTINUE; };
            FlowStepAction ship     = _ -> FlowOutcome.PARK;

            FlowDefinition def = engine.plans().newDefinition("identity-absent-saga")
                    .step("validate", validate, null)
                    .step("pay",      pay,      null)
                    .step("ship",     ship,     null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "identity-absent-saga");
            engine.scheduler().schedule(plan, ctx);

            assertThat(awaitCondition(() -> snapshotExists(ctx), 5)).as("saga MUST park").isTrue();
            FlowSnapshot parked = loadSnapshot(ctx).orElseThrow();
            int reexecBaseline = anyStepReexec.get();

            // Rewrite the row exactly as a pre-0.11 kernel would have left it: same state, same index,
            // no identity. The definition is NOT changed — so nothing but the missing identity can
            // cause the rejection, and a guard that only compared names would happily admit this.
            FlowSnapshot legacy = new FlowSnapshot(
                    parked.instanceIdMost(), parked.instanceIdLeast(), parked.definitionName(),FlowDefinition.INITIAL_VERSION,
                    parked.currentStep(), Optional.empty(), parked.state(), parked.lastUpdate(),
                    parked.timeout(), parked.compensationStack(), new String[0], parked.stackPointer(),
                    parked.opaqueState(), parked.schemaVersion());
            snapshotStore().save(legacy);

            engine.close();
            engine = rebuildEngine();
            engine.start();
            engine.plans().compile(def);

            assertThatThrownBy(() -> engine.scheduler().wake(ctx))
                    .as("resuming it would mean trusting the index again — the behaviour ADR-062 "
                            + "removes — so an unvalidatable snapshot is refused, not assumed safe")
                    .isInstanceOf(FlowEngineException.class)
                    .satisfies(thrown -> {
                        FlowEngineException ex = (FlowEngineException) thrown;
                        assertThat(ex.errorCode()).isEqualTo(KernelErrorCodes.EX_FLOW_7002);
                        assertThat(ex.rawArgs()[1]).isEqualTo("SCHEMA_MISMATCH");
                        assertThat(ex.rawArgs()[2])
                                .as("distinct from STEP_IDENTITY_MISMATCH: nothing disagreed, there "
                                        + "was simply nothing to compare — and the operator response "
                                        + "differs (drain before upgrading, not fix the definition)")
                                .isEqualTo(FlowEngineException.REASON_STEP_IDENTITY_ABSENT);
                    });

            assertThat(anyStepReexec.get())
                    .as("fail-closed: NO step re-executes on the rejected resume")
                    .isEqualTo(reexecBaseline);
        }
    }

    // =========================================================================
    // Restart under load (N concurrent contexts survive force-close)
    // =========================================================================

    /**
     * The mid-saga kill contract scaled to N concurrent instances on a single
     * definition. Half are driven to {@link FlowState#PARKED} mid-flow, half are left
     * {@link FlowState#RUNNING} at a no-op continue step at the moment of force-close.
     *
     * <p>The scenario asserts, in one batch:
     * <ul>
     *   <li>every PARKED snapshot survives {@code close()} and is loadable at its park step;</li>
     *   <li>the rebuilt engine resumes every parked instance to {@link FlowState#COMPLETED};</li>
     *   <li><b>idempotency fence</b> — the pre-park step does not re-execute after resume;</li>
     *   <li><b>counter reset</b> — the rebuilt engine's {@code stats()} starts a fresh
     *       generation at zero;</li>
     *   <li><b>no orphans</b> — no generation-1 worker virtual thread survives into
     *       generation-2 (the {@code close()} interrupt+join completed).</li>
     * </ul>
     *
     * <p>N is bounded by {@link #restartLoadCount()} (default 16) and MUST stay deterministic
     * on a 2-vCPU runner: this gate keeps N small on purpose, and larger N is a benchmark
     * concern rather than a contract one.
     */
    @Nested
    @DisplayName("Restart under load — N concurrent flows survive force-close and resume")
    class RestartUnderLoad {

        private static final String DEF_NAME = "restart-under-load-saga";
        private static final String WORKER_THREAD_PREFIX = "exeris-flow-";

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise restart-under-load recovery.
         */
        RestartUnderLoad() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        // 60s, not the suite's usual 30s: this method's own await budgets sum to 35s (10 + 5 + 15 +
        // 5), so a 30s ceiling can kill it mid-await and report an anonymous timeout instead of the
        // assertion that would name what actually went wrong.
        @Test
        @Timeout(value = 60, unit = TimeUnit.SECONDS)
        @DisplayName("N parked snapshots survive close(); all resume to COMPLETED; no re-exec, no orphans, counters reset")
        void parkedFleetSurvivesForceCloseAndResumes() {
            int n = restartLoadCount();
            assertThat(n).as("restartLoadCount() must be positive").isGreaterThan(0);

            // Per-instance execution counters keyed by instance UUID-most.
            java.util.Map<Long, AtomicInteger> step0Exec = new java.util.concurrent.ConcurrentHashMap<>();
            java.util.Map<Long, AtomicInteger> step2Exec = new java.util.concurrent.ConcurrentHashMap<>();
            // Instances selected to PARK at step 1 (the rest fall through CONTINUE at step 1).
            java.util.Set<Long> parkSet = java.util.concurrent.ConcurrentHashMap.newKeySet();

            FlowStepAction step0 = ctx -> {
                step0Exec.computeIfAbsent(ctx.instanceIdMost(), _ -> new AtomicInteger()).incrementAndGet();
                return FlowOutcome.CONTINUE;
            };
            // Step 1 is the divergence point: parked half PARKs, running half falls through.
            FlowStepAction step1 = ctx ->
                    parkSet.contains(ctx.instanceIdMost()) ? FlowOutcome.PARK : FlowOutcome.CONTINUE;
            FlowStepAction step2 = ctx -> {
                step2Exec.computeIfAbsent(ctx.instanceIdMost(), _ -> new AtomicInteger()).incrementAndGet();
                return FlowOutcome.CONTINUE;
            };

            FlowDefinition def = engine.plans().newDefinition(DEF_NAME)
                    .step("validate", step0, null)
                    .step("gate",     step1, null)
                    .step("ship",     step2, null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);

            List<FlowContext> all       = new ArrayList<>(n);
            List<FlowContext> parked    = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                FlowContext ctx = TestFlowContexts.create(
                        UUID.randomUUID().toString(), DEF_NAME);
                all.add(ctx);
                if ((i & 1) == 0) {          // ~half driven to PARK
                    parkSet.add(ctx.instanceIdMost());
                    parked.add(ctx);
                }
            }

            for (FlowContext ctx : all) {
                engine.scheduler().schedule(plan, ctx);
            }

            // Wait until the whole parked fleet has checkpointed.
            assertThat(awaitCondition(() -> parked.stream().allMatch(this::parkedAtStep1), 10))
                    .as("All %d PARKED instances MUST checkpoint at step 1 before force-close", parked.size())
                    .isTrue();

            // Force-close generation 1 — simulates JVM kill. The interrupt+bounded join
            // must complete (no generation-1 worker survives into generation 2).
            engine.close();
            engine = null;

            // (a) every parked snapshot survived and is at its park step.
            for (FlowContext ctx : parked) {
                Optional<FlowSnapshot> snap = loadSnapshot(ctx);
                assertThat(snap)
                        .as("PARKED checkpoint for %s MUST survive force-close", ctx.instanceIdMost())
                        .isPresent();
                assertThat(snap.get().currentStep())
                        .as("Checkpoint for %s MUST be at step 1 (gate)", ctx.instanceIdMost())
                        .isEqualTo(1);
                assertThat(snap.get().state())
                        .as("Checkpoint for %s MUST be PARKED", ctx.instanceIdMost())
                        .isEqualTo(FlowState.PARKED);
            }

            // (e) no orphan generation-1 worker VT survives the close() join. close() joins
            // synchronously, but VT teardown after join-return is racy by a few microseconds —
            // assert it settles to zero rather than sampling a single instant.
            assertThat(awaitCondition(() -> liveWorkerThreadCount() == 0L, 5))
                    .as("No generation-1 flow worker VT (%s*) may survive close()", WORKER_THREAD_PREFIX)
                    .isTrue();

            // Rebuild generation 2 on the same store, recompile the definition, wake the fleet.
            engine = rebuildEngine();
            engine.start();

            // (d) counter reset — a fresh generation starts at zero.
            assertThat(engine.stats().completedFlows())
                    .as("Rebuilt engine completedFlows MUST start at 0 (new lifecycle generation)")
                    .isZero();
            assertThat(engine.stats().activeFlows())
                    .as("Rebuilt engine activeFlows MUST start at 0")
                    .isZero();

            engine.plans().compile(def);
            for (FlowContext ctx : parked) {
                engine.scheduler().wake(ctx);
            }

            // (b) every parked instance resumes and reaches COMPLETED, and the terminal row it
            // leaves is the proof that outlives the next restart.
            int expectedCompleted = parked.size();
            assertThat(awaitCondition(
                    () -> engine.stats().completedFlows() >= expectedCompleted, 15))
                    .as("Rebuilt engine MUST drive all %d resumed instances to COMPLETED", expectedCompleted)
                    .isTrue();

            // No await: the COMPLETED write precedes the completedFlows increment.
            for (FlowContext ctx : parked) {
                assertThat(loadSnapshot(ctx))
                        .as("a COMPLETED row for %s is the proof that outlives the restart",
                                ctx.instanceIdMost())
                        .hasValueSatisfying(row -> assertThat(row.state()).isEqualTo(FlowState.COMPLETED));
            }

            // (c) idempotency fence — step0 (pre-park) executed exactly once per parked
            // instance across BOTH generations; the post-park step2 ran exactly once.
            for (FlowContext ctx : parked) {
                long key = ctx.instanceIdMost();
                assertThat(step0Exec.getOrDefault(key, new AtomicInteger()).get())
                        .as("step0 (validate) MUST NOT re-execute after resume for %s — idempotency fence", key)
                        .isEqualTo(1);
                assertThat(step2Exec.getOrDefault(key, new AtomicInteger()).get())
                        .as("step2 (ship) MUST execute exactly once after wake for %s", key)
                        .isEqualTo(1);
            }
        }

        private boolean parkedAtStep1(FlowContext ctx) {
            Optional<FlowSnapshot> snap = loadSnapshot(ctx);
            return snap.isPresent()
                    && snap.get().state() == FlowState.PARKED
                    && snap.get().currentStep() == 1;
        }

        private static long liveWorkerThreadCount() {
            return Thread.getAllStackTraces().keySet().stream()
                    .filter(Thread::isAlive)
                    .map(Thread::getName)
                    .filter(name -> name != null && name.startsWith(WORKER_THREAD_PREFIX))
                    .count();
        }
    }

    // =========================================================================
    // Test 2 — Saga Idempotency
    // =========================================================================

    @Nested
    @DisplayName("Saga Idempotency — re-scheduling a completed flow has no business effect")
    class SagaIdempotencyTest {

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise idempotent re-scheduling of a completed flow.
         */
        SagaIdempotencyTest() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("Re-scheduling a COMPLETED context does not re-execute the business step")
        void completedFlowNotReExecutedOnReschedule() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch completed = new CountDownLatch(1);

            FlowStepAction action = _ -> {
                executions.incrementAndGet();
                completed.countDown();
                return FlowOutcome.CONTINUE;
            };

            FlowDefinition def = engine.plans().newDefinition("idempotent-flow")
                    .step("charge", action, null)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "idempotent-flow");

            engine.scheduler().schedule(plan, ctx);
            assertThat(completed.await(5, TimeUnit.SECONDS)).as("Flow must complete on first schedule").isTrue();
            assertThat(executions.get()).isEqualTo(1);

            // Re-schedule the same context — simulates duplicate event replay
            engine.scheduler().schedule(plan, ctx);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));

            assertThat(executions.get())
                    .as(
                        "IDEMPOTENCY VIOLATION: step executed %d times after re-scheduling a COMPLETED flow.\n" +
                        "FlowEngine MUST guard duplicate execution via FlowSnapshotStore.exists().",
                        executions.get()
                    )
                    .isEqualTo(1);

            // give any spurious re-execution time to manifest — park carrier instead of busy-spin
            LockSupport.parkNanos(
                    TimeUnit.SECONDS.toNanos(1));
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("10 concurrent re-schedules of the same instance execute the step exactly once")
        void concurrentReschedulesExecuteStepExactlyOnce() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();

            FlowStepAction action = _ -> {
                executions.incrementAndGet();
                return FlowOutcome.CONTINUE;
            };

            FlowDefinition def = engine.plans().newDefinition("concurrent-idem-flow")
                    .step("reserve", action, null)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "concurrent-idem-flow");

            int concurrency     = 10;
            CountDownLatch go   = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(concurrency);

            for (int i = 0; i < concurrency; i++) {
                Thread.ofVirtual().name("exeris-idem-", i).start(() -> {
                    try {
                        go.await();
                        engine.scheduler().schedule(plan, ctx);
                    } catch (Exception _) {
                        // scheduling may reject duplicate — that is acceptable
                    } finally {
                        done.countDown();
                    }
                });
            }

            go.countDown();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));

            assertThat(executions.get())
                    .as(
                        "IDEMPOTENCY VIOLATION: %d concurrent schedules caused the step to execute " +
                        "%d times. Expected exactly 1.",
                        concurrency, executions.get()
                    )
                    .isEqualTo(1);

            // settle — park carrier instead of busy-spin
            LockSupport.parkNanos(
                    TimeUnit.SECONDS.toNanos(1));
        }
    }

    // =========================================================================
    // Bounded terminal catalogue — the durable row is the fence
    // =========================================================================

    @Nested
    @DisplayName("Bounded terminal catalogue — a finished instance stays finished once evicted from memory")
    class BoundedTerminalCatalogFence {

        private static final long NEGATIVE_WAIT_MILLIS = 300L;

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise the bounded-catalogue idempotency fence.
         */
        BoundedTerminalCatalogFence() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("A flow that never parked is not run again after its catalogue entry is evicted")
        void neverParkedCompletionIsAbsorbedAfterEviction() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch rerun = new CountDownLatch(1);
            WorkerProbe probe = new WorkerProbe();

            try (FlowEngine bounded = startedBoundedEngine()) {
                FlowDefinition def = bounded.plans().newDefinition("bounded-never-parked")
                        .step("charge", _ -> {
                            countExecution(executions, rerun);
                            probe.record();
                            return FlowOutcome.CONTINUE;
                        }, null)
                        .build();
                FlowExecutionPlan plan = bounded.plans().compile(def);
                FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());

                bounded.scheduler().schedule(plan, ctx);
                probe.awaitWorkerExit();
                assertThat(executions.get()).isEqualTo(1);
                assertThat(loadSnapshot(ctx))
                        .as("a bounded catalogue leaves a COMPLETED row as the proof that outlives eviction")
                        .hasValueSatisfying(row -> assertThat(row.state()).isEqualTo(FlowState.COMPLETED));
                evict(bounded);

                bounded.scheduler().schedule(plan, ctx);

                assertThat(rerun.await(NEGATIVE_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                        .as("IDEMPOTENCY VIOLATION: an evicted COMPLETED flow ran again")
                        .isFalse();
                assertThat(executions.get()).isEqualTo(1);
            }
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("A flow that parked and completed is not resurrected as parked after eviction")
        void parkedThenCompletedIsNotResurrectedAfterEviction() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            AtomicInteger parks = new AtomicInteger();
            CountDownLatch rerun = new CountDownLatch(1);
            WorkerProbe waitProbe = new WorkerProbe();
            WorkerProbe finishProbe = new WorkerProbe();

            try (FlowEngine bounded = startedBoundedEngine()) {
                FlowDefinition def = bounded.plans().newDefinition("bounded-parked-completed")
                        .step("await-callback", _ -> {
                            if (parks.incrementAndGet() > 1) {
                                rerun.countDown();
                            }
                            waitProbe.record();
                            return FlowOutcome.PARK;
                        }, null)
                        .step("ship", _ -> {
                            countExecution(executions, rerun);
                            finishProbe.record();
                            return FlowOutcome.CONTINUE;
                        }, null)
                        .transition(0, 1)
                        .build();
                FlowExecutionPlan plan = bounded.plans().compile(def);
                FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());

                bounded.scheduler().schedule(plan, ctx);
                waitProbe.awaitWorkerExit();
                bounded.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast());
                finishProbe.awaitWorkerExit();
                assertThat(executions.get()).isEqualTo(1);
                assertThat(loadSnapshot(ctx))
                        .as("completion replaces the PARKED row instead of leaving it behind")
                        .hasValueSatisfying(row -> assertThat(row.state()).isEqualTo(FlowState.COMPLETED));
                evict(bounded);

                bounded.scheduler().schedule(plan, ctx);

                assertThat(bounded.scheduler().lookupParked(ctx.instanceIdMost(), ctx.instanceIdLeast()))
                        .as("a finished instance MUST NOT be offered as parked")
                        .isEmpty();
                assertThat(rerun.await(NEGATIVE_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                        .as("IDEMPOTENCY VIOLATION: the flow ran again after eviction")
                        .isFalse();
                assertThat(parks.get()).as("the park step ran once, before the eviction").isEqualTo(1);
                assertThat(executions.get()).isEqualTo(1);
            }
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("A wake after eviction is refused as not parked and runs no step again")
        void wakeAfterEvictionIsRefusedAsNotParked() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch rerun = new CountDownLatch(1);
            WorkerProbe waitProbe = new WorkerProbe();
            WorkerProbe finishProbe = new WorkerProbe();

            try (FlowEngine bounded = startedBoundedEngine()) {
                FlowDefinition def = bounded.plans().newDefinition("bounded-wake-after-eviction")
                        .step("await-callback", _ -> {
                            waitProbe.record();
                            return FlowOutcome.PARK;
                        }, null)
                        .step("ship", _ -> {
                            countExecution(executions, rerun);
                            finishProbe.record();
                            return FlowOutcome.CONTINUE;
                        }, null)
                        .transition(0, 1)
                        .build();
                FlowExecutionPlan plan = bounded.plans().compile(def);
                FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());

                bounded.scheduler().schedule(plan, ctx);
                waitProbe.awaitWorkerExit();
                bounded.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast());
                finishProbe.awaitWorkerExit();
                evict(bounded);

                assertThatThrownBy(() -> bounded.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast()))
                        .matches(FlowEngineException::isNotParked);
                assertThat(rerun.await(NEGATIVE_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                        .as("IDEMPOTENCY VIOLATION: a wake after eviction ran the steps after the park")
                        .isFalse();
                assertThat(executions.get()).isEqualTo(1);
            }
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("A flow that never parked is not run again by a restarted engine on the same store")
        void neverParkedCompletionIsAbsorbedAfterRestart() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch rerun = new CountDownLatch(1);
            WorkerProbe probe = new WorkerProbe();
            FlowDefinition def;
            FlowContext ctx;

            try (FlowEngine first = startedBoundedEngine()) {
                def = first.plans().newDefinition("bounded-restart")
                        .step("charge", _ -> {
                            countExecution(executions, rerun);
                            probe.record();
                            return FlowOutcome.CONTINUE;
                        }, null)
                        .build();
                ctx = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());
                first.scheduler().schedule(first.plans().compile(def), ctx);
                probe.awaitWorkerExit();
                assertThat(executions.get()).isEqualTo(1);
            }

            try (FlowEngine second = startedBoundedEngine()) {
                second.scheduler().schedule(second.plans().compile(def), ctx);

                assertThat(rerun.await(NEGATIVE_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                        .as("IDEMPOTENCY VIOLATION: a COMPLETED flow ran again after a restart")
                        .isFalse();
                assertThat(executions.get()).isEqualTo(1);
            }
        }

        private FlowEngine startedBoundedEngine() {
            FlowEngine bounded = createBoundedEngine(1);
            bounded.start();
            return bounded;
        }

        private void countExecution(AtomicInteger executions, CountDownLatch rerun) {
            if (executions.incrementAndGet() > 1) {
                rerun.countDown();
            }
        }

        /** Completes a filler flow under a fresh id, which pushes the oldest catalogue entry out. */
        private void evict(FlowEngine bounded) throws InterruptedException {
            WorkerProbe probe = new WorkerProbe();
            String name = "bounded-filler-" + UUID.randomUUID();
            FlowDefinition def = bounded.plans().newDefinition(name)
                    .step("only", _ -> {
                        probe.record();
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build();
            bounded.scheduler().schedule(bounded.plans().compile(def),
                    TestFlowContexts.create(UUID.randomUUID().toString(), name));
            probe.awaitWorkerExit();
        }
    }

    // =========================================================================
    // A finished instance across an engine restart on the same store
    // =========================================================================

    @Nested
    @DisplayName("A finished instance stays finished across an engine restart on the same store")
    class CompletedInstanceAcrossRestart {

        private static final long NEGATIVE_WAIT_MILLIS = 300L;

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise a finished instance across an engine restart.
         */
        CompletedInstanceAcrossRestart() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("A flow that never parked is not run again by a rebuilt engine, and a fresh instance still runs")
        void neverParkedCompletionIsAbsorbedAfterRestart() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch rerun = new CountDownLatch(1);
            AtomicReference<WorkerProbe> probe = new AtomicReference<>(new WorkerProbe());

            FlowDefinition def = engine.plans().newDefinition("restart-never-parked")
                    .step("charge", _ -> {
                        if (executions.incrementAndGet() > 1) {
                            rerun.countDown();
                        }
                        probe.get().record();
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build();
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());
            engine.scheduler().schedule(engine.plans().compile(def), ctx);
            probe.get().awaitWorkerExit();
            assertThat(executions.get()).isEqualTo(1);
            assertCompletedRow(ctx);

            engine.close();
            engine = rebuildEngine();
            engine.start();
            FlowExecutionPlan plan = engine.plans().compile(def);

            engine.scheduler().schedule(plan, ctx);

            assertThat(rerun.await(NEGATIVE_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                    .as("IDEMPOTENCY VIOLATION: a COMPLETED flow ran again after a restart")
                    .isFalse();
            assertThat(executions.get()).isEqualTo(1);
            assertThat(engine.stats().completedFlows())
                    .as("the rebuilt engine ran nothing for the finished instance")
                    .isZero();
            assertCompletedRow(ctx);

            // Control: a new instance of the same plan still runs on the rebuilt engine.
            FlowContext fresh = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());
            probe.set(new WorkerProbe());
            engine.scheduler().schedule(plan, fresh);
            probe.get().awaitWorkerExit();
            assertThat(engine.stats().completedFlows())
                    .as("a fresh instance still runs after the restart")
                    .isEqualTo(1);
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("A flow that parked and completed is not offered as parked, nor run again, by a rebuilt engine")
        void parkedThenCompletedIsNotResurrectedAfterRestart() throws InterruptedException {
            AtomicInteger executions = new AtomicInteger();
            AtomicInteger parks = new AtomicInteger();
            CountDownLatch rerun = new CountDownLatch(1);
            WorkerProbe waitProbe = new WorkerProbe();
            WorkerProbe finishProbe = new WorkerProbe();

            FlowDefinition def = engine.plans().newDefinition("restart-parked-completed")
                    .step("await-callback", _ -> {
                        if (parks.incrementAndGet() > 1) {
                            rerun.countDown();
                        }
                        waitProbe.record();
                        return FlowOutcome.PARK;
                    }, null)
                    .step("ship", _ -> {
                        if (executions.incrementAndGet() > 1) {
                            rerun.countDown();
                        }
                        finishProbe.record();
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .transition(0, 1)
                    .build();
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), def.name());
            engine.scheduler().schedule(engine.plans().compile(def), ctx);
            waitProbe.awaitWorkerExit();
            engine.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast());
            finishProbe.awaitWorkerExit();
            assertThat(executions.get()).isEqualTo(1);
            assertCompletedRow(ctx);

            engine.close();
            engine = rebuildEngine();
            engine.start();
            FlowExecutionPlan plan = engine.plans().compile(def);

            assertThat(engine.scheduler().lookupParked(ctx.instanceIdMost(), ctx.instanceIdLeast()))
                    .as("a finished instance MUST NOT be offered as parked after a restart")
                    .isEmpty();
            assertThatThrownBy(() -> engine.scheduler().wake(ctx.instanceIdMost(), ctx.instanceIdLeast()))
                    .matches(FlowEngineException::isNotParked);
            engine.scheduler().schedule(plan, ctx);

            assertThat(rerun.await(NEGATIVE_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                    .as("IDEMPOTENCY VIOLATION: the flow ran again after a restart")
                    .isFalse();
            assertThat(parks.get()).as("the park step ran once, before the restart").isEqualTo(1);
            assertThat(executions.get()).isEqualTo(1);
            assertCompletedRow(ctx);
        }

        private void assertCompletedRow(FlowContext ctx) {
            assertThat(loadSnapshot(ctx))
                    .as("a COMPLETED row is the proof that outlives the restart")
                    .hasValueSatisfying(row -> assertThat(row.state()).isEqualTo(FlowState.COMPLETED));
        }
    }

    // =========================================================================
    // Test 3 — Saga Compensation
    // =========================================================================

    @Nested
    @DisplayName("Saga Compensation — FAIL drives engine through COMPENSATING to FAILED_ROLLEDBACK")
    class SagaCompensationTest {

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise reverse-order compensation on a failed step.
         */
        SagaCompensationTest() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("Step returning FAIL triggers compensation in reverse step order")
        void failStepTriggersReverseCompensation() throws InterruptedException {
            AtomicInteger comp0 = new AtomicInteger();
            AtomicInteger comp1 = new AtomicInteger();
            AtomicReference<String> order = new AtomicReference<>("");
            CountDownLatch compensationDone = new CountDownLatch(2);

            FlowStepAction compensate0 = _ -> {
                comp0.incrementAndGet();
                order.updateAndGet(s -> s + "step0|");
                compensationDone.countDown();
                return FlowOutcome.CONTINUE;
            };
            FlowStepAction compensate1 = _ -> {
                comp1.incrementAndGet();
                order.updateAndGet(s -> s + "step1|");
                compensationDone.countDown();
                return FlowOutcome.CONTINUE;
            };

            FlowDefinition def = engine.plans().newDefinition("compensation-flow")
                    .step("book-hotel",  _ -> FlowOutcome.CONTINUE, compensate0)
                    .step("book-flight", _ -> FlowOutcome.CONTINUE, compensate1)
                    .step("charge-card", _ -> FlowOutcome.FAIL,     null)
                    .transition(0, 1)
                    .transition(1, 2)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "compensation-flow");

            engine.scheduler().schedule(plan, ctx);

            assertThat(compensationDone.await(10, TimeUnit.SECONDS))
                    .as(
                        "COMPENSATION FAILURE: FlowEngine did not execute both compensation actions " +
                        "within 10 s after a FAIL outcome.\n" +
                        "FlowEngine MUST drive the flow to COMPENSATING and call compensation " +
                        "actions in reverse step order."
                    )
                    .isTrue();

            assertThat(comp1.get()).as("Compensation for step1 (book-flight) must fire").isEqualTo(1);
            assertThat(comp0.get()).as("Compensation for step0 (book-hotel) must fire").isEqualTo(1);

            // Reverse order: step1 compensation must appear before step0 compensation
            String observedOrder = order.get();
            assertThat(observedOrder.indexOf("step1|"))
                    .as(
                        "COMPENSATION ORDER VIOLATION: compensation must be reverse of execution order " +
                        "(step1 before step0). Observed: %s", observedOrder
                    )
                    .isLessThan(observedOrder.indexOf("step0|"));
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("FlowSnapshot transitions to COMPENSATING / FAILED_ROLLEDBACK after FAIL")
        void snapshotStateTransitionsAfterFail() throws InterruptedException {
            CountDownLatch failFired = new CountDownLatch(1);

            FlowDefinition def = engine.plans().newDefinition("state-transition-flow")
                    .step("action", _ -> { failFired.countDown(); return FlowOutcome.FAIL; }, null)
                    .build();

            FlowExecutionPlan plan = engine.plans().compile(def);
            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), "state-transition-flow");

            engine.scheduler().schedule(plan, ctx);
            assertThat(failFired.await(5, TimeUnit.SECONDS)).isTrue();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));

            Optional<FlowSnapshot> snapshotOpt = loadSnapshot(ctx);
            Assertions.assertThat(snapshotOpt)
                    .as("After FAIL, FlowSnapshot MUST be persisted for context %s", ctx)
                    .isPresent();
            Assertions.assertThat(snapshotOpt.get().state())
                    .as("After FAIL, FlowSnapshot state MUST be COMPENSATING or FAILED_ROLLEDBACK, was: %s", snapshotOpt.get().state())
                    .isIn(FlowState.COMPENSATING, FlowState.FAILED_ROLLEDBACK);

            // settle — park carrier instead of busy-spin
            LockSupport.parkNanos(
                    TimeUnit.SECONDS.toNanos(1));
        }
    }

    // =========================================================================
    // Cross-version upgrade — a saga parked before the upgrade meets the engine after it
    // =========================================================================

    /**
     * The version a saga parked under has to survive a <b>restart</b>, not only a wake (ADR-064).
     *
     * <p>Two suites already stand either side of this and neither crosses it.
     * {@code AbstractFlowDefinitionVersioningTck} covers version-bound resume exhaustively and
     * <b>never rebuilds an engine</b> — every case runs inside one runtime, so the version is read
     * back from a store the same process wrote. This suite rebuilds constantly and is
     * version-blind. An upgrade is exactly the intersection: the process that parked the saga is
     * gone, and the one that finds the row is running different code.
     *
     * <p>That is also the path the schema-column backfills reach production by. A row written before
     * {@code V0.11.1} carries {@code definition_version = 0}, and what makes it safe is a refusal on
     * resume — which only a rebuilt engine reading someone else's row can actually exercise.
     */
    @Nested
    @DisplayName("Cross-version upgrade — the parked version survives a restart")
    class CrossVersionUpgrade {

        private static final String DEFINITION = "upgrade-saga";

        /**
         * Creates a fixture with no state of its own; JUnit constructs one instance per
         * {@code @Test} method below to exercise cross-version upgrade recovery.
         */
        CrossVersionUpgrade() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("a saga parked under v1 resumes on v1 after a rebuild that also hosts v2")
        void parkedVersionSurvivesRebuild() {
            AtomicInteger v1Resumed = new AtomicInteger();
            AtomicInteger v2Resumed = new AtomicInteger();

            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), DEFINITION);
            engine.scheduler().schedule(engine.plans().compile(versioned(engine, 1, v1Resumed)), ctx);

            assertThat(awaitCondition(() -> snapshotExists(ctx), 5))
                    .as("the saga MUST park before the engine is killed")
                    .isTrue();
            engine.close();
            engine = null;

            // The upgrade: the new process hosts both, and the newest is the one an application
            // would naturally have compiled last.
            engine = rebuildEngine();
            engine.start();
            engine.plans().compile(versioned(engine, 1, v1Resumed));
            engine.plans().compile(versioned(engine, 2, v2Resumed));

            engine.scheduler().wake(ctx);

            assertThat(awaitCondition(() -> v1Resumed.get() >= 1, 5))
                    .as("the saga parked under v1 MUST resume on v1 across the restart")
                    .isTrue();
            assertThat(v2Resumed.get())
                    .as("v2 is hosted and newer, and resuming on it would be the silent mis-replay "
                            + "ADR-064 exists to stop — reached here through a restart rather than "
                            + "through a wake inside one runtime")
                    .isZero();
        }

        @Test
        @Timeout(value = 30, unit = TimeUnit.SECONDS)
        @DisplayName("an upgrade that drops v1 refuses the parked saga and leaves the row recoverable")
        void upgradeWithoutTheParkedVersionRefuses() {
            AtomicInteger v1Resumed = new AtomicInteger();
            AtomicInteger v2Resumed = new AtomicInteger();

            FlowContext ctx = TestFlowContexts.create(UUID.randomUUID().toString(), DEFINITION);
            engine.scheduler().schedule(engine.plans().compile(versioned(engine, 1, v1Resumed)), ctx);
            assertThat(awaitCondition(() -> snapshotExists(ctx), 5)).isTrue();
            engine.close();
            engine = null;

            // The ordinary upgrade an operator performs: deploy the new definition, stop shipping
            // the old one. The in-flight saga is now unservable and MUST say so.
            engine = rebuildEngine();
            engine.start();
            engine.plans().compile(versioned(engine, 2, v2Resumed));

            assertThatThrownBy(() -> engine.scheduler().wake(ctx))
                    .as("the engine hosts this definition and not that version — the saga is ours "
                            + "and unservable, which is a refusal rather than another node's work")
                    .isInstanceOfSatisfying(FlowEngineException.class, ex ->
                            assertThat(ex.rawArgs()[2])
                                    .isEqualTo(FlowEngineException.REASON_DEFINITION_VERSION_UNRESOLVED));

            assertThat(v2Resumed.get())
                    .as("refused, not resumed on the version that happened to be deployed")
                    .isZero();
            assertThat(snapshotExists(ctx))
                    .as("a refusal must leave the row recoverable — an operator redeploying v1 has "
                            + "to be able to finish the saga, so a refusal that consumed it would "
                            + "turn an upgrade mistake into data loss")
                    .isTrue();
        }

        /**
         * A two-step definition at {@code version}, parking on the first step so the row exists to
         * be found after the restart, and counting resumes of the second so the suite can tell
         * <em>which</em> version ran.
         */
        private FlowDefinition versioned(FlowEngine target, int version, AtomicInteger resumed) {
            return target.plans().newDefinition(DEFINITION)
                    .step("park-here", _ -> FlowOutcome.PARK, null)
                    .step("resumed-step", _ -> {
                        resumed.incrementAndGet();
                        return FlowOutcome.PARK;
                    }, null)
                    .transition(0, 1)
                    .version(version)
                    .build();
        }
    }
}
