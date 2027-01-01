/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.community.persistence.CommunityPersistenceProvider;
import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.tck.contract.flow.AbstractSagaRollbackTck;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Map;

/** The store whose rows outlive the process; its refusals and conflicts come from a real database. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: Saga rollback TCK over JdbcFlowSnapshotStore (PostgreSQL)")
class CommunityJdbcSagaRollbackTckIT extends AbstractSagaRollbackTck {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static PersistenceEngine persistence;

    private final FlowSnapshotStore store = new JdbcFlowSnapshotStore(persistence, "saga-rollback-tck");

    @BeforeAll
    static void openPersistence() {
        persistence = new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                8, 1, 5_000L, 60_000L, 600_000L, false, false, false, 0,
                Map.of("run.migrations", "true")));
    }

    @AfterAll
    static void closePersistence() {
        if (persistence != null) {
            persistence.close();
        }
    }

    @Override
    protected FlowEngine createEngine(FlowSnapshotStore store, int maxConcurrentFlows) {
        return CommunitySagaRollbackTckTest.engineOver(store, maxConcurrentFlows);
    }

    @Override
    protected FlowSnapshotStore snapshotStore() {
        return store;
    }
}
