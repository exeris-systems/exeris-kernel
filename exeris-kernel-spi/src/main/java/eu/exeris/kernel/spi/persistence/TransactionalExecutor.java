/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.persistence;

import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;

import java.util.Objects;
import java.util.function.Function;

/**
 * SPI: Pure contract for virtual-thread-native transaction lifecycle management.
 *
 * <h2>Why This Belongs in SPI</h2>
 * <p>The TCK Inquisition mandates that {@code AbstractTransactionalExecutorTck}
 * depends <b>only</b> on {@code exeris-kernel-spi}. A concrete class in Core
 * cannot be imported by the TCK without breaking The Wall. This interface is
 * the contract; {@code TransactionOrchestrator} in {@code exeris-kernel-core}
 * is its single canonical implementation.
 *
 * <h2>Responsibility</h2>
 * <p>A zero-{@code ThreadLocal}, pure-functional transaction API built on Virtual Threads and
 * {@link ScopedValue}: the executor owns the connection and the transaction boundary, and the
 * caller supplies only the work to run inside them.
 *
 * <h2>Usage</h2>
 * {@snippet lang="java" :
 * TransactionalExecutor tx = KernelProviders.transactionalExecutor(); // or passed to a constructor
 *
 * // Managed write — explicit bounds, auto commit/rollback, retry on 40001
 * tx.executeManaged(conn -> {
 *     conn.prepare("INSERT INTO events (id, data) VALUES ($1, $2)")
 *         .bindString(0, id).bindBytes(1, payload).executeUpdate();
 * });
 *
 * // Read — no transaction boundary, auto-closed connection
 * long count = tx.query(conn -> {
 *     try (QueryResult result = conn.executeQuery("SELECT count(*) FROM events")) {
 *         return result.row().getLong(0);
 *     }
 * });
 * }
 *
 * <h2>Retry Semantics</h2>
 * <p>PostgreSQL {@code 40001} (serialization failure) and {@code 40P01} (deadlock)
 * are retried up to the configured maximum with exponential back-off. The executor bound to
 * {@link eu.exeris.kernel.spi.context.KernelProviders#TRANSACTIONAL_EXECUTOR} takes that maximum
 * from {@code persistence.transaction.retry.maxAttempts}, which defaults to a single attempt.
 *
 * <h2>Nested calls</h2>
 * <p>A call made from inside the callback of a managed transaction — {@code executeManaged}, or
 * {@code inReadSession} above {@link TransactionIsolation#READ_COMMITTED} — on the thread that
 * runs it, through an executor over the same {@link PersistenceEngine} instance, <b>joins</b> that
 * transaction. This holds whether or not the engine pins a connection to the caller's scope.
 * <ul>
 *   <li>A joined {@code executeManaged}, {@code query} or {@code inReadSession} runs on the
 *       enclosing connection. It begins and commits nothing, acquires no further connection and
 *       makes one attempt. Its callback MUST NOT commit, roll back or close that connection.</li>
 *   <li>An exception that leaves a joined call marks the transaction rollback-only. The outermost
 *       call then rolls back and throws, even when the enclosing callback caught the exception:
 *       a {@link PersistenceProviderException} with SQLSTATE {@code 25P02} whose cause is that
 *       exception, or, for {@code 40001} and {@code 40P01}, the failure itself. There are no
 *       savepoints, so there is no partial rollback.</li>
 *   <li>A joined {@code query} is the one exception: a {@link RuntimeException} of the callback's own
 *       that leaves it, with no {@link PersistenceProviderException} among its causes, does not mark
 *       the transaction, so a caller that catches it may go on and commit.</li>
 *   <li>Retry happens only at the outermost level, including for a {@code 40001} or
 *       {@code 40P01} that left a joined call and was caught.</li>
 *   <li>Such a {@code 40001} or {@code 40P01} prevails over any {@link RuntimeException} that
 *       then leaves the outermost callback, a wrapper of the failure included: the call is
 *       retried, and once the attempts are exhausted it throws the failure of the joined call with
 *       that exception attached as suppressed. An {@link Error} propagates as it is and is not
 *       retried. A non-retryable failure of a joined call does not replace an exception the
 *       callback throws.</li>
 * </ul>
 * <p>Each {@code PersistenceProviderException} this section names carries {@code EX-PERS-5003}, with the
 * SQLSTATE as {@code rawArgs[0]}: match on that pair.
 * <p>A call the enclosing transaction cannot honour is refused with a
 * {@link PersistenceProviderException} before its callback runs. The refusal touches neither the
 * connection nor the outcome of the transaction, so a callback that catches it may go on and commit:
 * <ul>
 *   <li>SQLSTATE {@code 25006}: {@code executeManaged} with {@code readOnly == false} inside a
 *       read-only transaction.</li>
 *   <li>SQLSTATE {@code 25001}: an isolation level stronger than the enclosing one; a
 *       {@code StorageContext} that differs from the enclosing one; {@code execute}; or a thread
 *       other than the owner that can see the transaction. A thread that does not inherit the
 *       caller's scoped bindings is not inside the transaction, and its call is independent.</li>
 * </ul>
 * <p>A connection belongs to its owner thread. A thread that cannot see the transaction but is
 * handed the owner's pinned connection is refused only where a call would open a transaction on it
 * while one is open: {@code execute}, {@code executeManaged} and an isolated {@code inReadSession}.
 * {@code query} and a {@code READ_COMMITTED} read session from such a thread are unsupported and
 * are not detected.
 * <p>The callback of {@code execute} owns its transaction boundary, so nothing joins it: while the
 * transaction it began is open, a nested {@code executeManaged}, {@code execute} or isolated
 * {@code inReadSession} is refused with {@code 25001}, and {@code query} and a
 * {@code READ_COMMITTED} read session run on its connection.
 * <p>An executor never rolls back a transaction it did not begin. When the connection it is handed
 * already has one, {@code execute}, {@code executeManaged} and an isolated {@code inReadSession}
 * are refused with {@code 25001} and leave it as it was.
 * <p>{@link PersistenceEngine#openConnection()} is not an executor call and joins nothing: inside
 * a transaction it returns whatever the engine returns for the calling scope.
 *
 * <h2>ScopedValue Flow</h2>
 * <p>The {@link eu.exeris.kernel.spi.security.StorageContext} is read from
 * {@link eu.exeris.kernel.spi.context.KernelProviders#STORAGE_CONTEXT}.
 * No {@code ThreadLocal} — compliant with JEP 506.
 *
 * <p><b>Ownership:</b> the executor opens and closes the {@link PersistenceConnection} it passes
 * to a {@link TransactionalWork} or {@link ReadSession}; that connection is borrowed for the
 * duration of the callback and MUST NOT be closed or retained by it.
 *
 * @implSpec An implementation imports ONLY {@code exeris-kernel-spi} types, with no knowledge of
 *           HikariCP, pgjdbc, io_uring or any Community/Enterprise class.
 * @since 0.5
 * @see PersistenceEngine
 * @see PersistenceConnection
 */
