/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import eu.exeris.kernel.community.persistence.jdbc.JdbcPersistenceConnection;
import eu.exeris.kernel.core.persistence.ConnectionAcquireEvent;
import eu.exeris.kernel.core.persistence.ConnectionHoldEvent;
import eu.exeris.kernel.core.persistence.PersistenceErrorTranslator;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.EngineStats;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Community's HikariCP integration surface: pool construction, connection acquisition with
 * acquire/hold telemetry, admission and engine-stats snapshots, and discard-on-eviction.
 *
 * <p>An instance wraps exactly one {@link HikariDataSource} — the shared pool, one tenant pool,
 * or one dedicated pool — so every acquisition-time decision this class makes (telemetry
 * sampling, failure translation) is scoped to the pool it actually ran against.
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.CyclomaticComplexity"})
final class CommunityHikariSupport {

    /** Bound only for the synchronous close inside {@link #discardConnection}; see there for why. */
    private static final ScopedValue<Boolean> DISCARDING = ScopedValue.newInstance();

    private static final String LOGIN_TIMEOUT = "loginTimeout";
    private static final Pattern URL_LOGIN_TIMEOUT = Pattern.compile("[?&]loginTimeout=([^&]*)");
    private static final Duration LONGEST_LOGIN_TIMEOUT = Duration.ofDays(365);

    private final HikariDataSource pool;

    private CommunityHikariSupport(HikariDataSource pool) {
        this.pool = pool;
    }

    /* default */ static CommunityHikariSupport with(HikariDataSource pool) {
        return new CommunityHikariSupport(pool);
    }

    /* default */ static boolean hasNoActiveConnections(HikariDataSource pool) {
        return with(pool).hasNoActiveConnections();
    }

    /* default */ static int activeConnections(HikariDataSource pool) {
        return with(pool).activeConnections();
    }

    /**
     * Resolves the minimumIdle setting for a Hikari pool.
     *
     * <p>Shared pool ({@code tenantKey == null}) uses {@link PersistenceConfig#minIdleConnections()}.
     * Per-tenant pools read {@code persistence.minPoolSizePerTenant} from config properties
     * (default {@code 0}); invalid or negative values are clamped to 0.
     */
    /* default */ static int resolveMinIdle(PersistenceConfig config, String tenantKey) {
        if (tenantKey == null) {
            return config.minIdleConnections();
        }
        String minPerTenantStr = config.properties()
                .getOrDefault("persistence.minPoolSizePerTenant", "0");
        try {
            return Math.max(0, Integer.parseInt(minPerTenantStr));
        } catch (NumberFormatException _) {
            return 0;
        }
    }

    /** Builds the shared pool ({@code tenantKey == null}) or a tenant's pool. */
    /* default */ static HikariDataSource buildPool(PersistenceConfig config, String tenantKey) {
        String poolName = tenantKey == null
                ? "exeris-community-shared"
                : "exeris-community-tenant-" + tenantKey;
        return new HikariDataSource(hikariConfig(config, poolName, resolveMinIdle(config, tenantKey)));
    }

    /**
     * Builds the pool of a dedicated datasource, sized by that datasource's own configuration.
     *
     * <p>A PostgreSQL datasource whose properties set no {@code loginTimeout} gets
     * {@code loginTimeoutSeconds}, since the driver's own default waits without limit for a server
     * that accepts a connection and says nothing. A {@code loginTimeout} in the URL wins over either.
     * Other drivers are given no setting they may not know.
     */
    /* default */ static HikariDataSource buildDedicatedPool(PersistenceConfig config, String dataSourceKey,
                                                             int loginTimeoutSeconds) {
        HikariConfig hikariConfig = hikariConfig(
                config, "exeris-community-dedicated-" + dataSourceKey, config.minIdleConnections());
        if (isPostgreSql(config.connectionUrl()) && !config.properties().containsKey(LOGIN_TIMEOUT)) {
            hikariConfig.addDataSourceProperty(LOGIN_TIMEOUT, Integer.toString(loginTimeoutSeconds));
        }
        return new HikariDataSource(hikariConfig);
    }

