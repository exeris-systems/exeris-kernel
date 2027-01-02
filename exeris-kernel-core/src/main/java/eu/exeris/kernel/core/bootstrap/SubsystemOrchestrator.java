/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.bootstrap;

import eu.exeris.kernel.core.bootstrap.health.KernelHealthMonitor;
import eu.exeris.kernel.core.bootstrap.jfr.BootstrapJfrEvents;
import eu.exeris.kernel.core.telemetry.jfr.CoreJfrEventCatalogue;
import eu.exeris.kernel.spi.bootstrap.BootstrapPhase;
import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.spi.bootstrap.Subsystem;
import eu.exeris.kernel.spi.bootstrap.SubsystemProvider;
import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.spi.config.KernelProfile;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.ExerisKernelException;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.SubsystemException;
import eu.exeris.kernel.spi.exceptions.bootstrap.SubsystemCircularDependencyException;
import eu.exeris.kernel.spi.exceptions.bootstrap.SubsystemInitDeadlineException;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/**
 * Core: Subsystem lifecycle orchestrator — Kahn's topological sort, sequential init + phase-grouped start.
 *
 * <h2>Zero External Dependencies (L0 Mandate)</h2>
 * <p>This class uses {@link System.Logger} (JEP 264, JDK 9+) for all logging.
 * No SLF4J, no Logback, no Log4j — L0 pulls no external logging framework.
 * The JDK routes {@code System.Logger} calls to whatever backend is on the
 * classpath at runtime (SLF4J bridge, JUL, etc.), preserving full flexibility
 * for the implementor without coupling the kernel itself.
 *
 * <h2>Responsibilities</h2>
 * <ol>
 *   <li><b>Discovery:</b> Loads all {@link SubsystemProvider} implementations via
 *       {@link java.util.ServiceLoader}, sorted by priority descending. Higher-priority provider
 *       wins on name collision (Enterprise shadows Community).</li>
 *   <li><b>Closure:</b> Expands the {@link BootstrapSelector} to its full transitive
 *       dependency closure via BFS — requesting {@code "persistence"} automatically
 *       pulls in {@code "memory"} and {@code "telemetry"}.</li>
 *   <li><b>Topological Sort:</b> Kahn's BFS algorithm, O(V+E). Detects cycles and
 *       throws {@link SubsystemCircularDependencyException} immediately — FAIL_FAST
 *       with no recovery, no degradation, JVM halts.</li>
 *   <li><b>Lifecycle:</b> Initialization is sequential in topological order; start is grouped by
 *       phase into dependency-safe rounds. Every subsystem starts on the booting thread — see
 *       {@code startParallel} for why a subsystem never starts on a thread of its own (ADR-066).</li>
 *   <li><b>Reverse Shutdown:</b> Always the strict reverse of topological init order.</li>
 *   <li><b>JFR Telemetry:</b> Every init/start/stop/boot-ready/shutdown event is
 *       emitted via {@link BootstrapJfrEvents}.</li>
 * </ol>
 *
 * <h2>FailurePolicy</h2>
 * <ul>
 *   <li>{@link FailurePolicy#FAIL_FAST} — any failure aborts boot immediately.</li>
 *   <li>{@link FailurePolicy#DEGRADE} — optional subsystems ({@link Subsystem#isOptional()})
 *       are skipped on failure; {@link BootstrapPhase#FOUNDATION} subsystems are always
 *       mandatory regardless.</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 * <p>This class is single-use per kernel lifecycle. {@link AtomicBoolean} guards
 * protect lifecycle transitions without broad synchronized lifecycle guarding.
 * Narrow synchronized sections are used only for internal {@code orderedSubsystems}
 * list mutation/snapshots off the hot path. {@link #shutdown()} is entered through a
 * compare-and-set, so concurrent callers run the stop sequence once, and a latch holds the losers
 * until the winner has finished.
 *
 * @since 0.5
 * @see SubsystemCircularDependencyException
 * @see BootstrapJfrEvents
 */
// QA-018b extracted SubsystemRegistryLoader (ServiceLoader discovery + selector closure) and
// SubsystemTopologicalSorter (Kahn's BFS + DependencyGraph). Residual orchestrator owns
// lifecycle (initialize/start/shutdown), subsystem-state callbacks, phased start strategies
// (single-pass vs dependency-round), failure policy + transitive removal, and
// cycle-side-effects (JFR + entropy banner) on top of the pure sorter.
//
// Retained suppressions:
// - TooManyMethods, CyclomaticComplexity: inherent to a lifecycle orchestrator coordinating
//   discovery → sort → phased init → start → shutdown.
// - GodClass: the same lifecycle read as coupling; the sorter and registry loader are already extracted.
// - LawOfDemeter: chained calls on Subsystem / SubsystemException are intrinsic to the lifecycle.
@SuppressWarnings({
    "PMD.TooManyMethods",
    "PMD.CyclomaticComplexity",
    "PMD.LawOfDemeter",
    "PMD.GodClass"
})
public final class SubsystemOrchestrator {

    /* default */ static final Duration DEFAULT_INITIALIZE_DEADLINE = Duration.ofSeconds(300);

    /**
     * Zero-dependency JDK logger (JEP 264).
     * L0 mandates no external logging framework — System.Logger delegates to
     * whatever backend the runtime provides (SLF4J bridge, JUL, etc.).
     */
    private static final System.Logger LOG =
            System.getLogger(SubsystemOrchestrator.class.getName());

    // =========================================================================
    // 🜁 ANSI ENTROPY PALETTE
    //
    // Used exclusively on fatal / degraded error paths — paths that either
    // halt the JVM or emit a definitive warning. Zero cost on the happy path.
    // ANSI codes are safe to embed in System.Logger strings; the terminal
    // interprets them. Non-ANSI consoles (e.g., plain file appenders) will
    // show the raw escape sequences — acceptable for a fatal kernel error.
    // =========================================================================

    /** Resets all ANSI attributes. */
    private static final String E_RESET  = "\u001B[0m";

