/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;
import eu.exeris.kernel.community.persistence.jdbc.JdbcPersistenceConnection;
import eu.exeris.kernel.core.persistence.PersistenceEngineBootstrapEvent;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.ConnectionInterceptor;
import eu.exeris.kernel.spi.persistence.EngineStats;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceHealthStatus;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Community: JDBC-based {@link PersistenceEngine} backed by HikariCP connection pool.
 *
 * <h2>Architecture</h2>
 * <pre>
 *  CommunityPersistenceEngine
 *      ├── HikariDataSource (shared pool)
 *      ├── Map&lt;tenantKey, HikariDataSource&gt; (per-tenant pools, lazy)
 *      ├── List&lt;ConnectionInterceptor&gt; (RLS / schema injectors)
 *      └── JdbcPersistenceConnection → JdbcPersistenceStatement
 *                                    → JdbcQueryResult → JdbcRowCursor
 * </pre>
 *
 * <h2>Memory</h2>
 * <p>Uses temporary JDBC connections backed by HikariCP's default heap-based pool.
 * No {@code GlobalMemoryArbiter} claims — Community tier only.
 *
 * @since 0.5
 */
// Cohesion: migration bootstrap and pool warm-up live in dedicated helpers
// (CommunityPersistenceMigrationRunner, CommunityPersistencePoolWarmup). The remaining
// cyclomatic complexity is dominated by the per-request connection-acquisition decision
// tree (request-scope vs physical, tenant pool selection, interceptor chain).
//
// Residual GodClass / TooManyMethods suppressions reflect the central role the engine
// plays in the SPI integration surface — it is the single class that has to thread
// the request-scope session-box, the per-tenant pool registry, the interceptor chain,
// and the admission controller through one PersistenceEngine façade. Further
// decomposition (lifecycle vs. acquisition vs. admission) is the candidate if the
// WMC / method count stays above the gate threshold. PMD.CouplingBetweenObjects is the same
// façade role seen as imports: each PersistenceEngine member brings its SPI type with it.
@SuppressWarnings({"PMD.CouplingBetweenObjects", "PMD.CyclomaticComplexity", "PMD.GodClass",
        "PMD.TooManyMethods"})
