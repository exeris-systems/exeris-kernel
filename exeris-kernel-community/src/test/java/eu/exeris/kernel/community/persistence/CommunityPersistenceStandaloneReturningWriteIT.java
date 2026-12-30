/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.core.persistence.TransactionOrchestrator;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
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

/**
 * A standalone write that returns rows is persisted like one that returns a count.
 *
 * <p>The pool baseline is {@code autoCommit=false}, and closing a connection rolls back whatever
 * transaction it is in. A write made through {@code executeUpdate} outside an explicit transaction is
 * committed when it completes. {@code INSERT ... RETURNING} goes through {@code executeQuery}, so
 * this suite pins that its row survives the return of the connection as well: the caller has already
 * received the generated values and no error.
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
