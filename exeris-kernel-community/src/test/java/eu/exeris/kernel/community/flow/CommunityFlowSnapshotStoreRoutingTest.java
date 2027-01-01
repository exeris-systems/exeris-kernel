/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.community.persistence.PersistenceSessionBox;
import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Community: a flow snapshot store call uses the request's connection")
class CommunityFlowSnapshotStoreRoutingTest {

    private static final Duration LEASE = Duration.ofHours(1);
    private static final Instant NOW = Instant.parse("2026-05-02T10:30:00Z");

    private final UUID owner = UUID.randomUUID();
    private PersistenceEngine engine;
    private JdbcFlowSnapshotStore store;

    @BeforeEach
    void bootstrap() {
        engine = CommunityDurableStoreFixture.engine(
                "jdbc:h2:mem:store_routing_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        store = new JdbcFlowSnapshotStore(engine, "routing-test");
    }

    @AfterEach
    void teardown() {
        engine.close();
    }

    @Test
    @DisplayName("a single-statement write inside a request transaction is rolled back with it")
    void joinsTheRequestTransaction() {
        UUID id = UUID.randomUUID();

        inRequest(request -> {
            request.beginTransaction();
            assertThat(store.create(snapshot(id, FlowState.RUNNING, 1L), owner, LEASE)).isTrue();
            request.rollback();
        });

        assertThat(load(id)).isEmpty();
    }

    @Test
    @DisplayName("an operation with a transaction of its own is refused and leaves the caller's open")
    void refusesInsideACallersTransaction() {
        UUID id = UUID.randomUUID();
        long most = id.getMostSignificantBits();
        long least = id.getLeastSignificantBits();

        inRequest(request -> {
            request.beginTransaction();
            assertThat(store.create(snapshot(id, FlowState.RUNNING, 1L), owner, LEASE)).isTrue();

            assertRefused(() -> store.claim(most, least, owner, LEASE, NOW), request);
            assertRefused(() -> store.checkpoint(snapshot(id, FlowState.COMPLETED, 2L), owner), request);
            assertRefused(() -> store.resume(snapshot(id, FlowState.COMPLETED, 2L), owner), request);
            assertRefused(() -> store.release(most, least, owner, 2L, Optional.empty()), request);
            assertRefused(() -> store.signalWake(most, least), request);
            assertThatThrownBy(() -> store.save(snapshot(id, FlowState.COMPLETED, 2L)))
                    .satisfies(CommunityFlowSnapshotStoreRoutingTest::isActiveTransactionRefusal);
            assertThat(request.inTransaction()).isTrue();

            request.commit();
        });

        assertThat(load(id)).contains(snapshot(id, FlowState.RUNNING, 2L));
    }

    @Test
    @DisplayName("on a request connection with no transaction, an operation commits its own")
    void commitsItsOwnTransactionOnTheRequestConnection() {
        UUID id = UUID.randomUUID();

        inRequest(request -> {
            store.save(snapshot(id, FlowState.RUNNING, 1L));
            assertThat(request.inTransaction()).isFalse();
            request.beginTransaction();
            request.rollback();
        });

        assertThat(load(id)).isPresent();
        assertThat(store.listResumable(List.of("routing-saga"), NOW, Optional.empty(), 10)).hasSize(1);
    }

    private void inRequest(Consumer<PersistenceConnection> work) {
        PersistenceSessionBox session =
                new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);
        ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, session).run(() -> {
            try (PersistenceConnection request = engine.openConnection()) {
                work.accept(request);
            } finally {
                session.release();
            }
        });
    }

    private static void assertRefused(ThrowingCallable call, PersistenceConnection request) {
        assertThatThrownBy(call)
                .isInstanceOf(FlowEngineException.class)
                .cause()
                .satisfies(CommunityFlowSnapshotStoreRoutingTest::isActiveTransactionRefusal);
        assertThat(request.inTransaction()).isTrue();
    }

    private static void isActiveTransactionRefusal(Throwable thrown) {
        assertThat(thrown).isInstanceOfSatisfying(PersistenceProviderException.class,
                refused -> assertThat(refused.rawArgs()[0]).isEqualTo("25001"));
    }

    private Optional<FlowSnapshot> load(UUID id) {
        return store.load(id.getMostSignificantBits(), id.getLeastSignificantBits());
    }

    private static FlowSnapshot snapshot(UUID id, FlowState state, long version) {
        return new FlowSnapshot(
                id.getMostSignificantBits(), id.getLeastSignificantBits(), "routing-saga", 1, 0,
                Optional.empty(), state,
                Instant.parse("2026-05-02T10:00:00Z"), Instant.parse("2026-05-02T11:00:00Z"),
                new int[0], new String[0], 0, new byte[0], version);
    }
}
