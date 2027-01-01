/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events;

import eu.exeris.kernel.community.persistence.CommunityPersistenceProvider;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventStreamAppender;
import eu.exeris.kernel.spi.events.StreamId;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.events.EventEngineException;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What ends the retry of an {@code ANY_VERSION} append, each case forced rather than raced for. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class JdbcEventStreamAppenderRetryTest {

    private PersistenceEngine engine;
    private StreamId stream;

    @BeforeEach
    void setUp() {
        UUID id = UUID.randomUUID();
        stream = new StreamId(id.getMostSignificantBits(), id.getLeastSignificantBits(), "Retry");
        engine = new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                "jdbc:h2:mem:retry_" + id + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 4, 1, 5_000L,
                60_000L, 600_000L, false, false, false, 0, Map.of("run.migrations", "true")));
    }

    @AfterEach
    void tearDown() {
        engine.close();
    }

    private long append(EventStreamAppender appender) {
        return append(appender, EventStreamAppender.ANY_VERSION, 7);
    }

    private long append(EventStreamAppender appender, long expectedVersion, int eventType) {
        UUID eventId = UUID.randomUUID();
        return appender.append(stream, expectedVersion,
                new EventDescriptor(eventId.getMostSignificantBits(), eventId.getLeastSignificantBits(),
                        stream.streamIdHigh(), stream.streamIdLow(), eventType, EventDescriptor.FLAG_PERSISTENT, 0L),
                EventPayload.empty()).committedSequence();
    }

    /**
     * An engine on which another writer commits between the head read and the insert, so the append
     * under test loses the race each time {@code beforeInsert} appends.
     */
    private PersistenceEngine contended(Runnable beforeInsert) {
        return proxy(PersistenceEngine.class, engine, "openConnection", _ -> { },
                opened -> proxy(PersistenceConnection.class, (PersistenceConnection) opened, "prepare",
                        sql -> {
                            if (((String) sql).startsWith("INSERT")) {
                                beforeInsert.run();
                            }
                        },
                        statement -> statement));
    }

    private interface Before {
        void call(Object firstArgument);
    }

    private interface After {
        Object wrap(Object result);
    }

    private static <T> T proxy(Class<T> type, T target, String intercepted, Before before, After after) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (self, method, args) -> {
                    boolean matches = method.getName().equals(intercepted);
                    if (matches) {
                        before.call(args == null ? null : args[0]);
                    }
                    try {
                        Object result = method.invoke(target, args);
                        return matches ? after.wrap(result) : result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }

    @Test
    @DisplayName("a writer that loses twenty races in a row still commits")
    void retriesAsLongAsTheHeadAdvances() {
        var competitor = new JdbcEventStreamAppender(engine, "competitor");
        var losses = new AtomicInteger();
        var appender = new JdbcEventStreamAppender(contended(() -> {
            if (losses.get() < 20) {
                losses.incrementAndGet();
                append(competitor);
            }
        }), "retry");

        assertThat(append(appender)).isEqualTo(21L);
        assertThat(losses).hasValue(20);
    }

    private void alterLog(String change) {
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeUpdate(change);
        }
    }

    private static void assertAppendFailed(ThrowingCallable append, String message) {
        assertThatThrownBy(append)
                .isInstanceOfSatisfying(EventEngineException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(KernelErrorCodes.EX_EVENT_6001))
                .hasMessageContaining(message);
    }

    @Test
    @DisplayName("a duplicate key that leaves the head in place fails with EX-EVENT-6001")
    void duplicateThatDoesNotMoveTheHeadFails() {
        var appender = new JdbcEventStreamAppender(engine, "retry");
        append(appender);
        alterLog("CREATE UNIQUE INDEX one_per_type ON exeris_event_log (event_type_ordinal)");

        assertAppendFailed(() -> append(appender), "stood still");
    }

    @ParameterizedTest(name = "expectedVersion {0}")
    @ValueSource(longs = {EventStreamAppender.ANY_VERSION, 0L})
    @DisplayName("another integrity violation fails at once, while other writers advance the head")
    void otherViolationIsNotRetried(long expectedVersion) {
        alterLog("ALTER TABLE exeris_event_log ADD CHECK (event_type_ordinal <> 7)");
        var competitor = new JdbcEventStreamAppender(engine, "competitor");
        var commits = new AtomicInteger();
        var appender = new JdbcEventStreamAppender(contended(() -> {
            if (commits.get() < 10) {
                commits.incrementAndGet();
                append(competitor, EventStreamAppender.ANY_VERSION, 8);
            }
        }), "retry");

        assertAppendFailed(() -> append(appender, expectedVersion, 7), "Failed to append");
        assertThat(commits).hasValue(1);
    }

    @Test
    @DisplayName("an interrupt ends the retry and stays set")
    void interruptEndsTheRetry() {
        var competitor = new JdbcEventStreamAppender(engine, "competitor");
        var losses = new AtomicInteger();
        // The competitor gives up after ten, so an append that ignores the interrupt returns and fails here.
        var appender = new JdbcEventStreamAppender(contended(() -> {
            if (losses.get() < 10) {
                append(competitor);
                if (losses.incrementAndGet() == 3) {
                    Thread.currentThread().interrupt();
                }
            }
        }), "retry");

        try {
            assertThatThrownBy(() -> append(appender))
                    .isInstanceOf(EventEngineException.class)
                    .hasMessageContaining("Interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(losses).hasValue(3);
    }
}
