/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.time.TimeKernelProviders;
import eu.exeris.kernel.spi.time.TimeSource;
import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.FlowEngineConfig;
import eu.exeris.kernel.spi.flow.FlowEngineStats;
import eu.exeris.kernel.spi.flow.FlowScheduler;
import eu.exeris.kernel.spi.flow.IdempotencyGuard;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;
import eu.exeris.kernel.spi.flow.model.FlowOutcome;
import eu.exeris.kernel.spi.flow.model.FlowDefinitionMigration;
import eu.exeris.kernel.spi.flow.model.FlowMigrationState;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.flow.model.FlowStepAction;
import eu.exeris.kernel.spi.flow.model.FlowStepDescriptor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Executes and tracks every {@link RuntimeFlowInstance} a {@link CoreFlowEngine} schedules — plan
 * compilation lives in {@link CoreFlowPlanFactory}; this class owns submission, park, wake,
 * compensation and terminal-state accounting.
 *
 * <p>Each launched instance runs its steps on its own bare virtual thread (see {@link #launch}),
 * tracked in {@code runningThreads} so {@link #close()} can interrupt and join every one of them
 * within a bounded per-thread deadline. A {@code lifecycleGeneration} counter distinguishes threads
 * belonging to the current {@link #start()}/{@link #close()} cycle from stragglers left behind by a
 * prior cycle that outlived that join — see {@link #isActiveLifecycle} and its callers.
 *
 * <p>The snapshot store, idempotency guard and time source are provider seams captured once in
 * {@link #start()} from {@link KernelProviders} rather than read per call: a flow's virtual thread
 * inherits no {@code ScopedValue} binding, so a read on that thread would silently resolve to a
 * default instead of whatever the caller bound around {@code start()} (ADR-082).
 *
 * <p><b>Allocation:</b> allocates one virtual thread per launched flow instance, and one
 * {@code StepPlan} record per step dispatch. Whether the JIT scalarizes that record away is not
 * established here — no benchmark in this repository measures it.
 * <p><b>Thread confinement:</b> any thread — {@link #schedule}, {@link #park} and {@link #wake} may
 * be called from whichever thread submission or a choreography bridge runs on. A given instance's
 * state transitions are serialized under that instance's own {@code monitor()}, never a
 * runtime-wide lock.
 * <p><b>Ownership:</b> one runtime belongs to the {@link CoreFlowEngine} that constructed it, which
 * drives {@link #start()} and {@link #close()}. {@code close()} interrupts every virtual thread the
 * runtime launched and then waits up to five seconds for each one; a thread still running when that
 * budget expires is left behind rather than waited on, so {@code close()} returning is not proof
 * that every flow has stopped.
 */
@SuppressWarnings("PMD.PublicMemberInNonPublicType")
final class CoreFlowRuntime { // NOPMD

    /** Blast-radius bound only: adjacency enforced at registration is what terminates the chain. */
    private static final int MAX_MIGRATION_HOPS = 32;


    private static final long NO_TIMEOUT_OVERRUN       = 0L;
    private static final int  STEP_PROCEED             = Integer.MIN_VALUE;
    private static final int  EXIT_RUN_LOOP            = -1;

    /** What a schedule call did with the instance it was asked to start. */
    /* default */ enum ScheduleOutcome {
        /** A run was launched for the instance. */
        STARTED,
        /** A run already holds the instance; the request was absorbed. */
        RUNNING,
        /** The instance is parked; it was re-registered as parked and not run. */
        PARKED,
        /** The instance reached a terminal state; nothing was run. */
        TERMINAL,
        /** The runtime's lifecycle ended before the run could launch; no run holds the instance. */
        NOT_LAUNCHED;

        /** Whether the call found an instance already held by the engine and absorbed the request. */
        /* default */ boolean absorbed() {
            return this == RUNNING || this == PARKED || this == TERMINAL;
        }
    }

    private final FlowEngineConfig config;
    private final FlowProgressPublisher progressPublisher;
    private final Scheduler scheduler = new Scheduler();
    private final ConcurrentMap<FlowKey, RuntimeFlowInstance> liveInstances = new ConcurrentHashMap<>();
    private final ConcurrentMap<FlowKey, RuntimeFlowInstance> parkedInstances = new ConcurrentHashMap<>();
    private final ConcurrentMap<PlanKey, CoreFlowExecutionPlan> planCatalog = new ConcurrentHashMap<>();
    private final ConcurrentMap<MigrationKey, FlowDefinitionMigration> migrations = new ConcurrentHashMap<>();
    private final FlowSnapshotValidator validator;
    private final TerminalStateCatalog terminalStateCatalog;
    private final ParkedLookupMissCache parkedLookupMisses = new ParkedLookupMissCache();
    private final Set<Thread> runningThreads = ConcurrentHashMap.newKeySet();
    private final AtomicLong lifecycleGeneration = new AtomicLong();
    private final AtomicInteger activeFlows = new AtomicInteger();
    private final LongAdder parkedFlows = new LongAdder();
    private final LongAdder completedFlows = new LongAdder();
    private final LongAdder failedFlows = new LongAdder();
    private final LongAdder compensationsRun = new LongAdder();
    private final LongAdder stepExecutions = new LongAdder();
    // PERF-064: lifecycle baselines snapshotted on start()/close() instead of LongAdder.reset(),
    // which is intrinsically racy under concurrent updates. Visible per-generation count is
    // (totalSinceForever - baselineAtLifecycleTransition); baseline writes are atomic volatile
    // longs, so a stale worker that survives interruptAndJoinRunningThreads' 5s join timeout
    // cannot leave the next generation with a non-zero residual.
    private volatile long nonDurableParkedAtClose;
    private final FlowCheckpoint.Attempt parkAttempt = this::persistParkSnapshot;
    private final FlowCheckpoint.Attempt compensatingAttempt =
            (instance, stepIndex) -> persistSnapshot(instance, FlowState.COMPENSATING, stepIndex);
    private final FlowCheckpoint.Attempt rolledBackAttempt =
            (instance, stepIndex) -> persistSnapshot(instance, FlowState.FAILED_ROLLEDBACK, stepIndex);
    private volatile long parkedFlowsBaseline;
    private volatile long completedFlowsBaseline;
    private volatile long failedFlowsBaseline;
    private volatile long compensationsRunBaseline;
    private volatile long stepExecutionsBaseline;
    private final AtomicInteger queueDepth = new AtomicInteger();
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile FlowSnapshotStore snapshotStore;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile IdempotencyGuard guard;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile TimeSource timeSource = TimeSource.SYSTEM;
    private volatile boolean started;
    private volatile boolean closed;
    private volatile boolean shutdownFinalized;

    /* default */ CoreFlowRuntime(FlowEngineConfig config, FlowProgressPublisher progressPublisher) {
        this.config = Objects.requireNonNull(config, "config");
        this.validator = new FlowSnapshotValidator(config.engineName());
        this.progressPublisher = Objects.requireNonNull(progressPublisher, "progressPublisher");
        this.terminalStateCatalog = new TerminalStateCatalog(config.terminalCatalogMaxSize());
    }

    /**
     * Returns the {@link FlowScheduler} through which flows are submitted, parked and woken.
     *
     * @return the same {@link Scheduler} instance for the life of this runtime; never {@code null}
     * @implNote Does not itself check that {@link #start()} has run — the calling
     *           {@link CoreFlowEngine#scheduler()} performs that check before returning this value
     *           to a caller.
     */
    public FlowScheduler scheduler() {
        return scheduler;
    }

    /* default */ ConcurrentMap<PlanKey, CoreFlowExecutionPlan> planCatalog() {
        return planCatalog;
    }

    /* default */ ConcurrentMap<MigrationKey, FlowDefinitionMigration> migrations() {
        return migrations;
    }

    /* default */ void clearLookupSuppressionAfterPlanCompile() {
        parkedLookupMisses.clearAll();
    }

    /**
     * Reads the runtime's counters as one point-in-time snapshot.
     *
     * @return active, parked, completed and failed flow counts, compensations run and step
     *         executions for the current lifecycle generation; never {@code null}
     * @implNote {@code completedFlows}, {@code failedFlows}, {@code compensationsRun} and
     *           {@code stepExecutions} are each {@code totalSinceForever -
     *           baselineAtLifecycleTransition} (PERF-064): the underlying {@link LongAdder}s
     *           accumulate for the process lifetime, and {@link #start()}/{@link #close()} snapshot
     *           the baseline atomically instead of resetting the adder, which would race under
     *           concurrent updates. {@code activeFlows} is read directly, since
     *           {@link #resetLifecycleTotals} sets it to zero outright rather than baselining it.
     *           {@code schedulerQueueDepth} is always reported as {@code 0} — this binding does not
     *           surface the internal {@code queueDepth} counter here — and
     *           {@code slabUtilizationPct} is always {@code -1}, matching the heap-only Community
     *           tier {@link FlowEngineStats} documents that value for.
     */
    public FlowEngineStats stats() {
        return new FlowEngineStats(
                activeFlows.get(),
                Math.max(0L, parkedFlows.sum() - parkedFlowsBaseline),
                completedFlows.sum() - completedFlowsBaseline,
                failedFlows.sum() - failedFlowsBaseline,
                compensationsRun.sum() - compensationsRunBaseline,
                stepExecutions.sum() - stepExecutionsBaseline,
                0,
                -1
        );
    }

    /**
     * Opens this runtime for a new lifecycle generation: captures the snapshot store, idempotency
     * guard and time source from {@link KernelProviders}, advances {@code lifecycleGeneration}, and
     * resets the counters {@link #stats()} reports to zero.
     *
     * @throws FlowEngineException {@code EX-FLOW-7002} with {@code phase="START"} and
     *         {@code reasonCode="STARTUP_FAILED"} if {@link FlowEngineConfig#persistenceEnabled()}
     *         is {@code true} but no {@link FlowSnapshotStore} is bound to
     *         {@link KernelProviders#flowSnapshotStore()}
     * @implNote A no-op if already started and not yet closed. Reads every provider seam here rather
     *           than at first use (ADR-082): each launched flow runs on a bare virtual thread, which
     *           inherits no {@code ScopedValue} binding, so a seam read from inside a running flow
     *           would silently resolve to a default instead of whatever was bound around this call.
     */
    public void start() {
        if (started && !closed) {
            return;
        }
        if (config.persistenceEnabled()) {
            Optional<FlowSnapshotStore> store = KernelProviders.flowSnapshotStore();
            if (store.isEmpty()) {
                throw FlowEngineException.startupFailure(
                        config.engineName(),
                        new IllegalStateException("FlowSnapshotStore must be bound when persistence is enabled")
                );
            }
            snapshotStore = store.get();
        }
        guard = KernelProviders.idempotencyGuard().orElseGet(CoreIdempotencyGuard::new);
        // Captured here, not read at use (ADR-082). A flow runs on a bare virtual thread, which
        // inherits no ScopedValue binding — so a slot read on that thread always finds the system
        // clock, and the seam would look applied while remaining undrivable. start() is inside the
        // carrier scope, which is exactly why snapshotStore and guard are captured here too.
        timeSource = TimeKernelProviders.timeSource();
        lifecycleGeneration.incrementAndGet();
        resetLifecycleTotals();
        closed = false;
        shutdownFinalized = false;
        started = true;
    }

    /**
     * Interrupts every running flow's virtual thread and joins each within a bounded per-thread
     * deadline, then clears the in-memory live, parked, terminal-state and lookup-miss indices.
     *
     * <p>A close is not a failure of the step it interrupts: a step that throws or returns
     * {@code FAIL} once the close has begun is not compensated, and its row stays as last written. A
     * rollback already running stops before its next compensation where the row says
     * {@code COMPENSATING}, so that a restart can finish it.
     *
     * @implNote A no-op if already closed. Rebaselines {@code parkedFlows}, and sets
     *           {@code activeFlows} and the internal {@code queueDepth} counter to zero outright, but
     *           does <b>not</b> rebaseline {@code completedFlows}, {@code failedFlows},
     *           {@code compensationsRun} or {@code stepExecutions} — those four remain at whatever
     *           {@link #stats()} would have reported the instant before this call, and only reset
     *           when {@link #start()} next runs {@link #resetLifecycleTotals}. Setting
     *           {@code shutdownFinalized} before this method returns keeps any straggler thread that
     *           outlives the join from changing these counters or the terminal-state catalog
     *           afterward, but a terminal finalization (the {@code FAILED_ROLLEDBACK} of a rollback
     *           whose last compensation has run, or a {@code COMPLETED} snapshot write) is
     *           deliberately exempt and may still be persisted through the {@link eu.exeris.kernel.spi.flow.model.FlowSnapshotStore} after
     *           this method returns — which is why {@link #nonDurableParkedFlows()} freezes its own count
     *           as of this call rather than recomputing it afterward.
     */
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        started = false;
        interruptAndJoinRunningThreads();
        shutdownFinalized = true;
        runningThreads.removeIf(thread -> !thread.isAlive());
        nonDurableParkedAtClose = FlowCheckpoint.countNonDurable(parkedInstances.values());
        liveInstances.clear();
        parkedInstances.clear();
        terminalStateCatalog.clear();
        parkedLookupMisses.clearAll();
        activeFlows.set(0);
        queueDepth.set(0);
        parkedFlowsBaseline = parkedFlows.sum();
    }

    @SuppressWarnings("java:S2142")
    private void interruptAndJoinRunningThreads() {
        Thread[] threads = runningThreads.toArray(Thread[]::new);
        boolean interrupted = false;
        for (Thread thread : threads) {
            thread.interrupt();
        }
        for (Thread thread : threads) {
            long deadline = System.nanoTime() + 5_000_000_000L;
            try {
                while (thread.isAlive() && System.nanoTime() < deadline) {
                    thread.join(java.time.Duration.ofMillis(100));
                }
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Confirms this runtime is started and not closed, for a caller — such as
     * {@link CoreFlowEngine#scheduler()} — that must reject a call made outside that window.
     *
     * @throws FlowEngineException {@code EX-FLOW-7002} with {@code phase="START"} and
     *         {@code reasonCode="STARTUP_FAILED"} if {@link #start()} has not run since
     *         construction or the most recent {@link #close()}, or if {@link #close()} has run since
     *         the most recent {@link #start()}
     * @implNote Reuses {@code STARTUP_FAILED} for both cases above; the reason code does not
     *           distinguish "never started" from "already closed".
     */
    public void assertStarted() {
        ensureStarted();
    }

    private static void decrementToZeroFloor(AtomicInteger counter) {
        int current = counter.get();
        while (current > 0 && !counter.compareAndSet(current, current - 1)) {
            current = counter.get();
        }
    }

    private void decrementLifecycleCounterOnExit(AtomicInteger counter) {
        if (!closed && !shutdownFinalized) {
            counter.decrementAndGet();
            return;
        }
        decrementToZeroFloor(counter);
    }

    private void ensureStarted() {
        if (!started || closed) {
            throw engineNotStarted();
        }
    }

    private boolean isCurrentLifecycle(RuntimeFlowInstance instance) {
        return instance.lifecycleGeneration() == lifecycleGeneration.get();
    }

    private boolean isActiveLifecycle(RuntimeFlowInstance instance) {
        return started && !closed && isCurrentLifecycle(instance);
    }

    private boolean isStaleLifecycle(RuntimeFlowInstance instance) {
        return !isCurrentLifecycle(instance);
    }

    private boolean cleanupOnly(RuntimeFlowInstance instance) {
        return shutdownFinalized || isStaleLifecycle(instance);
    }

    private void resetLifecycleTotals() {
        activeFlows.set(0);
        queueDepth.set(0);
        // PERF-064: snapshot baselines instead of LongAdder.reset() — atomic per-counter,
        // race-safe against stale workers that may have survived the close() join timeout.
        parkedFlowsBaseline = parkedFlows.sum();
        completedFlowsBaseline = completedFlows.sum();
        failedFlowsBaseline = failedFlows.sum();
        compensationsRunBaseline = compensationsRun.sum();
        stepExecutionsBaseline = stepExecutions.sum();
    }

    private FlowEngineException engineNotStarted() {
        return FlowEngineException.startupFailure(
                config.engineName(),
                new IllegalStateException("Flow engine is not started"));
    }

    /** Structured, not concatenated — the reason is what lets a caller tell a race from a fault. */
    private FlowEngineException notParked(FlowKey key) {
        return FlowEngineException.notParked(
                config.engineName(), key.instanceIdMost(), key.instanceIdLeast());
    }

    /**
     * Admits a flow for execution, or reports why it did not start.
     *
     * @return {@link ScheduleOutcome#STARTED} when a run was launched, the state of the instance the
     *         call found when it absorbed the request, or {@link ScheduleOutcome#NOT_LAUNCHED} when
     *         the lifecycle ended before the launch
     */
    private ScheduleOutcome schedule(CoreFlowExecutionPlan plan, FlowContext context) {
        ensureStarted();
        FlowKey key = FlowKey.from(context);
        parkedLookupMisses.clearMiss(key);
        if (terminalStateCatalog.isTerminal(key)) {
            return ScheduleOutcome.TERMINAL;
        }

        RuntimeFlowInstance instance = liveInstances.compute(key, (flowKey, current) -> {
            if (current != null) {
                current.attachPlan(plan);
                return current;
            }
            RuntimeFlowInstance restored = restoreFromSnapshot(flowKey, plan, null, false);
            return restored != null
                    ? restored
                    : RuntimeFlowInstance.fromContext(plan, context, lifecycleGeneration.get(), timeSource);
        });

        if (instance.isTerminal() || terminalStateCatalog.isTerminal(key)) {
            retireTerminal(key, instance);
            return ScheduleOutcome.TERMINAL;
        }

        instance.captureEventEngine();

        int startStep = instance.beginScheduleForSchedule();
        if (startStep == RuntimeFlowInstance.PARKED_SCHEDULE_NOOP) {
            ensureParkedRegistration(instance);
            return ScheduleOutcome.PARKED;
        }
        if (startStep < 0) {
            // Refused only because a run already holds the instance, or because it finished in
            // the window since the terminal check above.
            return heldOutcome(instance);
        }
        if (instance.state() == FlowState.PARKED) {
            ensureParkedRegistration(instance);
            instance.markNotScheduled();
            return ScheduleOutcome.PARKED;
        }

        shedParkedRegistration(key);
        try {
            return launch(instance, startStep) ? ScheduleOutcome.STARTED : ScheduleOutcome.NOT_LAUNCHED;
        } catch (RuntimeException | Error refused) { //NOPMD AvoidCatchingGenericException — rethrown
            // The caller holds the refusal and submits again; an entry left here would only leak.
            // Out of the index first: released while still in it, it could be launched by another
            // submission and then dropped from the index while it runs.
            liveInstances.remove(key, instance);
            instance.markNotScheduled();
            throw refused;
        }
    }

    private void shedParkedRegistration(FlowKey key) {
        if (parkedInstances.remove(key) != null) {
            parkedFlows.decrement();
        }
    }

    private static ScheduleOutcome heldOutcome(RuntimeFlowInstance instance) {
        return instance.isTerminal() ? ScheduleOutcome.TERMINAL : ScheduleOutcome.RUNNING;
    }

    /**
     * Drops a terminal instance from the live index. A catalog miss with a terminal snapshot row
     * means the in-memory entry is no longer held in memory: evicted under a bound, or cleared by a
     * restart. The terminal state is cached again, so subsequent resubmits short-circuit on the
     * in-memory fast path.
     */
    private void retireTerminal(FlowKey key, RuntimeFlowInstance instance) {
        if (instance.isTerminal()) {
            terminalStateCatalog.recordTerminal(key, instance.state());
        }
        liveInstances.remove(key, instance);
    }

    /**
     * Submits a choreography Start through the same admission as the public schedule call, returning
     * what that call did so the choreography bridge can report a Start that did not start a flow.
     */
    /* default */ ScheduleOutcome submitStart(FlowExecutionPlan plan, FlowContext context) {
        return schedule(Scheduler.castPlan(plan), context);
    }

    /**
     * Names the state of the instance a Start was absorbed for, for the diagnostic event. Cold path:
     * runs only after an absorbed Start.
     *
     * @param key     the instance the Start named
     * @param outcome what the schedule call reported for it
     * @return {@code RUNNING}, {@code PARKED}, the terminal {@link FlowState} name, or {@code TERMINAL}
     *         when the terminal state is no longer cached
     */
    /* default */ String existingState(FlowKey key, ScheduleOutcome outcome) {
        if (outcome != ScheduleOutcome.TERMINAL) {
            return outcome.name();
        }
        FlowState terminal = terminalStateCatalog.stateOf(key);
        return terminal != null ? terminal.name() : outcome.name();
    }

    /** Whether the live index still holds an instance for the key; a test seam. */
    /* default */ boolean isLive(FlowKey key) {
        return liveInstances.containsKey(key);
    }

    /* default */ String engineName() {
        return config.engineName();
    }

    private void park(FlowContext context) {
        ensureStarted();
        FlowKey key = FlowKey.from(context);
        parkedLookupMisses.clearMiss(key);
        RuntimeFlowInstance instance = liveInstances.get(key);
        if (instance == null || !canPark(instance)) {
            return;
        }
        synchronized (instance.monitor()) {
            if (!canPark(instance)) {
                return;
            }
            instance.state(FlowState.PARKED);
            ensureParkedRegistration(instance);
            FlowCheckpoint.persist(instance, instance.currentStep(), parkAttempt);
        }
    }

    /** A rollback is never parked: a PARKED row would be resumed forward. */
    private static boolean canPark(RuntimeFlowInstance instance) {
        FlowState state = instance.state();
        return state != FlowState.PARKED && state != FlowState.COMPENSATING && !state.isTerminal();
    }

    private void wake(FlowContext context) {
        ensureStarted();
        wake(FlowKey.from(context), context.state());
    }

    /**
     * Key-addressed wake (SPI {@code FlowScheduler.wake(long, long)}).
     *
     * <p>Resolves the instance — parked, still live and already {@code PARKED}, or recoverable from
     * the durable store — through the single call to {@link #resolveParkedInstance}, so the fallback
     * event a durable-store read emits is recorded exactly once per wake regardless of which branch
     * resolves it.
     */
    private void wake(FlowKey key, FlowState requestedState) {
        parkedLookupMisses.clearMiss(key);
        if (terminalStateCatalog.isTerminal(key)) {
            return;
        }

        RuntimeFlowInstance instance = resolveParkedInstance(key, requestedState);

        if (instance.isTerminal() || terminalStateCatalog.isTerminal(key)) {
            // A wake that meets a finishing instance records the terminal state before it drops the
            // live entry: with the entry gone and the catalog silent, a concurrent schedule would
            // restore the older durable row and register a second, live instance for the key.
            retireTerminal(key, instance);
            return;
        }

        instance.captureEventEngine();

        int startStep = instance.beginScheduleAfterWake();
        if (startStep < 0) {
            return;
        }
        // Resolving through the live index leaves the registration in place.
        shedParkedRegistration(key);
        try {
            launch(instance, startStep);
        } catch (RuntimeException | Error refused) { //NOPMD AvoidCatchingGenericException — rethrown
            if (restoreParked(instance)) {
                reportDroppedWake(instance, refused);
            }
            throw refused;
        }
    }

    private RuntimeFlowInstance resolveParkedInstance(FlowKey key, FlowState requestedState) {
        RuntimeFlowInstance instance = parkedInstances.remove(key);
        if (instance != null) {
            parkedFlows.decrement();
            return instance;
        }
        RuntimeFlowInstance live = liveInstances.get(key);
        if (live != null) {
            if (live.state() == FlowState.PARKED) {
                return live;
            }
            if (requestedState == FlowState.PARKED && live.isScheduled()) {
                return live;
            }
            throw notParked(key);
        }
        // In-memory miss → durable store, the one probe this path pays. ADR-013 §8 telemetry
        // contract: emit whichever way the read goes, because `restored` is the flag that
        // separates a genuine cross-engine restore from a stale wake for a key this engine
        // will never know. Emitting only on the hit would leave the miss - the case an
        // operator most needs to see - dark on the key-addressed path.
        long fallbackStartNanos = System.nanoTime();
        RuntimeFlowInstance restored = restoreParkedFromSnapshot(key, false);
        WakeOnLoadFallbackEvent.emit(config.engineName(), key.instanceIdMost(),
                key.instanceIdLeast(), restored != null, System.nanoTime() - fallbackStartNanos);
        if (restored == null) {
            throw notParked(key);
        }
        return restored;
    }

    private RuntimeFlowInstance restoreParkedFromSnapshot(FlowKey key) {
        return restoreParkedFromSnapshot(key, true);
    }

    private RuntimeFlowInstance restoreParkedFromSnapshot(FlowKey key, boolean registerParked) {
        RuntimeFlowInstance restored = restoreFromSnapshot(key, null, FlowState.PARKED, true);
        if (restored == null) {
            return null;
        }
        RuntimeFlowInstance concurrent = liveInstances.putIfAbsent(key, restored);
        RuntimeFlowInstance resolved = concurrent != null ? concurrent : restored;
        if (resolved.state() != FlowState.PARKED) {
            return null;
        }
        if (registerParked && parkedInstances.putIfAbsent(key, resolved) == null) {
            parkedFlows.increment();
        }
        return resolved;
    }

    private RuntimeFlowInstance restoreFromSnapshot(
            FlowKey key,
            CoreFlowExecutionPlan directPlan,
            FlowState requiredState,
            boolean suppressRepeatedMisses) {
        FlowSnapshot persisted = loadSnapshot(key, requiredState, suppressRepeatedMisses);
        if (persisted == null) {
            return null;
        }
        // ADR-064 A1: wake only. The resubmit path fixes the target version at the caller's plan,
        // which makes the chain's terminating condition path-dependent — it keeps refusing instead.
        FlowSnapshot migrated = directPlan == null ? migrateIfNeeded(persisted) : null;
        FlowSnapshot resumable = migrated == null ? persisted : migrated;
        CoreFlowExecutionPlan resolvedPlan = resolvePlanForSnapshot(directPlan, resumable);
        if (resolvedPlan == null) {
            if (suppressRepeatedMisses) {
                parkedLookupMisses.recordMiss(key);
            }
            return null;
        }
        parkedLookupMisses.clearMiss(key);
        boolean migrationPersisted = false;
        if (migrated != null) {
            // ADR-064 A3. Not persisting would leave the row naming a version the saga no longer
            // runs, and would make transform purity an unstated obligation by re-running the chain
            // on every wake.
            migrationPersisted = persistMigratedSnapshot(migrated);
            FlowDefinitionMigratedEvent.emit(
                    config.engineName(), migrated.definitionName(),
                    migrated.instanceIdMost(), migrated.instanceIdLeast(),
                    persisted.definitionVersion(), migrated.definitionVersion());
        }
        RuntimeFlowInstance instance =
                RuntimeFlowInstance.fromSnapshot(resolvedPlan, resumable, lifecycleGeneration.get(), timeSource);
        if (migrationPersisted) {
            // ADR-013 §5, as on every other save. The migrated snapshot is built from the loaded one
            // and carries ITS schemaVersion, so the instance seeds the version the row held BEFORE
            // the migration write — which the store has already advanced. Without the bump the
            // saga's first checkpoint after a migration arrives one version behind and a durable
            // store rejects it as OPTIMISTIC_LOCK_CONFLICT: migration would work only on stores
            // that ignore the field, which is exactly where every migration case is exercised.
            instance.markPersisted();
        }
        return instance;
    }

    private FlowSnapshot loadSnapshot(FlowKey key, FlowState requiredState, boolean suppressRepeatedMisses) {
        if (snapshotStore == null) {
            return null;
        }
        if (suppressRepeatedMisses && parkedLookupMisses.hasMiss(key)) {
            return null;
        }
        FlowSnapshot snapshot = snapshotStore.load(key.instanceIdMost(), key.instanceIdLeast()).orElse(null);
        if (snapshot == null || !matchesRequiredState(snapshot, requiredState)) {
            if (suppressRepeatedMisses) {
                parkedLookupMisses.recordMiss(key);
            }
            return null;
        }
        parkedLookupMisses.clearMiss(key);
        return snapshot;
    }


    private void ensureParkedRegistration(RuntimeFlowInstance instance) {
        parkedLookupMisses.clearMiss(instance.key());
        if (parkedInstances.putIfAbsent(instance.key(), instance) == null) {
            parkedFlows.increment();
        }
    }

    private boolean matchesRequiredState(FlowSnapshot persisted, FlowState requiredState) {
        return requiredState == null || persisted.state() == requiredState;
    }

    private CoreFlowExecutionPlan resolvePlanForSnapshot(CoreFlowExecutionPlan directPlan, FlowSnapshot persisted) {
        if (directPlan == null) {
            CoreFlowExecutionPlan catalogPlan = resolveVersionedPlan(persisted);
            if (catalogPlan == null) {
                return null;
            }
            validator.validateSnapshotStepBounds(catalogPlan, persisted);
            return catalogPlan;
        }
        if (persisted.state().isTerminal()) {
            // A terminal row is never resumed, so the caller's plan is not bound to it. Refusing a
            // mismatched definition here would turn a redelivered Start for a finished instance into an
            // exception that the event source redelivers again.
            return directPlan;
        }
        if (!directPlan.definitionName().equals(persisted.definitionName())) {
            throw new FlowEngineException(
                    "Plan definition mismatch: scheduled '"
                    + directPlan.definitionName()
                    + "' but snapshot belongs to '"
                    + persisted.definitionName() + "'");
        }
        validator.validateSnapshotVersion(directPlan, persisted);
        validator.validateSnapshotStepBounds(directPlan, persisted);
        return directPlan;
    }

    /**
     * Walks adjacent registered migrations until the snapshot names a version this engine hosts.
     *
     * <p>Stops at the FIRST reachable registered version rather than running to the newest, and that
     * is forced by the data structure rather than chosen: the catalogue is keyed by
     * {@code PlanKey(name, version)} and offers point-gets only, so "newest" would need a
     * name-to-versions scan on the resume success path.
     *
     * <p>Returns {@code null} when no migration applies — including when the version is already
     * hosted, absent, or the snapshot is terminal. Null rather than the input, because the caller has
     * to know whether a migration happened in order to persist it, and answering that by comparing
     * object identity would be exactly the identity-sensitive operation carriers must avoid.
     *
     * <p>A transform that throws propagates. Application code failing here must surface rather than
     * be folded into a wake that quietly does nothing.
     */
    // Two small value keys allocated per hop. Justified rather than hoisted: both are keyed by the
    // version, which is precisely what each hop advances, so there is nothing loop-invariant to lift.
    // Cold path — a resume that needs migrating at all — and bounded by MAX_MIGRATION_HOPS.
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    private FlowSnapshot migrateIfNeeded(FlowSnapshot persisted) {
        if (!needsMigration(persisted)) {
            return null;
        }
        validator.refuseRowThatCannotBeWalked(persisted);
        FlowSnapshot current = persisted;
        for (int hop = 0; hop < MAX_MIGRATION_HOPS; hop++) {
            FlowDefinitionMigration migration =
                    migrations.get(new MigrationKey(current.definitionName(), current.definitionVersion()));
            if (migration == null) {
                return null;
            }
            current = applyHop(migration, current);
            if (planCatalog.containsKey(new PlanKey(current.definitionName(), current.definitionVersion()))) {
                return current;
            }
        }
        return null;
    }

    /**
     * Whether this snapshot needs a walk and this runtime may perform one.
     *
     * <p><b>Lifecycle write-fence.</b> {@code persistSnapshot} carries the same fence, with a comment
     * explaining why: a worker on a closed or not-yet-started runtime must not re-establish a
     * non-terminal row another runtime may already have reclaimed. It is hoisted to here rather than
     * applied at the save because the alternative — migrate in memory, skip the write — resumes the
     * saga on a version its row does not name, which is exactly what A3 exists to prevent. A migration
     * that cannot be persisted must not happen at all. The per-instance generation half of that fence
     * does not apply: there is no instance yet, and the restore binds to the current generation.
     *
     * <p>Read once, before the walk, rather than again before the save. {@code started} and
     * {@code closed} are plain volatiles here as everywhere else in this class, so a {@code close()}
     * landing mid-walk is not caught — the same tolerance the surrounding code already has, over a
     * window of at most {@link #MAX_MIGRATION_HOPS} in-memory transforms.
     */
    private boolean needsMigration(FlowSnapshot persisted) {
        return started
                && !closed
                && !persisted.state().isTerminal()
                && persisted.definitionVersion() != FlowSnapshot.VERSION_ABSENT
                && !planCatalog.containsKey(
                        new PlanKey(persisted.definitionName(), persisted.definitionVersion()));
    }

    /** Applies one adjacent hop, rebuilding the snapshot at {@code version + 1}. */
    private static FlowSnapshot applyHop(FlowDefinitionMigration migration, FlowSnapshot from) {
        FlowMigrationState before = new FlowMigrationState(
                from.currentStep(),
                from.currentStepName().orElseThrow(),
                from.compensationStack(),
                from.compensationStepNames(),
                from.stackPointer(),
                from.opaqueState());
        FlowMigrationState after = Objects.requireNonNull(
                migration.migrate(before), "FlowDefinitionMigration must not return null");
        return new FlowSnapshot(
                from.instanceIdMost(), from.instanceIdLeast(),
                from.definitionName(), from.definitionVersion() + 1,
                after.parkedStep(), Optional.of(after.parkedStepName()),
                from.state(), from.lastUpdate(), from.timeout(),
                after.compensationStack(), after.compensationStepNames(), after.stackPointer(),
                after.opaqueState(), from.schemaVersion());
    }

    private boolean persistMigratedSnapshot(FlowSnapshot migrated) {
        if (snapshotStore == null) {
            return false;
        }
        FlowSnapshotWriter.save(snapshotStore, migrated);
        return true;
    }

    private CoreFlowExecutionPlan resolveVersionedPlan(FlowSnapshot persisted) {
        if (persisted.state().isTerminal()) {
            return planCatalog.get(new PlanKey(persisted.definitionName(), persisted.definitionVersion()));
        }
        if (persisted.definitionVersion() == FlowSnapshot.VERSION_ABSENT) {
            throw FlowEngineException.schemaMismatchDefinitionVersionAbsent(
                    config.engineName(), persisted.currentStep());
        }
        PlanKey key = new PlanKey(persisted.definitionName(), persisted.definitionVersion());
        CoreFlowExecutionPlan plan = planCatalog.get(key);
        if (plan != null) {
            return plan;
        }
        if (!hostsDefinition(persisted.definitionName())) {
            return null;
        }
        throw FlowEngineException.schemaMismatchDefinitionVersionUnresolved(
                config.engineName(), persisted.definitionVersion());
    }

    private boolean hostsDefinition(String definitionName) {
        for (PlanKey registered : planCatalog.keySet()) {
            if (registered.name().equals(definitionName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Launches a run of the instance from the given step, unless the engine's lifecycle has ended.
     *
     * @param instance  the instance to run
     * @param startStep the step the run starts from
     * @return {@code true} when a run was launched, {@code false} when the lifecycle had ended
     * @throws FlowEngineException if {@code maxConcurrentFlows} runs are already admitted; the
     *         instance stays live and scheduled, and the caller decides what becomes of it, as it
     *         does when the thread cannot be started
     */
    private boolean launch(RuntimeFlowInstance instance, int startStep) {
        if (!isActiveLifecycle(instance)) {
            instance.markNotScheduled();
            return false;
        }
        int admitted = activeFlows.incrementAndGet();
        if (admitted > config.maxConcurrentFlows()) {
            activeFlows.decrementAndGet();
            throw new FlowEngineException(
                    "Flow scheduling rejected: maxConcurrentFlows limit reached (" + config.maxConcurrentFlows() + ')');
        }
        queueDepth.incrementAndGet();
        Thread thread = Thread.ofVirtual()
                .name("exeris-flow-" + instance.key().instanceIdMost() + '-' + instance.key().instanceIdLeast())
                .unstarted(() -> runInstance(instance, startStep));
        runningThreads.add(thread);
        try {
            thread.start();
        } catch (RuntimeException | Error startFailure) { //NOPMD AvoidCatchingGenericException
            // Only runInstance()'s finally releases these, and a thread that never started never
            // reaches it. Left in place, each refused start costs one activeFlows slot and one
            // queueDepth permanently, so the engine's budget shrinks per occurrence until every
            // launch is rejected with no flow running.
            runningThreads.remove(thread);
            queueDepth.decrementAndGet();
            activeFlows.decrementAndGet();
            throw startFailure;
        }
        return true;
    }

    private void runInstance(RuntimeFlowInstance instance, int startStep) {
        try {
            if (!initializeRunState(instance)) {
                return;
            }
            if (instance.state() == FlowState.COMPENSATING) {
                // A rollback interrupted by a restart: the row owes compensations, never a step.
                unwind(instance, instance.currentStep());
                return;
            }
            int stepIndex = Math.max(0, startStep);
            while (isActiveLifecycle(instance)) {
                stepIndex = runStep(instance, stepIndex);
                if (stepIndex < 0) {
                    return;
                }
            }
        } finally {
            instance.markNotScheduled();
            if (isCurrentLifecycle(instance)) {
                decrementLifecycleCounterOnExit(queueDepth);
                decrementLifecycleCounterOnExit(activeFlows);
            }
            runningThreads.remove(Thread.currentThread());
            honourDeferredWake(instance);
        }
    }

    /**
     * Re-submits a wake that arrived while this run still held the instance.
     *
     * <p>Ordering is load-bearing: this runs after the exiting thread has deregistered itself and
     * released its lifecycle counters, so {@code close()}'s bounded join never observes a half-torn
     * set. The re-submission hands off to a fresh Virtual Thread rather than nesting, so this thread
     * still exits immediately.
     *
     * <p>Refusals here are legitimately silent. A terminal instance has already finished — there is
     * nothing to wake. A superseded lifecycle generation means the engine restarted underneath this
     * run, and re-launching would resurrect a reclaimed snapshot row rather than resume anything.
     */
    private void honourDeferredWake(RuntimeFlowInstance instance) {
        if (instance.isTerminal() || !isActiveLifecycle(instance)) {
            return;
        }
        int startStep = instance.beginScheduleAfterDeferredWake();
        if (startStep < 0) {
            return;
        }
        // The instance is RUNNING again from here, so it must not remain in the parked index. The
        // immediate path sheds that registration inside resolveParkedInstance; the deferred path
        // reaches launch() without passing through it, so it sheds it here.
        shedParkedRegistration(instance.key());
        try {
            launch(instance, startStep);
        } catch (RuntimeException | Error failure) { //NOPMD AvoidCatchingGenericException — see below
            // This runs from runInstance()'s finally, so an exception leaving here would replace
            // whatever the run was already failing with. Nobody is told by a throw, so the event is
            // the only trace of the wake that was not honoured.
            restoreParked(instance);
            reportDroppedWake(instance, failure);
        }
    }

    /**
     * Parks an instance again after a wake whose run was refused. The instance never left the live
     * index, so no concurrent submission of its key can have started a second one.
     *
     * @return {@code true} if a wake another caller had recorded meanwhile was dropped with it
     */
    private boolean restoreParked(RuntimeFlowInstance instance) {
        // One monitor hold: a waker that finds the instance PARKED must also find it registered, or
        // the registration would appear after its run has started.
        synchronized (instance.monitor()) {
            boolean dropped = instance.abandonScheduleAfterWake();
            if (instance.state() == FlowState.PARKED && isActiveLifecycle(instance)) {
                ensureParkedRegistration(instance);
            }
            return dropped;
        }
    }

    private static void reportDroppedWake(RuntimeFlowInstance instance, Throwable failure) {
        FlowDeferredWakeFailedEvent event = new FlowDeferredWakeFailedEvent();
        event.definitionName = instance.definitionName();
        event.exceptionType = failure.getClass().getName();
        event.commit();
    }

    /**
     * Executes one step of the flow loop within the context of a running instance.
     * Called by {@link #runInstance} on each while-loop iteration.
     *
     * <p>Returns the next step index to process, or {@link #EXIT_RUN_LOOP} to terminate.
     * Must be called from OUTSIDE any synchronized block.
     */
    private int runStep(RuntimeFlowInstance instance, int stepIndex) {
        StepPlan plan = prepareStep(instance, stepIndex);
        if (plan.exitCode != STEP_PROCEED) {
            return plan.exitCode;
        }
        if (plan.timeoutOverrunNanos != NO_TIMEOUT_OVERRUN) {
            return failOnTimeout(instance, stepIndex, plan.timeoutOverrunNanos);
        }
        FlowOutcome outcome = executeStep(instance, stepIndex, plan.action);
        if (outcome == FlowOutcome.FAIL) {
            fail(instance, stepIndex);
            return EXIT_RUN_LOOP;
        }
        return finalizeStep(instance, plan.step, stepIndex, outcome);
    }

    /**
     * Synchronized prep phase: bounds-check, snapshot the step, enforce the absolute saga
     * deadline (DIST-303), and consult the {@code IdempotencyGuard}. Returns a {@link StepPlan}
     * describing whether to proceed, time-out, or short-circuit with an exit code.
     */
    private StepPlan prepareStep(RuntimeFlowInstance instance, int stepIndex) {
        synchronized (instance.monitor()) {
            if (stepIndex >= instance.plan().stepCount()) {
                complete(instance);
                return StepPlan.exit(EXIT_RUN_LOOP);
            }
            instance.currentStep(stepIndex);
            FlowStepDescriptor step = instance.plan().stepAt(stepIndex);

            // DIST-303: timeoutNanos == Long.MAX_VALUE encodes Instant.MAX (no timeout).
            // The deciding read (ADR-082): this comparison chooses timedOut, so it must be drivable.
            long now = timeSource.nanoTime();
            long deadline = instance.timeoutNanos();
            if (deadline != Long.MAX_VALUE && deadline < now) {
                return StepPlan.timedOut(step, now - deadline);
            }
            if (guard != null && !guard.tryClaimStep(
                    instance.key().instanceIdMost(),
                    instance.key().instanceIdLeast(),
                    stepIndex)) {
                int nextGuardIndex = instance.plan().nextStep(stepIndex);
                if (nextGuardIndex < 0) {
                    complete(instance);
                    return StepPlan.exit(EXIT_RUN_LOOP);
                }
                return StepPlan.exit(nextGuardIndex);
            }
            return StepPlan.proceed(step, step.action());
        }
    }

    /**
     * Synchronized post-execution phase: re-check lifecycle and dispatch the outcome through
     * {@link #applyOutcome}.
     */
    private int finalizeStep(
            RuntimeFlowInstance instance, FlowStepDescriptor step, int stepIndex, FlowOutcome outcome) {
        synchronized (instance.monitor()) {
            if (!isCurrentLifecycle(instance)) {
                if (outcome == FlowOutcome.COMPLETE) {
                    complete(instance);
                }
                return EXIT_RUN_LOOP;
            }
            return applyOutcome(instance, step, stepIndex, outcome);
        }
    }

    /**
     * Emits {@link FlowTimeoutEvent} and drives the instance through the compensation path
     * to {@link FlowState#FAILED_ROLLEDBACK}. Always returns {@link #EXIT_RUN_LOOP}.
     */
    private int failOnTimeout(RuntimeFlowInstance instance, int stepIndex, long overrunNanos) {
        FlowTimeoutEvent.emit(
                config.engineName(),
                instance.definitionName(),
                instance.key().instanceIdMost(),
                instance.key().instanceIdLeast(),
                stepIndex,
                overrunNanos);
        fail(instance, stepIndex);
        return EXIT_RUN_LOOP;
    }

    /**
     * Carrier for {@link #prepareStep} → {@link #runStep} hand-off.
     *
     * <ul>
     *   <li>{@code exitCode == STEP_PROCEED}: caller MUST execute {@code action}.</li>
     *   <li>otherwise: caller MUST short-circuit with {@code exitCode}.</li>
     *   <li>{@code timeoutOverrunNanos != NO_TIMEOUT_OVERRUN}: caller MUST run the timeout path.</li>
     * </ul>
     *
     * <p>Allocated once per step iteration on the cold prep path (already inside
     * {@code synchronized}); JIT escape analysis routinely scalarizes this carrier on the
     * Loom virtual-thread dispatch loop, so no heap pressure is introduced on the hot path.
     */
    private record StepPlan(
            FlowStepDescriptor step,
            FlowStepAction     action,
            int                exitCode,
            long               timeoutOverrunNanos) {

        /* default */ static StepPlan proceed(FlowStepDescriptor step, FlowStepAction action) {
            return new StepPlan(step, action, STEP_PROCEED, NO_TIMEOUT_OVERRUN);
        }

        /* default */ static StepPlan timedOut(FlowStepDescriptor step, long overrunNanos) {
            return new StepPlan(step, null, STEP_PROCEED, overrunNanos);
        }

        /* default */ static StepPlan exit(int exitCode) {
            return new StepPlan(null, null, exitCode, NO_TIMEOUT_OVERRUN);
        }
    }

    /**
     * Must be called outside any synchronized block.
     * Returns {@code false} if {@code runInstance} should return early.
     */
    private boolean initializeRunState(RuntimeFlowInstance instance) {
        synchronized (instance.monitor()) {
            if (!isActiveLifecycle(instance) || instance.isTerminal()) {
                return false;
            }
            if (instance.state() == FlowState.PARKED) {
                ensureParkedRegistration(instance);
                return false;
            }
            if (instance.state() != FlowState.COMPENSATING) {
                instance.state(FlowState.RUNNING);
            }
        }
        return true;
    }

    /**
     * Must be called from WITHIN {@code synchronized(instance.monitor())}.
     * Returns next step index, or {@code -1} to exit {@code runInstance}.
     */
    private int applyOutcome(
            RuntimeFlowInstance instance, FlowStepDescriptor step, int stepIndex, FlowOutcome outcome) {
        return switch (outcome) {
            case CONTINUE -> applyContinueOutcome(instance, step, stepIndex);
            case COMPLETE -> {
                applyCompleteOutcome(instance, step);
                yield -1;
            }
            case PARK -> {
                applyParkOutcome(instance, stepIndex);
                yield -1;
            }
            default -> -1;
        };
    }

    private int applyContinueOutcome(
            RuntimeFlowInstance instance, FlowStepDescriptor step, int stepIndex) {
        if (instance.state() == FlowState.PARKED) {
            return -1;
        }
        if (step.hasCompensation() && config.compensationEnabled()) {
            instance.pushCompensation(step.stepId());
        }
        int nextStep = instance.plan().nextStep(stepIndex);
        if (nextStep < 0) {
            complete(instance);
            return -1;
        }
        return nextStep;
    }

    private void applyCompleteOutcome(RuntimeFlowInstance instance, FlowStepDescriptor step) {
        if (step.hasCompensation() && config.compensationEnabled()) {
            instance.pushCompensation(step.stepId());
        }
        complete(instance);
    }

    private void applyParkOutcome(RuntimeFlowInstance instance, int stepIndex) {
        instance.state(FlowState.PARKED);
        ensureParkedRegistration(instance);
        FlowCheckpoint.persist(instance, stepIndex, parkAttempt);
    }

    // step action is a user-supplied SPI callback; any Exception is a step failure (Errors propagate)
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private FlowOutcome executeStep(RuntimeFlowInstance instance, int stepIndex, FlowStepAction action) {
        try {
            stepExecutions.increment();
            return action.execute(instance.contextView());
        } catch (Exception cause) {
            FlowStepFailedEvent.emit(
                    instance.definitionName(),
                    stepIndex,
                    instance.key().instanceIdMost(),
                    instance.key().instanceIdLeast(),
                    cause);
            return FlowOutcome.FAIL;
        }
    }

    /**
     * Rolls the instance back, unless the engine is closing.
     *
     * <p>A step that fails once the close has begun has most likely failed because of it. The
     * instance is left as it was last persisted and its step claims are released, so that recovery
     * runs the interrupted step again instead of skipping it.
     */
    private void fail(RuntimeFlowInstance instance, int stepIndex) {
        if (!isActiveLifecycle(instance)) {
            releaseInstanceClaims(instance, isStaleLifecycle(instance));
            return;
        }
        synchronized (instance.monitor()) {
            instance.currentStep(stepIndex);
            instance.state(FlowState.COMPENSATING);
        }
        try {
            FlowCheckpoint.persist(instance, stepIndex, compensatingAttempt);
        } finally {
            // Also when the store throws an Error: the compensations are owed, and it propagates
            // once they have run.
            unwind(instance, stepIndex);
        }
    }

    /** Runs the owed compensations of a {@code COMPENSATING} instance and ends it. */
    private void unwind(RuntimeFlowInstance instance, int stepIndex) {
        if (runCompensations(instance)) {
            finalizeFailedInstance(instance, stepIndex);
        } else {
            // The close can also win before the COMPENSATING write: the row then resumes a step.
            releaseInstanceClaims(instance, isStaleLifecycle(instance));
        }
    }

    /**
     * Runs the live compensation stack from the top.
     *
     * @return {@code false} if the rollback is left to a later engine, {@code true} if it is done
     */
    private boolean runCompensations(RuntimeFlowInstance instance) {
        if (!config.compensationEnabled()) {
            return true;
        }
        int top = instance.stackPointer() - 1;
        for (int index = top; index >= 0; index--) {
            if (leftToRecovery(instance, index == top)) {
                return false;
            }
            boolean succeeded = runCompensationStep(instance, index);
            // One that threw under the interrupt has not been compensated: the next owner repeats it.
            if (!succeeded && leftToRecovery(instance, false)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a closing engine stops this rollback here. Once a compensation has run, only a row that
     * says {@code COMPENSATING} lets a later engine finish it; without one the rest would never run,
     * so this engine carries on.
     */
    private boolean leftToRecovery(RuntimeFlowInstance instance, boolean nothingCompensated) {
        return !isActiveLifecycle(instance)
                && (nothingCompensated || (snapshotStore != null && !instance.checkpointDirty()));
    }

    /** Runs one compensation; {@code false} if it threw. */
    private boolean runCompensationStep(RuntimeFlowInstance instance, int stackIndex) {
        int compensationStep = instance.compensationStepAt(stackIndex);
        FlowStepDescriptor descriptor = instance.plan().stepAt(compensationStep);
        if (!descriptor.hasCompensation()) {
            return true;
        }
        try {
            instance.currentStep(compensationStep);
            if (!cleanupOnly(instance)) {
                compensationsRun.increment();
            }
            descriptor.compensation().execute(instance.contextView());
            return true;
        // cleanup must continue across all per-step compensation failures (Errors still propagate)
        } catch (Exception compensationCause) { //NOPMD AvoidCatchingGenericException
            FlowStepFailedEvent.emit(
                    instance.definitionName(),
                    compensationStep,
                    instance.key().instanceIdMost(),
                    instance.key().instanceIdLeast(),
                    compensationCause);
            return false;
        }
    }

    private void finalizeFailedInstance(RuntimeFlowInstance instance, int stepIndex) {
        boolean staleLifecycle = isStaleLifecycle(instance);
        boolean cleanupOnly = cleanupOnly(instance);
        instance.state(FlowState.FAILED_ROLLEDBACK);
        releaseInstanceClaims(instance, staleLifecycle);
        parkedLookupMisses.clearMiss(instance.key());
        if (!cleanupOnly) {
            failedFlows.increment();
            terminalStateCatalog.recordTerminal(instance.key(), FlowState.FAILED_ROLLEDBACK);
        }
        if (!staleLifecycle) {
            FlowCheckpoint.persist(instance, stepIndex, rolledBackAttempt);
        }
        if (!cleanupOnly) {
            progressPublisher.publishProgress(instance, stepIndex, FlowState.FAILED_ROLLEDBACK);
        }
        liveInstances.remove(instance.key(), instance);
        if (!cleanupOnly && parkedInstances.remove(instance.key(), instance)) {
            parkedFlows.decrement();
        }
    }

    private void complete(RuntimeFlowInstance instance) {
        boolean staleLifecycle = isStaleLifecycle(instance);
        boolean cleanupOnly = cleanupOnly(instance);
        instance.state(FlowState.COMPLETED);
        parkedLookupMisses.clearMiss(instance.key());
        retainCompletionProof(instance, staleLifecycle);
        if (!cleanupOnly) {
            terminalStateCatalog.recordTerminal(instance.key(), FlowState.COMPLETED);
        }
        releaseInstanceClaims(instance, staleLifecycle);
        if (!cleanupOnly) {
            completedFlows.increment();
            progressPublisher.publishProgress(instance, instance.currentStep(), FlowState.COMPLETED);
        }
        liveInstances.remove(instance.key(), instance);
        if (!cleanupOnly && parkedInstances.remove(instance.key(), instance)) {
            parkedFlows.decrement();
        }
    }

    private void releaseInstanceClaims(RuntimeFlowInstance instance, boolean staleLifecycle) {
        if (staleLifecycle || guard == null) {
            return;
        }
        guard.releaseInstance(instance.key().instanceIdMost(), instance.key().instanceIdLeast());
    }

    /**
     * Replaces the instance's durable row with a {@code COMPLETED} snapshot whenever a snapshot
     * store is bound. Memory forgets a finished instance (a bounded catalog on eviction, every
     * catalog on {@link #close()}), so afterwards the durable row is the only thing that tells a
     * resubmit or a redelivered Start the instance already finished.
     * The write precedes the live-index removal, so while it runs the live index still holds the
     * finishing instance; a bound small enough to evict during the write can still leave the
     * catalog without the entry, which is why a wake that meets the instance records its terminal
     * state before dropping it.
     *
     * <p>A failed write is absorbed and the completion stands, because the flow's work is done. What
     * is lost is the proof that outlives memory: a flow that never parked then runs again from
     * its first step after an eviction or a restart, and a flow that parked keeps its older
     * {@code PARKED} row and is offered as parked again. {@link FlowSnapshotWriter} emits the
     * persist-failed event for a store failure; a failure while building the snapshot is absorbed
     * without one.
     */
    private void retainCompletionProof(RuntimeFlowInstance instance, boolean staleLifecycle) {
        if (staleLifecycle || snapshotStore == null) {
            return;
        }
        try {
            persistSnapshot(instance, FlowState.COMPLETED, instance.currentStep());
        } catch (RuntimeException _) { //NOPMD AvoidCatchingGenericException — best-effort proof write
            // The completion stands; the proof that outlives memory is missing (see the method
            // javadoc for what that costs). An Error still propagates.
        }
    }

    /** Parked sagas the store refused: wakeable now, gone after a restart. */
    /* default */ long nonDurableParkedFlows() {
        return closed ? nonDurableParkedAtClose
                      : FlowCheckpoint.countNonDurable(parkedInstances.values());
    }

    private void persistParkSnapshot(RuntimeFlowInstance instance, int stepIndex) {
        persistSnapshot(instance, FlowState.PARKED, stepIndex);
    }

    private void persistSnapshot(RuntimeFlowInstance instance, FlowState state, int stepIndex) {
        if (snapshotStore == null) {
            return;
        }
        // Lifecycle write-fence: a worker whose runtime is no longer active (closed or not started,
        // or a retired generation) must not write a non-terminal checkpoint over the row a rebuilt
        // runtime owns; over a COMPLETED row it would offer a finished saga as parked again. In the
        // multi-runtime restart model (a new CoreFlowRuntime rebuilt on the same store) the
        // abandoned worker's own generation counter is unchanged by the other runtime's start(), so
        // isStaleLifecycle alone is not enough: the guard must also reject a closed or not-started
        // runtime (started && !closed). Terminal finalizations are exempt: work that did finish is
        // recorded even when close() has begun, or a restart would do it again, and
        // a late FAILED_ROLLEDBACK carries a stale version that a versioned store refuses while an
        // unversioned store keeps a terminal row either way, so no re-execution follows.
        if (!isActiveLifecycle(instance) && !state.isTerminal()) {
            return;
        }
        parkedLookupMisses.clearMiss(instance.key());
        FlowSnapshotWriter.save(snapshotStore, instance, state, stepIndex);
        // ADR-013 §5: durable stores advance schema_version by one on every accepted write.
        // Mirror that increment locally so the next save carries the now-current expected
        // version. In-memory bindings ignore schemaVersion, so the bump is harmless there.
        instance.markPersisted();
    }

    private final class Scheduler implements FlowScheduler {

        @Override
        public void schedule(FlowExecutionPlan plan, FlowContext context) {
            if (context == null) {
                throw new FlowEngineException("FlowContext must not be null");
            }
            CoreFlowRuntime.this.schedule(castPlan(plan), context);
        }

        @Override
        public void park(FlowContext context) {
            if (context == null) {
                throw new FlowEngineException("FlowContext must not be null");
            }
            CoreFlowRuntime.this.park(context);
        }

        @Override
        public void wake(FlowContext context) {
            if (context == null) {
                throw new FlowEngineException("FlowContext must not be null");
            }
            CoreFlowRuntime.this.wake(context);
        }

        @Override
        public void wake(long instanceIdMost, long instanceIdLeast) {
            ensureStarted();
            CoreFlowRuntime.this.wake(new FlowKey(instanceIdMost, instanceIdLeast),
                    FlowState.PARKED);
        }

        @Override
        public Optional<FlowContext> lookupParked(long instanceIdMost, long instanceIdLeast) {
            FlowKey key = new FlowKey(instanceIdMost, instanceIdLeast);
            if (terminalStateCatalog.isTerminal(key)) {
                return Optional.empty();
            }
            RuntimeFlowInstance parked = parkedInstances.get(key);
            if (parked != null) {
                parkedLookupMisses.clearMiss(key);
                return Optional.of(parked.contextView());
            }
            RuntimeFlowInstance live = liveInstances.get(key);
            if (live != null && live.state() == FlowState.PARKED) {
                parkedLookupMisses.clearMiss(key);
                return Optional.of(live.contextView());
            }
            // In-memory miss → fall back to durable snapshot store. Distributed-saga JFR
            // contract (ADR-013 §8): emit WakeOnLoadFallbackEvent so operators can monitor
            // cross-engine wake patterns and slow durable-store reads.
            long fallbackStartNanos = System.nanoTime();
            RuntimeFlowInstance restored = restoreParkedFromSnapshot(key);
            WakeOnLoadFallbackEvent.emit(
                    config.engineName(),
                    instanceIdMost,
                    instanceIdLeast,
                    restored != null,
                    System.nanoTime() - fallbackStartNanos);
            return restored == null ? Optional.empty() : Optional.of(restored.contextView());
        }

        private static CoreFlowExecutionPlan castPlan(FlowExecutionPlan plan) {
            if (plan == null) {
                throw new FlowEngineException("FlowExecutionPlan must not be null");
            }
            if (!(plan instanceof CoreFlowExecutionPlan corePlan)) {
                throw new FlowEngineException(
                        "Unsupported FlowExecutionPlan implementation: " + plan.getClass().getName());
            }
            return corePlan;
        }
    }

    /**
     * In-memory record of terminal flow instances.
     *
     * <p>Two operating modes selected at construction by {@link FlowEngineConfig#terminalCatalogMaxSize()};
     * both bound memory only:
     * <ul>
     *   <li><b>{@code maxSize == 0} — unbounded.</b> Backed by {@link ConcurrentHashMap}; entries
     *       accumulate until {@link CoreFlowRuntime#close()}.</li>
     *   <li><b>{@code maxSize  > 0} — bounded LRU.</b> Backed by {@link LinkedHashMap} with
     *       access-order; the least-recently-accessed entry is evicted when the cap is reached.</li>
     * </ul>
     *
     * <p>The fence that holds after an eviction or a restart is the terminal row that
     * {@link #retainCompletionProof} and {@link #finalizeFailedInstance} write whenever a snapshot
     * store is bound. The engine reclaims no terminal row; retention belongs to whoever binds the
     * store.
     *
     * <p>Lookups in bounded mode go through {@code synchronized} on a dedicated lock — the path is
     * cold (resubmit guard, called once per schedule attempt), so the lock cost is acceptable; a
     * read-write lock can be introduced if profiling later shows contention.
     */
    private static final class TerminalStateCatalog {

        private final int maxSize;
        private final Map<FlowKey, FlowState> map;
        private final Object lock = new Object();

        /* default */ TerminalStateCatalog(int maxSize) {
            this.maxSize = maxSize;
            if (maxSize == 0) {
                this.map = new ConcurrentHashMap<>();
            } else {
                this.map = new LinkedHashMap<>(16, 0.75f, true) {
                    private static final long serialVersionUID = 1L;
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<FlowKey, FlowState> eldest) {
                        return size() > maxSize;
                    }
                };
            }
        }

        /* default */ boolean isTerminal(FlowKey key) {
            if (maxSize == 0) {
                return map.containsKey(key);
            }
            synchronized (lock) {
                // get() — not containsKey — to mark the entry as recently accessed under accessOrder=true.
                return map.get(key) != null;
            }
        }

        /* default */ FlowState stateOf(FlowKey key) {
            if (maxSize == 0) {
                return map.get(key);
            }
            synchronized (lock) {
                return map.get(key);
            }
        }

        /* default */ void recordTerminal(FlowKey key, FlowState state) {
            if (maxSize == 0) {
                map.put(key, state);
                return;
            }
            synchronized (lock) {
                map.put(key, state);
            }
        }

        /* default */ void clear() {
            if (maxSize == 0) {
                map.clear();
                return;
            }
            synchronized (lock) {
                map.clear();
            }
        }
    }
}
