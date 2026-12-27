/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.community.persistence.CommunityPersistenceProvider;
import eu.exeris.kernel.core.persistence.TransactionOrchestrator;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpMode;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpServerEngine;
import eu.exeris.kernel.spi.http.HttpStatus;
import eu.exeris.kernel.spi.http.HttpVersion;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.persistence.TransactionalExecutor;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Nested executor calls against PostgreSQL, each scenario on a bare virtual thread and in the
 * handler of a request served over a real socket, where the engine pins the request's connection.
 * Both settings must end the same way.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class CommunityNestedExecuteManagedIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    private static PersistenceEngine engine;
    private static PersistenceEngine singleSlot;

    private enum Setting { OFF_REQUEST, SERVED_REQUEST }

    @BeforeAll
    static void start() {
        engine = createEngine(4);
        singleSlot = createEngine(1);
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeUpdate("CREATE TABLE ledger (id text NOT NULL)");
            conn.executeUpdate("CREATE TABLE counter (n int NOT NULL)");
            conn.executeUpdate("INSERT INTO counter VALUES (0)");
        }
    }

    @AfterAll
    static void stop() {
        singleSlot.close();
        engine.close();
        ALLOCATOR.close();
    }

    @BeforeEach
    void truncate() {
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeUpdate("TRUNCATE ledger");
        }
    }

    private static PersistenceEngine createEngine(int poolSize) {
        return new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                poolSize, 1, 750L, 60_000L, 600_000L,
                false, false, false, 0, Map.of()));
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void nestedCallJoinsOneBackendAndOneSlot(Setting setting) {
        run(setting, singleSlot, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(singleSlot);
            tx.executeManaged(outer -> {
                insert(outer, "outer");
                tx.executeManaged(inner -> {
                    assertThat(pid(inner)).isEqualTo(pid(outer));
                    assertThat(rows(inner)).isEqualTo("outer");
                    insert(inner, "inner");
                });
            });
        });

        assertThat(committed()).isEqualTo("inner,outer");
        assertThat(singleSlot.stats().activeConnections()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void caughtStatementFailureRollsEverythingBack(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            assertThatThrownBy(() -> tx.executeManaged(outer -> {
                insert(outer, "before");
                assertThatThrownBy(() -> tx.executeManaged(inner -> inner.executeUpdate("SELECT 1/0")))
                        .isInstanceOf(PersistenceProviderException.class);
            })).isInstanceOfSatisfying(PersistenceProviderException.class,
                    failure -> assertThat(failure.rawArgs()[0]).isEqualTo("25P02"));
        });

        assertThat(committed()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void caughtExceptionOfAQueryCallbackLeavesTheTransactionToCommit(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            tx.executeManaged(outer -> {
                insert(outer, "before");
                assertThatThrownBy(() -> tx.query(conn -> {
                    throw new IllegalStateException("not found: " + rows(conn));
                })).hasMessage("not found: before");
                insert(outer, "after");
            });
        });

        assertThat(committed()).isEqualTo("after,before");
    }

    /** The callback drops the cause, so only the database knows that the transaction is aborted. */
    @ParameterizedTest
    @EnumSource(Setting.class)
    void statementFailureHiddenByAQueryCallbackIsNotReportedAsCommitted(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            assertThatThrownBy(() -> tx.executeManaged(outer -> {
                insert(outer, "before");
                assertThatThrownBy(() -> tx.query(conn -> {
                    try {
                        return conn.executeUpdate("SELECT 1/0");
                    } catch (PersistenceProviderException _) {
                        throw new IllegalStateException("not found");
                    }
                })).hasMessage("not found");
            })).isInstanceOfSatisfying(PersistenceProviderException.class,
                    failure -> assertThat(failure.rawArgs()[0]).isEqualTo("25P02"));
        });

        assertThat(committed()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void statementFailureCaughtWithoutNestingIsNotReportedAsCommitted(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            assertThatThrownBy(() -> tx.executeManaged(conn -> {
                insert(conn, "before");
                assertThatThrownBy(() -> conn.executeUpdate("SELECT 1/0"))
                        .isInstanceOf(PersistenceProviderException.class);
            })).isInstanceOfSatisfying(PersistenceProviderException.class,
                    failure -> assertThat(failure.rawArgs()[0]).isEqualTo("25P02"));
        });

        assertThat(committed()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void failureUndoneToASavepointCommits(Setting setting) {
        run(setting, engine, () -> new TransactionOrchestrator(engine).executeManaged(conn -> {
            insert(conn, "before");
            conn.executeUpdate("SAVEPOINT attempt");
            assertThatThrownBy(() -> conn.executeUpdate("SELECT 1/0"))
                    .isInstanceOf(PersistenceProviderException.class);
            conn.executeUpdate("ROLLBACK TO SAVEPOINT attempt");
        }));

        assertThat(committed()).isEqualTo("before");
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void refusedCallLeavesTheTransactionToCommit(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            ScopedValue.Carrier otherTenant = ScopedValue
                    .where(KernelProviders.STORAGE_CONTEXT, ImmutableStorageContext.shared("tenant-b"));
            tx.executeManaged(outer -> {
                insert(outer, "outer-before");
                assertThatThrownBy(() -> tx.executeManaged(TransactionIsolation.SERIALIZABLE, false,
                        inner -> insert(inner, "inner")))
                        .isInstanceOf(PersistenceProviderException.class);
                assertThatThrownBy(() -> otherTenant.run(() -> tx.executeManaged(inner -> insert(inner, "inner"))))
                        .isInstanceOf(PersistenceProviderException.class);
                insert(outer, "outer-after");
            });
        });

        assertThat(committed()).isEqualTo("outer-after,outer-before");
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void nestedUpdateOfTheSameRowDoesNotBlockOnItself(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            tx.executeManaged(outer -> {
                outer.executeUpdate("SET LOCAL lock_timeout = '500ms'");
                outer.executeUpdate("UPDATE counter SET n = n + 1");
                tx.executeManaged(inner -> {
                    // Bounds the wait if the call runs on a second connection, which the first one blocks.
                    inner.executeUpdate("SET LOCAL lock_timeout = '500ms'");
                    inner.executeUpdate("UPDATE counter SET n = n + 1");
                });
            });
        });
    }

    @ParameterizedTest
    @EnumSource(Setting.class)
    void callerBegunTransactionIsNeverRolledBack(Setting setting) {
        run(setting, engine, () -> {
            TransactionalExecutor tx = new TransactionOrchestrator(engine);
            try (PersistenceConnection own = engine.openConnection()) {
                own.beginTransaction();
                insert(own, "own");
                if (setting == Setting.SERVED_REQUEST) {
                    assertThatThrownBy(() -> tx.executeManaged(conn -> insert(conn, "managed")))
                            .isInstanceOf(PersistenceProviderException.class);
                } else {
                    tx.executeManaged(conn -> insert(conn, "managed"));
                }
                assertThat(own.inTransaction()).isTrue();
                own.commit();
            }
        });

        assertThat(committed()).isEqualTo(setting == Setting.SERVED_REQUEST ? "own" : "managed,own");
    }

    private static void run(Setting setting, PersistenceEngine target, Runnable scenario) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Runnable recorded = () -> {
            try {
                scenario.run();
            } catch (RuntimeException | AssertionError thrown) {
                failure.set(thrown);
            }
        };
        if (setting == Setting.OFF_REQUEST) {
            joinVirtual(recorded);
        } else {
            serve(target, recorded);
        }
        assertThat(failure.get()).isNull();
    }

    private static String committed() {
        try (PersistenceConnection conn = engine.openConnection()) {
            return rows(conn);
        }
    }

    private static void joinVirtual(Runnable work) {
        try {
            Thread.ofVirtual().start(work).join();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    /** Runs {@code work} in the handler of one request served over a real socket. */
    private static void serve(PersistenceEngine target, Runnable work) {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        AtomicReference<Throwable> clientFailure = new AtomicReference<>();
        ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR)
                .where(KernelProviders.PERSISTENCE_ENGINE, target)
                .run(() -> {
                    HttpServerEngine server = new CommunityHttpProvider().createServerEngine(new HttpConfig(
                            HttpMode.SERVER, "127.0.0.1", port,
                            HttpConfig.DEFAULT_MAX_CONNECTIONS, HttpConfig.DEFAULT_IDLE_TIMEOUT_MS,
                            HttpConfig.DEFAULT_MAX_HEADER_COUNT, HttpConfig.DEFAULT_MAX_HEADER_SIZE,
                            HttpConfig.DEFAULT_MAX_REQUEST_BODY_BYTES, false, HttpVersion.HTTP_1_1));
                    server.setHandler(exchange -> {
                        work.run();
                        exchange.respond(HttpResponse.noBody(HttpStatus.OK, exchange.request().version()));
                    });
                    server.start();
                    try (HttpClient client = HttpClient.newBuilder()
                            .version(HttpClient.Version.HTTP_1_1).build()) {
                        int status = client.send(
                                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/n")).build(),
                                BodyHandlers.discarding()).statusCode();
                        if (status != 200) {
                            clientFailure.set(new IllegalStateException("status " + status));
                        }
                    } catch (IOException ex) {
                        clientFailure.set(ex);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        clientFailure.set(ex);
                    } finally {
                        server.close();
                    }
                });
        if (clientFailure.get() != null) {
            throw new IllegalStateException("request was not served", clientFailure.get());
        }
    }

    private static void insert(PersistenceConnection conn, String id) {
        conn.executeUpdate("INSERT INTO ledger (id) VALUES ('" + id + "')");
    }

    private static String rows(PersistenceConnection conn) {
        try (QueryResult result = conn.executeQuery(
                "SELECT coalesce(string_agg(id, ',' ORDER BY id), '') FROM ledger")) {
            result.next();
            return result.row().getString(0);
        }
    }

    private static int pid(PersistenceConnection conn) {
        try (QueryResult result = conn.executeQuery("SELECT pg_backend_pid()")) {
            result.next();
            return result.row().getInt(0);
        }
    }
}