    /** Deep purple — primary entropy colour. */
    private static final String E_PURPLE = "\u001B[38;5;93m";

    /** Neon cyan — secondary entropy colour for Zalgo / glitch text. */
    private static final String E_CYAN   = "\u001B[38;5;51m";

    /** Terminal blink — strobes the header on supported terminals (iTerm2, IntelliJ). */
    private static final String E_BLINK  = "\u001B[5m";

    /** Bold weight. */
    private static final String E_BOLD   = "\u001B[1m";

    // =========================================================================
    // FailurePolicy
    // =========================================================================

    /**
     * Controls what happens when a subsystem fails during initialize() or start().
     */
    public enum FailurePolicy {
        /**
         * Any failure aborts the bootstrap immediately — regardless of
         * {@link Subsystem#isOptional()}. Recommended for production.
         */
        FAIL_FAST,

        /**
         * Optional subsystems ({@link Subsystem#isOptional()} = true) that fail
         * are skipped; the kernel continues without them.
         * Non-optional and FOUNDATION subsystems still abort.
         * Recommended for dev/canary environments.
         */
        DEGRADE
    }

    // =========================================================================
    // State — single-use per lifecycle
    // =========================================================================

    private final FailurePolicy     failurePolicy;
    private final BootstrapSelector selector;
    private final ClassLoader       classLoader;
    /** Initialization deadline in nanoseconds; {@code 0} means no deadline is armed. */
    private final long              initializeDeadlineNanos;
    private final KernelHealthMonitor healthMonitor = new KernelHealthMonitor();
    private final Object orderedSubsystemsLock = new Object();

    /** Topologically sorted active subsystems — populated by initialize(). */
    private final List<Subsystem> orderedSubsystems = new ArrayList<>();

