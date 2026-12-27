/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.persistence;

import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionInterceptor;
import eu.exeris.kernel.spi.persistence.EngineStats;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceHealthStatus;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.spi.security.StorageContext;
import eu.exeris.kernel.tck.contract.persistence.AbstractNestedTransactionTck;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Core bindings of the nested-call contract: {@link TransactionOrchestrator} over an in-memory
 * ledger, with and without a connection pinned to the caller's scope.
 */
@DisplayName("Core TCK: TransactionOrchestrator ← AbstractNestedTransactionTck")
class NestedTransactionTckTest {

    @Nested
    @DisplayName("an engine that opens a fresh connection every time")
    class Unpinned extends LedgerBinding {
    }

    @Nested
    @DisplayName("an engine that pins a connection to the scope")
    class Pinned extends LedgerBinding {

        @Override
        protected boolean pinsConnection() {
            return true;
        }

        @Override
        protected void inEngineScope(PersistenceEngine engine, Runnable body) {
            ScopedValue.where(LedgerEngine.PIN, new LedgerConnection(((LedgerEngine) engine).rows, true)).run(body);
        }

        @Override
        protected Runnable carryEngineScope(Runnable task) {
            LedgerConnection pin = LedgerEngine.PIN.get();
            return () -> ScopedValue.where(LedgerEngine.PIN, pin).run(task);
        }
    }

    private abstract static class LedgerBinding extends AbstractNestedTransactionTck {

        @Override
        protected PersistenceEngine createEngine() {
            return new LedgerEngine();
        }

        @Override
        protected TransactionalExecutor createExecutor(PersistenceEngine engine, int maxAttempts) {
            return new TransactionOrchestrator(engine, maxAttempts == 1
                    ? TransactionRetryPolicy.NONE
                    : TransactionRetryPolicy.exponential(maxAttempts, 1L));
        }

        @Override
        protected void writeRow(PersistenceConnection connection, String id) {
            connection.executeUpdate(id);
        }

        @Override
        protected void failStatement(PersistenceConnection connection) {
            ((LedgerConnection) connection).fail();
        }

        @Override
        protected int countRows(PersistenceConnection connection, String id) {
            return ((LedgerConnection) connection).count(id);
        }
    }

    /** Hands out connections over one list of committed rows. */
    private static final class LedgerEngine implements PersistenceEngine {

        private static final ScopedValue<LedgerConnection> PIN = ScopedValue.newInstance();

        private final Queue<String> rows = new ConcurrentLinkedQueue<>();

        @Override
        public PersistenceConnection openConnection() {
            return PIN.isBound() ? PIN.get() : new LedgerConnection(rows, false);
        }

        @Override
        public PersistenceConnection openConnection(StorageContext storageContext) {
            return openConnection();
        }

        @Override
        public PersistenceHealthStatus healthCheckDetailed() {
            return PersistenceHealthStatus.ok(0L);
        }

        @Override
        public void registerInterceptor(ConnectionInterceptor interceptor) {
            throw new UnsupportedOperationException("not used by this contract");
        }

        @Override
        public EngineStats stats() {
            return EngineStats.empty();
        }

        @Override
        public boolean canServiceRequest() {
            return true;
        }

        @Override
        public void close() {
            rows.clear();
        }
    }

    /** Autocommits a write outside a transaction; a pinned connection ignores {@code close()}. */
    private static final class LedgerConnection implements PersistenceConnection {

        private final Queue<String> committed;
        private final boolean pinned;
        private final List<String> uncommitted = new ArrayList<>();
        private boolean transaction;
        private boolean aborted;
        private boolean open = true;

        private LedgerConnection(Queue<String> committed, boolean pinned) {
            this.committed = committed;
            this.pinned = pinned;
        }

        private int count(String id) {
            return Collections.frequency(uncommitted, id) + Collections.frequency(committed, id);
        }

        /** Aborts the open transaction, as PostgreSQL does at a failed statement. */
        private void fail() {
            aborted = transaction;
            throw PersistenceProviderException.queryFailed("42P01", "forced statement failure", null);
        }

        @Override
        public long executeUpdate(String id) {
            if (transaction) {
                uncommitted.add(id);
            } else {
                committed.add(id);
            }
            return 1L;
        }

        @Override
        public void beginTransaction() {
            if (transaction) {
                throw new IllegalStateException("a transaction is already open");
            }
            transaction = true;
        }

        @Override
        public void beginTransaction(TransactionIsolation isolation, boolean readOnly) {
            beginTransaction();
        }

        @Override
        public void commit() {
            if (aborted) {
                throw PersistenceProviderException.queryFailed("25P02", "the transaction is aborted", null);
            }
            committed.addAll(uncommitted);
            rollback();
        }

        @Override
        public void rollback() {
            uncommitted.clear();
            aborted = false;
            transaction = false;
        }

        @Override
        public boolean inTransaction() {
            return transaction;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            if (!pinned) {
                rollback();
                open = false;
            }
        }

        @Override
        public PersistenceStatement prepare(String sql) {
            throw new UnsupportedOperationException("not used by this contract");
        }

        @Override
        public QueryResult executeQuery(String sql) {
            throw new UnsupportedOperationException("not used by this contract");
        }
    }
}
