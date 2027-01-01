/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.tck.contract.flow.AbstractDurableFlowSnapshotStoreTck;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.time.Duration;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: JdbcFlowSnapshotStore durable-execution TCK (PostgreSQL)")
class CommunityJdbcDurableFlowSnapshotStoreTckIT extends AbstractDurableFlowSnapshotStoreTck {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static PersistenceEngine engine;

    @BeforeAll
    static void bootstrap() {
        engine = CommunityDurableStoreFixture.engine(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @AfterAll
    static void teardown() {
        engine.close();
    }

    @Override
    protected FlowSnapshotStore createStore() {
        CommunityDurableStoreFixture.truncate(engine);
        return new JdbcFlowSnapshotStore(engine, "tck-durable");
    }

    @Override
    protected void advanceStoreTime(FlowSnapshotStore target, Duration elapsed) {
        CommunityDurableStoreFixture.advanceStoreTime(engine, elapsed);
    }

    @Override
    protected void seedRowWithoutDurability(FlowSnapshotStore target, FlowSnapshot snapshot) {
        CommunityDurableStoreFixture.insertWithOlderColumns(engine, snapshot);
    }
}
