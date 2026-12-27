/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.persistence;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Core: Virtual-Thread-native transaction lifecycle manager.
 *
 * <h2>Responsibility (The Brain)</h2>
 * <p>Canonical implementation of {@link TransactionalExecutor} (SPI). Replaces the
 * legacy {@code @Transactional} AOP pattern and thread-bound
 * {@code JdbcTransactionManager} / {@code SessionTransactionManager} with a
 * zero-ThreadLocal, pure-functional API built on Virtual Threads and {@link ScopedValue}.
 *
 * <h2>Usage</h2>
 * {@snippet lang="java" :
 * TransactionOrchestrator tx = new TransactionOrchestrator(
 *     KernelProviders.PERSISTENCE_ENGINE.get(),
 *     TransactionRetryPolicy.exponential(3, 50L));
 *
 * // Managed write — explicit bounds, auto commit/rollback
 * tx.executeManaged(conn -> {
 *     conn.prepare("INSERT INTO events (id, data) VALUES ($1, $2)")
 *         .bindString(0, id).bindBytes(1, payload).executeUpdate();
 * });
 *
 * // Read — no transaction, auto-closed connection
 * long count = tx.query(conn ->
 *     conn.executeQuery("SELECT count(*) FROM events")
 *         .row().getLong(0));
 * }
 *
 * <h2>Retry Semantics</h2>
 * <p>PostgreSQL {@code 40001} (serialization failure) and {@code 40P01} (deadlock)
 * are retried up to {@link TransactionRetryPolicy#maxAttempts()} times, sleeping
 * {@link TransactionRetryPolicy#delayFor(int)} between attempts. The retry loop runs in
 * {@link #execute}, both {@link #executeManaged} overloads, and both {@link #inReadSession}
 * overloads; {@link #query} makes exactly one attempt and propagates a failure directly.
 *
 * <h2>Nested calls</h2>
 * <p>The rule is stated on {@link TransactionalExecutor}. It is enforced here through
 * {@code TransactionScope}, which is keyed by engine, so two instances over one engine join each
 * other's transactions.
 *
 * <h2>ScopedValue Flow</h2>
 * <p>The {@link StorageContext} is read from {@link KernelProviders#STORAGE_CONTEXT}.
 * No {@code ThreadLocal} — compliant with JEP 506.
 *
 * <h2>The Wall (Open-Core)</h2>
 * <p>Imports only {@code exeris-kernel-spi}. Zero knowledge of HikariCP, pgjdbc,
 * io_uring, or any Community/Enterprise class.
 *
 * @since 0.5
 */
// Coupling: the orchestrator is where the SPI persistence types, the lifecycle events and the
// transaction scope meet; splitting the executor's entry points would only move the same types.
@SuppressWarnings({
        "PMD.CouplingBetweenObjects",
        "PMD.CyclomaticComplexity",
        "PMD.AvoidCatchingGenericException",
        "PMD.TooManyMethods"
})
public final class TransactionOrchestrator implements TransactionalExecutor {

    private static final String WORK_NOT_NULL = "work must not be null";

    private final ScopedValue<PersistenceConnection> activeReadSessionConnection =
            ScopedValue.newInstance();

    // =========================================================================
    // Instance fields
    // =========================================================================

    private final PersistenceEngine      engine;
    private final TransactionRetryPolicy retryPolicy;
    private final StorageContext         systemContext;

    // =========================================================================
    // Constructors
    // =========================================================================

    /**
     * Creates an orchestrator with an explicit system-scope fallback context.
     *
     * <p>Use this constructor in bootstrap or maintenance tasks that run outside
     * a tenant request scope and require a specific non-default {@link StorageContext}.
     *
     * @param engine        persistence engine; must not be {@code null}
     * @param retryPolicy   retry policy; must not be {@code null}
     * @param systemContext fallback context when {@link KernelProviders#STORAGE_CONTEXT}
     *                      is unbound; must not be {@code null}
     */
    public TransactionOrchestrator(PersistenceEngine engine,
                                    TransactionRetryPolicy retryPolicy,
                                    StorageContext systemContext) {
        this.engine        = Objects.requireNonNull(engine,        "engine must not be null");
        this.retryPolicy   = Objects.requireNonNull(retryPolicy,   "retryPolicy must not be null");
        this.systemContext = Objects.requireNonNull(systemContext,  "systemContext must not be null");
    }

    /**
     * Creates an orchestrator bound to the given engine and retry policy.
     *
     * <p>Falls back to {@link ImmutableStorageContext#GLOBAL} (system scope, no tenant
     * isolation) when {@link KernelProviders#STORAGE_CONTEXT} is unbound. Use the
     * three-argument constructor if a different fallback is required.
     *
     * @param engine      persistence engine; must not be {@code null}
     * @param retryPolicy retry policy; must not be {@code null}
     */
    public TransactionOrchestrator(PersistenceEngine engine, TransactionRetryPolicy retryPolicy) {
        this(engine, retryPolicy, ImmutableStorageContext.GLOBAL);
    }

    /**
     * Creates an orchestrator with {@link TransactionRetryPolicy#NONE} — every operation
     * makes exactly one attempt.
     *
     * @param engine persistence engine; must not be {@code null}
     */
    public TransactionOrchestrator(PersistenceEngine engine) {
        this(engine, TransactionRetryPolicy.NONE, ImmutableStorageContext.GLOBAL);
    }

    // =========================================================================
    // TransactionalExecutor — SPI implementation
    // =========================================================================

    /**
     * {@inheritDoc}
     *
     * <p>Retries on {@code 40001} / {@code 40P01} per the configured {@link TransactionRetryPolicy}.
     * The {@code work} lambda is responsible for calling {@code beginTransaction()}
     * and {@code commit()} explicitly.
     */
    @Override
    public void execute(TransactionalWork work) {
        Objects.requireNonNull(work, WORK_NOT_NULL);
        StorageContext ctx = resolveStorageContext();
        if (TransactionScope.enclosing(engine) != null) {
            // execute() hands its work the boundary, which an enclosing transaction already owns.
            throw PersistenceProviderException.queryFailed(
                    "25001", "execute() cannot be called inside a transaction on the same engine", null);
        }
        int attemptIndex = 0;
        PersistenceProviderException lastError = null;

        while (attemptIndex < retryPolicy.maxAttempts()) {
            if (attemptIndex > 0) {
                sleepBackoff(retryPolicy.delayFor(attemptIndex));
            }
            int attemptNumber = attemptIndex + 1;
            attemptIndex++;

            try (PersistenceConnection conn = engine.openConnection(ctx)) {
                TransactionScope.requireNoForeignTransaction(conn);
                lastError = attemptWork(conn, ctx, work, attemptNumber);
                if (lastError == null) {
                    return;
                }
            }
        }

        TransactionLifecycleEvent.recordRetryExhausted(attemptIndex);
        if (lastError == null) {
            throw new IllegalStateException(
                    "Retry loop exhausted without recording a PersistenceProviderException");
        }
        throw lastError;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Wraps the work in a managed {@link TransactionIsolation#READ_COMMITTED}
     * transaction with {@code beginTransaction()} / {@code commit()} / {@code rollback()}.
     * Retries on {@code 40001} / {@code 40P01} per the configured
     * {@link TransactionRetryPolicy}.
     */
    @Override
    public void executeManaged(TransactionalWork work) {
        executeManaged(TransactionIsolation.READ_COMMITTED, false, work);
    }

    /** {@inheritDoc} */
    @Override
    public void executeManaged(TransactionIsolation isolation,
                                boolean readOnly,
                                TransactionalWork work) {
        Objects.requireNonNull(isolation, "isolation must not be null");
        Objects.requireNonNull(work,      WORK_NOT_NULL);

        StorageContext ctx = resolveStorageContext();
        TransactionScope outer = TransactionScope.enclosing(engine);
        if (outer != null) {
            outer.requireJoinableWrite(ctx, isolation, readOnly);
            joinedRun(outer, work);
            return;
        }
        int attemptIndex = 0;
        PersistenceProviderException lastError = null;

        while (attemptIndex < retryPolicy.maxAttempts()) {
            if (attemptIndex > 0) {
                sleepBackoff(retryPolicy.delayFor(attemptIndex));
            }
            int attemptNumber = attemptIndex + 1;
            attemptIndex++;

            try (PersistenceConnection conn = engine.openConnection(ctx)) {
                TransactionScope.requireNoForeignTransaction(conn);
                lastError = attemptManaged(conn, ctx, isolation, readOnly, work, attemptNumber);
                if (lastError == null) {
                    return;
                }
            }
        }

        TransactionLifecycleEvent.recordRetryExhausted(attemptIndex);
        if (lastError == null) {
            throw new IllegalStateException(
                    "Managed retry loop exhausted without recording a PersistenceProviderException");
        }
        throw lastError;
    }

    /**
     * {@inheritDoc}
     *
     * @implNote Inside a transaction on the same engine, {@code query} runs on its connection.
     *           Otherwise, while a read session started by this same instance is active on the
     *           current thread, it reuses that session's connection — the same sharing
     *           {@link ReadSession#query(Function)} provides, reachable here without a
     *           {@link ReadSession} reference in hand.
     */
    @Override
    public <T> T query(Function<PersistenceConnection, T> query) {
        Objects.requireNonNull(query, "query must not be null");
        TransactionScope outer = TransactionScope.enclosing(engine);
        if (outer != null) {
            outer.requireReachable(resolveStorageContext());
            return joinedQuery(outer, query);
        }
        if (activeReadSessionConnection.isBound()) {
            return query.apply(activeReadSessionConnection.get());
        }
        StorageContext ctx = resolveStorageContext();
        try (PersistenceConnection conn = engine.openConnection(ctx)) {
            return query.apply(conn);
        }
    }

    /** {@inheritDoc} */
    @Override
    public <T> T inReadSession(Function<ReadSession, T> work) {
        return inReadSession(TransactionIsolation.READ_COMMITTED, work);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote Unlike the interface default, this override honours {@code isolation}: for
     *           {@link TransactionIsolation#READ_COMMITTED} the session still runs on an
     *           auto-commit connection with no boundary of its own, but for any other isolation
     *           it opens a read-only transaction at that isolation, runs {@code work} inside it,
     *           and commits before returning — retrying on {@code 40001} / {@code 40P01} per the
     *           configured {@link TransactionRetryPolicy}, same as {@link #execute}.
     */
    @Override
    public <T> T inReadSession(TransactionIsolation isolation, Function<ReadSession, T> work) {
        Objects.requireNonNull(isolation, "isolation must not be null");
        Objects.requireNonNull(work, WORK_NOT_NULL);

        StorageContext ctx = resolveStorageContext();
        TransactionScope outer = TransactionScope.enclosing(engine);
        if (outer != null) {
            outer.requireJoinableRead(ctx, isolation);
            return joinedCall(outer, () -> work.apply(readSession(outer.connection())));
        }
        int attemptIndex = 0;
        PersistenceProviderException lastError = null;

        while (attemptIndex < retryPolicy.maxAttempts()) {
            if (attemptIndex > 0) {
                sleepBackoff(retryPolicy.delayFor(attemptIndex));
            }
            int attemptNumber = attemptIndex + 1;
            attemptIndex++;

            try (PersistenceConnection conn = engine.openConnection(ctx)) {
                try {
                    long startNs = System.nanoTime();
                    T result = isolation == TransactionIsolation.READ_COMMITTED
                            ? runReadSessionReadCommitted(conn, work, attemptNumber)
                            : runReadSessionIsolated(conn, ctx, isolation, work, attemptNumber);
                    long durationNs = System.nanoTime() - startNs;
                    TransactionLifecycleEvent.recordWorkComplete(attemptNumber, durationNs);
                    return result;
                } catch (PersistenceProviderException ppe) {
                    if (TransactionScope.isRetryable(ppe)) {
                        lastError = ppe;
                    } else {
                        throw ppe;
                    }
                }
            }
        }

        TransactionLifecycleEvent.recordRetryExhausted(attemptIndex);
        if (lastError == null) {
            throw new IllegalStateException(
                    "Read-session retry loop exhausted without recording a PersistenceProviderException");
        }
        throw lastError;
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    /**
     * One attempt at a managed transaction on a connection that has none. Returns {@code null} on
     * commit, or the failure to retry on; rethrows otherwise.
     */
    private PersistenceProviderException attemptManaged(PersistenceConnection conn,
                                                        StorageContext ctx,
                                                        TransactionIsolation isolation,
                                                        boolean readOnly,
                                                        TransactionalWork work,
                                                        int attempt) {
        TransactionScope scope = null;
        try {
            conn.beginTransaction(isolation, readOnly);
            TransactionLifecycleEvent.recordBegin(attempt);
            long startNs = System.nanoTime();
            scope = TransactionScope.managed(engine, conn, ctx, isolation, readOnly, work);
            scope.runBound();
            long durationNs = System.nanoTime() - startNs;
            scope.requireCommittable();
            conn.commit();
            TransactionLifecycleEvent.recordCommit(attempt, durationNs);
            return null;
        } catch (RuntimeException failure) {
            safeRollback(conn, attempt);
            RuntimeException prevailing = scope == null ? failure : scope.prevailing(failure);
            if (TransactionScope.isRetryable(prevailing)) {
                return (PersistenceProviderException) prevailing;
            }
            throw prevailing;
        } catch (Error error) {
            safeRollback(conn, attempt);
            throw error;
        }
    }

    /**
     * Attempts one execution of {@code work}. Returns {@code null} on success,
     * or the {@link PersistenceProviderException} if retryable — rethrows if not.
     */
    private PersistenceProviderException attemptWork(PersistenceConnection conn,
                                                      StorageContext ctx,
                                                      TransactionalWork work,
                                                      int attempt) {
        long startNs = System.nanoTime();
        try {
            TransactionScope.callerManaged(engine, conn, ctx, work).runBound();
        } catch (PersistenceProviderException ppe) {
            safeRollback(conn, attempt);
            if (TransactionScope.isRetryable(ppe)) {
                return ppe;
            }
            throw ppe;
        } catch (RuntimeException | Error unexpected) {
            safeRollback(conn, attempt);
            throw unexpected;
        }

        if (conn.inTransaction()) {
            safeRollback(conn, attempt);
            throw PersistenceProviderException.queryFailed(
                    "2D000",
                    "execute() work lambda returned without committing the transaction",
                    null);
        }

        long durationNs = System.nanoTime() - startNs;
        TransactionLifecycleEvent.recordWorkComplete(attempt, durationNs);
        return null;
    }

    private static void joinedRun(TransactionScope outer, TransactionalWork work) {
        try {
            work.run(outer.connection());
        } catch (RuntimeException | Error failure) {
            outer.markRollbackOnly(failure);
            throw failure;
        }
    }

    /** A read whose callback fails for a reason of its own leaves the transaction committable. */
    private static <T> T joinedQuery(TransactionScope outer, Function<PersistenceConnection, T> query) {
        try {
            return query.apply(outer.connection());
        } catch (RuntimeException failure) {
            if (TransactionScope.isPersistenceFailure(failure)) {
                outer.markRollbackOnly(failure);
            }
            throw failure;
        } catch (Error failure) {
            outer.markRollbackOnly(failure);
            throw failure;
        }
    }

    private static <T> T joinedCall(TransactionScope outer, Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException | Error failure) {
            outer.markRollbackOnly(failure);
            throw failure;
        }
    }

    private <T> T runReadSessionReadCommitted(PersistenceConnection conn,
                                               Function<ReadSession, T> work,
                                               int attempt) {
        // A transaction already open on the connection is somebody else's: read in it, leave it.
        boolean foreignTransaction = conn.inTransaction();
        T result = ScopedValue.where(activeReadSessionConnection, conn)
                .call(() -> work.apply(readSession(conn)));

        if (!foreignTransaction && conn.inTransaction()) {
            safeRollback(conn, attempt);
            throw PersistenceProviderException.queryFailed(
                    "2D000",
                    "inReadSession(READ_COMMITTED) work lambda returned with an open transaction",
                    null);
        }
        return result;
    }

    private <T> T runReadSessionIsolated(PersistenceConnection conn,
                                          StorageContext ctx,
                                          TransactionIsolation isolation,
                                          Function<ReadSession, T> work,
                                          int attempt) {
        TransactionScope.requireNoForeignTransaction(conn);
        TransactionScope scope = null;
        try {
            conn.beginTransaction(isolation, true);
            TransactionLifecycleEvent.recordBegin(attempt);
            long startNs = System.nanoTime();
            scope = TransactionScope.managed(engine, conn, ctx, isolation, true, null);
            T result = scope.callBound(() -> ScopedValue.where(activeReadSessionConnection, conn)
                    .call(() -> work.apply(readSession(conn))));
            long durationNs = System.nanoTime() - startNs;
            scope.requireCommittable();
            if (conn.inTransaction()) {
                conn.commit();
                TransactionLifecycleEvent.recordCommit(attempt, durationNs);
            }
            return result;
        } catch (RuntimeException failure) {
            safeRollback(conn, attempt);
            throw scope == null ? failure : scope.prevailing(failure);
        } catch (Error error) {
            safeRollback(conn, attempt);
            throw error;
        }
    }

    private static ReadSession readSession(PersistenceConnection conn) {
        return new ReadSession() {
            @Override
            public <R> R query(Function<PersistenceConnection, R> query) {
                return query.apply(conn);
            }
        };
    }

    private StorageContext resolveStorageContext() {
        return KernelProviders.STORAGE_CONTEXT.isBound()
                ? KernelProviders.STORAGE_CONTEXT.get()
                : systemContext;
    }

    private static void safeRollback(PersistenceConnection conn, int attempt) {
        try {
            if (conn.inTransaction()) {
                conn.rollback();
                TransactionLifecycleEvent.recordRollback(attempt);
            }
        } catch (RuntimeException _) {
            // Ignored
        }
    }

    private static void sleepBackoff(long delayMs) {
        if (delayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException interruptedEx) {
            Thread.currentThread().interrupt();
            throw PersistenceProviderException.queryFailed(
                    "57014", "Transaction retry interrupted during back-off", interruptedEx);
        }
    }
}
