/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Map;

/**
 * The nested-call contract on PostgreSQL, which aborts a transaction at a failed statement; the H2
 * binding does not, so only this one reaches the refusal of an aborted commit.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: nested transactions on PostgreSQL")
class CommunityNestedTransactionPostgresIT extends CommunityNestedTransactionTckTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    @Override
    protected PersistenceEngine createEngine() {
        PersistenceEngine engine = new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                4, 1, 1_000L, 60_000L, 600_000L, false, false, false, 0, Map.of()));
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeUpdate("DROP TABLE IF EXISTS ledger");
            conn.executeUpdate("CREATE TABLE ledger (id varchar(80) NOT NULL)");
        }
        return engine;
    }
}