    /**
     * The login limit in force for a dedicated datasource: the {@code loginTimeout} of a PostgreSQL
     * URL, else that of its properties, else {@code defaultSeconds}. A value that states no limit
     * counts as none stated, and a longer one than {@link #LONGEST_LOGIN_TIMEOUT} counts as that, so
     * what is derived from the result stays finite and fits in nanoseconds.
     */
    /* default */ static Duration loginTimeout(PersistenceConfig config, int defaultSeconds) {
        String stated = null;
        if (isPostgreSql(config.connectionUrl())) {
            stated = config.properties().get(LOGIN_TIMEOUT);
            Matcher inUrl = URL_LOGIN_TIMEOUT.matcher(config.connectionUrl());
            while (inUrl.find()) {
                stated = inUrl.group(1);
            }
        }
        if (stated != null) {
            try {
                long millis = Math.min((long) (Float.parseFloat(stated) * 1000), LONGEST_LOGIN_TIMEOUT.toMillis());
                if (millis > 0) {
                    return Duration.ofMillis(millis);
                }
            } catch (NumberFormatException _) {
                // the driver ignores it as well
            }
        }
        return Duration.ofSeconds(defaultSeconds);
    }

    private static HikariConfig hikariConfig(PersistenceConfig config, String poolName, int minIdle) {
        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(config.connectionUrl());
        hikariConfig.setUsername(config.username());
        hikariConfig.setPassword(config.password());
        hikariConfig.setMaximumPoolSize(config.maxPoolSize());
        hikariConfig.setMinimumIdle(minIdle);
        
        hikariConfig.setConnectionTimeout(config.connectionTimeoutMs());
        hikariConfig.setIdleTimeout(config.idleTimeoutMs());
        hikariConfig.setMaxLifetime(config.maxLifetimeMs());
        hikariConfig.setKeepaliveTime(30_000L);
        hikariConfig.setValidationTimeout(5_000L);
        hikariConfig.setAutoCommit(false);
        hikariConfig.setPoolName(poolName);
        hikariConfig.setRegisterMbeans(false);
        applyDataSourceProperties(hikariConfig, config);
        return hikariConfig;
    }

    /* default */ static void applyDataSourceProperties(HikariConfig hikariConfig, PersistenceConfig config) {
        Map<String, String> properties = new LinkedHashMap<>(config.properties());
        if (config.useTls() && !CommunityHikariUtils.containsKeyIgnoreCase(properties, "ssl")
                && !CommunityHikariUtils.containsKeyIgnoreCase(properties, "sslmode")) {
            properties.put("ssl", "true");
            properties.put("sslmode", "require");
        }
        if (isPostgreSql(config.connectionUrl())
                && !CommunityHikariUtils.containsKeyIgnoreCase(properties, "defaultRowFetchSize")) {
            properties.put("defaultRowFetchSize", "50");
        }
        // DOC-090: JDBC driver-side prepared-statement cache. Required for
        // JdbcFlowSnapshotStore + outbox + RLS-interceptor paths to amortise SQL parse cost
        // across the two-step OCC UPDATE-then-INSERT pattern. The first-writer's UPDATE_OCC
        // and INSERT statements are re-prepared every save without the cache; PostgreSQL also
        // promotes cached statements to server-side prepared form (saving a parse round trip
        // per save). Defaults match the Spring Boot reference set (size=250, sqlLimit=2048)
        // and stay overridable via PersistenceConfig.properties() — operators can dial them
        // down for memory-constrained deployments without removing the requirement.
        if (!CommunityHikariUtils.containsKeyIgnoreCase(properties, "cachePrepStmts")) {
            properties.put("cachePrepStmts", "true");
        }
        if (!CommunityHikariUtils.containsKeyIgnoreCase(properties, "prepStmtCacheSize")) {
            properties.put("prepStmtCacheSize", "250");
        }
        if (!CommunityHikariUtils.containsKeyIgnoreCase(properties, "prepStmtCacheSqlLimit")) {
            properties.put("prepStmtCacheSqlLimit", "2048");
        }
        properties.forEach(hikariConfig::addDataSourceProperty);
    }

    private static boolean isPostgreSql(String connectionUrl) {
        return connectionUrl != null
                && connectionUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:");
    }

