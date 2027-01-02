/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.persistence.CommunityAdmissionConfig;
import eu.exeris.kernel.community.persistence.RlsConnectionInterceptor;
import eu.exeris.kernel.core.bootstrap.BootstrapProviderSelector;
import eu.exeris.kernel.core.persistence.PersistenceBootstrap;
import eu.exeris.kernel.core.persistence.TransactionOrchestrator;
import eu.exeris.kernel.core.persistence.TransactionRetryPolicy;
import eu.exeris.kernel.core.telemetry.JfrCommitGate;
import eu.exeris.kernel.core.telemetry.JfrEventCommitter;
import eu.exeris.kernel.spi.bootstrap.BootstrapPhase;
import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionInterceptor;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceProvider;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;

import java.util.Comparator;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Bootstraps the Community persistence engine over a HikariCP-pooled JDBC connection, and publishes
 * the shared {@link PersistenceEngine} other subsystems read through
 * {@link CommunityBootstrapServices}.
 *
 * <p>Next to the engine it binds a {@link TransactionalExecutor} over that engine, so a caller that
 * needs a transaction boundary reads {@link KernelProviders#TRANSACTIONAL_EXECUTOR} rather than
 * constructing its own; the executor's retry policy comes from
 * {@link TransactionRetryPolicy#fromConfig(ConfigProvider)}.
 *
 * <p>Depends on {@code memory} only, and runs in the SERVICES phase. During {@code initialize()} it
 * also resolves {@link CommunityAdmissionConfig#CURRENT} directly from config and separately
 * registers a watch callback that would perform the same resolution — but Community's
 * {@link ConfigProvider#watch} is a no-op that never invokes it, so only Enterprise's
 * live-file-watching override (ADR-035) ever calls back into it — and, when
 * {@code persistence.rlsEnabled} is {@code true}, its default, installs
 * {@link RlsConnectionInterceptor} on every connection the engine hands out. Installing that
 * interceptor refuses a database that cannot hold the session keys ({@code EX-PERS-5001}), and a
 * role that bypasses row-level security ({@code EX-PERS-5009}) unless
 * {@code persistence.rlsAllowBypassRole} is set.
 *
 * <p>{@code start()} installs an off-request-thread {@link JfrEventCommitter} so admission and
 * connection-acquire JFR events commit on a platform thread rather than the virtual thread serving
 * the request (ADR-035, working around a carrier-bound-buffer crash in the JFR path); {@code stop()}
 * clears the commit gate before draining and closing that committer, then clears the shared engine
 * reference from {@link CommunityBootstrapServices} before closing the engine itself.
 */
final class CommunityPersistenceSubsystem extends AbstractCommunitySubsystem {

    private static final long DEFAULT_CONNECTION_TIMEOUT_MS = 250L;  // was 5_000L; fail-fast on pool exhaustion
    private static final long DEFAULT_IDLE_TIMEOUT_MS = 600_000L;
    private static final long DEFAULT_MAX_LIFETIME_MS = 1_800_000L;
    private static final int DEFAULT_MIN_IDLE_CONNECTIONS = 1;
    private static final int DEFAULT_MAX_TENANT_POOLS = 32;

    private PersistenceProvider persistenceProvider;
    private PersistenceEngine persistenceEngine;
    private TransactionalExecutor transactionalExecutor;
    // ADR-035 / VT-JFR safety: commits admission + connection-acquire JFR events off the request
    // virtual thread (JDK 26+35 carrier-bound-buffer crash). Owned here because this subsystem owns
    // the admission path that emits them; lifetime bounded to RUNNING.
    private JfrEventCommitter jfrCommitter;

    @Override
    public String name() {
        return "persistence";
    }

    @Override
    public List<String> dependsOn() {
        return List.of("memory");
    }

    @Override
    public BootstrapPhase phase() {
        return BootstrapPhase.SERVICES;
    }

    @Override
    public void initialize() {
        ConfigProvider configProvider = KernelProviders.CURRENT_CONFIG.get();
        // ADR-035: resolve tunable admission thresholds once at bootstrap, then register a
        // hot-reload watch. Community's watch() is a no-op (startup-only); Enterprise swaps
        // CURRENT atomically on file change via the @Dynamic watcher. The admission controller
        // reads CommunityAdmissionConfig.CURRENT at each decision, so a swap takes effect on
        // the next call with no locks. seal() runs after all initialize() calls (KernelBootstrap),
        // so this registration is always before the registry is sealed.
        CommunityAdmissionConfig.CURRENT = CommunityAdmissionConfig.fromConfigProvider(configProvider);
        configProvider.watch(
                CommunityAdmissionConfig.CONFIG_FILE,
                CommunityAdmissionConfig.KEY_PREFIX,
                _ -> CommunityAdmissionConfig.CURRENT = CommunityAdmissionConfig.fromConfigProvider(configProvider));
        // Resolved before the engine exists: a configuration refusal here must not leave an open
        // pool behind, and stop() never runs for a subsystem whose initialize() threw.
        TransactionRetryPolicy retryPolicy = TransactionRetryPolicy.fromConfig(configProvider);
        persistenceProvider = resolveProvider();
        PersistenceConfig config = CommunityPersistenceConfigResolver.buildPersistenceConfig(
                configProvider,
                DEFAULT_CONNECTION_TIMEOUT_MS,
                DEFAULT_IDLE_TIMEOUT_MS,
                DEFAULT_MAX_LIFETIME_MS,
                DEFAULT_MIN_IDLE_CONNECTIONS,
                DEFAULT_MAX_TENANT_POOLS);
        persistenceEngine = PersistenceBootstrap.load(persistenceProvider, config, interceptors(config));
        transactionalExecutor = new TransactionOrchestrator(persistenceEngine, retryPolicy);
        // Community-internal handoff: subsystems whose initialize() runs in a later phase
        // (e.g. flow during RUNTIME) cannot yet see PERSISTENCE_ENGINE via ScopedValue.
        // The bootstrap-services registry bridges that gap without exposing internals
        // across the SPI boundary. See ADR-022 §4 and CommunityBootstrapServices Javadoc.
        CommunityBootstrapServices.setSharedPersistenceEngine(persistenceEngine);
    }

    @Override
    public void start() {
        // No driver warm-up here: this module declares no JFR event class for the persistence
        // subsystem, so CommunityJfrEventCatalogue has no "persistence" group and a warmHotPath call
        // would resolve to an empty list on every boot. The Core persistence events — including
        // JfrCommitDropEvent, which the committer installed below can produce — are warmed by the
        // orchestrator, behind isRunning().
        // Install the off-thread JFR committer before marking running, so the first admission
        // decision already routes its commit onto the platform thread.
        jfrCommitter = JfrEventCommitter.start();
        JfrCommitGate.install(jfrCommitter);
        markRunning(persistenceEngine != null);
    }

    @Override
    public void stop() {
        markRunning(false);
        // Clear the gate first (no new events enqueue), then drain in-flight on the platform thread.
        JfrCommitGate.clear();
        if (jfrCommitter != null) {
            jfrCommitter.close();
        }
        CommunityBootstrapServices.clearSharedPersistenceEngine();
        if (persistenceEngine != null) {
            persistenceEngine.close();
        }
    }

    @Override
    public UnaryOperator<ScopedValue.Carrier> providerBindings() {
        if (persistenceProvider == null || persistenceEngine == null || transactionalExecutor == null) {
            return defaultProviderBindings();
        }
        return CommunityCarrierBindings.operator(
                CommunityCarrierBindings.binding(KernelProviders.PERSISTENCE_PROVIDER, persistenceProvider),
                CommunityCarrierBindings.binding(KernelProviders.PERSISTENCE_ENGINE, persistenceEngine),
                CommunityCarrierBindings.binding(KernelProviders.TRANSACTIONAL_EXECUTOR, transactionalExecutor)
        );
    }

    private static PersistenceProvider resolveProvider() {
        return BootstrapProviderSelector.loadHighestPriority(
                        PersistenceProvider.class, Comparator.comparingInt(PersistenceProvider::priority))
                .orElseThrow(() -> PersistenceProviderException
                        .noProviderAvailable("No PersistenceProvider found on classpath"));
    }

    private static List<ConnectionInterceptor> interceptors(PersistenceConfig config) {
        if (config.rlsEnabled()) {
            return List.of(RlsConnectionInterceptor.INSTANCE);
        }
        return List.of();
    }
}