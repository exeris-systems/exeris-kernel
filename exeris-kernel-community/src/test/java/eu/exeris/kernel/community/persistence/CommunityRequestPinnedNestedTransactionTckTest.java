/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Community binding of the nested-call contract inside a request session, bound the way the HTTP
 * dispatcher binds it, so every open returns the request's one connection.
 */
@DisplayName("Community: nested transactions, request-pinned engine")
class CommunityRequestPinnedNestedTransactionTckTest extends CommunityNestedTransactionTckTest {

    @Override
    protected boolean pinsConnection() {
        return true;
    }

    @Override
    protected void inEngineScope(PersistenceEngine engine, Runnable body) {
        PersistenceSessionBox box =
                new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);
        try {
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box).run(body);
        } finally {
            box.release();
        }
    }

    @Test
    @DisplayName("the affinity of a request session follows its scope key, its engine and its release")
    void affinityOfARequestSession() {
        ImmutableStorageContext tenant = ImmutableStorageContext.shared("tenant-a");
        ImmutableStorageContext unroutable = ImmutableStorageContext.dedicated("tenant-a", "nowhere");
        try (PersistenceEngine engine = createEngine(); PersistenceEngine other = createEngine()) {
            PersistenceSessionBox box =
                    new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box).run(() -> {
                assertThat(engine.connectionAffinity(tenant)).isEqualTo(ConnectionAffinity.PINNED);
                assertThat(engine.connectionAffinity(unroutable)).isEqualTo(ConnectionAffinity.UNKNOWN);
                assertThat(other.connectionAffinity(tenant)).isEqualTo(ConnectionAffinity.INDEPENDENT);
                assertThat(engine.stats().activeConnections()).isZero();

                engine.openConnection(tenant).close();

                assertThat(engine.connectionAffinity(tenant)).isEqualTo(ConnectionAffinity.PINNED);
                assertThat(engine.connectionAffinity(ImmutableStorageContext.GLOBAL))
                        .isEqualTo(ConnectionAffinity.INDEPENDENT);

                box.release();

                assertThat(engine.connectionAffinity(tenant)).isEqualTo(ConnectionAffinity.UNKNOWN);
                assertThatThrownBy(() -> engine.openConnection(tenant))
                        .isInstanceOf(IllegalStateException.class);
            });
        }
    }

    @Override
    protected Runnable carryEngineScope(Runnable task) {
        PersistenceSessionBox box = PersistenceSessionBox.currentOrNull();
        return () -> ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box).run(task);
    }
}