final class CommunityPersistenceEngine
        implements PersistenceEngine, PhysicalConnectionSource, KernelConnectionSource {

    /**
     * The migrations run at bootstrap, in order. Hand-maintained rather than discovered: adding a file
     * under {@code db/migration/} does nothing until it is listed here, which is a quiet failure mode —
     * {@code CommunityPersistenceEngineMigrationTest} compares this list against the directory so an
     * unregistered file fails the default build instead of a tagged gate.
     */
    /* default */ static final List<String> MIGRATION_RESOURCES = List.of(
            "db/migration/V0.5.0__create_outbox.sql",
            "db/migration/V0.7.0__create_saga_state.sql",
            "db/migration/V0.10.0__create_event_log.sql",
            "db/migration/V0.11.0__add_saga_step_name.sql",
            "db/migration/V0.11.1__add_saga_definition_version.sql",
            "db/migration/V0.11.2__add_saga_compensation_step_names.sql",
            "db/migration/V0.13.0__add_event_isolation_ordinal.sql",
            "db/migration/V1.0.0__add_saga_durability.sql"
    );

    private static final String ENGINE_CLOSED_MESSAGE = "CommunityPersistenceEngine is closed";
    private static final long MIN_CONNECTION_TIMEOUT_MS = 250L;
    private static final Runnable NOOP_ON_CLOSE = () -> { };
    private static final String NO_ISOLATION_KEY = "[none]";
    private static final String REQUIRED_INTERCEPTOR = "RlsConnectionInterceptor";
    private static final String SCHEMA_REQUIRES_RLS =
            "SEPARATED_SCHEMA strategy requires persistence.rlsEnabled=true: search_path is set only under it";
    private static final String SCHEMA_REQUIRES_INTERCEPTOR =
            "RLS enabled but no ConnectionInterceptor is registered for SEPARATED_SCHEMA strategy";
    private static final String SHARED_REQUIRES_INTERCEPTOR =
            "RLS enabled but no ConnectionInterceptor is registered for SHARED strategy";
    private static final String RUN_MIGRATIONS_KEY = "run.migrations";
    private static final String ALLOW_BYPASS_ROLE_KEY = "rls.allowBypassRole";

    private final PersistenceConfig config;
    private final HikariDataSource sharedPool;
    private final CommunityHikariSupport sharedHikari;
    private final Object lifecycleLock = new Object();
    private final CommunityTenantPoolRegistry poolRegistry;
    private final List<ConnectionInterceptor> interceptors;
    private final AtomicReference<List<ConnectionInterceptor>> interceptorSnapshot;
    private final AtomicBoolean firstConnectionOpened = new AtomicBoolean(false);
    private final AtomicBoolean rlsRoleCheckArmed = new AtomicBoolean(false);
    private final boolean allowBypassRole;
    private final CommunityPersistenceAdmissionController admissionController =
            new CommunityPersistenceAdmissionController();
    private volatile boolean closed;

    /* default */ CommunityPersistenceEngine(PersistenceConfig config) {
        validateRuntimeConfig(config);
        this.config = config;
        this.sharedPool = CommunityHikariSupport.buildPool(config, null);
        this.sharedHikari = CommunityHikariSupport.with(sharedPool);
        this.allowBypassRole = Boolean.parseBoolean(config.properties().getOrDefault(ALLOW_BYPASS_ROLE_KEY, "false"));
        this.poolRegistry = new CommunityTenantPoolRegistry(
            CommunityPersistenceConstants.PROVIDER_ID,
            config,
            lifecycleLock,
            sharedPool,
            rlsRoleCheckArmed::get,
            allowBypassRole);
        this.interceptors = new ArrayList<>(2);
        this.interceptorSnapshot = new AtomicReference<>(List.of());
        this.closed = false;

        // JFR-First: emit bootstrap event so SRE tooling can verify clean startup
        PersistenceEngineBootstrapEvent.emit(
                CommunityPersistenceConstants.PROVIDER_ID,
                "ExerisCommunity/JDBC+HikariCP",
                config.maxPoolSize(),
                config.rlsEnabled(),
                config.perTenantPooling(),
                config.useTls(),
                "BlockingTCP"
        );

        CommunityPersistenceMigrationRunner.runIfEnabled(
                Boolean.parseBoolean(config.properties().getOrDefault(RUN_MIGRATIONS_KEY, "false")),
                sharedPool,
                MIGRATION_RESOURCES,
                CommunityPersistenceConstants.PROVIDER_ID,
                config.connectionUrl());
        CommunityPersistencePoolWarmup.prewarm(sharedPool, config);
    }

    // =========================================================================
    // PersistenceEngine
    // =========================================================================

    /**
     * Opens a connection under the ambient {@link StorageContext}.
     *
     * <p>Delegates to the context overload rather than keying the request session {@code "shared"}
     * on its own. Two overloads deriving the session's scope key from different sources is what
     * produced {@code BYPASS_SCOPE_MISMATCH} on every request that touched both - a Saga touches
     * both by construction, since the snapshot store, the outbox adapter and the event log all
     * arrive here while repositories arrive through the context overload. The bypass was not a
     * neutral fallback: it returned a pooled connection with no {@link ConnectionInterceptor} run
     * on it, and because RlsConnectionInterceptor publishes its keys session-scoped, that
     * connection still carried the previous borrower's tenant. Deriving both keys from one source
     * removes the mismatch and the un-intercepted acquire together.
     *
     * <p>Outside a request scope this is unchanged: {@code storageContextOrSystem()} yields
     * {@code GLOBAL}, whose tenant key is {@code "shared"} and whose pool is the shared one.
     */
    @Override
    public PersistenceConnection openConnection() {
        return openConnection(KernelProviders.storageContextOrSystem());
    }

    @Override
    public PersistenceConnection openPhysical() {
        return openPhysicalConnection();
    }

    @Override
    public PersistenceConnection openKernelConnection() {
        if (closed) {
            throw new IllegalStateException(ENGINE_CLOSED_MESSAGE);
        }
        return openPhysicalConnection(ImmutableStorageContext.GLOBAL,
                CommunityPersistenceConstants.SHARED_TENANT, interceptorSnapshot.get());
    }

    @Override
    public void requireAmbientContextServable() {
        StorageContext ambient = KernelProviders.storageContextOrSystem();
        if (ambient.strategy() == StorageContext.IsolationStrategy.SEPARATED_SCHEMA) {
            ensureIsolationEnforceable(ambient, interceptorSnapshot.get());
        }
    }

    /* default */ PersistenceConnection openPhysicalConnection() {
        if (closed) {
            throw new IllegalStateException(ENGINE_CLOSED_MESSAGE);
        }
        firstConnectionOpened.set(true);
        try {
            return sharedHikari.acquireConnection(
                    CommunityPersistenceConstants.PROVIDER_ID,
                    CommunityPersistenceConstants.SHARED_TENANT,
                    NOOP_ON_CLOSE);
        } catch (HikariPool.PoolInitializationException | SQLException cause) {
            if (closed) {
                throw new IllegalStateException(ENGINE_CLOSED_MESSAGE, cause);
            }
            throw sharedHikari.translateAcquireFailure(
                    cause,
                    CommunityPersistenceConstants.PROVIDER_ID,
                    config.connectionTimeoutMs());
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>A {@code SEPARATED_SCHEMA} context requires {@code persistence.rlsEnabled=true} and a
     * registered {@link ConnectionInterceptor}; under the same key, so does a {@code SHARED} context
     * with an isolation key. A context that misses its requirement is refused with
     * {@code EX-PERS-5006} before any pool or request session is consulted.
     */
    @Override
    public PersistenceConnection openConnection(StorageContext storageContext) {
        if (closed) {
            throw new IllegalStateException(ENGINE_CLOSED_MESSAGE);
        }
        String tenantKey = selectTenantKey(storageContext);
        ensureIsolationEnforceable(storageContext, interceptorSnapshot.get());
        // Set after the check: a refused open hands out nothing, so the missing interceptor can still
        // be registered. The list the open runs is read after the flag, so it is not older than it.
        firstConnectionOpened.set(true);
        List<ConnectionInterceptor> snapshot = interceptorSnapshot.get();

        PersistenceSessionBox requestBox = PersistenceSessionBox.currentOrNull();
        if (requestBox != null && requestBox.belongsTo(this)) {
            RequestPersistenceSession requestSession = requestBox.getOrAcquireIfScopeMatches(
                    tenantKey,
                    storageContext,
                    () -> openPhysicalConnection(storageContext, tenantKey, snapshot));
            if (requestSession != null) {
                return requestBox.requestScopedConnection(requestSession);
            }
        }

        return openPhysicalConnection(storageContext, tenantKey, snapshot);
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@code PINNED} while a request session of this engine is bound and either holds no
     * connection yet or holds one under the context's scope key. {@code INDEPENDENT} with no
     * session bound, with another engine's, or under another scope key. {@code UNKNOWN} where the
     * open would fail: a closed engine, a released request session, a {@code DEDICATED} context
     * naming no configured datasource, or a context {@link #openConnection(StorageContext)} refuses
     * for want of {@code persistence.rlsEnabled} or of a registered interceptor.
     */
    @Override
    public ConnectionAffinity connectionAffinity(StorageContext storageContext) {
        Objects.requireNonNull(storageContext, "storageContext must not be null");
        if (closed || storageContext.strategy() == StorageContext.IsolationStrategy.DEDICATED
                && storageContext.dataSourceKey().filter(config.dedicatedDataSources()::containsKey).isEmpty()) {
            return ConnectionAffinity.UNKNOWN;
        }
        if (unmetRequirement(storageContext, interceptorSnapshot.get()) != null) {
            return ConnectionAffinity.UNKNOWN;
        }
        PersistenceSessionBox requestBox = PersistenceSessionBox.currentOrNull();
        if (requestBox == null || !requestBox.belongsTo(this)) {
            return ConnectionAffinity.INDEPENDENT;
        }
        if (requestBox.isReleased()) {
            return ConnectionAffinity.UNKNOWN;
        }
        return requestBox.wouldServe(selectTenantKey(storageContext))
                ? ConnectionAffinity.PINNED
                : ConnectionAffinity.INDEPENDENT;
    }

    private JdbcPersistenceConnection openPhysicalConnection(StorageContext storageContext,
                                                             String tenantKey,
                                                             List<ConnectionInterceptor> snapshot) {
        CommunityHikariSupport tenantHikari = null;
        try {
            tenantHikari = CommunityHikariSupport.with(resolvePoolForTenant(tenantKey));
            JdbcPersistenceConnection conn =
                    tenantHikari.acquireConnection(CommunityPersistenceConstants.PROVIDER_ID, tenantKey, NOOP_ON_CLOSE);
            applyConnectionInterceptors(tenantHikari, conn, storageContext, snapshot);
            return conn;
        } catch (HikariPool.PoolInitializationException | SQLException cause) {
            if (closed) {
                throw new IllegalStateException(ENGINE_CLOSED_MESSAGE, cause);
            }
            CommunityHikariSupport hikari =
                    tenantHikari != null ? tenantHikari : CommunityHikariSupport.with(sharedPool);
            throw hikari.translateAcquireFailure(
                    cause,
                    CommunityPersistenceConstants.PROVIDER_ID,
                    config.connectionTimeoutMs());
        }
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void applyConnectionInterceptors(CommunityHikariSupport tenantHikari,
                                             JdbcPersistenceConnection conn,
                                             StorageContext storageContext,
                                             List<ConnectionInterceptor> snapshot) {
        for (ConnectionInterceptor interceptor : snapshot) {
            try {
                interceptor.onConnectionAcquired(conn, storageContext);
            } catch (PersistenceProviderException ppe) {
                discardAfterInterceptorFailure(tenantHikari, conn);
                throw ppe;
            } catch (RuntimeException ex) {
                discardAfterInterceptorFailure(tenantHikari, conn);
                throw PersistenceProviderException.interceptorInitFailed(
                        interceptor.getClass().getSimpleName(),
                        storageContext.isolationKey().orElse(NO_ISOLATION_KEY),
                        ex);
            }
        }
    }

    @Override
    public PersistenceHealthStatus healthCheckDetailed() {
        synchronized (lifecycleLock) {
            ensureOpenUnderLock();
        }
        long start = System.nanoTime();
        try (Connection conn = sharedPool.getConnection()) {
            boolean valid = conn.isValid(2);
            long latency = System.nanoTime() - start;
            return valid ? PersistenceHealthStatus.ok(latency)
                         : PersistenceHealthStatus.failed("JDBC isValid() returned false");
        } catch (SQLException sqlEx) {
            return PersistenceHealthStatus.failed(sqlEx);
        }
    }

    @Override
    public EngineStats stats() {
        return sharedHikari.toEngineStats(config.maxPoolSize(), poolRegistry.tenantPoolCount());
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>v1 limitation:</b> saturation is assessed against the shared pool only.
     * Dedicated-datasource pool saturation is not checked here; a request backed
     * exclusively by a DEDICATED pool may be admitted even if that pool is fully
     * saturated.
     */
    @Override
    public boolean canServiceRequest() {
        if (closed) {
            return canServiceRequest(new CommunityHikariSupport.AdmissionSnapshot(0, 0, 0, 0));
        }

        CommunityHikariSupport.AdmissionSnapshot snapshot =
                sharedHikari.admissionSnapshot(config.maxPoolSize());
        return canServiceRequest(snapshot);
    }

    /* default */ boolean canServiceRequest(CommunityHikariSupport.AdmissionSnapshot snapshot) {
        return admissionController.canServiceRequest(snapshot, closed, CommunityAdmissionConfig.CURRENT);
    }

    /* default */ String decisionReason(CommunityHikariSupport.AdmissionSnapshot snapshot) {
        return admissionController.decisionReason(snapshot, closed, CommunityAdmissionConfig.CURRENT);
    }

    @Override
    public void close() {
        CommunityTenantPoolRegistry.PoolShutdownPlan shutdownPlan = preparePoolShutdown();
        if (shutdownPlan == null) {
            return;
        }
        poolRegistry.close(shutdownPlan);
        closeSharedPoolSafely();
    }

    private CommunityTenantPoolRegistry.PoolShutdownPlan preparePoolShutdown() {
        synchronized (lifecycleLock) {
            if (closed) {
                return null;
            }
            closed = true;
            return poolRegistry.prepareShutdownPlan();
        }
    }

    private void closeSharedPoolSafely() {
        if (!sharedPool.isClosed()) {
            sharedPool.close();
        }
    }

    // =========================================================================
    // Package-private — interceptor registration (called by bootstrap / TCK)
    // =========================================================================

    /**
     * {@inheritDoc}
     *
     * <p>Registering the row-level-security interceptor probes the role behind the shared pool
     * first, and refuses with {@code EX-PERS-5009} when it bypasses row-level security unless
     * {@code persistence.rlsAllowBypassRole} is set. With {@code persistence.rlsEnabled} it also
     * refuses, with {@code EX-PERS-5001}, a database that cannot hold the session keys. Migrations
     * and pool warm-up have already run as that role by then; the kernel's own tables carry no
     * policy. A direct caller owns the engine and closes it after a refusal; the bootstrap path
     * closes it itself.
     */
    @Override
    public void registerInterceptor(ConnectionInterceptor interceptor) {
        Objects.requireNonNull(interceptor, "interceptor must not be null");
        boolean rls = interceptor instanceof RlsConnectionInterceptor;
        if (rls) {
            // Outside the monitor: the probe is database I/O. Not guarded by a once-flag, so a caller
            // that retries after a refusal is checked again instead of slipping through.
            verifySharedRoleDoesNotBypassRls();
        }
        synchronized (lifecycleLock) {
            ensureOpenUnderLock();
            if (firstConnectionOpened.get()) {
                throw new IllegalStateException(
                        "Interceptors must be registered before the first connection is opened");
            }
            interceptors.add(interceptor);
            interceptorSnapshot.set(List.copyOf(interceptors));
            if (rls) {
                rlsRoleCheckArmed.set(true);
            }
        }
    }

    private void verifySharedRoleDoesNotBypassRls() {
        ensureOpenUnderLock();
        // Taken from the pool directly: this must not count as the first connection, which would make
        // the interceptor registration that follows illegal.
        if (config.rlsEnabled()) {
            RlsRoleCheck.requireSessionKeys(
                    sharedPool, CommunityPersistenceConstants.PROVIDER_ID, config.connectionUrl());
        }
        RlsRoleCheck.verifyPool(
                sharedPool, allowBypassRole, CommunityPersistenceConstants.PROVIDER_ID, config.connectionUrl());
    }

    // =========================================================================
    // Internal helpers
    // =========================================================================

    private HikariDataSource resolvePoolForTenant(String tenantKey) {
        return poolRegistry.resolvePoolForTenant(
                tenantKey,
                this::ensureOpenUnderLock,
                () -> closed,
                this::computeActiveConnections);
    }

    private String selectTenantKey(StorageContext storageContext) {
        return switch (storageContext.strategy()) {
            case DEDICATED -> {
                String dataSourceKey = storageContext.dataSourceKey()
                        .orElseThrow(() -> PersistenceProviderException.dedicatedDatasourceNotFound(
                                CommunityPersistenceConstants.PROVIDER_ID, NO_ISOLATION_KEY));
                if (!config.dedicatedDataSources().containsKey(dataSourceKey)) {
                    throw PersistenceProviderException.dedicatedDatasourceNotFound(
                            CommunityPersistenceConstants.PROVIDER_ID, dataSourceKey);
                }
                yield CommunityPersistenceConstants.DEDICATED_KEY_PREFIX + dataSourceKey;
            }
            case SEPARATED_SCHEMA -> storageContext.schemaName()
                    .orElseGet(() -> storageContext.isolationKey()
                        .orElse(CommunityPersistenceConstants.SHARED_TENANT));
                case SHARED           -> storageContext.isolationKey()
                    .orElse(CommunityPersistenceConstants.SHARED_TENANT);
        };
    }

    private void ensureOpenUnderLock() {
        if (closed) {
            throw new IllegalStateException(ENGINE_CLOSED_MESSAGE);
        }
    }

    private void ensureIsolationEnforceable(StorageContext storageContext,
                                            List<ConnectionInterceptor> snapshot) {
        String unmet = unmetRequirement(storageContext, snapshot);
        if (unmet != null) {
            throw PersistenceProviderException.interceptorInitFailed(
                    REQUIRED_INTERCEPTOR,
                    storageContext.isolationKey().orElse(NO_ISOLATION_KEY),
                    new IllegalStateException(unmet));
        }
    }

    /**
     * What this engine lacks to apply the context's isolation, or {@code null} when nothing.
     *
     * <p>Only the interceptor sets {@code search_path}, so without it a {@code SEPARATED_SCHEMA}
     * request resolves names in the default schema. The configuration key is the rule for that
     * strategy: an interceptor registered by hand does not stand in for it.
     */
    private String unmetRequirement(StorageContext storageContext, List<ConnectionInterceptor> snapshot) {
        return switch (storageContext.strategy()) {
            case SEPARATED_SCHEMA -> {
                if (!config.rlsEnabled()) {
                    yield SCHEMA_REQUIRES_RLS;
                }
                yield snapshot.isEmpty() ? SCHEMA_REQUIRES_INTERCEPTOR : null;
            }
            case SHARED -> config.rlsEnabled() && snapshot.isEmpty()
                    && storageContext.isolationKey().filter(key -> !key.isBlank()).isPresent()
                    ? SHARED_REQUIRES_INTERCEPTOR
                    : null;
            case DEDICATED -> null;
        };
    }

    private static void discardAfterInterceptorFailure(CommunityHikariSupport tenantHikari,
                                                       JdbcPersistenceConnection conn) {
        tenantHikari.discardConnection(conn);
    }

    private static void validateRuntimeConfig(PersistenceConfig config) {
        if (config.perTenantPooling() && config.maxTenantPools() < 1) {
            throw new IllegalArgumentException(
                    "Invalid persistence config: perTenantPooling=true requires maxTenantPools>=1, got maxTenantPools="
                            + config.maxTenantPools() + ", maxPoolSize=" + config.maxPoolSize());
        }
        if (config.connectionTimeoutMs() < MIN_CONNECTION_TIMEOUT_MS) {
            throw new IllegalArgumentException(
                "Invalid persistence config: connectionTimeoutMs must be >= 250ms for Hikari, "
                    + "got connectionTimeoutMs="
                            + config.connectionTimeoutMs() + ", maxPoolSize=" + config.maxPoolSize());
        }
    }

    private int computeActiveConnections() {
        return poolRegistry.computeActiveConnections();
    }
}