    /**
     * Names of the subsystems whose {@code initialize()} has returned and whose {@code start()} has not.
     * They hold resources although they report {@code isRunning() == false}, so they are stopped
     * without asking.
     */
    private final Set<String> initializedNotStarted = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Composed enricher function accumulated from {@link Subsystem#providerBindings()} after
     * each successful {@link Subsystem#initialize()} call.
     *
     * <p>Each subsystem's operator is composed via {@link UnaryOperator#andThen(java.util.function.Function)}
     * in topological order. The result is a single pure function that, when applied to
     * a base {@link ScopedValue.Carrier}, produces a fully enriched carrier containing
     * every provider binding in the correct order.
     *
     * <p>No casts, no wildcards, no {@code @SuppressWarnings} — type safety is enforced
     * by the compiler at each {@code .where(ScopedValue<T>, T)} call site inside the
     * subsystem's own lambda.
     *
     * <p>Access is single-threaded within the {@link #initialize(ConfigProvider)} loop.
     */
    private UnaryOperator<ScopedValue.Carrier> composedEnricher = carrier -> carrier;

    /**
     * {@code true} if at least one subsystem registered a non-identity
     * {@link Subsystem#providerBindings()} enricher during {@link #initialize(ConfigProvider)}.
     * Used by {@link #buildKernelScope()} to avoid wrapping in a scope when there is nothing to bind.
     */
    private boolean hasBindings;

    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicBoolean started     = new AtomicBoolean(false);
    private final AtomicBoolean terminated  = new AtomicBoolean(false);
    private final CountDownLatch shutdownCompleted = new CountDownLatch(1);
    /** The thread running the stop sequence; read to let a stop() that re-enters shutdown() return. */
    private final java.util.concurrent.atomic.AtomicReference<Thread> stoppingThread =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile long bootStartNanos;

    // =========================================================================
    // Constructor (Zero-Magic DI — pure constructor, no Spring, no CDI)
    // =========================================================================

    private SubsystemOrchestrator(Builder builder) {
        this.failurePolicy = builder.failurePolicy;
        this.selector      = builder.selector;
        this.classLoader   = builder.classLoader != null
                ? builder.classLoader
                : Thread.currentThread().getContextClassLoader();
        this.initializeDeadlineNanos = InitDeadlines.budgetNanos(builder.initializeDeadline);
    }

    // =========================================================================
    // Public lifecycle API
    // =========================================================================

    /**
     * Phase 1 — discovers providers, resolves closure, topologically sorts, and calls
     * {@link Subsystem#initialize()} on each active subsystem in order.
     *
     * <p>FOUNDATION subsystems are initialized sequentially.
     * SERVICES and RUNTIME subsystems within the same phase may be parallelized
     * if their individual dependency graph allows — this method initializes them
     * sequentially to preserve the topo-sort order. Parallel <em>start()</em>
     * happens in {@link #start(ConfigProvider)}.
     *
     * @param config the active kernel config (bound to CURRENT_CONFIG before this call)
     * @throws SubsystemCircularDependencyException if a dependency cycle is detected
     *         (FAIL_FAST — cannot be suppressed)
     * @throws BootstrapException on any other unrecoverable failure
     */
    public void initialize(ConfigProvider config) throws BootstrapException {
        if (terminated.get()) {
            throw new BootstrapException("SubsystemOrchestrator cannot be reused after shutdown()");
        }
        if (!initialized.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.WARNING,
                    "SubsystemOrchestrator already initialized — skipping");
            return;
        }

        bootStartNanos = System.nanoTime();
        healthMonitor.reset();
        LOG.log(System.Logger.Level.INFO,
                "╔══════════════════════════════════════════════╗");
        LOG.log(System.Logger.Level.INFO,
                "║    Exeris Subsystem Orchestrator (L0)       ║");
        LOG.log(System.Logger.Level.INFO,
                "╚══════════════════════════════════════════════╝");
        LOG.log(System.Logger.Level.INFO,
                "Selector={0}, FailurePolicy={1}", selector, failurePolicy);

        KernelProfile profile = config.kernelSettings().get().profile();

        List<Subsystem> selected = discoverSelected(config);

        // 3. Topological sort — Kahn's BFS, throws on cycle
        sortAndAdoptTopologicalOrder(selected);

        for (Subsystem subsystem : orderedSubsystems) {
            boolean required = subsystem.phase() == BootstrapPhase.FOUNDATION || !subsystem.isOptional();
            healthMonitor.registerSubsystem(subsystem.name(), required);
        }

        // 4. Initialize in topological order
        for (Subsystem subsystem : new ArrayList<>(orderedSubsystems)) {
            if (!isOrderedSubsystemActive(subsystem)) {
                continue;
            }
            doInitialize(subsystem, profile);
        }

        LOG.log(System.Logger.Level.INFO,
                "INITIALIZED — {0} subsystem(s) in {1} ms",
                orderedSubsystems.size(), elapsedMs(bootStartNanos));
        healthMonitor.markKernelState(KernelHealthMonitor.KernelState.INITIALIZED);
    }

    /**
     * Resolves the selected, topologically-sorted subsystem inventory <b>without initializing or
     * starting any subsystem</b> — load registry → selector closure → Kahn sort only. Read-only
     * introspection support for the {@code KernelDiagnostics} SPI (ADR-033): no
     * {@code Subsystem.initialize()} is invoked, so no infrastructure (DB drivers, ports, native
     * libraries) is touched. The returned subsystems report {@code isRunning() == false}, which is the
     * honest answer for a static composition snapshot.
     *
     * @param config the active kernel config
     * @return the selected subsystems in bootstrap (topological) order; never {@code null}
     * @throws SubsystemCircularDependencyException if the selected subsystems contain a
     *         dependency cycle (FAIL_FAST — cannot be suppressed)
     * @throws BootstrapException if the selector requests a subsystem not present in the
     *         registry, or the registry contains a duplicate subsystem name
     */
    public List<Subsystem> resolveTopology(ConfigProvider config) throws BootstrapException {
        List<Subsystem> selected = discoverSelected(config);
        sortAndAdoptTopologicalOrder(selected);
        return List.copyOf(orderedSubsystems);
    }

    @SuppressWarnings("java:S1181") // an Error from a subsystem is a subsystem failure;
                                    // VirtualMachineError is rethrown by rethrowIfFatal
    private List<Subsystem> discoverSelected(ConfigProvider config) throws BootstrapException {
        try {
            Map<String, Subsystem> registry = SubsystemRegistryLoader.loadRegistry(config, classLoader, LOG);
            LOG.log(System.Logger.Level.INFO,
                    "{0} subsystem(s) in registry: {1}", registry.size(), registry.keySet());
            List<Subsystem> selected = SubsystemRegistryLoader.applySelectorClosure(selector, registry);
            LOG.log(System.Logger.Level.INFO,
                    "Selector resolved {0} subsystem(s): {1}",
                    selected.size(),
                    selected.stream().map(Subsystem::name).collect(java.util.stream.Collectors.joining(", ")));
            return selected;
        } catch (Error ex) { // NOPMD — discovery failure is converted to BootstrapException
            rethrowIfFatal(ex);
            throw new BootstrapException("Subsystem discovery failed: " + ex, ex);
        }
    }

    /**
     * Phase 2 — calls {@link Subsystem#start()} grouped by {@link BootstrapPhase}.
     * FOUNDATION starts sequentially; SERVICES and RUNTIME start in parallel via
     * dependency-safe rounds on the booting thread.
     *
     * @param config the active kernel config
     * @throws BootstrapException if any mandatory subsystem fails to start
     */
    public void start(ConfigProvider config) throws BootstrapException {
        if (terminated.get()) {
            throw new BootstrapException("SubsystemOrchestrator cannot be reused after shutdown()");
        }
        if (!initialized.get()) {
            throw new BootstrapException("initialize() must be called before start()");
        }
        if (!started.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.WARNING,
                    "SubsystemOrchestrator already started — skipping");
            return;
        }

        long startNanos = System.nanoTime();
        KernelProfile profile = config.kernelSettings().get().profile();
        String profileName  = profile.toString();
        Set<String> startedNames = new LinkedHashSet<>();
        LOG.log(System.Logger.Level.INFO,
                "Starting {0} subsystem(s)", orderedSubsystems.size());

        for (BootstrapPhase phase : BootstrapPhase.values()) {
            List<Subsystem> forPhase = orderedSubsystems.stream()
                    .filter(s -> s.phase() == phase)
                    .toList();
            if (forPhase.isEmpty()) {
                continue;
            }

            if (phase == BootstrapPhase.FOUNDATION) {
                startSequential(forPhase, phase, profileName, startedNames);
            } else {
                startParallel(forPhase, phase, profileName, startedNames);
            }
        }

        LOG.log(System.Logger.Level.INFO, "STARTED in {0} ms", elapsedMs(startNanos));
        healthMonitor.markKernelState(KernelHealthMonitor.KernelState.STARTED);
        BootstrapJfrEvents.emitBootReady(bootStartNanos, orderedSubsystems.size(), profile,
                System.getProperty("exeris.node.id", "local"),
                selector.toString());
    }

    /**
     * Graceful shutdown — calls {@code stop()}, in strict reverse topological order, on each subsystem
     * for which {@link Subsystem#isRunning()} reports {@code true} and on each that was initialized
     * and never started, which is what a failed or interrupted boot leaves behind.
     * A {@code stop()} that throws is caught and logged as WARNING, and the shutdown continues
     * with the next subsystem. The one exception is a {@link VirtualMachineError}, which
     * propagates unchanged and ends the shutdown.
     *
     * <p>Idempotent. Concurrent callers run the sequence once and every caller returns after it
     * completed; a call from the stopping thread itself (a {@code stop()} that calls back) returns at
     * once. A call on an orchestrator that was never initialized is a no-op and leaves it reusable.
     * Must not run concurrently with {@link #initialize(ConfigProvider)} or
     * {@link #start(ConfigProvider)} — {@link KernelBootstrap} enforces that.
     */
    public void shutdown() {
        if (!terminated.get() && !initialized.get() && !started.get()) {
            return; // never initialized: nothing to stop, stays reusable
        }
        if (!terminated.compareAndSet(false, true)) {
            // identity is the question: a stop() on the stopping thread re-entering shutdown()
            if (Thread.currentThread() == stoppingThread.get()) { // NOPMD CompareObjectsWithEquals
                LOG.log(System.Logger.Level.WARNING,
                        "shutdown() re-entered from the stopping thread — returning");
            } else {
                awaitShutdownCompleted(); // loser: return only after the winner finished
            }
            return;
        }
        stoppingThread.set(Thread.currentThread());
        try {
            long shutdownStartNanos = System.nanoTime();
            int count = orderedSubsystems.size();
            healthMonitor.markKernelState(KernelHealthMonitor.KernelState.SHUTTING_DOWN);
            LOG.log(System.Logger.Level.INFO, "Shutting down {0} subsystem(s)", count);

            for (Subsystem subsystem : orderedSubsystems.reversed()) {
                // Stopping the subsystem that failed the boot releases it and does not undo the failure.
                boolean failedToStart = initializedNotStarted.contains(subsystem.name())
                        && healthMonitor.stateOf(subsystem.name()) == KernelHealthMonitor.SubsystemState.FAILED;
                if (stopIfHolding(subsystem) && !failedToStart) {
                    healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.STOPPED);
                }
            }

            started.set(false);
            initialized.set(false);
            BootstrapJfrEvents.emitShutdownComplete(shutdownStartNanos, count);
            LOG.log(System.Logger.Level.INFO, "SHUTDOWN complete in {0} ms",
                    elapsedMs(shutdownStartNanos));
        } finally {
            stoppingThread.set(null); // no stopping thread once the stop ended
            shutdownCompleted.countDown();
        }
    }

