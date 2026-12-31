/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.persistence;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.BulkInserter;
import eu.exeris.kernel.spi.persistence.EngineStats;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceHealthStatus;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TCK: Abstract base for {@link PersistenceEngine} contract verification.
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li>{@code openConnection()} returns a valid, open connection</li>
 *   <li>{@code openConnection(StorageContext)} returns a tenant-scoped connection</li>
 *   <li>Connections correctly report {@link TransactionIsolation}</li>
 *   <li>{@code healthCheckDetailed()} returns a healthy status for a reachable database</li>
 *   <li>{@code stats()} returns valid metrics</li>
 *   <li>{@code close()} is idempotent</li>
 *   <li>Outside an explicit transaction, a data-modifying statement is committed when
 *       {@code executeQuery} or {@code executeUpdate} returns, and every returned row stays
 *       readable; inside a transaction nothing is committed before {@code commit()}</li>
 *   <li>A commit that fails makes the execute method throw and persists nothing</li>
 * </ul>
 *
 * @since 0.5
 */
public abstract class AbstractPersistenceEngineTck {

    /**
     * Creates a fully bootstrapped {@link PersistenceEngine}.
     *
     * @return a ready-to-use engine
     */
    protected abstract PersistenceEngine createEngine();

    /**
     * Creates a {@link PersistenceEngine} configured with a dedicated datasource registered
     * under the key returned by {@link #dedicatedKey()}.
     *
     * <p>Returns {@code null} if the implementation under test does not support dedicated
     * datasource routing, causing all {@link DedicatedRoutingContract} tests to be skipped.
     *
     * @param dedicatedKey the datasource key to configure
     * @return engine with dedicated routing, or {@code null} to skip
     */
    protected PersistenceEngine createEngineWithDedicatedConfig(String dedicatedKey) {
        return null;
    }

    /**
     * Creates a {@link PersistenceEngine} with {@code rlsEnabled=true} and a dedicated
     * datasource registered under the key returned by {@link #dedicatedKey()}.
     * No interceptors should be registered on the returned engine.
     *
     * <p>Returns {@code null} if the implementation under test does not support this
     * combination, causing
     * {@link DedicatedRoutingContract#assert_dedicated_strategy_skips_rls_interceptor}
     * to be skipped.
     *
     * @param dedicatedKey the datasource key to configure
     * @return engine with rlsEnabled and dedicated routing, or {@code null} to skip
     */
    protected PersistenceEngine createEngineWithDedicatedRlsEnabledConfig(String dedicatedKey) {
        return null;
    }

    /**
     * Returns the datasource routing key used in {@link DedicatedRoutingContract} tests.
     * Default: {@code "ds-primary"}.
     *
     * @return the dedicated datasource key to configure and route against
     */
    protected String dedicatedKey() {
        return "ds-primary";
    }

