/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.persistence;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: {@link eu.exeris.kernel.spi.security.StorageContext.IsolationStrategy#DEDICATED} routing of a
 * {@link PersistenceEngine} (ADR-012 §9).
 *
 * <p>Binding this suite declares support for {@code DEDICATED}: every factory is abstract and no case
 * is skipped by an assumption.
 *
 * <h2>What a binding supplies</h2>
 * <ul>
 *   <li>Three databases: a shared one and two dedicated ones, configured under the datasource keys
 *       {@link #DATASOURCE_A} and {@link #DATASOURCE_B}. No database is configured under
 *       {@link #UNCONFIGURED_DATASOURCE}.</li>
 *   <li>In each database, a table {@value #MARKER_TABLE} with the single column
 *       {@code database_name VARCHAR(64) NOT NULL} and exactly one row: {@link #SHARED_DATABASE} in
 *       the shared database, and the datasource key in each dedicated one. The binding seeds it by its
 *       own means, not through the engine under test.</li>
 *   <li>The right to create and drop tables in all three databases.</li>
 *   <li>Pools of at most {@value #MAX_POOL_SIZE} connections each, with an acquisition timeout, so
 *       that a connection lost on a refused or failed open exhausts a pool and fails the suite.</li>
 *   <li>An engine per factory call, on which no connection has been opened and no interceptor is
 *       registered, with per-tenant pooling disabled.</li>
 *   <li>A {@link TransactionalExecutor} over a given engine.</li>
 * </ul>
 *
 * <h2>Not asserted</h2>
 * <p>What a row-level-security interceptor does on a {@code DEDICATED} connection, including whether
 * it publishes the session keys named on {@link eu.exeris.kernel.spi.persistence.ConnectionInterceptor}.
 *
 * @since 1.0
 */
public abstract class AbstractDedicatedRoutingTck {

    /** Datasource routing key of the first dedicated database, and its marker value. */
    protected static final String DATASOURCE_A = "tck-ds-a";

    /** Datasource routing key of the second dedicated database, and its marker value. */
    protected static final String DATASOURCE_B = "tck-ds-b";

    /** A routing key the binding MUST NOT configure. */
    protected static final String UNCONFIGURED_DATASOURCE = "tck-ds-unconfigured";

    /** Marker value of the shared database. */
    protected static final String SHARED_DATABASE = "tck-shared";

    /** Name of the table that tells the three databases apart. */
    protected static final String MARKER_TABLE = "tck_database_marker";

    /** Largest pool a binding may configure. */
    protected static final int MAX_POOL_SIZE = 4;

    private static final int MORE_THAN_A_POOL = 3 * MAX_POOL_SIZE;
    private static final String TENANT = "tck-tenant";
    private static final String FAILING_TENANT = "tck-failing-tenant";

    private PersistenceEngine engine;

    /**
     * Creates the contract; subclasses supply the engine and the executor.
     */
    public AbstractDedicatedRoutingTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Creates an engine over the shared database with both dedicated datasources configured and
     * row-level security disabled.
     *
     * @return a new engine, closed by the suite
     */
    protected abstract PersistenceEngine createDedicatedRoutingEngine();

    /**
     * Creates the engine of {@link #createDedicatedRoutingEngine()} with
     * {@link eu.exeris.kernel.spi.persistence.PersistenceConfig#rlsEnabled()} set.
     *
     * @return a new engine with no interceptor registered, closed by the suite
     */
    protected abstract PersistenceEngine createRlsEnabledDedicatedRoutingEngine();

    /**
     * Creates the transactional executor the driver runs over an engine.
     *
     * @param engine an engine one of this suite's factories returned
     * @return an executor over {@code engine}
     */
    protected abstract TransactionalExecutor createTransactionalExecutor(PersistenceEngine engine);

    @BeforeEach
    final void setUpEngine() {
        engine = createDedicatedRoutingEngine();
    }

    @AfterEach
    final void tearDownEngine() {
        engine.close();
    }

    private static StorageContext dedicated(String dataSourceKey) {
        return ImmutableStorageContext.dedicated(TENANT, dataSourceKey);
    }

    private static String markerOf(PersistenceConnection connection) {
        try (QueryResult result = connection.executeQuery("SELECT database_name FROM " + MARKER_TABLE)) {
            assertThat(result.next()).as("the marker table holds one row").isTrue();
            String marker = result.row().getString(0);
            assertThat(result.next()).as("the marker table holds only one row").isFalse();
            return marker;
        }
    }

    private static String databaseOf(PersistenceEngine target, StorageContext context) {
        try (PersistenceConnection connection = target.openConnection(context)) {
            return markerOf(connection);
        }
    }

    private void assertEveryContextReachesItsDatabase() {
        assertThat(databaseOf(engine, ImmutableStorageContext.GLOBAL)).isEqualTo(SHARED_DATABASE);
        assertThat(databaseOf(engine, dedicated(DATASOURCE_A))).isEqualTo(DATASOURCE_A);
        assertThat(databaseOf(engine, dedicated(DATASOURCE_B))).isEqualTo(DATASOURCE_B);
    }

    private static void assertRefused(Runnable open) {
        assertThatThrownBy(open::run)
                .isInstanceOfSatisfying(PersistenceProviderException.class, refusal ->
                        assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5006));
    }

    /** A {@code DEDICATED} context without a key, which {@link ImmutableStorageContext} cannot express. */
    private record KeylessDedicatedContext() implements StorageContext {

        @Override
        public Optional<String> isolationKey() {
            return Optional.of(TENANT);
        }

        @Override
        public IsolationStrategy strategy() {
            return IsolationStrategy.DEDICATED;
        }

        @Override
        public Optional<String> schemaName() {
            return Optional.empty();
        }

        @Override
        public Optional<String> dataSourceKey() {
            return Optional.empty();
        }
    }

    // =========================================================================
    // Routing
    // =========================================================================

    @Nested
    @DisplayName("DEDICATED routing")
    class Routing {

        /** Groups the assertions on which database a connection reaches. */
        Routing() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("a DEDICATED context reaches the database its key names, a SHARED one the shared database")
        void eachContextReachesItsOwnDatabase() {
            assertEveryContextReachesItsDatabase();
            assertThat(databaseOf(engine, ImmutableStorageContext.shared(TENANT)))
                    .as("one tenant key under SHARED stays in the shared database")
                    .isEqualTo(SHARED_DATABASE);
        }

        @Test
        @DisplayName("openConnection() routes by the ambient DEDICATED context")
        void ambientDedicatedContextRoutes() {
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, dedicated(DATASOURCE_B)).run(() -> {
                try (PersistenceConnection connection = engine.openConnection()) {
                    assertThat(markerOf(connection)).isEqualTo(DATASOURCE_B);
                }
            });
        }

        @Test
        @DisplayName("connections held at the same time each stay on their own database")
        void heldConnectionsStayOnTheirDatabase() {
            try (PersistenceConnection a = engine.openConnection(dedicated(DATASOURCE_A));
                 PersistenceConnection b = engine.openConnection(dedicated(DATASOURCE_B));
                 PersistenceConnection shared = engine.openConnection(ImmutableStorageContext.GLOBAL);
                 PersistenceConnection secondA = engine.openConnection(dedicated(DATASOURCE_A))) {
                assertThat(markerOf(a)).isEqualTo(DATASOURCE_A);
                assertThat(markerOf(b)).isEqualTo(DATASOURCE_B);
                assertThat(markerOf(shared)).isEqualTo(SHARED_DATABASE);
                assertThat(markerOf(secondA)).isEqualTo(DATASOURCE_A);
                assertThat(markerOf(a)).isEqualTo(DATASOURCE_A);
            }
        }

        @Test
        @DisplayName("reused connections keep reaching the database of the context that opened them")
        void reusedConnectionsStayOnTheirDatabase() {
            for (int round = 0; round < MORE_THAN_A_POOL; round++) {
                assertEveryContextReachesItsDatabase();
            }
        }

        @Test
        @DisplayName("with row-level security enabled, DEDICATED needs no registered interceptor")
        void rlsEnabledNeedsNoInterceptorForDedicated() {
            try (PersistenceEngine rlsEngine = createRlsEnabledDedicatedRoutingEngine()) {
                assertThat(databaseOf(rlsEngine, dedicated(DATASOURCE_A))).isEqualTo(DATASOURCE_A);
                assertThat(databaseOf(rlsEngine, dedicated(DATASOURCE_B))).isEqualTo(DATASOURCE_B);
            }
        }

        @Test
        @DisplayName("a row written under one key is visible under that key only")
        void writeStaysInItsDatabase() {
            assertEveryContextReachesItsDatabase();
            String table = "tck_dedicated_write_" + System.nanoTime();
            List<StorageContext> databases = List.of(
                    ImmutableStorageContext.GLOBAL, dedicated(DATASOURCE_A), dedicated(DATASOURCE_B));
            databases.forEach(context -> run(context, "CREATE TABLE " + table + " (id BIGINT PRIMARY KEY)"));
            try {
                run(dedicated(DATASOURCE_A), "INSERT INTO " + table + " (id) VALUES (1)");

                assertThat(rowsIn(engine, dedicated(DATASOURCE_A), table)).isEqualTo(1L);
                assertThat(rowsIn(engine, dedicated(DATASOURCE_B), table)).isZero();
                assertThat(rowsIn(engine, ImmutableStorageContext.GLOBAL, table)).isZero();

                run(dedicated(DATASOURCE_B), "INSERT INTO " + table + " (id) VALUES (1)");
                run(dedicated(DATASOURCE_B), "INSERT INTO " + table + " (id) VALUES (2)");

                assertThat(rowsIn(engine, dedicated(DATASOURCE_A), table)).isEqualTo(1L);
                assertThat(rowsIn(engine, dedicated(DATASOURCE_B), table)).isEqualTo(2L);
                assertThat(rowsIn(engine, ImmutableStorageContext.GLOBAL, table)).isZero();
            } finally {
                databases.forEach(context -> run(context, "DROP TABLE " + table));
            }
        }

        private void run(StorageContext context, String sql) {
            try (PersistenceConnection connection = engine.openConnection(context)) {
                connection.executeUpdate(sql);
            }
        }
    }

    private static long rowsIn(PersistenceEngine target, StorageContext context, String table) {
        try (PersistenceConnection connection = target.openConnection(context);
             QueryResult result = connection.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertThat(result.next()).isTrue();
            return result.row().getLong(0);
        }
    }

    // =========================================================================
    // Refusal
    // =========================================================================

    @Nested
    @DisplayName("DEDICATED refusal")
    class Refusal {

        /** Groups the assertions on opens that are refused or that fail. */
        Refusal() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("an unconfigured key fails with EX-PERS-5006, before and after other keys were served")
        void unconfiguredKeyIsRefused() {
            assertRefused(() -> engine.openConnection(dedicated(UNCONFIGURED_DATASOURCE)).close());
            assertEveryContextReachesItsDatabase();
            assertRefused(() -> engine.openConnection(dedicated(UNCONFIGURED_DATASOURCE)).close());
        }

        @Test
        @DisplayName("an unconfigured ambient key is refused by openConnection() too")
        void unconfiguredAmbientKeyIsRefused() {
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, dedicated(UNCONFIGURED_DATASOURCE))
                    .run(() -> assertRefused(() -> engine.openConnection().close()));
        }

        @Test
        @DisplayName("a DEDICATED context without a key fails with EX-PERS-5006")
        void absentKeyIsRefused() {
            assertRefused(() -> engine.openConnection(new KeylessDedicatedContext()).close());
            assertEveryContextReachesItsDatabase();
            assertRefused(() -> engine.openConnection(new KeylessDedicatedContext()).close());
        }

        @Test
        @DisplayName("after refused opens the shared and dedicated databases still serve")
        void refusedOpensLeaveTheEngineUsable() {
            for (int attempt = 0; attempt < MORE_THAN_A_POOL; attempt++) {
                assertRefused(() -> engine.openConnection(dedicated(UNCONFIGURED_DATASOURCE)).close());
                assertRefused(() -> engine.openConnection(new KeylessDedicatedContext()).close());
            }
            assertEveryContextReachesItsDatabase();
        }

        @Test
        @DisplayName("after opens a ConnectionInterceptor failed, no connection is lost from any database")
        void failedOpensLeaveTheEngineUsable() {
            AtomicInteger failures = new AtomicInteger();
            engine.registerInterceptor((connection, context) -> {
                if (context.isolationKey().filter(FAILING_TENANT::equals).isPresent()) {
                    failures.incrementAndGet();
                    throw PersistenceProviderException.interceptorInitFailed(
                            "TckFailingInterceptor", FAILING_TENANT, new IllegalStateException("refused"));
                }
            });
            StorageContext failing = ImmutableStorageContext.dedicated(FAILING_TENANT, DATASOURCE_A);

            for (int attempt = 0; attempt < MORE_THAN_A_POOL; attempt++) {
                assertRefused(() -> engine.openConnection(failing).close());
            }

            assertThat(failures).hasValue(MORE_THAN_A_POOL);
            assertEveryContextReachesItsDatabase();
        }
    }

    // =========================================================================
    // Interceptors
    // =========================================================================

    @Nested
    @DisplayName("DEDICATED interceptor invocation")
    class Interceptors {

        /** Groups the assertions on which connections an interceptor is handed. */
        Interceptors() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("every DEDICATED checkout hands the interceptor the caller's context and that database")
        void interceptorRunsOnEveryDedicatedCheckout() {
            record Checkout(String database, StorageContext context) {
            }
            List<Checkout> checkouts = new ArrayList<>();
            engine.registerInterceptor((connection, context) ->
                    checkouts.add(new Checkout(markerOf(connection), context)));
            StorageContext a = dedicated(DATASOURCE_A);
            StorageContext b = dedicated(DATASOURCE_B);

            databaseOf(engine, a);
            databaseOf(engine, b);
            databaseOf(engine, a);

            assertThat(checkouts).containsExactly(
                    new Checkout(DATASOURCE_A, a),
                    new Checkout(DATASOURCE_B, b),
                    new Checkout(DATASOURCE_A, a));
        }
    }

    // =========================================================================
    // Transactions
    // =========================================================================

    @Nested
    @DisplayName("DEDICATED transactional path")
    class Transactions {

        private final String table = "tck_dedicated_tx_" + System.nanoTime();
        private TransactionalExecutor executor;

        /** Groups the {@link TransactionalExecutor} assertions under a bound DEDICATED context. */
        Transactions() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @BeforeEach
        void createTables() {
            assertEveryContextReachesItsDatabase();
            forEachDatabase("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY)");
            executor = createTransactionalExecutor(engine);
        }

        @AfterEach
        void dropTables() {
            forEachDatabase("DROP TABLE " + table);
        }

        private void forEachDatabase(String sql) {
            for (StorageContext context : List.of(
                    ImmutableStorageContext.GLOBAL, dedicated(DATASOURCE_A), dedicated(DATASOURCE_B))) {
                try (PersistenceConnection connection = engine.openConnection(context)) {
                    connection.executeUpdate(sql);
                }
            }
        }

        private void under(StorageContext context, Runnable work) {
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, context).run(work);
        }

        private void insert(PersistenceConnection connection, int id) {
            connection.executeUpdate("INSERT INTO " + table + " (id) VALUES (" + id + ")");
        }

        private void assertRows(long shared, long a, long b) {
            assertThat(rowsIn(engine, ImmutableStorageContext.GLOBAL, table)).as("shared").isEqualTo(shared);
            assertThat(rowsIn(engine, dedicated(DATASOURCE_A), table)).as(DATASOURCE_A).isEqualTo(a);
            assertThat(rowsIn(engine, dedicated(DATASOURCE_B), table)).as(DATASOURCE_B).isEqualTo(b);
        }

        @Test
        @DisplayName("executeManaged commits in the dedicated database")
        void managedTransactionCommitsInTheDedicatedDatabase() {
            under(dedicated(DATASOURCE_A), () -> executor.executeManaged(connection -> {
                assertThat(markerOf(connection)).isEqualTo(DATASOURCE_A);
                insert(connection, 1);
            }));

            assertRows(0L, 1L, 0L);
        }

        @Test
        @DisplayName("execute commits in the dedicated database")
        void callerManagedTransactionCommitsInTheDedicatedDatabase() {
            under(dedicated(DATASOURCE_B), () -> executor.execute(connection -> {
                connection.beginTransaction();
                insert(connection, 1);
                connection.commit();
            }));

            assertRows(0L, 0L, 1L);
        }

        @Test
        @DisplayName("a failed executeManaged rolls back in the dedicated database")
        void failedTransactionRollsBackInTheDedicatedDatabase() {
            IllegalStateException failure = new IllegalStateException("tck rollback");

            under(dedicated(DATASOURCE_A), () ->
                    assertThatThrownBy(() -> executor.executeManaged(connection -> {
                        assertThat(markerOf(connection)).isEqualTo(DATASOURCE_A);
                        insert(connection, 1);
                        throw failure;
                    })).isSameAs(failure));

            assertRows(0L, 0L, 0L);
        }

        @Test
        @DisplayName("query and inReadSession read the dedicated database")
        void readsRouteToTheDedicatedDatabase() {
            under(dedicated(DATASOURCE_B), () -> {
                assertThat(executor.query(AbstractDedicatedRoutingTck::markerOf)).isEqualTo(DATASOURCE_B);
                assertThat(executor.<String>inReadSession(
                        session -> session.query(AbstractDedicatedRoutingTck::markerOf)))
                        .isEqualTo(DATASOURCE_B);
            });
        }

        @Test
        @DisplayName("inside a transaction, a nested call for another key is refused and writes nothing")
        void nestedCallForAnotherKeyIsRefused() {
            AtomicBoolean innerRan = new AtomicBoolean();

            under(dedicated(DATASOURCE_A), () -> executor.executeManaged(connection -> {
                insert(connection, 1);
                under(dedicated(DATASOURCE_B), () ->
                        assertThatThrownBy(() -> executor.executeManaged(inner -> innerRan.set(true)))
                                .isInstanceOfSatisfying(PersistenceProviderException.class, refusal -> {
                                    assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5003);
                                    assertThat(refusal.rawArgs()[0]).isEqualTo("25001");
                                }));
            }));

            assertThat(innerRan).isFalse();
            assertRows(0L, 1L, 0L);
        }

        @Test
        @DisplayName("under an unconfigured key no work runs")
        void unconfiguredKeyRunsNoWork() {
            AtomicBoolean ran = new AtomicBoolean();

            under(dedicated(UNCONFIGURED_DATASOURCE), () ->
                    assertRefused(() -> executor.executeManaged(connection -> ran.set(true))));

            assertThat(ran).isFalse();
            assertRows(0L, 0L, 0L);
        }
    }

    // =========================================================================
    // Affinity and lifecycle
    // =========================================================================

    @Nested
    @DisplayName("DEDICATED affinity and lifecycle")
    class AffinityAndLifecycle {

        /** Groups the {@code connectionAffinity} and post-{@code close()} assertions. */
        AffinityAndLifecycle() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("connectionAffinity answers UNKNOWN for an unroutable key, running no interceptor")
        void affinityOfAnUnroutableKeyIsUnknown() {
            AtomicInteger checkouts = new AtomicInteger();
            engine.registerInterceptor((connection, context) -> checkouts.incrementAndGet());

            assertThat(engine.connectionAffinity(dedicated(UNCONFIGURED_DATASOURCE)))
                    .isEqualTo(ConnectionAffinity.UNKNOWN);
            assertThat(engine.connectionAffinity(new KeylessDedicatedContext()))
                    .isEqualTo(ConnectionAffinity.UNKNOWN);
            assertThat(checkouts).hasValue(0);
        }

        @Test
        @DisplayName("after close() every DEDICATED open throws IllegalStateException")
        void openAfterCloseThrows() {
            assertThat(databaseOf(engine, dedicated(DATASOURCE_A))).isEqualTo(DATASOURCE_A);

            engine.close();

            // A served key, a key never served, and the two unroutable forms.
            for (StorageContext context : List.of(dedicated(DATASOURCE_A), dedicated(DATASOURCE_B),
                    dedicated(UNCONFIGURED_DATASOURCE), new KeylessDedicatedContext())) {
                assertThatThrownBy(() -> engine.openConnection(context).close())
                        .as("open under %s", context)
                        .isInstanceOf(IllegalStateException.class);
            }
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, dedicated(DATASOURCE_A)).run(() ->
                    assertThatThrownBy(() -> engine.openConnection().close())
                            .isInstanceOf(IllegalStateException.class));
        }
    }
}
