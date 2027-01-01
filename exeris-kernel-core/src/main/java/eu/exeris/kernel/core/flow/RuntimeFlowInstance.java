/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.events.EventEngine;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.telemetry.TraceContext;

import eu.exeris.kernel.spi.time.TimeSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core: the in-memory state of one running or parked saga — identity, definition binding,
 * lifecycle {@link FlowState}, the compensation stack, and the optimistic-lock
 * {@link #schemaVersion() schema version} that round-trips with the durable snapshot store.
 *
 * <p>Built once per saga by {@link #fromContext} (a fresh instance) or {@link #fromSnapshot}
 * (recovered from a persisted {@link FlowSnapshot}), then mutated in place by
 * {@link CoreFlowRuntime} for the life of the saga. A saga is not confined to one thread — each
 * schedule or wake launches it on a freshly created virtual thread — but
 * {@link #beginScheduleForSchedule()} and {@link #beginScheduleAfterWake()} admit at most one
 * runner at a time, synchronized on {@link #monitor()}, so exactly one thread ever mutates the
 * instance at once.
 *
 * <p>Also implements {@link RuntimeFlowContextStateView}, the seam {@link RuntimeFlowContext}
 * reads through to serve the {@link FlowContext} handed to step and compensation actions.
 *
 * @implNote {@link #captureEventEngine()} and the {@code timeSource} field both exist because a
 *           saga runs on a bare virtual thread, which inherits no {@code ScopedValue} binding:
 *           anything this class needs from {@link KernelProviders} must be captured while a
 *           binding is available — at schedule or wake time — and held as a field rather than
 *           read again later on the run.
 */
@SuppressWarnings("PMD.PublicMemberInNonPublicType")
final class RuntimeFlowInstance implements RuntimeFlowContextStateView { // NOPMD

    /* default */ static final int PARKED_SCHEDULE_NOOP = -2;

    private static final int[]    EMPTY_STACK        = new int[0];
    private static final String[] EMPTY_STEP_NAMES   = new String[0];
    private static final byte[]   EMPTY_OPAQUE_STATE = new byte[0];

    private final FlowKey key;
    private final String definitionName;
    /** The definition version this instance runs under; written into every snapshot (ADR-064). */
    private final int definitionVersion;
    private final long lifecycleGeneration;
    private final AtomicBoolean scheduled = new AtomicBoolean(false);
    private final Object monitor = new Object();
    private final RuntimeFlowContext contextView;
    private final Carried carried;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile CoreFlowExecutionPlan plan;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile EventEngine eventEngine;
    private volatile FlowState state;
    /** A wake refused because a run still held the instance; guarded by {@code monitor}. */
    private boolean wakePending;
    private volatile boolean checkpointDirty;
    /**
     * The source this instance decides time on (ADR-082). Held as a field rather than read from
     * {@code KernelProviders} at use: a flow runs on a bare virtual thread, which inherits no
     * {@code ScopedValue} binding, so a slot read here would always find the system clock and the
     * seam would look applied while being undrivable.
     */
    private final TimeSource timeSource;

    private volatile int currentStep;
    private volatile long timeoutNanos;
    private int[] compensationStack;
    private int stackPointer;
    // ADR-013 §5: optimistic-lock version that round-trips with the durable snapshot store.
    // fromContext seeds this to FlowSnapshot.SCHEMA_VERSION_INITIAL (new instance — never
    // saved); fromSnapshot reads back the loaded version so subsequent saves stay aligned
    // with the on-disk row. Bumped via markPersisted() after every accepted save (INSERT
    // and UPDATE both advance by one in any compliant durable store).
    //
    // AtomicLong rather than volatile long: read-modify-write on volatile is not atomic
    // (java:S3078) and we cannot rely on the per-instance monitor for every call site of
    // markPersisted() to make the increment safe — the durable-store contract permits
    // multiple persist paths, and AtomicLong removes the dependency on caller discipline.
    private final AtomicLong schemaVersion;

    /**
     * Carrier for {@link RuntimeFlowInstance} construction parameters. Groups identity,
     * persisted state, and the compensation stack into a single record so the constructor
     * stays under the SonarQube S107 arity limit (≤ 7).
     *
     * <p>The {@code int[] compensationStack} component is shared by reference with the
     * surrounding instance — this is the ownership the rest of the class relies on (the array
     * is mutated in place by {@code pushCompensation()} / {@code compensationStepAt()})
     * and keeps the bootstrap allocation-free. Because the record holds a mutable array
     * it is <em>not</em> a Valhalla value-type candidate; the carrier is intentionally
     * private and consumed within a single constructor frame so no escape can race the
     * subsequent in-place mutation.
     *
     * <p>{@code java:S6218}: the default record {@code equals}/{@code hashCode}/
     * {@code toString} compare {@code int[]} by identity rather than by content. This is
     * acceptable here because {@code Seed} is a private one-shot carrier — never compared,
     * hashed, or logged. Suppressing rather than overriding keeps the carrier lean and
     * avoids accidental array copies on a path that runs once per flow instance.
     *
     * @param key                 the saga's identity
     * @param definitionName      the compiled definition's name
     * @param definitionVersion   the compiled definition's version
     * @param lifecycleGeneration the runtime generation this instance is created under
     * @param plan                the execution plan this instance is bound to
     * @param state               the lifecycle state to start from
     * @param currentStep         the step index to start from
     * @param timeoutNanos        the absolute timeout deadline, in the {@code System.nanoTime()} epoch
     * @param compensationStack   the compensation stack, shared by reference with the surrounding instance
     * @param stackPointer        the number of live entries at the bottom of {@code compensationStack}
     * @param schemaVersion       the optimistic-lock version to seed {@link #schemaVersion()} with
     * @param carried             the snapshot components this runtime only carries
     */
    @SuppressWarnings("java:S6218")
    private record Seed(FlowKey key,
                        String definitionName,
                        int definitionVersion,
                        long lifecycleGeneration,
                        CoreFlowExecutionPlan plan,
                        FlowState state,
                        int currentStep,
                        long timeoutNanos,
                        int[] compensationStack,
                        int stackPointer,
                        long schemaVersion,
                        Carried carried) { }

    /**
     * The snapshot components this runtime does not act on. They go back into every snapshot as they
     * were loaded, so a write from a restored instance does not erase what the row holds.
     */
    private record Carried(Optional<ImmutableStorageContext> scope,
                           Optional<Instant> dueAt,
                           Optional<Instant> suspendedAt,
                           int stepAttempts,
                           Optional<TraceContext> traceContext) {

        private static final Carried NONE =
                new Carried(Optional.empty(), Optional.empty(), Optional.empty(), 0, Optional.empty());
    }

    private RuntimeFlowInstance(Seed seed, TimeSource timeSource) {
        this.timeSource = timeSource;
        this.key = seed.key();
        this.definitionName = seed.definitionName();
        this.definitionVersion = seed.definitionVersion();
        this.lifecycleGeneration = seed.lifecycleGeneration();
        this.contextView = new RuntimeFlowContext(seed.key(), seed.definitionName(), this);
        this.plan = seed.plan();
        this.state = seed.state();
        this.currentStep = seed.currentStep();
        this.timeoutNanos = seed.timeoutNanos();
        this.compensationStack = seed.compensationStack();
        this.stackPointer = seed.stackPointer();
        this.schemaVersion = new AtomicLong(seed.schemaVersion());
        this.carried = seed.carried();
    }

    private static RuntimeFlowInstance newInstance(TimeSource time, Seed seed) {
        return new RuntimeFlowInstance(seed, time);
    }

    public static RuntimeFlowInstance fromContext(
            CoreFlowExecutionPlan plan,
            FlowContext context,
            long lifecycleGeneration,
            TimeSource time) {
        long timeoutNanos = context.timeoutNanos() > 0
                ? context.timeoutNanos()
                : time.nanoTime() + plan.timeoutDurationNanos();
        return newInstance(time, new Seed(
                FlowKey.from(context),
                context.definitionName(),
                plan.definitionVersion(),
                lifecycleGeneration,
                plan,
                context.state(),
                Math.max(0, context.currentStep()),
                timeoutNanos,
                new int[Math.max(4, plan.stepCount())],
                0,
                FlowSnapshot.SCHEMA_VERSION_INITIAL,
                Carried.NONE
        ));
    }

    public static RuntimeFlowInstance fromSnapshot(
            CoreFlowExecutionPlan plan,
            FlowSnapshot snapshot,
            long lifecycleGeneration,
            TimeSource time) {
        long timeoutNanos;
        if (Instant.MAX.equals(snapshot.timeout())) {
            timeoutNanos = Long.MAX_VALUE;
        } else {
            // Both reads come from ONE source (ADR-082): this converts a persisted calendar
            // deadline into a monotonic one, and a virtual clock that moved only one of them would
            // make the conversion drift instead of advancing the saga's remaining time.
            long remainingNanos = Duration.between(time.wallTime(), snapshot.timeout()).toNanos();
            timeoutNanos = time.nanoTime() + Math.max(0L, remainingNanos);
        }
        int[] snapshotStack = snapshot.compensationStack();
        int[] compensationStack = snapshotStack.length == 0
                ? new int[Math.max(4, plan.stepCount())]
                : snapshotStack;
        return newInstance(time, new Seed(
                new FlowKey(snapshot.instanceIdMost(), snapshot.instanceIdLeast()),
                snapshot.definitionName(),
                plan.definitionVersion(),
                lifecycleGeneration,
                plan,
                snapshot.state(),
                snapshot.currentStep(),
                timeoutNanos,
                compensationStack,
                snapshot.stackPointer(),
                snapshot.schemaVersion(),
                new Carried(snapshot.scope(), snapshot.dueAt(), snapshot.suspendedAt(),
                        snapshot.stepAttempts(), snapshot.traceContext())
        ));
    }

    public FlowKey key() {
        return key;
    }

    public String definitionName() {
        return definitionName;
    }

    public Object monitor() {
        return monitor;
    }

    public long lifecycleGeneration() {
        return lifecycleGeneration;
    }

    public CoreFlowExecutionPlan plan() {
        return plan;
    }

    @Override
    public FlowState state() {
        return state;
    }

    public void state(FlowState newState) {
        this.state = newState;
    }

    @Override
    public int currentStep() {
        return currentStep;
    }

    public void currentStep(int step) {
        this.currentStep = step;
    }

    @Override
    public long timeoutNanos() {
        return timeoutNanos;
    }

    public int stackPointer() {
        return stackPointer;
    }

    public int compensationStepAt(int index) {
        return compensationStack[index];
    }

    public void markNotScheduled() {
        synchronized (monitor) {
            scheduled.set(false);
        }
    }

    public boolean isScheduled() {
        return scheduled.get();
    }

    public void attachPlan(CoreFlowExecutionPlan candidate) {
        if (plan == null && candidate != null) {
            plan = candidate;
        }
    }

    public void captureEventEngine() {
        if (KernelProviders.EVENT_ENGINE.isBound()) {
            eventEngine = KernelProviders.eventEngine();
        }
    }

    public EventEngine eventEngine() {
        return eventEngine;
    }

    public void pushCompensation(int stepId) {
        if (stackPointer == compensationStack.length) {
            compensationStack = Arrays.copyOf(compensationStack, compensationStack.length * 2);
        }
        compensationStack[stackPointer] = stepId;
        stackPointer++;
    }

    public int beginScheduleForSchedule() {
        synchronized (monitor) {
            if (scheduled.get() || isTerminal()) {
                return -1;
            }
            if (state == FlowState.PARKED) {
                return PARKED_SCHEDULE_NOOP;
            }
            scheduled.set(true);
            return currentStep;
        }
    }

    public int beginScheduleAfterWake() {
        synchronized (monitor) {
            if (isTerminal()) {
                return -1;
            }
            if (scheduled.get()) {
                // A run still owns this instance, so it cannot be re-submitted yet. Recording the
                // intent under the same monitor that guards `scheduled` makes the refusal and the
                // deferral atomic: FlowScheduler.wake() promises to re-submit the flow for
                // execution, and dropping the request here left a parked saga stranded with no
                // trace — a choreography wake is one event per business trigger, not a poll.
                wakePending = true;
                return -1;
            }
            return leavePark();
        }
    }

    /**
     * Starts the run owed to a wake that arrived while the previous run was still in flight.
     *
     * <p>If another run has claimed the instance meanwhile, a recorded wake is left to it: leaving
     * the park answered every earlier one, so this one asks for a park that run may still take.
     *
     * @return the step to run from, or a negative value when no recorded wake is owed a run
     */
    public int beginScheduleAfterDeferredWake() {
        synchronized (monitor) {
            if (scheduled.get()) {
                return -1;
            }
            boolean owed = wakePending;
            wakePending = false;
            return owed ? leavePark() : -1;
        }
    }

    /**
     * Takes the instance out of its park, answering every wake recorded so far. A wake left recorded
     * would be honoured at the end of this run and pass the next park without anybody asking.
     */
    private int leavePark() {
        if (state != FlowState.PARKED) {
            return -1;
        }
        wakePending = false;
        scheduled.set(true);
        state = FlowState.RUNNING;
        return Math.min(currentStep + 1, plan.stepCount());
    }

    /**
     * Undoes a wake whose run never started: the instance is {@code PARKED} again, as it was.
     *
     * <p>The wake is not kept. It is reported to whoever sent it, and kept it would pass a second
     * park together with the wake that is sent instead.
     *
     * @return {@code true} if a further wake had been recorded in the meantime and is dropped here
     */
    public boolean abandonScheduleAfterWake() {
        synchronized (monitor) {
            scheduled.set(false);
            boolean dropped = wakePending;
            wakePending = false;
            if (!isTerminal()) {
                state = FlowState.PARKED;
            }
            return dropped;
        }
    }

    public boolean isTerminal() {
        return state.isTerminal();
    }

    public FlowSnapshot toSnapshot(FlowState snapshotState, int stepIndex) {
        int[] stack = stackPointer == 0 ? EMPTY_STACK : Arrays.copyOf(compensationStack, stackPointer);
        return new FlowSnapshot(
                key.instanceIdMost(),
                key.instanceIdLeast(),
                definitionName,
                definitionVersion,
                Math.max(0, stepIndex),
                stepNameAt(Math.max(0, stepIndex)),
                snapshotState,
                timeSource.wallTime(),
                timeoutInstant(),
                stack,
                compensationStepNames(),
                stackPointer,
                EMPTY_OPAQUE_STATE,
                schemaVersion.get(),
                carried.scope(),
                carried.dueAt(),
                carried.suspendedAt(),
                carried.stepAttempts(),
                carried.traceContext()
        );
    }

    /**
     * Resolves the identity of every live compensation-stack entry (ADR-064 A5).
     *
     * <p>Derived at snapshot time rather than tracked alongside {@code compensationStack}, because in
     * memory the two can never disagree: every push comes from a descriptor the bound plan resolved, so
     * a parallel in-heap array would be redundant state whose only distinctive behaviour is the way it
     * desynchronises — {@code pushCompensation} grows the stack by doubling off {@code
     * compensationStack.length} alone, and a second array that missed a growth would silently shift.
     *
     * <p>Cold path: a snapshot is written on park, eviction or a terminal transition, never per step.
     *
     * @return one name per live entry, or an empty array when nothing is live
     */
    private String[] compensationStepNames() {
        CoreFlowExecutionPlan currentPlan = plan;
        if (stackPointer == 0 || currentPlan == null) {
            return EMPTY_STEP_NAMES;
        }
        String[] names = new String[stackPointer];
        for (int index = 0; index < stackPointer; index++) {
            names[index] = currentPlan.stepAt(compensationStack[index]).name();
        }
        return names;
    }

    /**
     * Resolves the identity of the step this snapshot parks at (ADR-062).
     *
     * <p>Empty when the index addresses no step — which happens on completion, where
     * {@code stepIndex == stepCount}. That is not a missing identity: a terminal snapshot is never
     * resumed, so the resume-side identity check skips it before the absence could matter.
     *
     * @param stepIndex the index being recorded
     * @return the step's name, or empty when the index addresses no step
     */
    private Optional<String> stepNameAt(int stepIndex) {
        CoreFlowExecutionPlan currentPlan = plan;
        if (currentPlan == null || stepIndex >= currentPlan.stepCount()) {
            return Optional.empty();
        }
        return Optional.of(currentPlan.stepAt(stepIndex).name());
    }

    /**
     * Returns the optimistic-lock version expected by the durable snapshot store
     * for the next save (ADR-013 §5).
     *
     * @return the schema version this instance expects the durable row to currently hold
     */
    public long schemaVersion() {
        return schemaVersion.get();
    }

    /**
     * Advances the local view of {@code schemaVersion} after a successful save.
     * Compliant durable stores advance the on-disk version by exactly one on every
     * accepted write (INSERT or UPDATE), so the caller bumps locally by one
     * regardless of which path the store took. The bump is atomic via {@link AtomicLong},
     * so this method is safe under concurrent persist paths without external locking.
     */
    public void markPersisted() {
        schemaVersion.incrementAndGet();
        checkpointDirty = false;
    }

    /**
     * Records that this instance is running on a state the durable store refused.
     *
     * <p>Set when a PARK or a rollback checkpoint cannot be written. A parked instance stays parked
     * and stays wakeable in this JVM - dropping it there would turn a transient store outage into a
     * lost saga - but it is not recoverable across a restart until a later write lands, so
     * the flag is what keeps that difference visible instead of implied. Cleared by
     * {@link #markPersisted()}, i.e. by the next accepted write, whichever transition
     * carries it.
     */
    public void markCheckpointDirty() {
        checkpointDirty = true;
    }

    /** Whether the durable store is known to be behind this instance's in-memory state. */
    public boolean checkpointDirty() {
        return checkpointDirty;
    }

    public RuntimeFlowContext contextView() {
        return contextView;
    }

    private Instant timeoutInstant() {
        if (timeoutNanos == Long.MAX_VALUE) {
            return Instant.MAX;
        }
        long remainingNanos = Math.max(0L, timeoutNanos - timeSource.nanoTime());
        return timeSource.wallTime().plusNanos(remainingNanos);
    }
}
