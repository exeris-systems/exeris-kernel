/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.core.persistence.TransactionOrchestrator;
import eu.exeris.kernel.core.persistence.TransactionRetryPolicy;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.tck.contract.persistence.AbstractNestedTransactionTck;
import org.junit.jupiter.api.DisplayName;

import java.util.Map;

/**
 * Community binding of the nested-call contract outside a request session, where every open is a
 * fresh pooled connection.
 */
@DisplayName("Community: nested transactions, unpinned engine")
class CommunityNestedTransactionTckTest extends AbstractNestedTransactionTck {

    @Override
    protected PersistenceEngine createEngine() {
        PersistenceEngine engine = new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                "jdbc:h2:mem:nested_tx_tck_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 4, 1, 1_000L, 60_000L, 600_000L, false, false, false, 0, Map.of()));
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeUpdate("CREATE TABLE ledger (id varchar(80) NOT NULL)");
        }
        return engine;
    }

    @Override
    protected TransactionalExecutor createExecutor(PersistenceEngine engine, int maxAttempts) {
        return new TransactionOrchestrator(engine, maxAttempts == 1
                ? TransactionRetryPolicy.NONE
                : TransactionRetryPolicy.exponential(maxAttempts, 1L));
    }

    @Override
    protected void writeRow(PersistenceConnection connection, String id) {
        connection.executeUpdate("INSERT INTO ledger (id) VALUES ('" + id + "')");
    }

    @Override
    protected int countRows(PersistenceConnection connection, String id) {
        try (QueryResult result = connection.executeQuery(
                "SELECT count(*) FROM ledger WHERE id = '" + id + "'")) {
            result.next();
            return (int) result.row().getLong(0);
        }
    }
}