    /* default */ JdbcPersistenceConnection acquireConnection(
            String providerId,
            String tenantKey,
            Runnable onClose
    ) throws SQLException {
        Objects.requireNonNull(onClose, "onClose must not be null");
        long startNs = System.nanoTime();
        boolean success = false;
        // Both discriminators are sampled HERE, at acquire, not at release. A request session is a
        // ScopedValue and the release can happen on a different thread than the acquire, so reading
        // either at release would answer a question about the returning thread rather than about the
        // hold. See ConnectionHoldEvent on why withinRequestScope is not an ownership claim.
        boolean withinRequestScope = PersistenceSessionBox.currentOrNull() != null;
        boolean onVirtualThread = Thread.currentThread().isVirtual();
        // The checkout below can park (and unmount) a virtual thread. The JFR event is
        // committed single-phase after it returns — never held across the unmount — to
        // avoid a carrier-bound EventWriter flushing a stale buffer. See ConnectionAcquireEvent.
        try (ConnectionLease lease = ConnectionLease.open(pool)) {
            long acquiredAtNs = System.nanoTime();
            // Wrapping onClose rather than widening the signature: JdbcPersistenceConnection.close()
            // runs it in a finally, so every close path is covered — including the rollback-and-close
            // one — and the two call sites in CommunityPersistenceEngine stay untouched.
            JdbcPersistenceConnection connection = lease.transferToJdbc(() -> {
                ConnectionHoldEvent.commitHold(providerId, tenantKey, withinRequestScope,
                        onVirtualThread, DISCARDING.orElse(Boolean.FALSE), acquiredAtNs);
                onClose.run();
            });
            success = true;
            return connection;
        } finally {
            ConnectionAcquireEvent.commitAcquire(providerId, tenantKey, success, startNs);
        }
    }

    /* default */ void discardConnection(JdbcPersistenceConnection connection) {
        Objects.requireNonNull(connection, "connection must not be null");
        // An eviction reaches the same close() as a healthy return, and the onClose captured at
        // acquire cannot see which one it is. The reason is bound for the synchronous close below
        // rather than threaded through JdbcPersistenceConnection, because the close is on this
        // thread inside this scope and nothing else needs to know. ScopedValue, not a field on the
        // connection: no per-connection state to reset, and nothing to leak if evictConnection throws.
        ScopedValue.where(DISCARDING, Boolean.TRUE).run(() -> {
            try (connection) {
                pool.evictConnection(connection.rawJdbcConnection());
            } catch (IllegalArgumentException | IllegalStateException _) {
                // best-effort: connection already detached or pool is shutting down
            }
        });
    }

    private static final class ConnectionLease implements AutoCloseable {
        private final Connection connection;
        private boolean transferred;

        private ConnectionLease(Connection connection) {
            this.connection = connection;
            this.transferred = false;
        }

        private static ConnectionLease open(HikariDataSource pool) throws SQLException {
            return new ConnectionLease(pool.getConnection());
        }

        private JdbcPersistenceConnection transferToJdbc(Runnable onClose) {
            transferred = true;
            return new JdbcPersistenceConnection(connection, onClose);
        }

        @Override
        public void close() throws SQLException {
            if (!transferred) {
                connection.close();
            }
        }
    }

    /* default */ EngineStats toEngineStats(int maxPoolSize, int tenantPoolCount) {
        HikariPoolMXBean poolMxBean = mxBean();
        if (poolMxBean == null) {
            return EngineStats.empty();
        }
        return new EngineStats(
                poolMxBean.getActiveConnections(),
                poolMxBean.getIdleConnections(),
                maxPoolSize,
                poolMxBean.getThreadsAwaitingConnection(),
                0L,
                0L,
                0L,
                tenantPoolCount
        );
    }

    /* default */ AdmissionSnapshot admissionSnapshot(int maxPoolSize) {
        HikariPoolMXBean poolMxBean = mxBean();
        if (poolMxBean == null) {
            return new AdmissionSnapshot(0, 0, 0, maxPoolSize);
        }
        return new AdmissionSnapshot(
                poolMxBean.getActiveConnections(),
                poolMxBean.getIdleConnections(),
                poolMxBean.getThreadsAwaitingConnection(),
                maxPoolSize
        );
    }

    /* default */ PersistenceProviderException translateAcquireFailure
                (Throwable failure, String providerId, long timeoutMs) {
        SQLException sqlException = CommunityHikariUtils.findSqlException(failure);
        if (sqlException != null && CommunityHikariUtils.hasSqlState(sqlException)) {
            return PersistenceErrorTranslator.translate(sqlException.getSQLState(), sqlException.getMessage(), 
                sqlException);
        }
        return PersistenceProviderException.connectionExhausted(providerId, timeoutMs, activeConnections());
    }

    private int activeConnections() {
        HikariPoolMXBean poolMxBean = mxBean();
        return poolMxBean != null ? poolMxBean.getActiveConnections() : -1;
    }

    private boolean hasNoActiveConnections() {
        HikariPoolMXBean poolMxBean = mxBean();
        return poolMxBean == null || poolMxBean.getActiveConnections() == 0;
    }

    private HikariPoolMXBean mxBean() {
        return pool.getHikariPoolMXBean();
    }

    /** A point-in-time read of one pool's occupancy, for the admission-control decision. */
    /* default */ record AdmissionSnapshot(
            int activeConnections,
            int idleConnections,
            int pendingAcquires,
            int maxConnections) {
    }
}