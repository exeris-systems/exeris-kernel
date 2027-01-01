/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import com.zaxxer.hikari.HikariDataSource;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community persistence — the dedicated login limit against live PostgreSQL")
class CommunityDedicatedPoolLoginTimeoutIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    @Test
    @DisplayName("a query on an established connection runs longer than the login limit")
    void loginLimitDoesNotBoundQueries() throws SQLException {
        PersistenceConfig config = new PersistenceConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword(), 1, 0, 10_000L, 60_000L, 600_000L,
                false, false, false, 16, Map.of());

        try (HikariDataSource pool = CommunityHikariSupport.buildDedicatedPool(config, "live", 1);
             Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT 1 FROM pg_sleep(3)")) {
            assertThat(pool.getDataSourceProperties()).containsEntry("loginTimeout", "1");
            assertThat(rows.next()).isTrue();
        }
    }
}
