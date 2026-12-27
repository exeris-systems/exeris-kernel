/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.persistence;

import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.spi.security.StorageContext;

/**
 * The connection an executor call holds for the duration of its callback, bound so that a
 * transactional call made from inside the callback can find it.
 *
 * <p>Looked up by engine identity rather than by executor instance, because several executors may
 * serve one engine and a nested call must join whichever of them opened the transaction. Scopes of
 * different engines chain through {@code parent}.
 *
 * <p>A scope is either <em>managed</em>, where the executor began the transaction and decides how
 * it ends, or <em>caller-managed</em> ({@code execute()}), where the work does both. Only a managed
 * scope can be joined: rollback-only cannot be honoured on a boundary the executor does not end.
 *
 * <p>Confined to the owner thread; the mutable state is plain for that reason.
 */
// The class is the whole nested-call rule: each refusal is one small method, and their sum is what
// the class-level complexity and method counts measure.
@SuppressWarnings({"PMD.CyclomaticComplexity", "PMD.TooManyMethods"})
final class TransactionScope implements Runnable {

    private static final String ACTIVE_SQL_TRANSACTION = "25001";
    private static final String READ_ONLY_SQL_TRANSACTION = "25006";
    private static final String IN_FAILED_SQL_TRANSACTION = "25P02";

    /** Ends the walk over a cause chain that loops. */
    private static final int MAX_CAUSE_DEPTH = 64;

    private static final ScopedValue<TransactionScope> ACTIVE = ScopedValue.newInstance();

    private final PersistenceEngine engine;
    private final PersistenceConnection connection;
    private final StorageContext context;
    private final TransactionIsolation isolation;
    private final boolean readOnly;
    private final TransactionalExecutor.TransactionalWork work;
    private final Thread owner;
    private final TransactionScope parent;
    private Throwable rollbackCause;

    private TransactionScope(PersistenceEngine engine,
                             PersistenceConnection connection,
                             StorageContext context,
                             TransactionIsolation isolation,
                             boolean readOnly,
                             TransactionalExecutor.TransactionalWork work) {
        this.engine = engine;
        this.connection = connection;
        this.context = context;
        this.isolation = isolation;
        this.readOnly = readOnly;
        this.work = work;
        this.owner = Thread.currentThread();
        this.parent = ACTIVE.isBound() ? ACTIVE.get() : null;
    }

    /** A scope for a transaction the executor has begun and will end. */
    /* default */ static TransactionScope managed(PersistenceEngine engine,
                                                  PersistenceConnection connection,
                                                  StorageContext context,
                                                  TransactionIsolation isolation,
                                                  boolean readOnly,
                                                  TransactionalExecutor.TransactionalWork work) {
        return new TransactionScope(engine, connection, context, isolation, readOnly, work);
    }

    /** A scope for a connection whose transaction boundary belongs to the work. */
    /* default */ static TransactionScope callerManaged(PersistenceEngine engine,
                                                        PersistenceConnection connection,
                                                        StorageContext context,
                                                        TransactionalExecutor.TransactionalWork work) {
        return new TransactionScope(engine, connection, context, null, false, work);
    }

    /**
     * The nearest scope on {@code engine} that currently has a transaction, or {@code null}.
     */
    // Engine identity: a decorator or a second engine over one database is a different engine,
    // whatever equals() would say.
    @SuppressWarnings("PMD.CompareObjectsWithEquals")
    /* default */ static TransactionScope enclosing(PersistenceEngine engine) {
        TransactionScope scope = ACTIVE.isBound() ? ACTIVE.get() : null;
        while (scope != null) {
            if (scope.engine == engine && scope.hasTransaction()) {
                return scope;
            }
            scope = scope.parent;
        }
        return null;
    }

    /** Runs the work this scope was created for, with the scope bound. */
    /* default */ void runBound() {
        ScopedValue.where(ACTIVE, this).run(this);
    }

    /** Runs {@code operation} with this scope bound. */
    /* default */ <T> T callBound(ScopedValue.CallableOp<T, RuntimeException> operation) {
        return ScopedValue.where(ACTIVE, this).call(operation);
    }

    @Override
    public void run() {
        work.run(connection);
    }

    /* default */ PersistenceConnection connection() {
        return connection;
    }

    private boolean hasTransaction() {
        return isolation != null || connection.inTransaction();
    }

    /**
     * Refuses a managed write that this transaction cannot honour. Touches nothing.
     */
    /* default */ void requireJoinableWrite(StorageContext requested,
                                            TransactionIsolation requestedIsolation,
                                            boolean requestedReadOnly) {
        requireReachable(requested);
        requireManaged();
        requireNotStronger(requestedIsolation);
        if (readOnly && !requestedReadOnly) {
            throw PersistenceProviderException.queryFailed(READ_ONLY_SQL_TRANSACTION,
                    "a read-write call cannot join a read-only transaction", null);
        }
    }

