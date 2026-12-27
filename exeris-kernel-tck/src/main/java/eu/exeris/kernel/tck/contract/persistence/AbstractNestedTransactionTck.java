/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.persistence;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: what a {@link TransactionalExecutor} call does when it is made from inside another one.
 *
 * <p>A binding runs this twice: over an engine that hands out a fresh connection on every open, and
 * over one that pins a connection to the caller's scope ({@link #pinsConnection()},
 * {@link #inEngineScope}). Every case expects the same outcome from both, except where an engine's
 * pinning is what carries the transaction to the caller.
 *
 * @since 1.0
 */
@DisplayName("TCK: nested TransactionalExecutor calls")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public abstract class AbstractNestedTransactionTck {

    private PersistenceEngine engine;

    /**
     * Creates the contract; a binding supplies the engine, the executor and the row operations.
     */
    public AbstractNestedTransactionTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Creates an engine over a transactional store that holds no rows.
     *
     * @return the engine; the suite closes it
     */
    protected abstract PersistenceEngine createEngine();

    /**
     * Creates an executor over {@code engine}.
     *
     * @param engine      the engine to serve
     * @param maxAttempts total attempts for a retryable failure; {@code 1} disables retry
     * @return the executor
     */
    protected abstract TransactionalExecutor createExecutor(PersistenceEngine engine, int maxAttempts);

    /**
     * Writes one row identified by {@code id} on {@code connection}.
     *
     * @param connection the connection to write on
     * @param id         the row identifier
     */
    protected abstract void writeRow(PersistenceConnection connection, String id);

    /**
     * Counts the rows with {@code id} that are visible to {@code connection}.
     *
     * @param connection the connection to read on
     * @param id         the row identifier
     * @return the visible row count
     */
    protected abstract int countRows(PersistenceConnection connection, String id);

    /**
     * Runs a statement on {@code connection} that the store rejects, and lets its failure propagate.
     * On a store that aborts a transaction at a failed statement, it leaves the transaction aborted.
     *
     * @param connection the connection, with a transaction open
     */
    protected abstract void failStatement(PersistenceConnection connection);

    /**
     * Whether, inside {@link #inEngineScope}, every open returns the same underlying connection.
     *
     * @return {@code true} for a pinning engine
     */
    protected boolean pinsConnection() {
        return false;
    }

    /**
     * Runs {@code body} inside whatever scope makes the engine pin, and ends that scope.
     *
     * @param engine the engine under test
     * @param body   the scenario
     */
    protected void inEngineScope(PersistenceEngine engine, Runnable body) {
        body.run();
    }

    /**
     * Wraps {@code task} so that another thread running it is in the caller's engine scope. Called
     * on the owner thread. It must not carry anything belonging to the executor.
     *
     * @param task the task
     * @return the task, inside the caller's engine scope
     */
    protected Runnable carryEngineScope(Runnable task) {
        return task;
    }

    /** Creates the engine for one case. */
    @BeforeEach
    final void setUpEngine() {
        engine = createEngine();
    }

    /** Closes the engine of one case. */
    @AfterEach
    final void closeEngine() {
        engine.close();
    }

    @Test
    @DisplayName("a nested executeManaged joins: one transaction, and it sees the uncommitted rows")
    void nestedManagedJoins() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicInteger seenByInner = new AtomicInteger();

        inEngineScope(engine, () -> tx.executeManaged(outer -> {
            writeRow(outer, "outer");
            tx.executeManaged(inner -> {
                seenByInner.set(countRows(inner, "outer"));
                writeRow(inner, "inner");
            });
        }));

        assertThat(seenByInner).hasValue(1);
        assertThat(committed("outer")).isOne();
        assertThat(committed("inner")).isOne();
    }

    @Test
    @DisplayName("a second executor over the same engine joins too")
    void anotherExecutorJoins() {
        TransactionalExecutor first = createExecutor(engine, 1);
        TransactionalExecutor second = createExecutor(engine, 1);

        inEngineScope(engine, () -> assertThatThrownBy(() -> first.executeManaged(outer -> {
            second.executeManaged(inner -> writeRow(inner, "inner"));
            throw new OuterFailure();
        })).isInstanceOf(OuterFailure.class));

        assertThat(committed("inner")).as("the inner call committed on its own").isZero();
    }

    @Test
    @DisplayName("a weaker isolation joins")
    void weakerIsolationJoins() {
        TransactionalExecutor tx = createExecutor(engine, 1);

        inEngineScope(engine, () -> tx.executeManaged(TransactionIsolation.SERIALIZABLE, false,
                outer -> tx.executeManaged(TransactionIsolation.READ_COMMITTED, false,
                        inner -> writeRow(inner, "inner"))));

        assertThat(committed("inner")).isOne();
    }

    @Test
    @DisplayName("query() and both kinds of read session inside a transaction use its connection")
    void readsUseTheTransaction() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicInteger query = new AtomicInteger();
        AtomicInteger session = new AtomicInteger();
        AtomicInteger readOnlyOuter = new AtomicInteger();

        inEngineScope(engine, () -> tx.executeManaged(TransactionIsolation.REPEATABLE_READ, false, outer -> {
            writeRow(outer, "outer");
            query.set(tx.query(conn -> countRows(conn, "outer")));
            session.set(tx.inReadSession(TransactionIsolation.REPEATABLE_READ,
                    read -> read.query(conn -> countRows(conn, "outer"))));
        }));
        inEngineScope(engine, () -> tx.executeManaged(TransactionIsolation.READ_COMMITTED, true,
                outer -> readOnlyOuter.set(tx.inReadSession(read -> read.query(conn -> countRows(conn, "outer"))))));

        assertThat(query).hasValue(1);
        assertThat(session).hasValue(1);
        assertThat(readOnlyOuter).hasValue(1);
    }

    @Test
    @DisplayName("an outer failure rolls back what a joined call wrote")
    void outerFailureRollsBackTheInner() {
        TransactionalExecutor tx = createExecutor(engine, 1);

        inEngineScope(engine, () -> assertThatThrownBy(() -> tx.executeManaged(outer -> {
            writeRow(outer, "outer");
            tx.executeManaged(inner -> writeRow(inner, "inner"));
            throw new OuterFailure();
        })).isInstanceOf(OuterFailure.class));

        assertThat(committed("outer")).isZero();
        assertThat(committed("inner")).isZero();
    }

    @Test
    @DisplayName("an uncaught inner failure propagates unchanged and nothing commits")
    void uncaughtInnerFailure() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        InnerFailure failure = new InnerFailure();

        inEngineScope(engine, () -> assertThatThrownBy(() -> tx.executeManaged(outer -> {
            writeRow(outer, "outer");
            tx.executeManaged(inner -> {
                throw failure;
            });
        })).isSameAs(failure));

        assertThat(committed("outer")).isZero();
    }

    @Test
    @DisplayName("a caught inner failure still rolls back and throws")
    void caughtInnerFailureIsRollbackOnly() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        InnerFailure failure = new InnerFailure();

        inEngineScope(engine, () -> assertThatThrownBy(() -> tx.executeManaged(outer -> {
            writeRow(outer, "before");
            assertThatThrownBy(() -> tx.executeManaged(inner -> {
                writeRow(inner, "inner");
                throw failure;
            })).isSameAs(failure);
            writeRow(outer, "after");
        })).isInstanceOfSatisfying(PersistenceProviderException.class, refused -> {
            assertThat(refused.rawArgs()[0]).isEqualTo("25P02");
            assertThat(refused.getCause()).isSameAs(failure);
        }));

        assertThat(committed("before")).isZero();
        assertThat(committed("inner")).isZero();
        assertThat(committed("after")).isZero();
    }

    @Test
    @DisplayName("a caught persistence failure of a joined query() is rollback-only, wrapped or not")
    void caughtQueryPersistenceFailureIsRollbackOnly() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        PersistenceProviderException failure =
                PersistenceProviderException.queryFailed("42P01", "forced statement failure", null);

        for (RuntimeException thrown : List.of(failure, new DomainFailure(failure))) {
            inEngineScope(engine, () -> assertThatThrownBy(() -> tx.executeManaged(outer -> {
                writeRow(outer, "outer");
                assertThatThrownBy(() -> tx.query(conn -> {
                    throw thrown;
                })).isSameAs(thrown);
            })).isInstanceOfSatisfying(PersistenceProviderException.class, refused -> {
                assertThat(refused.rawArgs()[0]).isEqualTo("25P02");
                assertThat(refused.getCause()).isSameAs(thrown);
            }));
        }

        assertThat(committed("outer")).isZero();
    }

    @Test
    @DisplayName("a caught exception of the callback's own leaves a joined query() committable")
    void caughtQueryCallbackFailureCommits() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicInteger session = new AtomicInteger();

        inEngineScope(engine, () -> {
            tx.executeManaged(outer -> {
                writeRow(outer, "outer");
                assertThatThrownBy(() -> tx.query(conn -> {
                    throw new InnerFailure();
                })).isInstanceOf(InnerFailure.class);
            });
            session.set(tx.inReadSession(TransactionIsolation.REPEATABLE_READ, read -> {
                assertThatThrownBy(() -> tx.query(conn -> {
                    throw new InnerFailure();
                })).isInstanceOf(InnerFailure.class);
                return read.query(conn -> countRows(conn, "outer"));
            }));
        });

        assertThat(committed("outer")).isOne();
        assertThat(session).hasValue(1);
    }

    @Test
    @DisplayName("a caught failure inside an isolated read session makes the session throw")
    void rollbackOnlyReadSession() {
        TransactionalExecutor tx = createExecutor(engine, 1);

        inEngineScope(engine, () -> assertThatThrownBy(() ->
                tx.inReadSession(TransactionIsolation.REPEATABLE_READ, session -> {
                    assertThatThrownBy(() -> tx.inReadSession(read -> {
                        throw new InnerFailure();
                    })).isInstanceOf(InnerFailure.class);
                    return null;
                })).isInstanceOf(PersistenceProviderException.class));
    }

    @Test
    @DisplayName("a stronger isolation is refused and the transaction is untouched")
    void strongerIsolationRefused() {
        TransactionalExecutor tx = createExecutor(engine, 1);

        refusedInsideManaged(tx, "25001", ran -> tx.executeManaged(
                TransactionIsolation.SERIALIZABLE, false, inner -> ran.set(true)));
        refusedInsideManaged(tx, "25001", ran -> tx.inReadSession(
                TransactionIsolation.REPEATABLE_READ, session -> ran.getAndSet(true)));
    }

    @Test
    @DisplayName("a write inside a read-only transaction is refused")
    void writeInsideReadOnlyRefused() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicBoolean ran = new AtomicBoolean();

        inEngineScope(engine, () -> {
            tx.executeManaged(TransactionIsolation.READ_COMMITTED, true, outer ->
                    assertRefused("25006", () -> tx.executeManaged(inner -> ran.set(true))));
            tx.inReadSession(TransactionIsolation.REPEATABLE_READ, session -> {
                assertRefused("25006", () -> tx.executeManaged(inner -> ran.set(true)));
                return null;
            });
        });

        assertThat(ran).isFalse();
    }

    @Test
    @DisplayName("a different StorageContext is refused, for writes and reads alike")
    void differentStorageContextRefused() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        ScopedValue.Carrier other =
                ScopedValue.where(KernelProviders.STORAGE_CONTEXT, ImmutableStorageContext.shared("other"));

        refusedInsideManaged(tx, "25001",
                ran -> other.run(() -> tx.executeManaged(inner -> ran.set(true))));
        refusedInsideManaged(tx, "25001",
                ran -> other.run(() -> tx.query(conn -> ran.getAndSet(true))));
        refusedInsideManaged(tx, "25001",
                ran -> other.run(() -> tx.inReadSession(session -> ran.getAndSet(true))));
    }

    @Test
    @DisplayName("execute() is refused inside a transaction")
    void executeRefused() {
        TransactionalExecutor tx = createExecutor(engine, 1);

        refusedInsideManaged(tx, "25001", ran -> tx.execute(inner -> ran.set(true)));
    }

    @Test
    @DisplayName("nothing joins execute(): its transaction is refused to managed calls and left alone")
    void callerManagedTransactionIsNotJoined() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicBoolean ran = new AtomicBoolean();
        AtomicInteger seen = new AtomicInteger();

        inEngineScope(engine, () -> tx.execute(conn -> {
            conn.beginTransaction();
            writeRow(conn, "outer");
            assertRefused("25001", () -> tx.executeManaged(inner -> ran.set(true)));
            assertRefused("25001", () -> tx.execute(inner -> ran.set(true)));
            seen.set(tx.query(read -> countRows(read, "outer")));
            conn.commit();
        }));

        assertThat(ran).isFalse();
        assertThat(seen).hasValue(1);
        assertThat(committed("outer")).isOne();
    }

    @Test
    @DisplayName("a transaction the executor did not begin is never rolled back")
    void foreignTransactionSurvives() {
        TransactionalExecutor tx = createExecutor(engine, 1);

        inEngineScope(engine, () -> {
            try (PersistenceConnection own = engine.openConnection()) {
                own.beginTransaction();
                writeRow(own, "foreign");
                if (pinsConnection()) {
                    assertRefused("25001", () -> tx.executeManaged(conn -> writeRow(conn, "managed")));
                    assertRefused("25001", () -> tx.execute(conn -> writeRow(conn, "managed")));
                    assertRefused("25001", () -> tx.inReadSession(
                            TransactionIsolation.REPEATABLE_READ, session -> null));
                    tx.inReadSession(session -> session.query(conn -> countRows(conn, "foreign")));
                } else {
                    tx.executeManaged(conn -> writeRow(conn, "managed"));
                }
                assertThat(own.inTransaction()).isTrue();
                own.commit();
            }
        });

        assertThat(committed("foreign")).isOne();
        assertThat(committed("managed")).isEqualTo(pinsConnection() ? 0 : 1);
    }

    @Test
    @DisplayName("commit() after a failed statement commits, or throws 25P02 and leaves the rollback to do")
    void commitAfterAFailedStatementIsHonest() {
        AtomicBoolean returned = new AtomicBoolean();

        inEngineScope(engine, () -> {
            try (PersistenceConnection own = engine.openConnection()) {
                own.beginTransaction();
                writeRow(own, "own");
                assertThatThrownBy(() -> failStatement(own)).isInstanceOf(PersistenceProviderException.class);
                try {
                    own.commit();
                    returned.set(true);
                } catch (PersistenceProviderException refused) {
                    assertThat(refused.rawArgs()[0]).isEqualTo("25P02");
                    assertThat(own.inTransaction()).as("left for the caller to roll back").isTrue();
                    own.rollback();
                }
            }
        });

        assertThat(committed("own")).as("commit() returned: %s", returned).isEqualTo(returned.get() ? 1 : 0);
    }

    @Test
    @DisplayName("executeManaged whose callback hid a failed statement commits, or throws 25P02")
    void hiddenStatementFailureIsHonest() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicBoolean returned = new AtomicBoolean();

        inEngineScope(engine, () -> {
            try {
                tx.executeManaged(conn -> {
                    writeRow(conn, "managed");
                    assertThatThrownBy(() -> failStatement(conn))
                            .isInstanceOf(PersistenceProviderException.class);
                });
                returned.set(true);
            } catch (PersistenceProviderException refused) {
                assertThat(refused.rawArgs()[0]).isEqualTo("25P02");
            }
        });

        assertThat(committed("managed")).as("executeManaged returned: %s", returned)
                .isEqualTo(returned.get() ? 1 : 0);
    }

    @Test
    @DisplayName("a call on another thread never changes the outcome of the transaction")
    void anotherThread() {
        TransactionalExecutor tx = createExecutor(engine, 1);
        AtomicReference<Throwable> thrown = new AtomicReference<>();

        inEngineScope(engine, () -> tx.executeManaged(outer -> {
            writeRow(outer, "outer");
            Runnable nested = carryEngineScope(() -> {
                try {
                    tx.executeManaged(inner -> writeRow(inner, "other"));
                } catch (PersistenceProviderException refused) {
                    thrown.set(refused);
                }
            });
            join(Thread.ofVirtual().start(nested));
        }));

        assertThat(committed("outer")).isOne();
        if (pinsConnection()) {
            assertThat(thrown.get()).isInstanceOfSatisfying(PersistenceProviderException.class,
                    refused -> assertThat(refused.rawArgs()[0]).isEqualTo("25001"));
            assertThat(committed("other")).isZero();
        } else {
            assertThat(thrown.get()).isNull();
            assertThat(committed("other")).isOne();
        }
    }

    @Test
    @DisplayName("only the outermost level retries")
    void retryIsOutermostOnly() {
        TransactionalExecutor tx = createExecutor(engine, 3);
        AtomicInteger outerRuns = new AtomicInteger();
        AtomicInteger innerRuns = new AtomicInteger();

        inEngineScope(engine, () -> tx.executeManaged(outer -> {
            outerRuns.incrementAndGet();
            writeRow(outer, "outer");
            tx.executeManaged(inner -> {
                if (innerRuns.incrementAndGet() == 1) {
                    throw serializationFailure();
                }
            });
        }));

        assertThat(outerRuns).hasValue(2);
        assertThat(innerRuns).hasValue(2);
        assertThat(committed("outer")).isOne();
    }

    @Test
    @DisplayName("a retryable failure the callback caught still drives the outer retry")
    void caughtRetryableFailureRetries() {
        TransactionalExecutor tx = createExecutor(engine, 3);
        AtomicInteger returned = new AtomicInteger();
        AtomicInteger threw = new AtomicInteger();

        inEngineScope(engine, () -> {
            tx.executeManaged(outer -> {
                writeRow(outer, "returned");
                if (returned.incrementAndGet() == 1) {
                    failInJoinedCallAndCatch(tx);
                }
            });
            tx.executeManaged(outer -> {
                writeRow(outer, "threw");
                if (threw.incrementAndGet() == 1) {
                    failInJoinedCallAndCatch(tx);
                    // What a database answers to the next statement of an aborted transaction.
                    throw PersistenceProviderException.queryFailed("25P02", "aborted", null);
                }
            });
        });

        assertThat(returned).hasValue(2);
        assertThat(threw).hasValue(2);
        assertThat(committed("returned")).isOne();
        assertThat(committed("threw")).isOne();
    }

    @Test
    @DisplayName("an exhausted retry surfaces the retryable failure")
    void exhaustedRetry() {
        TransactionalExecutor tx = createExecutor(engine, 2);
        AtomicInteger runs = new AtomicInteger();

        inEngineScope(engine, () -> assertThatThrownBy(() -> tx.executeManaged(outer -> {
            runs.incrementAndGet();
            failInJoinedCallAndCatch(tx);
        })).isInstanceOfSatisfying(PersistenceProviderException.class,
                failure -> assertThat(failure.rawArgs()[0]).isEqualTo("40001")));

        assertThat(runs).hasValue(2);
    }

    @Test
    @DisplayName("a retryable failure prevails over the exception that wraps it, in both entry points")
    void wrappedRetryableFailureRetries() {
        TransactionalExecutor tx = createExecutor(engine, 3);
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger result = new AtomicInteger();

        inEngineScope(engine, () -> {
            tx.executeManaged(outer -> {
                writeRow(outer, "wrapped");
                if (writes.incrementAndGet() == 1) {
                    failInJoinedCallAndWrap(tx);
                }
            });
            result.set(tx.inReadSession(TransactionIsolation.REPEATABLE_READ, session -> {
                if (reads.incrementAndGet() == 1) {
                    failInJoinedQueryAndWrap(tx);
                }
                return session.query(conn -> countRows(conn, "wrapped"));
            }));
        });

        assertThat(writes).hasValue(2);
        assertThat(reads).hasValue(2);
        assertThat(result).hasValue(1);
        assertThat(committed("wrapped")).isOne();
    }

    @Test
    @DisplayName("an exhausted retry throws the retryable failure with the wrapper suppressed")
    void exhaustedRetryKeepsTheWrapperSuppressed() {
        TransactionalExecutor tx = createExecutor(engine, 2);
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();

        inEngineScope(engine, () -> {
            assertSerializationFailureSuppressing(DomainFailure.class, () -> tx.executeManaged(outer -> {
                writeRow(outer, "exhausted");
                writes.incrementAndGet();
                failInJoinedCallAndWrap(tx);
            }));
            assertSerializationFailureSuppressing(DomainFailure.class,
                    () -> tx.inReadSession(TransactionIsolation.REPEATABLE_READ, session -> {
                        reads.incrementAndGet();
                        failInJoinedQueryAndWrap(tx);
                        return null;
                    }));
        });

        assertThat(writes).hasValue(2);
        assertThat(reads).hasValue(2);
        assertThat(committed("exhausted")).isZero();
    }

    @Test
    @DisplayName("a retryable failure that is not caught surfaces with nothing suppressed")
    void uncaughtRetryableFailureIsNotSuppressedOnItself() {
        TransactionalExecutor tx = createExecutor(engine, 2);
        PersistenceProviderException failure = serializationFailure();

        inEngineScope(engine, () -> {
            assertThatThrownBy(() -> tx.executeManaged(outer -> tx.executeManaged(inner -> {
                throw failure;
            }))).isSameAs(failure);
            assertThatThrownBy(() -> tx.inReadSession(TransactionIsolation.REPEATABLE_READ,
                    session -> tx.query(conn -> {
                        throw failure;
                    }))).isSameAs(failure);
        });

        assertThat(failure.getSuppressed()).isEmpty();
    }

    @Test
    @DisplayName("an Error propagates as it is, whatever a joined call recorded, and is not retried")
    void errorIsNeitherReplacedNorRetried() {
        TransactionalExecutor tx = createExecutor(engine, 3);
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        AssertionError error = new AssertionError("TCK: forced error in the outer call");

        inEngineScope(engine, () -> {
            assertThatThrownBy(() -> tx.executeManaged(outer -> {
                writeRow(outer, "error");
                writes.incrementAndGet();
                failInJoinedCallAndCatch(tx);
                throw error;
            })).isSameAs(error);
            assertThatThrownBy(() -> tx.inReadSession(TransactionIsolation.REPEATABLE_READ, session -> {
                reads.incrementAndGet();
                failInJoinedCallOfAReadSession(tx);
                throw error;
            })).isSameAs(error);
        });

        assertThat(writes).hasValue(1);
        assertThat(reads).hasValue(1);
        assertThat(committed("error")).isZero();
    }

    @Test
    @DisplayName("a non-retryable failure of a joined call does not replace the callback's exception")
    void nonRetryableFailureDoesNotReplaceTheCallbackException() {
        TransactionalExecutor tx = createExecutor(engine, 3);
        AtomicInteger runs = new AtomicInteger();

        inEngineScope(engine, () -> assertThatThrownBy(() -> tx.executeManaged(outer -> {
            runs.incrementAndGet();
            assertThatThrownBy(() -> tx.executeManaged(inner -> {
                throw new InnerFailure();
            })).isInstanceOf(InnerFailure.class);
            throw new OuterFailure();
        })).isInstanceOf(OuterFailure.class));

        assertThat(runs).hasValue(1);
    }

    @Test
    @DisplayName("connectionAffinity() never contradicts what an open does, and acquires nothing")
    void connectionAffinity() {
        ConnectionAffinity truth =
                pinsConnection() ? ConnectionAffinity.PINNED : ConnectionAffinity.INDEPENDENT;

        inEngineScope(engine, () -> {
            int activeBefore = engine.stats().activeConnections();
            ConnectionAffinity beforeAnyOpen =
                    engine.connectionAffinity(ImmutableStorageContext.GLOBAL);
            assertThat(engine.stats().activeConnections()).isEqualTo(activeBefore);
            assertThat(beforeAnyOpen).isIn(truth, ConnectionAffinity.UNKNOWN);
            try (PersistenceConnection held = engine.openConnection()) {
                assertThat(held.isOpen()).isTrue();
                assertThat(engine.connectionAffinity(ImmutableStorageContext.GLOBAL))
                        .isEqualTo(beforeAnyOpen);
            }
        });
        assertThatThrownBy(() -> engine.connectionAffinity(null)).isInstanceOf(NullPointerException.class);
    }

    private void failInJoinedCallAndCatch(TransactionalExecutor tx) {
        assertThatThrownBy(() -> tx.executeManaged(inner -> {
            throw serializationFailure();
        })).isInstanceOf(PersistenceProviderException.class);
    }

    private static void failInJoinedCallAndWrap(TransactionalExecutor tx) {
        try {
            tx.executeManaged(inner -> {
                throw serializationFailure();
            });
        } catch (PersistenceProviderException failure) {
            throw new DomainFailure(failure);
        }
    }

    private static void failInJoinedQueryAndWrap(TransactionalExecutor tx) {
        try {
            tx.query(conn -> {
                throw serializationFailure();
            });
        } catch (PersistenceProviderException failure) {
            throw new DomainFailure(failure);
        }
    }

    private static void failInJoinedCallOfAReadSession(TransactionalExecutor tx) {
        assertThatThrownBy(() -> tx.query(conn -> {
            throw serializationFailure();
        })).isInstanceOf(PersistenceProviderException.class);
    }

    private static void assertSerializationFailureSuppressing(Class<? extends Throwable> suppressed,
                                                              Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(PersistenceProviderException.class, failure -> {
            assertThat(failure.rawArgs()[0]).isEqualTo("40001");
            assertThat(failure.getSuppressed()).hasExactlyElementsOfTypes(suppressed);
        });
    }

    /**
     * Runs a refused call inside a managed transaction and checks that its callback did not run and
     * that the transaction still commits.
     */
    private void refusedInsideManaged(TransactionalExecutor tx, String sqlState,
                                      java.util.function.Consumer<AtomicBoolean> nested) {
        AtomicBoolean ran = new AtomicBoolean();
        String id = "refused-" + System.nanoTime();

        inEngineScope(engine, () -> tx.executeManaged(outer -> {
            writeRow(outer, id);
            assertRefused(sqlState, () -> nested.accept(ran));
        }));

        assertThat(ran).as("the refused callback ran").isFalse();
        assertThat(committed(id)).as("the enclosing transaction did not commit").isOne();
    }

    private static void assertRefused(String sqlState, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(PersistenceProviderException.class,
                refused -> assertThat(refused.rawArgs()[0]).isEqualTo(sqlState));
    }

    private int committed(String id) {
        return createExecutor(engine, 1).query(conn -> countRows(conn, id));
    }

    private static PersistenceProviderException serializationFailure() {
        return PersistenceProviderException.queryFailed("40001", "forced serialization failure", null);
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static final class InnerFailure extends RuntimeException {
        private InnerFailure() {
            super("TCK: forced failure in a joined call");
        }
    }

    private static final class DomainFailure extends RuntimeException {
        private DomainFailure(Throwable cause) {
            super("TCK: the callback's own exception around a failed call", cause);
        }
    }

    private static final class OuterFailure extends RuntimeException {
        private OuterFailure() {
            super("TCK: forced failure in the outer call");
        }
    }
}
