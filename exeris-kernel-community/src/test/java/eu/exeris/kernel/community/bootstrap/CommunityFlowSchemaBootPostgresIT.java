/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.context.KernelProviders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The flow snapshot table check against PostgreSQL: schema resolution through the connection's
 * {@code search_path}, and roles that hold no DDL rights. Every test creates its own database.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: flow persistence checks its snapshot table at boot (PostgreSQL)")
class CommunityFlowSchemaBootPostgresIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static final Map<String, String> FLOW_ON = Map.of("exeris.flow.persistenceEnabled", "true");
    private static final Map<String, String> FLOW_ON_WITH_MIGRATIONS = Map.of(
            "exeris.flow.persistenceEnabled", "true",
            "exeris.persistence.runMigrations", "true");

    @Test
    @DisplayName("empty database: the boot fails, naming the table and persistence.runMigrations")
    void failsOnEmptyDatabase() throws SQLException {
        String url = newDatabase();

        assertThatThrownBy(() -> boot(url, FLOW_ON))
                .hasStackTraceContaining("exeris_saga_state is not visible")
                .hasStackTraceContaining("persistence.runMigrations");
    }

    @Test
    @DisplayName("table already applied: a boot without persistence.runMigrations succeeds")
    void bootsWhenTheTableExists() throws Exception {
        String url = newDatabase();
        boot(url, FLOW_ON_WITH_MIGRATIONS);

        assertThat(boot(url, FLOW_ON)).isTrue();
    }

    @Test
    @DisplayName("table without the later columns: the boot fails, naming them and persistence.runMigrations")
    void failsWhenColumnsAreMissing() throws Exception {
        String url = newDatabase();
        boot(url, FLOW_ON_WITH_MIGRATIONS);
        execute(url, "ALTER TABLE exeris_saga_state DROP COLUMN trace_state");
        execute(url, "ALTER TABLE exeris_saga_state DROP COLUMN wake_pending");

        assertThatThrownBy(() -> boot(url, FLOW_ON))
                .hasStackTraceContaining("lacks the column(s) trace_state, wake_pending")
                .hasStackTraceContaining("persistence.runMigrations");
    }

    @Test
    @DisplayName("table in another schema than the search_path: the boot fails")
    void failsWhenTheTableIsOutsideTheSearchPath() throws Exception {
        String url = newDatabase();
        boot(url, FLOW_ON_WITH_MIGRATIONS);
        execute(url, "CREATE SCHEMA other");

        assertThatThrownBy(() -> boot(withSchema(url, "other"), FLOW_ON))
                .hasStackTraceContaining("exeris_saga_state is not visible");
    }

    @Test
    @DisplayName("table only in the connection's schema: the boot succeeds")
    void bootsWhenTheTableIsInTheConnectionSchema() throws Exception {
        String url = newDatabase();
        execute(url, "CREATE SCHEMA app");
        boot(withSchema(url, "app"), FLOW_ON_WITH_MIGRATIONS);

        assertThat(boot(withSchema(url, "app"), FLOW_ON)).isTrue();
    }

    @Test
    @DisplayName("a role holding only DML rights on the table boots")
    void bootsForARoleWithoutDdlRights() throws Exception {
        String url = newDatabase();
        boot(url, FLOW_ON_WITH_MIGRATIONS);
        String role = newRole(url);
        execute(url, "GRANT SELECT, INSERT, UPDATE, DELETE ON exeris_saga_state TO " + role);

        assertThat(boot(url, role, role, FLOW_ON)).isTrue();
    }

    @Test
    @DisplayName("a role that may not read the table fails the boot without reporting it missing")
    void permissionFailureIsNotReportedAsMissingTable() throws Exception {
        String url = newDatabase();
        boot(url, FLOW_ON_WITH_MIGRATIONS);
        String role = newRole(url);

        assertThatThrownBy(() -> boot(url, role, role, FLOW_ON))
                .hasStackTraceContaining("Could not verify the flow snapshot table exeris_saga_state")
                .hasStackTraceContaining("permission denied")
                .satisfies(thrown -> assertThat(stackTrace(thrown))
                        .doesNotContain("is not visible"));
    }

    @Test
    @DisplayName("a role without USAGE on the table's schema: the message names that cause")
    void missingSchemaUsageIsNamedAsACause() throws Exception {
        String url = newDatabase();
        execute(url, "CREATE SCHEMA app");
        String inApp = withSchema(url, "app");
        boot(inApp, FLOW_ON_WITH_MIGRATIONS);
        String role = newRole(url);
        execute(url, "GRANT SELECT ON app.exeris_saga_state TO " + role);

        assertThatThrownBy(() -> boot(inApp, role, role, FLOW_ON))
                .hasStackTraceContaining("exeris_saga_state is not visible")
                .hasStackTraceContaining("lacks USAGE on its schema");
    }

    private static boolean boot(String url, Map<String, String> properties) throws Exception {
        return boot(url, POSTGRES.getUsername(), POSTGRES.getPassword(), properties);
    }

    private static boolean boot(String url, String username, String password,
                                Map<String, String> properties) throws Exception {
        AtomicBoolean storeBound = new AtomicBoolean();
        FlowSchemaBoot.boot(url, username, password, properties,
                () -> storeBound.set(KernelProviders.FLOW_SNAPSHOT_STORE.isBound()));
        return storeBound.get();
    }

    private static String stackTrace(Throwable thrown) {
        java.io.StringWriter out = new java.io.StringWriter();
        thrown.printStackTrace(new java.io.PrintWriter(out));
        return out.toString();
    }

    private static String newDatabase() throws SQLException {
        String name = "flow_" + UUID.randomUUID().toString().replace("-", "");
        execute(POSTGRES.getJdbcUrl(), "CREATE DATABASE " + name);
        return POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name);
    }

    /** Creates a login role whose password equals its name. */
    private static String newRole(String url) throws SQLException {
        String role = "app_" + UUID.randomUUID().toString().replace("-", "");
        execute(url, "CREATE ROLE " + role + " LOGIN PASSWORD '" + role + "'");
        return role;
    }

    private static String withSchema(String url, String schema) {
        return url + (url.indexOf('?') < 0 ? '?' : '&') + "currentSchema=" + schema;
    }

    private static void execute(String url, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                url, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