public interface TransactionalExecutor {

    // =========================================================================
    // Core API
    // =========================================================================

    /**
     * Executes a transactional unit of work with automatic rollback and retry
     * on serialization failure ({@code 40001}) or deadlock ({@code 40P01}).
     *
     * <p>The {@code work} lambda receives an open connection and is responsible
     * for calling {@link PersistenceConnection#beginTransaction()} and
     * {@link PersistenceConnection#commit()}. On any exception the executor
     * rolls back and decides whether to retry based on the configured policy.
     *
     * @param work lambda receiving an open connection; must not be {@code null}
     * @throws PersistenceProviderException on non-retryable error or exhausted retries; or
     *         {@code EX-PERS-5003} with SQLSTATE {@code 25001} when refused inside a transaction
     */
    void execute(TransactionalWork work);

    /**
     * Executes a managed write with automatic {@code beginTransaction()} /
     * {@code commit()} / {@code rollback()} boundaries.
     *
     * <p>The {@code work} lambda only performs data operations — no explicit
     * {@code BEGIN} or {@code COMMIT} is required.
     *
     * <p>A call that joins an enclosing transaction opens no boundary of its own and is not
     * retried by itself; see <i>Nested calls</i> above.
     *
     * @param work data operations to execute; must not be {@code null}
     * @throws PersistenceProviderException on failure or exhausted retries; or {@code EX-PERS-5003}
     *         with SQLSTATE {@code 25001} or {@code 25006} when refused inside a transaction, and
     *         {@code 25P02} when a joined call failed and its exception was caught
     */
    void executeManaged(TransactionalWork work);

