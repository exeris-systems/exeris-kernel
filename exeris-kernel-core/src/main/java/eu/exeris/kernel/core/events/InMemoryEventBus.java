/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.events;

import eu.exeris.kernel.core.events.jfr.EventBusPublishEvent;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.events.EventBus;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventHandler;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventRegistry;
import eu.exeris.kernel.spi.events.IsolationKeyRegistry;
import eu.exeris.kernel.spi.events.SubscriptionToken;
import eu.exeris.kernel.spi.exceptions.events.EventBusException;
import eu.exeris.kernel.spi.telemetry.TraceContext;
import jdk.jfr.FlightRecorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core: In-Memory Event Bus — local distribution mechanism for subscribers within the same Kernel instance.
 *
 * <h2>Routing</h2>
 * <p>Routing uses {@link EventDescriptor#eventTypeOrdinal()} — O(1) integer key lookup via
 * {@code ConcurrentHashMap<Integer, CopyOnWriteArrayList<Slot>>}. No {@link String}
 * comparison on the hot dispatch path.
 *
 * <h2>RAII Broadcast Protocol</h2>
 * <ul>
 *   <li>{@code N == 0}: {@link EventPayload#close()} called immediately — no leak.</li>
 *   <li>{@code N == 1}: payload passed as-is; handler closes.</li>
 *   <li>{@code N > 1}: {@link EventPayload#retain()} called {@code (N-1)} times before
 *       forking; total refCount = N; each handler's close() decrements by 1.</li>
 * </ul>
 *
 * <h2>Concurrency</h2>
 * <p>{@link #publish} is fire-and-forget: after retain normalization, the calling thread
 * starts one virtual thread per handler and returns immediately without waiting.
 *
 * <p>{@link #publishAndAwait} runs the handlers <em>on the calling thread</em>, in subscription
 * order, and returns once all have completed. This is the preferred pattern when the caller needs
 * delivery confirmation.
 *
 * <h2>Isolation Scoping (ADR-101)</h2>
 * <p>A subscriber made with {@link #subscribeScoped} receives only the publications whose
 * {@link EventDescriptor#isolationOrdinal()} equals its own; an unscoped subscriber receives every
 * publication. This bus does not stamp the ordinal: the publisher side resolves it from the bound
 * storage context before the descriptor reaches here, so the ordinal is taken as given.
 *
 * <h2>ScopedValue Propagation (JEP 506)</h2>
 * <p>The two paths differ, and the difference is not cosmetic:
 * <ul>
 *   <li>{@link #publishAndAwait} — a handler observes <b>every</b> binding the publisher had,
 *       including scoped values the kernel does not know about, because it never leaves the
 *       publisher's thread. This is the contract {@code AbstractEventBusTck}'s golden case
 *       asserts, and running in-thread is what keeps it reachable without {@code --enable-preview}
 *       (ADR-066).</li>
 *   <li>{@link #publish} — a handler observes <b>no</b> bindings. A plain
 *       {@code Thread.ofVirtual().start(...)} does not inherit {@code ScopedValue} bindings; only
 *       a fork inside a structured scope does.</li>
 * </ul>
 * <p>Zero {@code ThreadLocal} either way.
 *
 * @since 0.5
 */
// CouplingBetweenObjects: EventBus coordinates registry, handlers and JFR — inherent to the bus role
@SuppressWarnings({"PMD.CyclomaticComplexity", "PMD.CloseResource", "PMD.GodClass", "PMD.TooManyMethods"})
// CyclomaticComplexity: aggregate inflated by helpers; no single method exceeds threshold.
// CloseResource: TrackingWrapper ownership transferred across lambda/loop boundaries —
//   closed deterministically by TWR in fork lambda or closeUnclosed() on interrupt path.
// GodClass, TooManyMethods: the bus is the one routing table; its matching and dispatch helpers
//   read and write the same subscriber state, so they stay beside it rather than in a second class.
public final class InMemoryEventBus implements EventBus {

    /** Unique bus ID embedded in each {@link SubscriptionToken}. */
    private static final AtomicInteger BUS_ID_SEQ = new AtomicInteger(0);

    /** Minimum subscriber count that requires explicit retain before dispatch. */
    private static final int MULTI_SUBSCRIBER_THRESHOLD = 1;

    private final int           busId;
    private final EventRegistry registry;

    /** Resolves a subscriber's bound isolation key; {@code null} when this bus does not scope subscribers. */
    private final IsolationKeyRegistry isolationRegistry;

    /** Subscriber table: eventTypeOrdinal → ordered list of Slot. */
    private final Map<Integer, List<Slot>> subscribers =
            new ConcurrentHashMap<>();

    /** Monotonically-increasing sequence for subscription ordinals — O(1) token generation. */
    private final AtomicLong subscriptionSeq = new AtomicLong(0L);

    /**
     * Creates a bus that does not support scoped subscriptions: {@link #subscribeScoped} always refuses.
     *
     * @param registry the active event type registry — used to resolve ordinals on subscribe
     */
    public InMemoryEventBus(EventRegistry registry) {
        this.busId    = BUS_ID_SEQ.incrementAndGet();
        this.registry = Objects.requireNonNull(registry, "registry");
        this.isolationRegistry = null;
    }

    /**
     * Creates a bus that supports scoped subscriptions.
     *
     * @param registry          the active event type registry — used to resolve ordinals on subscribe
     * @param isolationRegistry the registry that resolves a subscriber's bound isolation key
     */
    public InMemoryEventBus(EventRegistry registry, IsolationKeyRegistry isolationRegistry) {
        this.busId             = BUS_ID_SEQ.incrementAndGet();
        this.registry          = Objects.requireNonNull(registry, "registry");
        this.isolationRegistry = Objects.requireNonNull(isolationRegistry, "isolationRegistry");
    }

    // =========================================================================
    // EventBus — publish (fire-and-forget)
    // =========================================================================

    /**
     * {@inheritDoc}
     *
    * <p>If {@code N == 0} handlers are registered, closes the payload immediately.
    * Otherwise retains the payload {@code (N-1)} times and starts one virtual thread
    * per subscriber directly from the calling thread. The calling thread returns
     * immediately and does not wait for handlers.
     *
     * <p>Fire-and-forget semantics are preserved: the calling thread returns immediately
     * after starting all handler virtual threads. ScopedValue bindings are inherited at
     * virtual thread creation time — no latch, no wait.
     *
     * <p>If the fan-out itself fails part-way, the refs no handler thread will ever own are released
     * before the failure is rethrown. Fire-and-forget applies to the handlers, not to setting them
     * up: a caller that never learns the dispatch failed also never learns its payload is stranded.
     */
    // java:S1181 — same exemption as publishAndAwait: the Throwable is rethrown unchanged and the
    // catch exists only to release refs no handler will reach. Narrowing it restores the leak for
    // exactly the types that reach this path.
    @Override
    @SuppressWarnings("java:S1181")
    public void publish(EventDescriptor descriptor, EventPayload payload) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(payload,    "payload");

        List<Slot> slots = resolveSlots(descriptor.eventTypeOrdinal());
        int isolationOrdinal = descriptor.isolationOrdinal();
        int match = countMatches(slots, isolationOrdinal);
        emitJfr(descriptor.eventTypeOrdinal(), match, false);

        if (match == 0) {
            payload.close();
            return;
        }

        // unowned = refs currently held that no handler will ever close. It starts at one (the
        // caller's), rises with each retain(), and falls as each successful start() transfers
        // ownership to that thread; whatever it holds when something throws is exactly what the bus
        // must release. Both throwing sites are real: retain() is specified to throw once the
        // payload is fully released, and start() throws OutOfMemoryError when a thread cannot be
        // allocated — precisely the moment an off-heap leak matters most.
        int unowned   = 1;
        try {
            if (match > MULTI_SUBSCRIBER_THRESHOLD) {
                for (int i = 1; i < match; i++) {
                    payload.retain();
                    unowned++;
                }
            }
            for (Slot slot : slots) {
                if (!slot.matches(isolationOrdinal)) {
                    continue;
                }
                EventPayload slotPayload = payload;
                Thread.ofVirtual().start(() -> slot.handler().handle(descriptor, slotPayload));
                unowned--;
            }
        } catch (Throwable escaped) { //NOPMD AvoidCatchingThrowable — release before rethrow
            // Each close() is guarded on its own: a throw here would replace the caller's original
            // failure with a secondary one AND abandon the refs still outstanding, so the loop has
            // to finish whatever any single release does.
            for (int i = 0; i < unowned; i++) {
                try {
                    payload.close();
                } catch (Throwable _) { //NOPMD AvoidCatchingThrowable — best-effort release
                    // Deliberately empty: one failed release must not strand the refs still owed.
                }
            }
            throw escaped;
        }
    }

    // =========================================================================
    // EventBus — publishAndAwait (blocks calling thread until all handlers done)
    // =========================================================================

    /**
     * {@inheritDoc}
     *
     * <p><b>Handlers run on the calling thread, in subscription order</b> — the method blocks until
     * all of them have completed, which is what it promises, so it does the work rather than
     * delegating it and waiting.
     *
     * <p>That choice is what preserves this path's {@code ScopedValue} contract without a preview
     * API (ADR-066). The contract is that a handler observes <em>whatever</em> the publisher had
     * bound, including scoped values the kernel has never heard of — an application's own trace or
     * tenant context. {@code StructuredTaskScope} delivered that by inheriting bindings into forked
     * subtasks; no GA mechanism can, because building a {@code ScopedValue.Carrier} requires naming
     * each value and nothing can enumerate a thread's live bindings. Staying on the publisher's
     * thread satisfies the contract by construction instead of reconstructing it.
     *
     * <p>The trade is latency: handler durations sum rather than overlap, and a slow handler
     * delays its successors. Callers that want fan-out have {@link #publish}, which is
     * fire-and-forget and unchanged.
     *
     * <p>A handler that throws a {@code RuntimeException} does not stop its successors: every
     * handler runs, and once all have finished the bus throws one {@link EventBusException}
     * ({@code EX-EVENT-6010}, {@code rawArgs [eventTypeOrdinal, failedHandlerCount]}) with each
     * handler's exception attached as suppressed, in subscription order. An {@code Error} out of a
     * handler is rethrown as it is, after the remaining payload references are released.
     */
    // java:S1181 — the same exemption the five other release-before-rethrow sites carry (see
    // NativeCipherContext, SecurityInterceptor, PaqsScheduler). The Throwable is not handled here:
    // it is rethrown unchanged, and the catch exists only so the wrappers no handler will ever
    // reach are released first. Narrowing it would restore the leak for exactly the types that
    // reach this path — an Error out of a handler is the case it exists for.
    @Override
    @SuppressWarnings("java:S1181")
    public void publishAndAwait(EventDescriptor descriptor, EventPayload payload)
            throws InterruptedException {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(payload,    "payload");

        List<Slot> slots = resolveSlots(descriptor.eventTypeOrdinal());
        int isolationOrdinal = descriptor.isolationOrdinal();
        int match = countMatches(slots, isolationOrdinal);
        emitJfr(descriptor.eventTypeOrdinal(), match, true);

        if (match == 0) {
            payload.close();
            return;
        }

        // The matching subset, or the snapshot itself when every slot matches, so the common path
        // builds no list of its own.
        List<Slot> targets = match == slots.size() ? slots : selectMatching(slots, isolationOrdinal, match);

        // Build one TrackingWrapper per matching slot so deterministic cleanup is possible on any
        // early-exit path (interrupt, RuntimeException) — every retain() is balanced.
        List<TrackingWrapper> wrappers = buildWrappers(payload, match);

        // Plain list, deliberately: dispatch does not cross a thread boundary, so a concurrent queue
        // would buy nothing but an allocation and a CAS per add.
        List<Throwable> failures = new ArrayList<>(match);
        try {
            dispatchOnCallingThread(targets, wrappers, descriptor, failures);
        } catch (InterruptedException interruptEx) {
            closeUnclosed(wrappers);
            // The handlers that already ran and threw are not un-run by the interrupt. throwIfFailed
            // is only reachable on the normal exit, so without this the caller is told delivery was
            // cut short and never told that part of what was delivered also failed — the more
            // actionable of the two facts, and the one it cannot recover by retrying.
            failures.forEach(interruptEx::addSuppressed);
            Thread.currentThread().interrupt();
            throw interruptEx;
        } catch (Throwable escaped) { //NOPMD AvoidCatchingThrowable — release before rethrow, SPI boundary
            // Only InterruptedException was caught here, so anything else — an Error out of a handler,
            // or a failure closing one wrapper — left the remaining wrappers open and leaked the
            // payload's off-heap refcount permanently. The per-handler try-with-resources inside the
            // loop covers the handler that threw; it cannot cover the ones never reached.
            closeUnclosed(wrappers);
            throw escaped;
        }
        throwIfFailed(descriptor.eventTypeOrdinal(), failures);
    }

    // =========================================================================
    // EventBus — subscribe / unsubscribe
    // =========================================================================

    @Override
    public SubscriptionToken subscribe(String eventType, EventHandler handler) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(handler,   "handler");

        int ordinal = registry.ordinalOf(eventType);
        if (ordinal < 0) {
            throw EventBusException.subscriptionRejected(eventType);
        }

        long seq  = subscriptionSeq.incrementAndGet();
        Slot slot = new Slot(seq, handler, 0);
        subscribers.computeIfAbsent(ordinal, _ -> new CopyOnWriteArrayList<>()).add(slot);
        return new SubscriptionToken(busId, seq);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The subscriber's scope is the isolation key bound on the calling thread, captured here. A
     * subscription with no bound context, an empty key, or a key the registry does not hold is
     * refused, as is any call on a bus built without an isolation registry.
     */
    @Override
    public SubscriptionToken subscribeScoped(String eventType, EventHandler handler) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(handler,   "handler");

        int ordinal = registry.ordinalOf(eventType);
        if (ordinal < 0) {
            throw EventBusException.subscriptionRejected(eventType);
        }

        int isolationOrdinal = boundIsolationOrdinal(eventType);
        long seq  = subscriptionSeq.incrementAndGet();
        Slot slot = new Slot(seq, handler, isolationOrdinal);
        subscribers.computeIfAbsent(ordinal, _ -> new CopyOnWriteArrayList<>()).add(slot);
        return new SubscriptionToken(busId, seq);
    }

    @Override
    public void unsubscribe(SubscriptionToken token) {
        if (!token.isValid() || token.busId() != busId) {
            return;
        }
        long seq = token.subscriptionOrdinal();
        for (List<Slot> slots : subscribers.values()) {
            slots.removeIf(slotEntry -> slotEntry.ordinalSeq() == seq);
        }
    }

    // =========================================================================
    // Internal
    // =========================================================================

    /**
     * Resolves the ordinal of the isolation key bound on the calling thread, refusing when there is
     * no scope to subscribe under.
     */
    private int boundIsolationOrdinal(String eventType) {
        if (isolationRegistry == null || !KernelProviders.STORAGE_CONTEXT.isBound()) {
            throw EventBusException.subscriptionRejected(eventType);
        }
        Optional<String> key = KernelProviders.STORAGE_CONTEXT.get().isolationKey();
        if (key.isEmpty()) {
            throw EventBusException.subscriptionRejected(eventType);
        }
        int ordinal = isolationRegistry.ordinalOf(key.get());
        if (ordinal < 0) {
            throw EventBusException.subscriptionRejected(eventType);
        }
        return ordinal;
    }

    // Indexed on purpose: the publish path walks the snapshot by position, and an iterator is an
    // allocation this path is measured against.
    @SuppressWarnings("PMD.ForLoopCanBeForeach")
    private static int countMatches(List<Slot> slots, int isolationOrdinal) {
        int matched = 0;
        for (int i = 0; i < slots.size(); i++) {
            if (slots.get(i).matches(isolationOrdinal)) {
                matched++;
            }
        }
        return matched;
    }

    @SuppressWarnings("PMD.ForLoopCanBeForeach") // indexed, for the same reason as countMatches
    private static List<Slot> selectMatching(List<Slot> slots, int isolationOrdinal, int match) {
        List<Slot> selected = new ArrayList<>(match);
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.get(i);
            if (slot.matches(isolationOrdinal)) {
                selected.add(slot);
            }
        }
        return selected;
    }

    private static List<TrackingWrapper> buildWrappers(EventPayload payload, int slotCount) {
        List<TrackingWrapper> wrappers = new ArrayList<>(slotCount);
        for (int i = 0; i < slotCount; i++) {
            if (i > 0) {
                payload.retain();
            }
            wrappers.add(new TrackingWrapper(payload));
        }
        return wrappers;
    }

    /**
     * Invokes each handler in subscription order on the caller's thread.
     *
     * <p>Interruption is honoured <em>between</em> handlers rather than inside one: a handler is an
     * application SPI callback with its own resources, so aborting mid-invocation would leave it no
     * chance to unwind. The remaining wrappers are closed by the caller's catch.
     */
    private static void dispatchOnCallingThread(List<Slot> slots,
                                                List<TrackingWrapper> wrappers,
                                                EventDescriptor descriptor,
                                                List<Throwable> failures) throws InterruptedException {
        int slotCount = slots.size();
        for (int i = 0; i < slotCount; i++) {
            if (Thread.interrupted()) {
                throw new InterruptedException("publishAndAwait interrupted after " + i + " handler(s)");
            }
            Slot slot = slots.get(i);
            try (TrackingWrapper wrapper = wrappers.get(i)) {
                slot.handler().handle(descriptor, wrapper);
            } catch (RuntimeException handlerEx) { //NOPMD AvoidCatchingGenericException — SPI boundary
                failures.add(handlerEx);
            }
        }
    }

    private static void closeUnclosed(List<TrackingWrapper> wrappers) {
        for (TrackingWrapper w : wrappers) {
            if (!w.isClosed()) {
                w.close();
            }
        }
    }

    private static void throwIfFailed(int eventTypeOrdinal, List<Throwable> failures) {
        if (failures.isEmpty()) {
            return;
        }
        EventBusException busException =
                EventBusException.handlersFailed(eventTypeOrdinal, failures.size());
        failures.forEach(busException::addSuppressed);
        throw busException;
    }

    private List<Slot> resolveSlots(int ordinal) {
        List<Slot> slots = subscribers.get(ordinal);
        // A snapshot, not the live list. CopyOnWriteArrayList makes a single ITERATION safe, and
        // that was the whole argument for handing the live list out — but neither publish path
        // iterates only once. Both read size() to decide how many refs to hold, then walk the list
        // separately, and a subscribe or unsubscribe landing between those two reads makes the
        // count describe a different list than the one dispatched to.
        //
        // publish(): three handler threads against two retained refs means the third close() is an
        // over-release — a SIGSEGV in the allocator, arriving where the memory policy exists to
        // prevent it. publishAndAwait(): more slots than wrappers is an IndexOutOfBoundsException
        // thrown at the publisher; fewer is a wrapper nobody closes and a refcount that never
        // reaches zero.
        //
        // One copy of a list that is typically empty or a single element, and the empty case
        // returns the shared List.of() without copying anything.
        return slots == null ? List.of() : List.copyOf(slots);
    }

    private static void emitJfr(int ordinal, int handlerCount, boolean awaitMode) {
        if (!FlightRecorder.isInitialized()) {
            return;
        }
        EventBusPublishEvent evt = new EventBusPublishEvent();
        if (evt.isEnabled()) {
            evt.eventTypeOrdinal = ordinal;
            evt.handlerCount     = handlerCount;
            evt.awaitMode        = awaitMode;
            evt.commit();
        }
    }

    /**
     * Internal subscription slot — pairs ordinalSeq with the handler and the subscriber's isolation
     * ordinal ({@code 0} for an unscoped subscriber).
     * Valhalla-ready: primitive {@code long} key, no identity operations.
     */
    private record Slot(long ordinalSeq, EventHandler handler, int isolationOrdinal) {

        /**
         * An unscoped slot receives every publication; a scoped slot receives only publications
         * carrying its own ordinal.
         */
        /* default */ boolean matches(int publicationIsolationOrdinal) {
            return isolationOrdinal == 0 || isolationOrdinal == publicationIsolationOrdinal;
        }
    }

    /**
     * Delegates all {@link EventPayload} operations to the underlying ref.
     * Tracks whether {@link #close()} has been called so the bus can deterministically
     * release any ref that a handler failed to close, without risking over-release.
     */
    private static final class TrackingWrapper implements EventPayload {
        private final EventPayload delegate;
        private final AtomicBoolean closed = new AtomicBoolean();

        /* default */ TrackingWrapper(EventPayload delegate) {
            this.delegate = delegate;
        }

        /* default */ boolean isClosed() {
            return closed.get();
        }

        @Override
        public java.lang.foreign.MemorySegment segment() {
            return delegate.segment();
        }

        @Override
        public int length() {
            return delegate.length();
        }

        @Override
        public void retain() {
            delegate.retain();
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                delegate.close();
            }
        }

        @Override
        public int refCount() {
            return delegate.refCount();
        }

        @Override
        public boolean isAlive() {
            return !closed.get() && delegate.isAlive();
        }

        @Override
        public Optional<TraceContext> traceContext() {
            return delegate.traceContext();
        }
    }
}