    /**
     * Refuses a read session that this transaction cannot honour. Touches nothing.
     */
    /* default */ void requireJoinableRead(StorageContext requested,
                                           TransactionIsolation requestedIsolation) {
        requireReachable(requested);
        if (isolation != null) {
            requireNotStronger(requestedIsolation);
        } else if (requestedIsolation != TransactionIsolation.READ_COMMITTED) {
            requireManaged();
        }
    }

    /**
     * Refuses a call from another thread, or for another storage context: a connection serves one
     * thread, and its isolation keys are not switched inside a transaction.
     */
    // Thread identity is the only correct confinement check.
    @SuppressWarnings("PMD.CompareObjectsWithEquals")
    /* default */ void requireReachable(StorageContext requested) {
        if (Thread.currentThread() != owner) {
            throw refused("the enclosing transaction belongs to another thread");
        }
        if (!sameContext(context, requested)) {
            throw refused("the storage context differs from that of the enclosing transaction");
        }
    }

    private void requireManaged() {
        if (isolation == null) {
            throw refused("the enclosing execute() work owns its transaction boundary");
        }
    }

    private void requireNotStronger(TransactionIsolation requested) {
        if (requested.compareTo(isolation) > 0) {
            throw refused("the requested isolation is stronger than that of the enclosing transaction");
        }
    }

    /**
     * Records the failure of a joined call. A managed scope then ends in rollback; a
     * caller-managed one has no outcome for the executor to change.
     */
    /* default */ void markRollbackOnly(Throwable failure) {
        if (rollbackCause == null || !isRetryable(rollbackCause) && isRetryable(failure)) {
            rollbackCause = failure;
        }
    }

    /**
     * Whether {@code failure} is a persistence failure or was caused by one. A callback may wrap the
     * failure of a statement, and the database has aborted the transaction all the same.
     */
    /* default */ static boolean isPersistenceFailure(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof PersistenceProviderException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * Throws if a joined call failed, so that the transaction is not committed.
     */
    /* default */ void requireCommittable() {
        if (rollbackCause == null) {
            return;
        }
        if (isRetryable(rollbackCause)) {
            throw (PersistenceProviderException) rollbackCause;
        }
        throw PersistenceProviderException.queryFailed(IN_FAILED_SQL_TRANSACTION,
                "transaction is rollback-only because a joined call failed", rollbackCause);
    }

    /**
     * The failure that decides what follows a rollback when {@code thrown} left the outermost
     * work. A retryable failure of a joined call prevails over it, and carries it as suppressed:
     * the database aborted the transaction, so whatever the work threw afterwards, its own
     * wrapper of that failure included, does not describe an outcome a retry cannot change.
     */
    // Identity: a throwable must not be suppressed on itself.
    @SuppressWarnings("PMD.CompareObjectsWithEquals")
    /* default */ RuntimeException prevailing(RuntimeException thrown) {
        if (!isRetryable(rollbackCause)) {
            return thrown;
        }
        PersistenceProviderException retryable = (PersistenceProviderException) rollbackCause;
        if (retryable != thrown) {
            retryable.addSuppressed(thrown);
        }
        return retryable;
    }

    /**
     * Refuses a connection that already has a transaction this executor did not begin, before
     * anything on it is begun, committed or rolled back.
     */
    /* default */ static void requireNoForeignTransaction(PersistenceConnection connection) {
        if (connection.inTransaction()) {
            throw refused("the connection already has a transaction this executor did not begin");
        }
    }

    /**
     * The SPI retry predicate: only {@code 40001} (serialization failure) and {@code 40P01}
     * (deadlock detected). {@link PersistenceErrorTranslator#isRetryable(String)} is broader, for
     * message hints, and must not replace this one.
     */
    /* default */ static boolean isRetryable(Throwable failure) {
        if (failure instanceof PersistenceProviderException ppe) {
            Object[] args = ppe.rawArgs();
            if (args != null && args.length > 0 && args[0] instanceof String sqlState) {
                return "40001".equals(sqlState) || "40P01".equals(sqlState);
            }
        }
        return false;
    }

    private static PersistenceProviderException refused(String detail) {
        return PersistenceProviderException.queryFailed(ACTIVE_SQL_TRANSACTION, detail, null);
    }

    private static boolean sameContext(StorageContext held, StorageContext requested) {
        return held.equals(requested)
                || held.strategy() == requested.strategy()
                && held.isolationKey().equals(requested.isolationKey())
                && held.schemaName().equals(requested.schemaName())
                && held.dataSourceKey().equals(requested.dataSourceKey())
                && held.sharedScopeKey().equals(requested.sharedScopeKey())
                && held.attributes().equals(requested.attributes());
    }
}
