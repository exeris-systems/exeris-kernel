/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.tck.contract.persistence.AbstractPersistenceEngineTck;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Map;
import java.util.Optional;

/**
 * The {@link PersistenceEngine} contract against PostgreSQL, which has what the in-memory binding
 * lacks: a result held behind a portal that a commit destroys, and constraints checked at commit.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: PersistenceEngine TCK on PostgreSQL")
class CommunityPersistenceEnginePostgresTckIT extends AbstractPersistenceEngineTck {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    @Override
    protected PersistenceEngine createEngine() {
        return new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                4, 1, 5_000L, 60_000L, 600_000L,
                false, false, false, 0, Map.of()));
    }

    @Override
    protected Optional<CommitFailingWrite> commitFailingWrite(String table) {
        String insert = "INSERT INTO " + table + " (id) VALUES (1), (1)";
        return Optional.of(new CommitFailingWrite(
                "CREATE TABLE " + table + " (id BIGINT, UNIQUE (id) DEFERRABLE INITIALLY DEFERRED)",
                insert,
                insert + " RETURNING id"));
    }
}
