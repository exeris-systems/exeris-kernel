/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.core.persistence.TransactionOrchestrator;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.tck.contract.persistence.AbstractDedicatedRoutingTck;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/**
 * Community binding of {@link AbstractDedicatedRoutingTck} against a live PostgreSQL instance, with the
 * shared and the two dedicated databases in one server.
 *
 * <h2>Execution</h2>
 * <pre>mvn -pl exeris-kernel-community -am test -DincludedGroups=integration -DexcludedGroups=</pre>
 *
 * @since 1.0
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: DEDICATED routing TCK — live PostgreSQL binding")
class CommunityDedicatedRoutingTckIT extends AbstractDedicatedRoutingTck {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static final String SHARED_NAME = "tck_shared";
    private static final String NAME_A = "tck_ds_a";
    private static final String NAME_B = "tck_ds_b";

    @BeforeAll
    static void createDatabases() throws SQLException {
        createDatabase(SHARED_NAME, SHARED_DATABASE);
        createDatabase(NAME_A, DATASOURCE_A);
        createDatabase(NAME_B, DATASOURCE_B);
    }

    private static void createDatabase(String name, String marker) throws SQLException {
        try (Connection admin = connect(POSTGRES.getJdbcUrl());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + name);
        }
        try (Connection connection = connect(urlOf(name));
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + MARKER_TABLE + " (database_name VARCHAR(64) NOT NULL)");
            statement.execute("INSERT INTO " + MARKER_TABLE + " (database_name) VALUES ('" + marker + "')");
        }
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static String urlOf(String database) {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ':'
                + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + '/' + database;
    }

    @Override
    protected PersistenceEngine createDedicatedRoutingEngine() {
        return engine(false);
    }

    @Override
    protected PersistenceEngine createRlsEnabledDedicatedRoutingEngine() {
        return engine(true);
    }

    @Override
    protected TransactionalExecutor createTransactionalExecutor(PersistenceEngine engine) {
        return new TransactionOrchestrator(engine);
    }

    private static PersistenceEngine engine(boolean rlsEnabled) {
        PersistenceConfig shared = new PersistenceConfig(
                urlOf(SHARED_NAME), POSTGRES.getUsername(), POSTGRES.getPassword(),
                MAX_POOL_SIZE, 1, 2_000L, 60_000L, 600_000L, rlsEnabled, false, false, 0, Map.of(),
                Map.of(DATASOURCE_A, dedicated(NAME_A), DATASOURCE_B, dedicated(NAME_B)));
        return new CommunityPersistenceProvider().createEngine(shared);
    }

    private static PersistenceConfig dedicated(String database) {
        return new PersistenceConfig(urlOf(database), POSTGRES.getUsername(), POSTGRES.getPassword(),
                MAX_POOL_SIZE, 1, 2_000L, 60_000L, 600_000L, false, false, false, 0, Map.of());
    }
}
