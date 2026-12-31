/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.community.persistence.PersistenceSessionBox;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Community: a flow snapshot store call stays outside the request session")
class CommunityFlowSnapshotStoreScopeTest {

    @Test
    @DisplayName("a save inside a request transaction survives its rollback and does not pin the session")
    void savesOutsideTheRequestSession() {
        PersistenceEngine engine = CommunityDurableStoreFixture.engine(
                "jdbc:h2:mem:store_scope_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        try {
            JdbcFlowSnapshotStore store = new JdbcFlowSnapshotStore(engine, "scope-test");
            UUID id = UUID.randomUUID();
            PersistenceSessionBox session =
                    new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);

            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, session)
                    .where(KernelProviders.STORAGE_CONTEXT, ImmutableStorageContext.shared("tenant-a"))
                    .run(() -> {
                        store.save(snapshot(id));
                        assertThat(engine.connectionAffinity(ImmutableStorageContext.shared("tenant-b")))
                                .as("the session still holds no connection, so it would serve any scope")
                                .isEqualTo(ConnectionAffinity.PINNED);
                        try (PersistenceConnection request = engine.openConnection()) {
                            request.beginTransaction();
                            store.save(snapshot(UUID.randomUUID()));
                            request.rollback();
                        } finally {
                            session.release();
                        }
                    });

            assertThat(store.load(id.getMostSignificantBits(), id.getLeastSignificantBits())).isPresent();
            assertThat(store.listParked()).hasSize(2);
        } finally {
            engine.close();
        }
    }

    private static FlowSnapshot snapshot(UUID id) {
        return new FlowSnapshot(id.getMostSignificantBits(), id.getLeastSignificantBits(), "scope-saga", 0,
                FlowState.PARKED,
                Instant.parse("2026-05-02T10:00:00Z"), Instant.parse("2026-05-02T11:00:00Z"),
                new int[0], 0, new byte[0]);
    }
}
