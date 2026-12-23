/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import org.junit.jupiter.api.DisplayName;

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

    @Override
    protected Runnable carryEngineScope(Runnable task) {
        PersistenceSessionBox box = PersistenceSessionBox.currentOrNull();
        return () -> ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box).run(task);
    }
}
