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
import org.junit.jupiter.api.DisplayName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/**
 * Community binding of {@link AbstractDedicatedRoutingTck} over three in-memory H2 databases, so the
 * contract runs in the default build. {@link CommunityDedicatedRoutingTckIT} binds it over PostgreSQL.
 *
 * @since 1.0
 */
@DisplayName("Community: DEDICATED routing TCK (H2)")
class CommunityDedicatedRoutingTckTest extends AbstractDedicatedRoutingTck {

    private final String run = "dedicated_tck_" + System.nanoTime();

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

    private PersistenceEngine engine(boolean rlsEnabled) {
        PersistenceConfig shared = new PersistenceConfig(
                seededDatabase("shared", SHARED_DATABASE), "sa", "",
                MAX_POOL_SIZE, 1, 2_000L, 60_000L, 600_000L, rlsEnabled, false, false, 0, Map.of(),
                Map.of(DATASOURCE_A, dedicated("a", DATASOURCE_A),
                        DATASOURCE_B, dedicated("b", DATASOURCE_B)));
        return new CommunityPersistenceProvider().createEngine(shared);
    }

    private PersistenceConfig dedicated(String suffix, String marker) {
        return new PersistenceConfig(seededDatabase(suffix, marker), "sa", "",
                MAX_POOL_SIZE, 1, 2_000L, 60_000L, 600_000L, false, false, false, 0, Map.of());
    }

    private String seededDatabase(String suffix, String marker) {
        String url = "jdbc:h2:mem:" + run + '_' + suffix + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + MARKER_TABLE
                    + " (database_name VARCHAR(64) NOT NULL)");
            statement.execute("DELETE FROM " + MARKER_TABLE);
            statement.execute("INSERT INTO " + MARKER_TABLE + " (database_name) VALUES ('" + marker + "')");
        } catch (SQLException e) {
            throw new IllegalStateException("Could not seed " + url, e);
        }
        return url;
    }
}