    /**
     * SQL that inserts {@code rowCount} rows with consecutive ids, starting at {@code firstId},
     * into {@code table}, whose only column is {@code id BIGINT}, and returns the inserted ids as
     * the single result column. Override for a database that spells a row-returning insert
     * differently.
     *
     * <p>Return an empty value only when {@code executeQuery} cannot run a data-modifying statement
     * on the database under test; the cases that need the statement are then skipped.
     *
     * @param table    name of the table to insert into
     * @param firstId  first id to insert
     * @param rowCount number of rows, at least one
     * @return the statement text, without parameters
     */
    protected Optional<String> rowReturningInsertSql(String table, long firstId, int rowCount) {
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" (id) VALUES ");
        for (int index = 0; index < rowCount; index++) {
            sql.append(index == 0 ? "(" : ", (").append(firstId + index).append(')');
        }
        return Optional.of(sql.append(" RETURNING id").toString());
    }

    /**
     * SQL that deletes the row with the given id from {@code table}, whose only column is
     * {@code id BIGINT}, and returns that id as the single result column. Override or return an
     * empty value under the same conditions as {@link #rowReturningInsertSql}.
     *
     * @param table name of the table to delete from
     * @param id    id of the row to delete
     * @return the statement text, without parameters
     */
    protected Optional<String> rowReturningDeleteSql(String table, long id) {
        return Optional.of("DELETE FROM " + table + " WHERE id = " + id + " RETURNING id");
    }

    /**
     * Writes that the database accepts statement by statement and refuses at commit, such as a
     * duplicate under a {@code DEFERRABLE INITIALLY DEFERRED} unique constraint. A binding whose
     * database has deferred constraints overrides this; the commit-failure cases are skipped
     * while it is empty, which is the default.
     *
     * @param table name of the table for the returned statements to create and write
     * @return the statements, or an empty value when the database cannot fail at commit
     */
    protected Optional<CommitFailingWrite> commitFailingWrite(String table) {
        return Optional.empty();
    }

    /**
     * Statements, without parameters, for a write that fails only when it is committed.
     *
     * @param createTableSql        creates the table, with the constraint that is checked at commit
     * @param countedInsertSql      an insert for {@code executeUpdate} that the commit refuses
     * @param rowReturningInsertSql an insert for {@code executeQuery}, returning rows, that the
     *                              commit refuses
     */
    public record CommitFailingWrite(String createTableSql,
                                     String countedInsertSql,
                                     String rowReturningInsertSql) {
    }

    private PersistenceEngine engine;

    /**
     * Creates the contract; subclasses supply the engine via {@link #createEngine()}.
     */
    public AbstractPersistenceEngineTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    @BeforeEach
    final void setUpEngine() {
        engine = createEngine();
    }

    @AfterEach
    final void tearDownEngine() {
        engine.close();
    }

    // =========================================================================
    // Connection contract
    // =========================================================================

    @Nested
    @DisplayName("Connection contract")
    class ConnectionContract {

        /**
         * Groups the {@code openConnection()} assertions, including ambient-context propagation
         * and try-with-resources closing.
         */
        ConnectionContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("openConnection() returns an open connection")
        void openConnectionReturnsOpen() {
            try (PersistenceConnection conn = engine.openConnection()) {
                assertThat(conn).isNotNull();
                assertThat(conn.isOpen()).isTrue();
            }
        }

        @Test
        @DisplayName("openConnection() configures the connection for the ambient StorageContext")
        void openConnectionHonoursAmbientContext() {
            ImmutableStorageContext ambient = ImmutableStorageContext.shared("tck-ambient-tenant");
            List<StorageContext> configuredFor = new CopyOnWriteArrayList<>();
            engine.registerInterceptor((connection, storageContext) ->
                    configuredFor.add(storageContext));

            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, ambient).run(() -> {
                try (PersistenceConnection conn = engine.openConnection()) {
                    assertThat(conn.isOpen()).isTrue();
                }
            });

            assertThat(configuredFor)
                    .as("the no-arg overload must resolve the ambient context and configure the "
                        + "connection for it exactly as the context overload would. Skipping that "
                        + "is not neutral: session-scoped settings survive pool checkin, so a "
                        + "connection handed over without isolation setup carries whatever the "
                        + "previous borrower published")
                    .containsExactly(ambient);
        }

        @Test
        @DisplayName("connection is closed after try-with-resources")
        void connectionClosedAfterTwr() {
            PersistenceConnection conn = engine.openConnection();
            conn.close();
            assertThat(conn.isOpen()).isFalse();
        }

        /**
         * Confirms only that the context-accepting overload succeeds and yields an open
         * connection.
         *
         * @apiNote This does not establish tenant isolation. It opens one connection under
         *          {@link ImmutableStorageContext#GLOBAL} and asserts the call does not fail;
         *          it neither asserts that a tenant sees its own rows nor that a different
         *          tenant is denied them, so it covers neither direction of that guarantee.
         */
        @Test
        @DisplayName("openConnection(StorageContext) returns tenant-scoped connection")
        void openConnectionWithStorageContext() {
            StorageContext ctx = ImmutableStorageContext.GLOBAL;
            try (PersistenceConnection conn = engine.openConnection(ctx)) {
                assertThat(conn).isNotNull();
                assertThat(conn.isOpen()).isTrue();
            }
        }
    }

    // =========================================================================
    // Transaction isolation
    // =========================================================================

    @Nested
    @DisplayName("Transaction isolation contract")
    class TransactionContract {

        /**
         * Groups the {@code beginTransaction()}/{@code commit()}/{@code rollback()}
         * isolation-level assertions.
         */
        TransactionContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("beginTransaction() with READ_COMMITTED succeeds")
        void beginReadCommitted() {
            try (PersistenceConnection conn = engine.openConnection()) {
                assertThatCode(() -> conn.beginTransaction(TransactionIsolation.READ_COMMITTED, false))
                        .doesNotThrowAnyException();
                assertThat(conn.inTransaction()).isTrue();
                conn.rollback();
            }
        }

        @Test
        @DisplayName("beginTransaction() with SERIALIZABLE succeeds")
        void beginSerializable() {
            try (PersistenceConnection conn = engine.openConnection()) {
                assertThatCode(() -> conn.beginTransaction(TransactionIsolation.SERIALIZABLE, false))
                        .doesNotThrowAnyException();
                assertThat(conn.inTransaction()).isTrue();
                conn.rollback();
            }
        }

        @Test
        @DisplayName("beginTransaction() with readOnly flag succeeds")
        void beginReadOnly() {
            try (PersistenceConnection conn = engine.openConnection()) {
                assertThatCode(() -> conn.beginTransaction(TransactionIsolation.READ_COMMITTED, true))
                        .doesNotThrowAnyException();
                conn.rollback();
            }
        }

        @Test
        @DisplayName("commit() ends the transaction")
        void commitEndsTransaction() {
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.beginTransaction();
                conn.commit();
                assertThat(conn.inTransaction()).isFalse();
            }
        }

        @Test
        @DisplayName("rollback() ends the transaction")
        void rollbackEndsTransaction() {
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.beginTransaction();
                conn.rollback();
                assertThat(conn.inTransaction()).isFalse();
            }
        }
    }

    // =========================================================================
    // Health check & stats
    // =========================================================================

    @Nested
    @DisplayName("Health check & stats")
    class HealthAndStats {

        /**
         * Groups the {@code healthCheckDetailed()} and {@code stats()} assertions.
         */
        HealthAndStats() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("healthCheckDetailed() returns true for a reachable database")
        void healthCheckDetailedReturnsTrue() {
            assertThat(engine.healthCheckDetailed().healthy()).isTrue();
        }

        @Test
        @DisplayName("healthCheckDetailed() returns healthy=true for a reachable database")
        void healthCheckDetailedReturnsHealthy() {
            PersistenceHealthStatus status = engine.healthCheckDetailed();
            assertThat(status).isNotNull();
            assertThat(status.healthy()).isTrue();
            assertThat(status.message()).isNotBlank();
        }

        @Test
        @DisplayName("healthCheckDetailed() measures non-negative latency")
        void healthCheckDetailedMeasuresLatency() {
            PersistenceHealthStatus status = engine.healthCheckDetailed();
            assertThat(status.latencyNanos()).isGreaterThanOrEqualTo(0L);
        }

        @Test
        @DisplayName("healthCheckDetailed() after close() throws IllegalStateException")
        void healthCheckDetailedAfterCloseThrowsIllegalState() {
            engine.close();
            assertThatThrownBy(() -> engine.healthCheckDetailed())
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("stats() returns non-null snapshot")
        void statsNonNull() {
            EngineStats stats = engine.stats();
            assertThat(stats).isNotNull();
            assertThat(stats.maxConnections()).isGreaterThan(0);
        }
    }

    // =========================================================================
    // BulkInserter capability (tier-gated)
    // =========================================================================

    @Nested
    @DisplayName("BulkInserter capability contract")
    class BulkInserterCapability {

        /**
         * Groups the tier-gated {@code openBulkInserter()} presence and stability assertions.
         */
        BulkInserterCapability() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("openBulkInserter() returns Optional (empty or present based on tier)")
        void openBulkInserterReturnsOptional() {
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.executeUpdate("CREATE TABLE IF NOT EXISTS tck_test (id INT)");

                try {
                    java.util.Optional<BulkInserter> inserter = conn.openBulkInserter("tck_test");
                    assertThat(inserter).isNotNull();
                    inserter.ifPresent(BulkInserter::close);
                } finally {
                    conn.executeUpdate("DROP TABLE IF EXISTS tck_test");
                }
            }
        }

        @Test
        @DisplayName("openBulkInserter() presence is stable for a given connection")
        void bulkInserterTierConsistency() {
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.executeUpdate("CREATE TABLE IF NOT EXISTS tck_test (id INT)");
                try {
                    java.util.Optional<BulkInserter> first = conn.openBulkInserter("tck_test");
                    java.util.Optional<BulkInserter> second = conn.openBulkInserter("tck_test");

                    assertThat(first).isNotNull();
                    assertThat(second).isNotNull();
                    assertThat(first.isPresent())
                            .as("openBulkInserter() must return a stable present/empty result")
                            .isEqualTo(second.isPresent());

                    first.ifPresent(eu.exeris.kernel.spi.persistence.BulkInserter::close);
                    // Identity, not equality: two equal-but-distinct inserters must each be closed exactly once.
                    if (second.isPresent() && first.map(b -> b != second.get()).orElse(true)) {  // NOPMD CompareObjectsWithEquals
                        second.get().close();
                    }
                } finally {
                    conn.executeUpdate("DROP TABLE IF EXISTS tck_test");
                }
            }
        }
    }

    // =========================================================================
    // Statement and result lifecycle
    // =========================================================================

    @Nested
    @DisplayName("Statement and query result lifecycle contract")
    class StatementLifecycleContract {

        /**
         * Groups the {@link PersistenceStatement}/{@link QueryResult} closing and reuse assertions.
         */
        StatementLifecycleContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("closing QueryResult keeps the same connection reusable for another prepared query")
        void closingQueryResultKeepsConnectionReusable() {
            String table = "tck_stmt_lifecycle_" + System.nanoTime();

            try (PersistenceConnection conn = engine.openConnection()) {
                try {
                    conn.executeUpdate("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, v BIGINT)");
                    conn.executeUpdate("INSERT INTO " + table + " (id, v) VALUES (1, 11)");
                    conn.executeUpdate("INSERT INTO " + table + " (id, v) VALUES (2, 22)");

                    try (PersistenceStatement first = conn.prepare("SELECT v FROM " + table + " WHERE id = $1")) {
                        QueryResult firstResult = first.bindLong(0, 1L).executeQuery();
                        assertThat(firstResult.next()).isTrue();
                        assertThat(firstResult.row().getLong(0)).isEqualTo(11L);
                        firstResult.close();
                    }

                    try (PersistenceStatement second = conn.prepare("SELECT v FROM " + table + " WHERE id = $1");
                         QueryResult secondResult = second.bindLong(0, 2L).executeQuery()) {
                        assertThat(secondResult.next()).isTrue();
                        assertThat(secondResult.row().getLong(0)).isEqualTo(22L);
                    }
                } finally {
                    conn.executeUpdate("DROP TABLE IF EXISTS " + table);
                }
            }
        }

        @Test
        @DisplayName("try-with-resources over PersistenceStatement and QueryResult is safe and idempotent")
        void tryWithResourcesStatementAndResultIsSafeAndIdempotent() {
            assertThatCode(() -> {
                String table = "tck_stmt_lifecycle_" + System.nanoTime();

                try (PersistenceConnection conn = engine.openConnection()) {
                    try {
                        conn.executeUpdate("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, v BIGINT)");
                        conn.executeUpdate("INSERT INTO " + table + " (id, v) VALUES (1, 111)");

                        try (PersistenceStatement stmt = conn.prepare("SELECT v FROM " + table + " WHERE id = $1");
                             QueryResult result = stmt.bindLong(0, 1L).executeQuery()) {
                            assertThat(result.next()).isTrue();
                            assertThat(result.row().getLong(0)).isEqualTo(111L);
                            result.close();
                            stmt.close();
                        }
                    } finally {
                        conn.executeUpdate("DROP TABLE IF EXISTS " + table);
                    }
                }
            }).doesNotThrowAnyException();
        }
    }

    // =========================================================================
    // Standalone writes
    // =========================================================================

    @Nested
    @DisplayName("Standalone write contract")
    class StandaloneWriteContract {

        /** More rows than a driver fetches in one batch, so a cursor cannot hold them all at once. */
        private static final int MANY_ROWS = 1_000;

        /**
         * Groups the assertions on what a write outside an explicit transaction persists.
         */
        StandaloneWriteContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("standalone prepared executeQuery() insert is committed when it returns")
        void standalonePreparedInsertIsCommittedOnReturn() {
            String table = newTableName();
            String sql = insertSql(table, 1L, 1);
            createTable(table);
            try (PersistenceConnection writer = engine.openConnection();
                 PersistenceStatement stmt = writer.prepare(sql);
                 QueryResult result = stmt.executeQuery()) {
                // Counted while the writer and its result are still open: neither close commits.
                assertThat(rowsSeenByAnotherConnection(table)).isEqualTo(1L);
                assertThat(result.next()).isTrue();
                assertThat(result.row().getLong(0)).isEqualTo(1L);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("standalone parameterless executeQuery() insert is committed when it returns")
        void standaloneParameterlessInsertIsCommittedOnReturn() {
            String table = newTableName();
            String sql = insertSql(table, 2L, 1);
            createTable(table);
            try (PersistenceConnection writer = engine.openConnection();
                 QueryResult result = writer.executeQuery(sql)) {
                assertThat(rowsSeenByAnotherConnection(table)).isEqualTo(1L);
                assertThat(result.next()).isTrue();
                assertThat(result.row().getLong(0)).isEqualTo(2L);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("every returned row is readable after a standalone prepared executeQuery()")
        void everyRowOfAPreparedInsertIsReadable() {
            String table = newTableName();
            String sql = insertSql(table, 1L, MANY_ROWS);
            createTable(table);
            try (PersistenceConnection writer = engine.openConnection();
                 PersistenceStatement stmt = writer.prepare(sql);
                 QueryResult result = stmt.executeQuery()) {
                assertThat(rowsSeenByAnotherConnection(table)).isEqualTo(MANY_ROWS);
                assertThat(remainingRows(result)).isEqualTo(MANY_ROWS);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("every returned row is readable after a standalone parameterless executeQuery()")
        void everyRowOfAParameterlessInsertIsReadable() {
            String table = newTableName();
            String sql = insertSql(table, 1L, MANY_ROWS);
            createTable(table);
            try (PersistenceConnection writer = engine.openConnection();
                 QueryResult result = writer.executeQuery(sql)) {
                assertThat(rowsSeenByAnotherConnection(table)).isEqualTo(MANY_ROWS);
                assertThat(remainingRows(result)).isEqualTo(MANY_ROWS);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("standalone prepared executeUpdate() insert is committed when it returns")
        void standalonePreparedUpdateCountIsCommittedOnReturn() {
            String table = newTableName();
            createTable(table);
            try (PersistenceConnection writer = engine.openConnection();
                 PersistenceStatement stmt = writer.prepare("INSERT INTO " + table + " (id) VALUES (?)")) {
                assertThat(stmt.bindLong(0, 1L).executeUpdate()).isEqualTo(1L);
                assertThat(rowsSeenByAnotherConnection(table)).isEqualTo(1L);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("standalone parameterless executeUpdate() insert is committed when it returns")
        void standaloneParameterlessUpdateCountIsCommittedOnReturn() {
            String table = newTableName();
            createTable(table);
            try (PersistenceConnection writer = engine.openConnection()) {
                assertThat(writer.executeUpdate("INSERT INTO " + table + " (id) VALUES (1)")).isEqualTo(1L);
                assertThat(rowsSeenByAnotherConnection(table)).isEqualTo(1L);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("standalone prepared executeQuery() delete is committed when it returns")
        void standalonePreparedDeleteIsCommittedOnReturn() {
            String table = newTableName();
            String sql = deleteSql(table, 1L);
            createTable(table);
            insertCommitted(table, 1L);
            try (PersistenceConnection writer = engine.openConnection();
                 PersistenceStatement stmt = writer.prepare(sql);
                 QueryResult result = stmt.executeQuery()) {
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
                assertThat(remainingRows(result)).isEqualTo(1);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("standalone parameterless executeQuery() delete is committed when it returns")
        void standaloneParameterlessDeleteIsCommittedOnReturn() {
            String table = newTableName();
            String sql = deleteSql(table, 1L);
            createTable(table);
            insertCommitted(table, 1L);
            try (PersistenceConnection writer = engine.openConnection();
                 QueryResult result = writer.executeQuery(sql)) {
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
                assertThat(remainingRows(result)).isEqualTo(1);
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("executeQuery() insert inside a rolled-back transaction is not persisted")
        void insertInRolledBackTransactionIsNotPersisted() {
            String table = newTableName();
            String prepared = insertSql(table, 3L, 1);
            String parameterless = insertSql(table, 4L, 1);
            createTable(table);
            try {
                try (PersistenceConnection writer = engine.openConnection()) {
                    writer.beginTransaction();
                    try (PersistenceStatement stmt = writer.prepare(prepared);
                         QueryResult result = stmt.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                    try (QueryResult result = writer.executeQuery(parameterless)) {
                        assertThat(result.next()).isTrue();
                    }
                    assertThat(rowsSeenByAnotherConnection(table)).isZero();
                    writer.rollback();
                }
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("prepared executeQuery() throws when its commit fails")
        void preparedQueryThrowsWhenTheCommitFails() {
            String table = newTableName();
            CommitFailingWrite write = failingWrite(table);
            execute(write.createTableSql());
            try (PersistenceConnection writer = engine.openConnection();
                 PersistenceStatement stmt = writer.prepare(write.rowReturningInsertSql())) {
                assertThatThrownBy(stmt::executeQuery).isInstanceOf(PersistenceProviderException.class);
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("parameterless executeQuery() throws when its commit fails")
        void parameterlessQueryThrowsWhenTheCommitFails() {
            String table = newTableName();
            CommitFailingWrite write = failingWrite(table);
            execute(write.createTableSql());
            try (PersistenceConnection writer = engine.openConnection()) {
                assertThatThrownBy(() -> writer.executeQuery(write.rowReturningInsertSql()))
                        .isInstanceOf(PersistenceProviderException.class);
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("prepared executeUpdate() throws when its commit fails")
        void preparedUpdateThrowsWhenTheCommitFails() {
            String table = newTableName();
            CommitFailingWrite write = failingWrite(table);
            execute(write.createTableSql());
            try (PersistenceConnection writer = engine.openConnection();
                 PersistenceStatement stmt = writer.prepare(write.countedInsertSql())) {
                assertThatThrownBy(stmt::executeUpdate).isInstanceOf(PersistenceProviderException.class);
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
            } finally {
                dropTable(table);
            }
        }

        @Test
        @DisplayName("parameterless executeUpdate() throws when its commit fails")
        void parameterlessUpdateThrowsWhenTheCommitFails() {
            String table = newTableName();
            CommitFailingWrite write = failingWrite(table);
            execute(write.createTableSql());
            try (PersistenceConnection writer = engine.openConnection()) {
                assertThatThrownBy(() -> writer.executeUpdate(write.countedInsertSql()))
                        .isInstanceOf(PersistenceProviderException.class);
                assertThat(rowsSeenByAnotherConnection(table)).isZero();
            } finally {
                dropTable(table);
            }
        }

        private String insertSql(String table, long firstId, int rowCount) {
            Optional<String> sql = rowReturningInsertSql(table, firstId, rowCount);
            assumeTrue(sql.isPresent(), "No row-returning insert on this database; skipping");
            return sql.orElseThrow();
        }

        private String deleteSql(String table, long id) {
            Optional<String> sql = rowReturningDeleteSql(table, id);
            assumeTrue(sql.isPresent(), "No row-returning delete on this database; skipping");
            return sql.orElseThrow();
        }

        private CommitFailingWrite failingWrite(String table) {
            Optional<CommitFailingWrite> write = commitFailingWrite(table);
            assumeTrue(write.isPresent(), "No write that fails at commit on this database; skipping");
            return write.orElseThrow();
        }

        private String newTableName() {
            return "tck_standalone_" + System.nanoTime();
        }

        private void createTable(String table) {
            execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY)");
        }

        private void insertCommitted(String table, long id) {
            execute("INSERT INTO " + table + " (id) VALUES (" + id + ")");
        }

        /** Set-up statements commit explicitly, so they do not depend on the behaviour under test. */
        private void execute(String sql) {
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.beginTransaction();
                conn.executeUpdate(sql);
                conn.commit();
            }
        }

        private void dropTable(String table) {
            execute("DROP TABLE IF EXISTS " + table);
        }

        private int remainingRows(QueryResult result) {
            int rows = 0;
            while (result.next()) {
                rows++;
            }
            return rows;
        }

        private long rowsSeenByAnotherConnection(String table) {
            try (PersistenceConnection conn = engine.openConnection();
                 QueryResult result = conn.executeQuery("SELECT count(*) FROM " + table)) {
                assertThat(result.next()).isTrue();
                return result.row().getLong(0);
            }
        }
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    @Nested
    @DisplayName("Lifecycle contract")
    class Lifecycle {

        /**
         * Groups the engine {@code close()} idempotency and post-close assertions.
         */
        Lifecycle() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("close() is idempotent")
        void closeIsIdempotent() {
            engine.close();
            assertThatCode(() -> engine.close()).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("openConnection() after close() throws IllegalStateException")
        void openAfterCloseThrows() {
            engine.close();
            assertThatThrownBy(() -> engine.openConnection())
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // =========================================================================
    // DEDICATED routing contract
    // =========================================================================

    @Nested
    @DisplayName("DEDICATED routing contract")
    class DedicatedRoutingContract {

        /**
         * Groups the DEDICATED-strategy routing assertions, skipped when
         * {@link #createEngineWithDedicatedConfig} returns {@code null}.
         */
        DedicatedRoutingContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("DEDICATED strategy routes to configured dedicated datasource (connection opens successfully)")
        void assert_dedicated_strategy_routes_to_dedicated_datasource_config() {
            PersistenceEngine e = createEngineWithDedicatedConfig(dedicatedKey());
            assumeTrue(e != null, "Dedicated routing not configured for this provider \u2014 skipping");
            try (e) {
                StorageContext ctx = ImmutableStorageContext.dedicated("tenant-x", dedicatedKey());
                assertThatCode(() -> {
                    try (PersistenceConnection conn = e.openConnection(ctx)) {
                        assertThat(conn.isOpen()).isTrue();
                    }
                }).as("DEDICATED strategy with a configured key must open a connection without error")
                  .doesNotThrowAnyException();
            }
        }

        @Test
        @DisplayName("DEDICATED strategy with unknown key throws PersistenceProviderException EX-PERS-5006")
        void assert_dedicated_strategy_with_unknown_key_throws_pers_5006() {
            PersistenceEngine e = createEngineWithDedicatedConfig(dedicatedKey());
            assumeTrue(e != null, "Dedicated routing not configured for this provider \u2014 skipping");
            try (e) {
                StorageContext ctx = ImmutableStorageContext.dedicated(
                        "tenant-x", "ds-not-configured-" + System.nanoTime());
                assertThatThrownBy(() -> e.openConnection(ctx))
                        .isInstanceOfSatisfying(PersistenceProviderException.class, ex ->
                                assertThat(ex.errorCode())
                                        .as("Unknown DEDICATED key must throw EX-PERS-5006")
                                        .isEqualTo(KernelErrorCodes.EX_PERS_5006));
            }
        }

        @Test
        @DisplayName("DEDICATED strategy bypasses RLS interceptor requirement (rlsEnabled=true, no interceptor \u2192 no EX-PERS-5006)")
        void assert_dedicated_strategy_skips_rls_interceptor() {
            PersistenceEngine e = createEngineWithDedicatedRlsEnabledConfig(dedicatedKey());
            assumeTrue(e != null, "Dedicated + RLS engine not configured for this provider \u2014 skipping");
            try (e) {
                // No interceptors registered; rlsEnabled=true.
                // DEDICATED must succeed \u2014 it does not trigger the SHARED interceptor requirement check.
                StorageContext ctx = ImmutableStorageContext.dedicated("tenant-x", dedicatedKey());
                assertThatCode(() -> {
                    try (PersistenceConnection conn = e.openConnection(ctx)) {
                        assertThat(conn.isOpen()).isTrue();
                    }
                }).as("DEDICATED strategy must not require RLS interceptor even when rlsEnabled=true. "
                        + "If this fails, the engine is incorrectly applying the SHARED interceptor "
                        + "requirement check to DEDICATED connections.")
                  .doesNotThrowAnyException();
            }
        }
    }

    // =========================================================================
    // unwrap() seam contract (tier-blind — no driver type named here)
    // =========================================================================

    @Nested
    @DisplayName("unwrap(Class) seam contract")
    class UnwrapSeamContract {

        /**
         * Groups the {@code unwrap(Class)} presence, emptiness and side-effect-free assertions.
         */
        UnwrapSeamContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        /** A type no PersistenceConnection should ever be assignable to. */
        private interface UnrelatedFacility {
        }

        @Test
        @DisplayName("unwrap(PersistenceConnection.class) returns a present, self-assignable instance")
        void unwrapToAssignableTypeIsPresent() {
            try (PersistenceConnection conn = engine.openConnection()) {
                java.util.Optional<PersistenceConnection> unwrapped =
                        conn.unwrap(PersistenceConnection.class);
                assertThat(unwrapped)
                        .as("default contract: unwrap to an assignable type yields a value")
                        .isPresent();
                assertThat(unwrapped.get()).isInstanceOf(PersistenceConnection.class);
            }
        }

        @Test
        @DisplayName("unwrap of an unrelated type returns empty (never null)")
        void unwrapToUnrelatedTypeIsEmpty() {
            try (PersistenceConnection conn = engine.openConnection()) {
                java.util.Optional<UnrelatedFacility> unwrapped = conn.unwrap(UnrelatedFacility.class);
                assertThat(unwrapped)
                        .as("default contract: unwrap to an unsupported type is empty, not null")
                        .isNotNull()
                        .isEmpty();
            }
        }

        @Test
        @DisplayName("unwrap() is side-effect-free — does not transfer ownership or close the connection")
        void unwrapDoesNotTransferOwnership() {
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.unwrap(PersistenceConnection.class);
                conn.unwrap(UnrelatedFacility.class);
                assertThat(conn.isOpen())
                        .as("unwrap must not consume or close the connection")
                        .isTrue();
            }
        }
    }
}
