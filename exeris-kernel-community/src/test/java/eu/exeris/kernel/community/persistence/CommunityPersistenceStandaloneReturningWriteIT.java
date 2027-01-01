/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.core.persistence.TransactionOrchestrator;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A standalone write that returns rows is persisted like one that returns a count.
 *
 * <p>The pool baseline is {@code autoCommit=false}, and closing a connection rolls back whatever
 * transaction it is in. A write made through {@code executeUpdate} outside an explicit transaction is
 * committed when it completes. {@code INSERT ... RETURNING} goes through {@code executeQuery}, so
 * this suite pins that its row survives the return of the connection as well: the caller has already
 * received the generated values and no error.
 *
 * <p>The pool holds one connection, so every borrow reuses the physical connection the previous one
 * returned.
 *
 * <p>Rows are counted over a JDBC connection of the test's own, outside the pool, so the assertion
 * sees committed data only.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community persistence: a standalone write that returns rows is persisted")
class CommunityPersistenceStandaloneReturningWriteIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static PersistenceEngine engine;
    private static TransactionalExecutor executor;

    @BeforeAll
    static void startEngine() throws SQLException {
        try (Connection conn = plainConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE returning_probe (id BIGSERIAL PRIMARY KEY, value TEXT NOT NULL)");
            st.execute("CREATE TABLE deferred_probe (id INT, "
                    + "CONSTRAINT deferred_probe_id UNIQUE (id) DEFERRABLE INITIALLY DEFERRED)");
            st.execute("INSERT INTO deferred_probe (id) VALUES (1)");
            st.execute("CREATE FUNCTION write_probe(v TEXT) RETURNS BIGINT LANGUAGE sql AS "
                    + "'INSERT INTO returning_probe(value) VALUES (v) RETURNING id'");
        }
        engine = new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                1, 1, 5_000L, 60_000L, 600_000L,
                false, false, false, 0, Map.of()));
        executor = new TransactionOrchestrator(engine);
    }

    @AfterAll
    static void stopEngine() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    @DisplayName("INSERT ... RETURNING through query() is persisted once the connection is returned")
    void returningInsertThroughQueryIsPersisted() throws SQLException {
        Long id = executor.query(conn -> {
            try (PersistenceStatement stmt = conn.prepare(
                    "INSERT INTO returning_probe(value) VALUES (?) RETURNING id")) {
                stmt.bindString(0, "returning");
                try (QueryResult result = stmt.executeQuery()) {
                    return result.next() ? result.row().getLong(0) : null;
                }
            }
        });

        assertThat(id).as("the caller receives the generated key").isNotNull();
        assertThat(committedRows("returning"))
                .as("query() returned id %s without an error, so its row must be committed", id)
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("every row of a long RETURNING result is readable after the commit, prepared")
    void longPreparedResultIsReadInFull() throws SQLException {
        // Longer than the pool's row fetch size, which would otherwise leave a portal behind.
        long rows = executor.query(conn -> {
            try (PersistenceStatement stmt = conn.prepare(
                    "INSERT INTO returning_probe(value) SELECT ? FROM generate_series(1, 200) RETURNING id")) {
                try (QueryResult result = stmt.bindString(0, "long-prepared").executeQuery()) {
                    return count(result);
                }
            }
        });

        assertThat(rows).isEqualTo(200L);
        assertThat(committedRows("long-prepared")).isEqualTo(200L);
    }

    @Test
    @DisplayName("every row of a long RETURNING result is readable after the commit, parameterless")
    void longParameterlessResultIsReadInFull() throws SQLException {
        long rows = executor.query(conn -> {
            try (QueryResult result = conn.executeQuery("INSERT INTO returning_probe(value) "
                    + "SELECT 'long-plain' FROM generate_series(1, 200) RETURNING id")) {
                return count(result);
            }
        });

        assertThat(rows).isEqualTo(200L);
        assertThat(committedRows("long-plain")).isEqualTo(200L);
    }

    @Test
    @DisplayName("a long plain SELECT is still read in full through its cursor")
    void longSelectIsReadInFull() {
        long rows = executor.query(conn -> {
            try (PersistenceStatement stmt = conn.prepare("SELECT g FROM generate_series(1, 200) AS g");
                 QueryResult result = stmt.executeQuery()) {
                return count(result);
            }
        });

        assertThat(rows).isEqualTo(200L);
    }

    @Test
    @DisplayName("a data-modifying CTE is persisted")
    void dataModifyingCteIsPersisted() throws SQLException {
        executor.query(conn -> {
            try (QueryResult result = conn.executeQuery(
                    "WITH x AS (INSERT INTO returning_probe(value) VALUES ('cte') RETURNING id) "
                            + "SELECT id FROM x")) {
                return count(result);
            }
        });

        assertThat(committedRows("cte")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a result closed before it is read to the end keeps every row written")
    void partlyReadResultKeepsEveryRow() throws SQLException {
        executor.query(conn -> {
            try (QueryResult result = conn.executeQuery("INSERT INTO returning_probe(value) "
                    + "SELECT 'partly-read' FROM generate_series(1, 200) RETURNING id")) {
                return result.next();
            }
        });

        assertThat(committedRows("partly-read")).isEqualTo(200L);
    }

    @Test
    @DisplayName("statement and connection closed without closing the result keep the row")
    void unclosedResultKeepsTheRow() throws SQLException {
        try (PersistenceConnection conn = engine.openConnection()) {
            try (PersistenceStatement stmt = conn.prepare(insertReturning("unclosed-prepared"))) {
                stmt.executeQuery();
            }
        }
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeQuery(insertReturning("unclosed-plain"));
        }

        assertThat(committedRows("unclosed-prepared")).isEqualTo(1L);
        assertThat(committedRows("unclosed-plain")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a callback that throws after the write leaves the row")
    void rowStaysWhenTheCallbackThrows() throws SQLException {
        assertThatThrownBy(() -> executor.query(conn -> {
            try (QueryResult result = conn.executeQuery(insertReturning("callback-throws"))) {
                throw new IllegalStateException("after the write, row " + result.next());
            }
        })).isInstanceOf(IllegalStateException.class);

        assertThat(committedRows("callback-throws")).isEqualTo(1L);
    }

    @Test
    @DisplayName("inside executeManaged nothing is committed before the transaction is")
    void managedTransactionIsNotCommittedEarly() throws SQLException {
        assertThatThrownBy(() -> executor.executeManaged(conn -> {
            try (QueryResult result = conn.executeQuery(insertReturning("managed-plain"))) {
                count(result);
            }
            try (PersistenceStatement stmt = conn.prepare(insertReturning("managed-prepared"));
                 QueryResult result = stmt.executeQuery()) {
                count(result);
            }
            assertThat(uncheckedCommittedRows("managed-plain")).isZero();
            assertThat(uncheckedCommittedRows("managed-prepared")).isZero();
            throw new IllegalStateException("roll back");
        })).isInstanceOf(IllegalStateException.class).hasMessage("roll back");

        assertThat(committedRows("managed-plain")).isZero();
        assertThat(committedRows("managed-prepared")).isZero();
    }

    @Test
    @DisplayName("a joined query() does not commit the enclosing transaction")
    void joinedQueryDoesNotCommit() throws SQLException {
        assertThatThrownBy(() -> executor.executeManaged(outer -> {
            executor.query(conn -> {
                try (QueryResult result = conn.executeQuery(insertReturning("joined"))) {
                    return count(result);
                }
            });
            assertThat(uncheckedCommittedRows("joined")).isZero();
            throw new IllegalStateException("roll back");
        })).isInstanceOf(IllegalStateException.class).hasMessage("roll back");

        assertThat(committedRows("joined")).isZero();
    }

    @Test
    @DisplayName("on the request-pinned connection the write is committed and a transaction can follow")
    void requestPinnedConnectionCommitsAndStaysIdle() {
        PersistenceSessionBox box =
                new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);
        try {
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box).run(() -> {
                executor.query(conn -> {
                    try (QueryResult result = conn.executeQuery(insertReturning("pinned"))) {
                        return count(result);
                    }
                });
                assertThat(uncheckedCommittedRows("pinned")).isEqualTo(1L);

                try (PersistenceConnection conn = engine.openConnection()) {
                    conn.beginTransaction(TransactionIsolation.SERIALIZABLE, false);
                    conn.rollback();
                }
            });
        } finally {
            box.release();
        }
    }

    @Test
    @DisplayName("a write in a READ_COMMITTED read session is persisted")
    void readSessionWriteIsPersisted() throws SQLException {
        executor.inReadSession(session -> session.query(conn -> {
            try (QueryResult result = conn.executeQuery(insertReturning("read-session"))) {
                return count(result);
            }
        }));

        assertThat(committedRows("read-session")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a write in an isolated read session is refused")
    void isolatedReadSessionRefusesTheWrite() throws SQLException {
        assertThatThrownBy(() -> executor.inReadSession(TransactionIsolation.REPEATABLE_READ,
                session -> session.query(conn -> conn.executeQuery(insertReturning("isolated-session")))))
                .isInstanceOf(PersistenceProviderException.class)
                .satisfies(failure -> assertSqlState(failure, "25006"));

        assertThat(committedRows("isolated-session")).isZero();
    }

    @Test
    @DisplayName("a commit that fails on a deferred constraint makes executeQuery throw, prepared")
    void deferredConstraintFailsThePreparedQuery() {
        assertThatThrownBy(() -> executor.query(conn -> {
            try (PersistenceStatement stmt =
                         conn.prepare("INSERT INTO deferred_probe(id) VALUES (?) RETURNING id")) {
                return stmt.bindInt(0, 1).executeQuery();
            }
        }))
                .isInstanceOf(PersistenceProviderException.class)
                .satisfies(failure -> assertSqlState(failure, "23505"));

        assertPooledConnectionUsable();
    }

    @Test
    @DisplayName("a commit that fails on a deferred constraint makes executeQuery throw, parameterless")
    void deferredConstraintFailsTheParameterlessQuery() {
        assertThatThrownBy(() -> executor.query(conn ->
                conn.executeQuery("INSERT INTO deferred_probe(id) VALUES (1) RETURNING id")))
                .isInstanceOf(PersistenceProviderException.class)
                .satisfies(failure -> assertSqlState(failure, "23505"));

        assertPooledConnectionUsable();
    }

    @Test
    @DisplayName("a session setting made by a standalone SELECT does not survive the pool return")
    void selectIsNotCommitted() {
        executor.query(conn -> {
            try (QueryResult result = conn.executeQuery("SELECT set_config('probe.leak', 'set', false)")) {
                return count(result);
            }
        });

        String seenByNextBorrower = executor.query(conn -> {
            try (QueryResult result = conn.executeQuery("SELECT current_setting('probe.leak', true)")) {
                return result.next() ? result.row().getString(0) : null;
            }
        });

        assertThat(seenByNextBorrower).isNullOrEmpty();
    }

    @Test
    @DisplayName("a write made by a function called from a SELECT is not persisted")
    void writingFunctionIsNotPersisted() throws SQLException {
        executor.query(conn -> {
            try (QueryResult result = conn.executeQuery("SELECT write_probe('function')")) {
                return count(result);
            }
        });

        assertThat(committedRows("function")).isZero();
    }

    @Test
    @DisplayName("the commit of a write ends the cursor of an earlier standalone result")
    void laterWriteEndsAnEarlierCursor() {
        try (PersistenceConnection conn = engine.openConnection();
             QueryResult earlier = conn.executeQuery("SELECT g FROM generate_series(1, 200) AS g")) {
            assertThat(earlier.next()).isTrue();
            conn.executeQuery(insertReturning("cursor-ender")).close();

            // The rows already fetched are still handed out; the next fetch has no portal to read.
            assertThatThrownBy(() -> count(earlier)).isInstanceOf(PersistenceProviderException.class);
        }
    }

    @Test
    @DisplayName("the same insert through executeUpdate is persisted")
    void plainInsertThroughQueryIsPersisted() throws SQLException {
        // Guards the fixture: the same path with executeUpdate must pass, or the test above would
        // fail for a reason that has nothing to do with RETURNING.
        executor.query(conn -> {
            try (PersistenceStatement stmt = conn.prepare("INSERT INTO returning_probe(value) VALUES (?)")) {
                return stmt.bindString(0, "plain").executeUpdate();
            }
        });

        assertThat(committedRows("plain")).isEqualTo(1L);
    }

    private static String insertReturning(String value) {
        return "INSERT INTO returning_probe(value) VALUES ('" + value + "') RETURNING id";
    }

    private static long count(QueryResult result) {
        long rows = 0;
        while (result.next()) {
            rows++;
        }
        return rows;
    }

    private static void assertSqlState(Throwable failure, String sqlState) {
        assertThat(((PersistenceProviderException) failure).rawArgs()[0]).isEqualTo(sqlState);
    }

    private static void assertPooledConnectionUsable() {
        Long one = executor.query(conn -> {
            try (QueryResult result = conn.executeQuery("SELECT count(*) FROM deferred_probe")) {
                return result.next() ? result.row().getLong(0) : null;
            }
        });
        assertThat(one).isEqualTo(1L);
    }

    private static long uncheckedCommittedRows(String value) {
        try {
            return committedRows(value);
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static long committedRows(String value) throws SQLException {
        try (Connection conn = plainConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM returning_probe WHERE value = ?")) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        }
    }

    private static Connection plainConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