    /**
     * Executes a managed write with explicit isolation level and read-only flag.
     *
     * <p>A call that joins an enclosing transaction begins and commits nothing: the work runs
     * under the enclosing transaction's isolation and read-only flag, and that transaction is
     * still open when the call returns. See <i>Nested calls</i> above for the calls that are
     * refused instead.
     *
     * @param isolation transaction isolation level; must not be {@code null}
     * @param readOnly  {@code true} for read-only transactions
     * @param work      data operations to execute; must not be {@code null}
     * @throws PersistenceProviderException on failure or exhausted retries; or {@code EX-PERS-5003}
     *         with SQLSTATE {@code 25001} or {@code 25006} when refused inside a transaction, and
     *         {@code 25P02} when a joined call failed and its exception was caught
     * @implSpec An implementation MAY optimise the {@code readOnly=true} +
     *           {@link TransactionIsolation#READ_COMMITTED} combination by running the work
     *           without an explicit {@code BEGIN}/{@code COMMIT} cycle (auto-commit semantics),
     *           but MUST still leave no transaction that the call itself began open when it
     *           returns.
     */
    void executeManaged(TransactionIsolation isolation, boolean readOnly, TransactionalWork work);

    /**
     * Runs a query without a transaction boundary and returns a result.
     *
     * <p>Intended for reads; read-only is not enforced. Each data-modifying statement commits on its
     * own and stays committed if the callback later throws; see
     * {@linkplain PersistenceConnection Transaction Control}. Use
     * {@link #executeManaged(TransactionalWork)} for atomicity or for functions that write.
     * The connection is closed when the lambda returns. A call that joins an enclosing
     * transaction runs inside it instead, on its connection, which stays open; see
     * <i>Nested calls</i> above.
     *
     * @param query lambda that receives a connection and returns a value;
     *              must not be {@code null}
     * @param <T>   result type
     * @return result of {@code query}; may be {@code null} if the lambda returns {@code null}
     * @throws PersistenceProviderException on query failure; or {@code EX-PERS-5003} with SQLSTATE
     *         {@code 25001} when refused inside a transaction
     */
    <T> T query(Function<PersistenceConnection, T> query);

    /**
     * Executes a read session at {@link TransactionIsolation#READ_COMMITTED}.
     *
     * <p>Within a single read session, multiple {@link ReadSession#query(Function)}
     * calls may reuse the same underlying connection.
     *
     * @param work read-session callback; must not be {@code null}
     * @param <T>  callback result type
     * @return callback result
     */
    default <T> T inReadSession(Function<ReadSession, T> work) {
        return inReadSession(TransactionIsolation.READ_COMMITTED, work);
    }

    /**
     * Executes a read session with an explicit isolation level.
     *
     * @param isolation transaction isolation level; must not be {@code null}
     * @param work      read-session callback; must not be {@code null}
     * @param <T>       callback result type
     * @return callback result
     * @implSpec The default implementation delegates to a single {@link #query(Function)} call and
     *           exposes a session wrapper running every nested query on that one connection. It
     *           establishes no transactional boundary and issues no isolation-setting command, so
     *           an implementation that must actually honour {@code isolation} has to override this
     *           method with provider-specific transactional semantics.
     */
    default <T> T inReadSession(TransactionIsolation isolation, Function<ReadSession, T> work) {
        Objects.requireNonNull(isolation, "isolation must not be null");
        Objects.requireNonNull(work, "work must not be null");
        return query(conn -> work.apply(new ReadSession() {
            @Override
            public <R> R query(Function<PersistenceConnection, R> query) {
                return query.apply(conn);
            }
        }));
    }

    // =========================================================================
    // Functional interface
    // =========================================================================

    /**
     * A unit of transactional work executed within a managed connection scope.
     *
     * @implSpec An implementation MUST NOT close the supplied {@link PersistenceConnection}, nor
     *           retain it beyond {@link #run(PersistenceConnection)} — its lifecycle belongs to
     *           the {@link TransactionalExecutor}.
     */
    @FunctionalInterface
    interface TransactionalWork {
        /**
         * Executes the unit of work.
         *
         * @param connection the active connection; never {@code null}
         * @throws PersistenceProviderException on domain-level persistence failures
         */
        void run(PersistenceConnection connection);
    }

    /**
     * Read-session view over one connection scope, through which several queries can be issued
     * without each one acquiring a connection of its own.
     */
    @FunctionalInterface
    interface ReadSession {
        /**
         * Executes a query operation using the active read-session connection.
         *
         * <p>At {@link TransactionIsolation#READ_COMMITTED} the rule of
         * {@link TransactionalExecutor#query(Function)} applies to writes. Above it, an
         * implementation that honours the isolation level runs the session in a read-only
         * transaction, where a write is refused if the driver and database enforce the read-only
         * flag. The default {@link TransactionalExecutor#inReadSession(TransactionIsolation, Function)}
         * does not honour the level, so the {@code query} rule applies at every level.
         *
         * @param query query callback; must not be {@code null}. The connection it receives is
         *              borrowed for the call and MUST NOT be closed by it
         * @param <T>   callback result type
         * @return callback result
         */
        <T> T query(Function<PersistenceConnection, T> query);
    }
}