    /**
     * Stops {@code subsystem} if it runs, or if it was initialized and never started.
     *
     * @return {@code true} if {@code stop()} was called and returned
     */
    @SuppressWarnings("java:S1181") // an Error from a subsystem is a subsystem failure;
                                    // VirtualMachineError is rethrown by rethrowIfFatal
    private boolean stopIfHolding(Subsystem subsystem) {
        boolean neverStarted = initializedNotStarted.remove(subsystem.name());
        if (!neverStarted && !subsystem.isRunning()) {
            return false;
        }
        long stopStartNanos = System.nanoTime();
        LOG.log(System.Logger.Level.INFO, "  Stopping [{0}]", subsystem.name());
        try {
            subsystem.stop();
            BootstrapJfrEvents.emitStopped(subsystem.name(), stopStartNanos);
            return true;
        } catch (RuntimeException | Error ex) { // NOPMD — stop() must never throw; swallowed by design
            rethrowIfFatal(ex);
            LOG.log(System.Logger.Level.WARNING,
                    "  [{0}] stop() threw — ignoring: {1}",
                    subsystem.name(), ex.getMessage());
            return false;
        }
    }

    /** Waits for the winning shutdown to finish; uninterruptible, and restores the interrupt flag. */
    private void awaitShutdownCompleted() {
        boolean interrupted = false;
        while (true) {
            try {
                shutdownCompleted.await();
                break;
            } catch (InterruptedException _) { // NOSONAR — an uninterruptible wait restores the flag once it ends
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // =========================================================================
    // Query API
    // =========================================================================

    /**
     * Reports whether {@link #initialize(ConfigProvider)} has completed successfully and
     * {@link #shutdown()} has not yet reset it.
     *
     * @return {@code true} after a successful {@link #initialize(ConfigProvider)}
     */
    public boolean isInitialized() {
        return initialized.get();
    }

    /**
     * Reports whether {@link #start(ConfigProvider)} has completed successfully and
     * {@link #shutdown()} has not yet reset it.
     *
     * @return {@code true} after a successful {@link #start(ConfigProvider)}
     */
    public boolean isStarted() {
        return started.get();
    }

    /**
     * Builds a {@link ScopedValue.Carrier} from all provider bindings collected
     * during {@link #initialize(ConfigProvider)}.
     *
     * <h4>Protocol</h4>
     * <p>Called by {@link KernelBootstrap} <em>after</em> {@link #initialize(ConfigProvider)}
     * returns and <em>before</em> {@link #start(ConfigProvider)} is called.
     * {@code KernelBootstrap} then executes both {@code start()} and the application
     * {@code kernelMain} <em>inside</em> the returned carrier scope, so that every
     * subsystem's {@code start()} can call
     * {@link eu.exeris.kernel.spi.context.KernelProviders#allocator()} etc. without
     * argument threading.
     *
     * <h4>Type safety</h4>
     * <p>This implementation applies the {@link #composedEnricher} — a {@link UnaryOperator}
     * composed from each subsystem's pure enricher function — to a base carrier.
     * No casts, no wildcards, no suppressions. The compiler validates each
     * {@code .where(ScopedValue<T>, T)} binding at the subsystem's own call site.
     *
     * <h4>Empty bindings</h4>
     * <p>If no subsystem overrode {@link Subsystem#providerBindings()}, the composed
     * enricher is the identity function and this method returns {@code null}.
     * {@link KernelBootstrap} treats {@code null} as "no additional scope required"
     * and runs {@code start()} directly.
     *
     * @return a {@link ScopedValue.Carrier} containing all provider bindings,
     *         or {@code null} if no subsystem registered bindings
     */
    public ScopedValue.Carrier buildKernelScope() {
        if (!hasBindings) {
            return null;
        }
        // Seed the carrier chain with a well-known bootstrap sentinel so the
        // composedEnricher lambda has a valid Carrier to call .where() on.
        // The sentinel slot is never read by application code.
        ScopedValue<Boolean> seed = ScopedValue.newInstance();
        // Also bind the active subsystem inventory so the in-process KernelDiagnostics SPI (ADR-033)
        // can describe the bootstrap DAG / composition / subsystem detail on its cold read path,
        // without reaching into Core or treating the orchestrator's public methods as a shadow SPI.
        ScopedValue.Carrier  base = ScopedValue.where(seed, Boolean.TRUE)
                .where(KernelProviders.SUBSYSTEMS, List.copyOf(subsystems()));
        // Defensive check: return base when composedEnricher is null.
        if (composedEnricher == null) {
            return base;
        }
        return composedEnricher.apply(base);
    }

    /**
     * Looks up a subsystem by name.
     *
     * @param name subsystem name
     * @return optional subsystem
     */
    public Optional<Subsystem> subsystem(String name) {
        return orderedSubsystems.stream()
                .filter(s -> name.equals(s.name()))
                .findFirst();
    }

    /**
     * Returns an unmodifiable view of all active subsystems in topological order.
     *
     * @return immutable subsystem list
     */
    public List<Subsystem> subsystems() {
        return Collections.unmodifiableList(orderedSubsystems);
    }

    /**
     * Exposes readiness/liveness registry for probe wiring.
     *
     * @return the health monitor tracking this orchestrator's subsystems
     */
    public KernelHealthMonitor healthMonitor() {
        return healthMonitor;
    }

    // =========================================================================
    // Topological Sort — delegates to SubsystemTopologicalSorter (QA-018b)
    //
    // CYCLE DETECTION: the sorter throws SubsystemCircularDependencyException
    // on cycles. The orchestrator catches it here to attach side-effecting
    // diagnostics (JFR event + ENTROPY INTERVENTION banner) before re-throwing
    // — L0 FAIL_FAST, no recovery.
    // =========================================================================

    private void sortAndAdoptTopologicalOrder(List<Subsystem> subsystems)
            throws BootstrapException {
        List<Subsystem> result;
        try {
            result = SubsystemTopologicalSorter.sort(subsystems);
        } catch (SubsystemCircularDependencyException cycle) {
            announceCircularDependency(cycle.cycleMembers());
            throw cycle;
        }

        LOG.log(System.Logger.Level.INFO, "Init order: {0}",
                result.stream()
                        .map(Subsystem::name)
                        .collect(java.util.stream.Collectors.joining(" -> ")));
        orderedSubsystems.addAll(result);
    }

    private void announceCircularDependency(Set<String> cycleMembers) {
        BootstrapJfrEvents.emitCircularDependency(cycleMembers);

        LOG.log(System.Logger.Level.ERROR, "");
        LOG.log(System.Logger.Level.ERROR,
                E_PURPLE + E_BOLD + E_BLINK
                + "  [ 🌁 E N T R O P Y   I N T E R V E N T I O N ]"
                + E_RESET);
        LOG.log(System.Logger.Level.ERROR,
                E_CYAN
                + "  \"D̶e̷t̷e̷r̷m̶i̶n̶i̶s"
                + "̶t̶i̶c̶ ̶s̷y̶s̷t̶e̷m"
                + "̷s̶ ̷a̷r̶e̷ ̷b̷e̶a̷u"
                + "̷t̶i̶f̶u̶l̶.̷ ̷T̶o̶o"
                + "̶ ̶b̶a̷d̷ ̶t̶h̷e̷y̶ "
                + "̶a̶r̷e̶ ̷t̶e̶m̷p̷o̶r"
                + "̶a̷r̷y̶.\""
                + E_RESET);
        LOG.log(System.Logger.Level.ERROR, "");
        LOG.log(System.Logger.Level.ERROR,
                E_PURPLE + "  FATAL ANOMALY  :  " + KernelErrorCodes.EX_BOOT_0001
                + "  (Circular Dependency)" + E_RESET);
        LOG.log(System.Logger.Level.ERROR,
                E_PURPLE + "  The strict topological order has collapsed into a paradox."
                + E_RESET);
        LOG.log(System.Logger.Level.ERROR,
                E_PURPLE + "  Cycle detected in modules: {0}" + E_RESET, cycleMembers);
        LOG.log(System.Logger.Level.ERROR, "");
        LOG.log(System.Logger.Level.ERROR,
                E_CYAN + "  System decay accelerated."
                + " Halting JVM to prevent state corruption." + E_RESET);
        LOG.log(System.Logger.Level.ERROR, "");
    }

    // =========================================================================
    // Subsystem lifecycle helpers
    // =========================================================================

    @SuppressWarnings("java:S1181") // an Error from a subsystem is a subsystem failure;
                                    // VirtualMachineError is rethrown by rethrowIfFatal
    private void doInitialize(Subsystem subsystem, KernelProfile profile) throws BootstrapException {
        long initStartNanos = System.nanoTime();
        LOG.log(System.Logger.Level.INFO,
                "  init [{0}] (phase={1})", subsystem.name(), subsystem.phase());
        try {
            InitDeadlineWatch.initialize(subsystem, healthMonitor, initializeDeadlineNanos,
                    initializedNotStarted::add);

            // ── Compose provider enricher after successful init ───────────
            // Each subsystem's UnaryOperator<ScopedValue.Carrier> is composed onto
            // the accumulated enricher via andThen(). The result is a single pure
            // function applied once in buildKernelScope() — no Map, no casts.
            //
            // We probe whether the enricher actually adds bindings by applying it to
            // a private sentinel carrier and checking if the output differs from the
            // input. This correctly handles subsystems that return the default
            // identity (carrier -> carrier) without flagging them as having bindings.
            UnaryOperator<ScopedValue.Carrier> enricher = subsystem.providerBindings();
            ScopedValue<Boolean> probe    = ScopedValue.newInstance();
            ScopedValue.Carrier  probeIn  = ScopedValue.where(probe, Boolean.TRUE);
            ScopedValue.Carrier  probeOut = enricher.apply(probeIn);
            // Reference identity check is intentional: ScopedValue.Carrier.where() always
            // returns a NEW instance. If probeOut == probeIn, the enricher is the identity
            // function (no real bindings). PMD:CompareObjectsWithEquals suppressed here.
            @SuppressWarnings("PMD.CompareObjectsWithEquals")
            boolean enricherAddsBindings = probeOut != probeIn;
            if (enricherAddsBindings) {
                composedEnricher = composedEnricher.andThen(enricher)::apply;
                hasBindings      = true;
                LOG.log(System.Logger.Level.INFO,
                        "  [{0}] provider bindings composed", subsystem.name());
            }

            LOG.log(System.Logger.Level.INFO,
                    "  [{0}] initialized ({1} ms)", subsystem.name(), elapsedMs(initStartNanos));
            healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.INITIALIZED);
            BootstrapJfrEvents.emitInitialized(
                    subsystem.name(), initStartNanos, profile,
                    subsystem.phase().name(), true, "");
        } catch (SubsystemException | SubsystemInitDeadlineException ex) {
            healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.FAILED);
            BootstrapJfrEvents.emitInitialized(
                    subsystem.name(), initStartNanos, profile,
                    subsystem.phase().name(), false, ex.getMessage());
            handleFailure(subsystem, ex);
        } catch (RuntimeException ex) { // NOPMD — subsystem.initialize() may throw any unchecked
            handleUncheckedInitializeFailure(subsystem, ex, ex.getMessage(), profile, initStartNanos);
        } catch (Error ex) { // NOPMD — an Error from a subsystem is routed through the failure policy
            rethrowIfFatal(ex);
            handleUncheckedInitializeFailure(subsystem, ex, ex.toString(), profile, initStartNanos);
        }
    }

    private void handleUncheckedInitializeFailure(Subsystem subsystem,
                                                  Throwable cause,
                                                  String detail,
                                                  KernelProfile profile,
                                                  long initStartNanos) throws BootstrapException {
        SubsystemException wrapped = new SubsystemException(
                subsystem.name(), SubsystemException.Phase.INITIALIZE,
                detail, cause);
        healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.FAILED);
        BootstrapJfrEvents.emitInitialized(
                subsystem.name(), initStartNanos, profile,
                subsystem.phase().name(), false, detail);
        handleFailure(subsystem, wrapped);
    }

