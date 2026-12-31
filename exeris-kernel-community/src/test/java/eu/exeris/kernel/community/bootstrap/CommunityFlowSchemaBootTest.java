/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Community: flow persistence checks its snapshot table at boot (H2)")
class CommunityFlowSchemaBootTest {

    private static final Map<String, String> FLOW_PERSISTENCE_ON =
            Map.of("exeris.flow.persistenceEnabled", "true");

    @Test
    @DisplayName("empty database: the boot fails, naming the table and persistence.runMigrations")
    void failsOnEmptyDatabase() {
        String url = h2Url("flow_empty");

        assertThatThrownBy(() -> FlowSchemaBoot.boot(url, "sa", "", FLOW_PERSISTENCE_ON, () -> { }))
                .hasStackTraceContaining("exeris_saga_state is not visible")
                .hasStackTraceContaining("persistence.runMigrations");
    }

    @Test
    @DisplayName("database holding other tables only: the boot fails the same way")
    void failsWhenOnlyOtherTablesExist() throws SQLException {
        String url = h2Url("flow_other_tables");
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE unrelated (id INT PRIMARY KEY)");
        }

        assertThatThrownBy(() -> FlowSchemaBoot.boot(url, "sa", "", FLOW_PERSISTENCE_ON, () -> { }))
                .hasStackTraceContaining("exeris_saga_state is not visible")
                .hasStackTraceContaining("persistence.runMigrations");
    }

    @Test
    @DisplayName("empty database with persistence.runMigrations=true boots")
    void bootsWhenMigrationsCreateTheTable() {
        Map<String, String> properties = Map.of(
                "exeris.flow.persistenceEnabled", "true",
                "exeris.persistence.runMigrations", "true");
        AtomicBoolean booted = new AtomicBoolean();

        assertThatCode(() -> FlowSchemaBoot.boot(h2Url("flow_migrated"), "sa", "", properties,
                () -> booted.set(KernelProviders.FLOW_SNAPSHOT_STORE.isBound())))
                .doesNotThrowAnyException();
        assertThat(booted).isTrue();
    }

    @Test
    @DisplayName("table without the later columns: the boot fails, naming them and persistence.runMigrations")
    void failsWhenColumnsAreMissing() throws Exception {
        String url = h2Url("flow_old_columns");
        FlowSchemaBoot.boot(url + ";MODE=PostgreSQL", "sa", "",
                Map.of("exeris.flow.persistenceEnabled", "true",
                        "exeris.persistence.runMigrations", "true"), () -> { });
        try (Connection connection = DriverManager.getConnection(url + ";MODE=PostgreSQL", "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE exeris_saga_state DROP COLUMN trace_state");
            statement.execute("ALTER TABLE exeris_saga_state DROP COLUMN wake_pending");
        }

        assertThatThrownBy(() -> FlowSchemaBoot.boot(url + ";MODE=PostgreSQL", "sa", "",
                FLOW_PERSISTENCE_ON, () -> { }))
                .hasStackTraceContaining("lacks the column(s) trace_state, wake_pending")
                .hasStackTraceContaining("persistence.runMigrations");
    }

    @Test
    @DisplayName("flow persistence off: an empty database boots")
    void bootsWithoutTheTableWhenFlowPersistenceIsOff() {
        AtomicBoolean booted = new AtomicBoolean();

        assertThatCode(() -> FlowSchemaBoot.boot(h2Url("flow_off"), "sa", "",
                Map.of("exeris.flow.persistenceEnabled", "false"), () -> booted.set(true)))
                .doesNotThrowAnyException();
        assertThat(booted).isTrue();
    }

    @Test
    @DisplayName("a connection failure fails the subsystem without reporting a missing table")
    void connectionFailureIsNotReportedAsMissingTable() {
        PersistenceEngine engine = Mockito.mock(PersistenceEngine.class);
        Mockito.when(engine.openConnection(ImmutableStorageContext.GLOBAL)).thenThrow(PersistenceProviderException.bootstrapFailure(
                "test", "jdbc:h2:mem:unreachable", new SQLException("connection refused", "08001")));
        ConfigProvider config = Mockito.mock(ConfigProvider.class);
        Mockito.when(config.getBoolean("flow.persistenceEnabled")).thenReturn(Optional.of(true));
        CommunityBootstrapServices.setSharedPersistenceEngine(engine);
        try {
            CommunityFlowSubsystem subsystem = new CommunityFlowSubsystem();

            assertThatThrownBy(() -> ScopedValue.where(KernelProviders.CURRENT_CONFIG, config)
                    .run(subsystem::initialize))
                    .hasMessageContaining("Could not verify the flow snapshot table exeris_saga_state")
                    .hasMessageNotContaining("is not visible")
                    .hasRootCauseMessage("connection refused");
        } finally {
            CommunityBootstrapServices.clearSharedPersistenceEngine();
        }
    }

    private static String h2Url(String name) {
        return "jdbc:h2:mem:" + name + '_' + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
    }
}