    @SuppressWarnings("java:S1181") // an Error from a subsystem is a subsystem failure;
                                    // VirtualMachineError is rethrown by rethrowIfFatal
    private void doStart(Subsystem subsystem, BootstrapPhase phase, String profile)
            throws BootstrapException {
        long startNanos = System.nanoTime();
        LOG.log(System.Logger.Level.INFO,
                "  start [{0}] (profile={1})", subsystem.name(), profile);
        try {
            subsystem.start();
            initializedNotStarted.remove(subsystem.name());
            // This subsystem's hot-path JFR event classes initialise here, on the booting thread,
            // and not later on the first virtual thread to emit one: a virtual thread inside a
            // <clinit> cannot unmount, so it pins its carrier for the whole of it. The catalogue
            // states which classes are warmed and which are deliberately left cold; the cost is
            // counted into this subsystem's start time below, because it is part of starting it.
            //
            // Behind isRunning(), which is the check stopAll already trusts to decide what it has
            // to stop: a subsystem that found no provider, or that was configured off, reports
            // false and emits none of these events, so it should not pay their class load at boot.
            // That is only readable once start() has run, which is why the warm-up follows it.
            //
            // The limit of warming after start(): a subsystem that emits one of its own Core events
            // from inside start() still initialises that class wherever that emit lands. Transport
            // is the one place that happens, and NativeTcpCarrier.start() warms both of its groups
            // itself, before it stands anything up, to cover it.
            //
            // Its own catch, and not the one below. The subsystem is up and holding resources by the
            // time this runs, so marking it FAILED over a diagnostic would take a mandatory
            // subsystem's boot down with it. JfrEventWarmup swallows ClassNotFoundException and
            // LinkageError per class for the same reason; this keeps the seam and the thing it
            // calls to one rule.
            if (subsystem.isRunning()) {
                try {
                    CoreJfrEventCatalogue.warmHotPath(subsystem.name());
                } catch (RuntimeException | Error ex) { // NOPMD — a warm-up must not fail a started subsystem
                    rethrowIfFatal(ex);
                    LOG.log(System.Logger.Level.WARNING,
                            "  [{0}] JFR event warm-up failed; the subsystem is running and its events will "
                                    + "initialise at their first emit: {1}",
                            subsystem.name(), ex.toString());
                }
            }
            LOG.log(System.Logger.Level.INFO,
                    "  [{0}] started ({1} ms)", subsystem.name(), elapsedMs(startNanos));
            healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.RUNNING);
            BootstrapJfrEvents.emitStarted(subsystem.name(), startNanos, phase.name());
        } catch (SubsystemException ex) {
            healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.FAILED);
            handleFailure(subsystem, ex);
        } catch (RuntimeException ex) { // NOPMD — subsystem.start() may throw any unchecked
            handleUncheckedStartFailure(subsystem, ex, ex.getMessage());
        } catch (Error ex) { // NOPMD — an Error from a subsystem is routed through the failure policy
            rethrowIfFatal(ex);
            handleUncheckedStartFailure(subsystem, ex, ex.toString());
        }
    }

    private void handleUncheckedStartFailure(Subsystem subsystem,
                                             Throwable cause,
                                             String detail) throws BootstrapException {
        healthMonitor.markSubsystemState(subsystem.name(), KernelHealthMonitor.SubsystemState.FAILED);
        handleFailure(subsystem, new SubsystemException(
                subsystem.name(), SubsystemException.Phase.START,
                detail, cause));
    }

    // =========================================================================
    // Phase-based start strategies
    // =========================================================================

    private void startSequential(List<Subsystem> subsystems,
                                  BootstrapPhase phase,
                                  String profile,
                                  Set<String> startedNames) throws BootstrapException {
        LOG.log(System.Logger.Level.INFO,
                "Phase {0}: sequential start ({1} subsystem(s))",
                phase, subsystems.size());
        for (Subsystem subsystem : subsystems) {
            if (!isOrderedSubsystemActive(subsystem)) {
                LOG.log(System.Logger.Level.DEBUG,
                        "  skip start [{0}] — no longer active in DEGRADE",
                        subsystem.name());
                continue;
            }
            doStart(subsystem, phase, profile);
            startedNames.add(subsystem.name());
        }
    }

    /**
     * Starts a phase's subsystems in dependency-safe rounds, each round in order on the calling
     * thread.
     *
     * <p><b>This does not run one virtual thread per subsystem</b>, and the reason is a hard limit
     * rather than a preference (ADR-066). A subsystem's {@code start()} reads
     * {@link ScopedValue} bindings established by two callers the orchestrator cannot see through:
     * {@code KernelBootstrap} binds {@code CURRENT_CONFIG} around the boot, and the <em>application</em>
     * binds its own — {@code HTTP_SERVER_HANDLER} is the load-bearing example, and an application is
     * free to bind values the kernel has never heard of. {@code StructuredTaskScope} forks inherit
     * all of it; a plain virtual thread inherits none of it, and a {@code ScopedValue.Carrier} can
     * only carry values named in advance. Rebuilding the kernel's own carrier is not enough: it
     * starts the HTTP subsystem with no handler bound — every route answering 404.
     *
     * <p>The cost is boot latency: a phase takes the sum of its subsystems' start times rather than
     * the longest. It is paid once per JVM, {@code FOUNDATION} is sequential regardless, and the
     * dependency rounds still decide the order — only the execution inside a round is sequential.
     */
    private void startParallel(List<Subsystem> subsystems,
                                BootstrapPhase phase,
                    String profile,
                    Set<String> startedNames) throws BootstrapException {
        LOG.log(System.Logger.Level.INFO,
                "Phase {0}: start in dependency rounds ({1} subsystem(s))",
                phase, subsystems.size());
        List<Subsystem> pending = new ArrayList<>(subsystems);
        while (!pending.isEmpty()) {
            Set<String> pendingNames = pending.stream()
                    .map(Subsystem::name)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));

            List<Subsystem> ready = pending.stream()
                    .filter(subsystem -> dependenciesReadyForRound(subsystem, pendingNames, startedNames))
                    .toList();

            if (ready.isEmpty()) {
                throw new BootstrapException(
                        "Phase " + phase + " cannot make progress: unresolved dependencies among pending subsystems "
                        + pendingNames);
            }

            // Each round runs on THIS thread, in order. See the method javadoc: a subsystem's
            // start() reads scoped values the orchestrator cannot enumerate — the application's
            // own, bound around boot() — and only staying on the binding thread delivers them.
            for (Subsystem subsystem : ready) {
                if (Thread.interrupted()) {
                    Thread.currentThread().interrupt();
                    throw new BootstrapException("Bootstrap interrupted during phase " + phase);
                }
                // Propagated, not collected. doStart routes a SubsystemException through
                // handleFailure, which under DEGRADE removes the subsystem and returns — so a
                // BootstrapException escaping here means the profile is fail-fast. The rest of the
                // round is the subsystems that bind sockets and accept traffic: collecting failures
                // and checking after the loop starts them anyway, and a boot already known to be
                // doomed then serves requests on a half-built kernel before it admits it. Running
                // in-thread, there are no siblings to cancel, so the first failure has to leave the
                // loop itself. Nothing rolls http back once it is listening.
                doStart(subsystem, phase, profile);
            }

            Set<String> readyNames = ready.stream()
                    .map(Subsystem::name)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            startedNames.addAll(readyNames);
            Set<String> activeNames = orderedSubsystemNamesSnapshot();
            pending.removeIf(subsystem ->
                    readyNames.contains(subsystem.name()) || !activeNames.contains(subsystem.name()));
        }
    }

    private boolean dependenciesReadyForRound(Subsystem subsystem,
                                              Set<String> pendingNames,
                                              Set<String> startedNames) {
        for (String dependency : subsystem.dependsOn()) {
            if (pendingNames.contains(dependency)) {
                return false;
            }
            if (!startedNames.contains(dependency)) {
                return false;
            }
        }
        return true;
    }

    private Set<String> orderedSubsystemNamesSnapshot() {
        synchronized (orderedSubsystemsLock) {
            Set<String> names = new LinkedHashSet<>(orderedSubsystems.size());
            for (Subsystem subsystem : orderedSubsystems) {
                names.add(subsystem.name());
            }
            return names;
        }
    }

    private boolean isOrderedSubsystemActive(Subsystem subsystem) {
        synchronized (orderedSubsystemsLock) {
            return orderedSubsystems.contains(subsystem);
        }
    }

    // =========================================================================
    // Failure policy enforcement
    // =========================================================================

    private void handleFailure(Subsystem subsystem, ExerisKernelException failure)
            throws BootstrapException {

        // FOUNDATION subsystems are ALWAYS mandatory — DEGRADE cannot save them
        boolean isMandatory =
                (subsystem.phase() == BootstrapPhase.FOUNDATION) || !subsystem.isOptional();

        if (failurePolicy == FailurePolicy.DEGRADE && !isMandatory) {
            // 🜁 Soft entropy — the system degrades, but does not collapse
            LOG.log(System.Logger.Level.WARNING,
                    E_CYAN + "  [ \uD83C\uDF01 ] Module ''{0}'' failed."
                    + " Order is an anomaly. Continuing in degraded state." + E_RESET,
                    subsystem.name());
            dropSubsystemAndTransitiveDependents(subsystem.name());
        } else {
            // 🜁 ENTROPY INTERVENTION — mandatory module failure
            LOG.log(System.Logger.Level.ERROR, "");
            LOG.log(System.Logger.Level.ERROR,
                    E_PURPLE + E_BOLD + E_BLINK
                    + "  [ \uD83C\uDF01 E N T R O P Y   I N T E R V E N T I O N ]"
                    + E_RESET);
            LOG.log(System.Logger.Level.ERROR,
                    E_CYAN
                    + "  \"E\u0336v\u0337e\u0337r\u0337y\u0336 \u0336b\u0336y\u0337t\u0337e"
                    + "\u0336 \u0337i\u0336n\u0336 \u0336i\u0336t\u0337s\u0337 \u0337p\u0337l"
                    + "\u0336a\u0336c\u0337e\u0337.\u0337.\u0337.\u0337 \u0337f\u0337o\u0336r"
                    + "\u0336 \u0337n\u0337o\u0336w\u0336.\""
                    + E_RESET);
            LOG.log(System.Logger.Level.ERROR, "");
            LOG.log(System.Logger.Level.ERROR,
                    E_PURPLE + "  FATAL: Mandatory module ''{0}'' failed to start."
                    + E_RESET, subsystem.name());
            LOG.log(System.Logger.Level.ERROR,
                    E_PURPLE + "  Reason: {0}" + E_RESET, failure.getMessage());
            LOG.log(System.Logger.Level.ERROR, "");
            healthMonitor.markKernelState(KernelHealthMonitor.KernelState.FAILED);
            throw new BootstrapException(
                    "Subsystem '" + subsystem.name() + "' failed: "
                    + failure.getMessage(), failure);
        }
    }

    /**
     * Takes the failed subsystem and everything that depends on it out of the boot, and stops them at
     * once, dependents first: nothing else would release what their {@code initialize()} acquired.
     */
    private void dropSubsystemAndTransitiveDependents(String failedSubsystemName) {
        for (Subsystem dropped : removeWithTransitiveDependents(failedSubsystemName).reversed()) {
            if (!dropped.name().equals(failedSubsystemName)) {
                healthMonitor.markDropped(dropped.name());
            }
            stopIfHolding(dropped);
        }
    }

    private List<Subsystem> removeWithTransitiveDependents(String failedSubsystemName) {
        synchronized (orderedSubsystemsLock) {
            Set<String> toRemove = new LinkedHashSet<>();
            Deque<String> frontier = new ArrayDeque<>();
            frontier.add(failedSubsystemName);

            while (!frontier.isEmpty()) {
                String current = frontier.poll();
                if (!toRemove.add(current)) {
                    continue;
                }
                for (Subsystem candidate : orderedSubsystems) {
                    if (candidate.dependsOn().contains(current) && !toRemove.contains(candidate.name())) {
                        frontier.add(candidate.name());
                    }
                }
            }

            List<Subsystem> removed = orderedSubsystems.stream()
                    .filter(subsystem -> toRemove.contains(subsystem.name()))
                    .toList();
            orderedSubsystems.removeAll(removed);
            return removed;
        }
    }

    // =========================================================================
    // Utilities
    // =========================================================================

    private static long elapsedMs(long nanoStart) {
        return (System.nanoTime() - nanoStart) / 1_000_000;
    }

    private static void rethrowIfFatal(Throwable throwable) {
        if (throwable instanceof VirtualMachineError fatal) {
            throw fatal;
        }
    }

    // =========================================================================
    // Builder
    // =========================================================================

    /**
     * Creates a new {@link Builder}.
     *
     * @return a new builder with default settings
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Fluent builder for {@link SubsystemOrchestrator}.
     * Zero external dependencies — pure constructor wiring.
     */
    public static final class Builder {
        private FailurePolicy     failurePolicy = FailurePolicy.FAIL_FAST;
        private BootstrapSelector selector      = BootstrapSelector.all();
        private ClassLoader       classLoader;
        private Duration          initializeDeadline = DEFAULT_INITIALIZE_DEADLINE;

        /**
         * Creates a builder with every setting at its default.
         *
         * <p>Obtain one through {@link SubsystemOrchestrator#builder()} rather than directly; the factory is the
         * documented entry point and this constructor exists only because the class is public.
         */
        public Builder() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        /**
         * Sets the failure policy (default: {@link FailurePolicy#FAIL_FAST}).
         *
         * @param policy failure policy
         * @return this builder
         */
        public Builder failurePolicy(FailurePolicy policy) {
            this.failurePolicy = Objects.requireNonNull(policy);
            return this;
        }

        /**
         * Sets which subsystems to activate (default: {@link BootstrapSelector#all()}).
         * The orchestrator expands the selector to its full transitive closure.
         *
         * @param sel bootstrap selector
         * @return this builder
         */
        public Builder selector(BootstrapSelector sel) {
            this.selector = Objects.requireNonNull(sel);
            return this;
        }

        /**
         * Sets the {@link ClassLoader} for {@link java.util.ServiceLoader} discovery.
         * Defaults to {@code Thread.currentThread().getContextClassLoader()}.
         *
         * @param loaderClass class loader
         * @return this builder
         */
        public Builder classLoader(ClassLoader loaderClass) {
            this.classLoader = loaderClass;
            return this;
        }

        /**
         * Sets how long one subsystem's {@code initialize()} may run before the orchestrator interrupts the
         * booting thread and fails the boot with {@link SubsystemInitDeadlineException} (EX-BOOT-0003).
         * Default: 300 seconds. {@link Duration#ZERO} disables the deadline.
         *
         * <p>Only {@code initialize()} is bounded; {@code start()} and {@code stop()} are not. An
         * {@code initialize()} that ignores interruption still holds the boot until it returns, and the
         * deadline then applies to that return.
         *
         * @param deadline the longest one {@code initialize()} may run; {@link Duration#ZERO} for none
         * @return this builder
         * @throws IllegalArgumentException if {@code deadline} is negative, or positive but shorter than
         *                                   one millisecond
         */
        public Builder initializeDeadline(Duration deadline) {
            this.initializeDeadline = InitDeadlines.requireValidDeadline(deadline);
            return this;
        }

        /**
         * Builds the orchestrator. Does not start or initialize any subsystem.
         *
         * @return a new orchestrator configured from this builder
         */
        public SubsystemOrchestrator build() {
            return new SubsystemOrchestrator(this);
        }
    }

    // =========================================================================
    // BootstrapException
    // =========================================================================

    /**
     * Thrown when bootstrap fails for any reason other than a dependency cycle.
     * Cycles use {@link SubsystemCircularDependencyException} (always FAIL_FAST).
     */
    public static final class BootstrapException extends Exception {

        /**
         * Creates the exception with {@code message} and no cause.
         *
         * @param message failure detail message
         */
        public BootstrapException(String message) {
            super(message);
        }

        /**
         * Creates the exception with {@code message} and the underlying {@code cause}.
         *
         * @param message failure detail message
         * @param cause   the underlying failure
         */
        public BootstrapException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
