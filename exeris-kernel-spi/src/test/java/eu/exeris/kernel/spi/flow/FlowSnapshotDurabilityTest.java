/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.flow;

import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("FlowSnapshot and FlowSnapshotStore durability surface (ADR-116)")
class FlowSnapshotDurabilityTest {

    private static final Instant AT = Instant.parse("2026-05-02T10:00:00Z");

    private static FlowSnapshot fourteen() {
        return new FlowSnapshot(1L, 2L, "saga", 1, 0, Optional.of("step"), FlowState.PARKED, AT, AT,
                new int[0], new String[0], 0, new byte[0], 1L);
    }

    private static FlowSnapshot with(Optional<ImmutableStorageContext> scope, Optional<Instant> dueAt,
                                     Optional<Instant> suspendedAt, int attempts,
                                     Optional<TraceContext> trace) {
        return new FlowSnapshot(1L, 2L, "saga", 1, 0, Optional.of("step"), FlowState.PARKED, AT, AT,
                new int[0], new String[0], 0, new byte[0], 1L, scope, dueAt, suspendedAt, attempts, trace);
    }

    private static FlowSnapshot withScope(ImmutableStorageContext scope) {
        return with(Optional.of(scope), Optional.empty(), Optional.empty(), 0, Optional.empty());
    }

    @Nested
    @DisplayName("Components")
    class Components {

        @Test
        @DisplayName("the earlier constructors pass the empty values")
        void earlierConstructorsPassEmptyValues() {
            List<FlowSnapshot> snapshots = List.of(
                    fourteen(),
                    new FlowSnapshot(1L, 2L, "saga", 0, FlowState.PARKED, AT, AT, new int[0], 0,
                            new byte[0], 1L),
                    new FlowSnapshot(1L, 2L, "saga", 0, FlowState.PARKED, AT, AT, new int[0], 0, new byte[0]));

            assertThat(snapshots).isNotEmpty().allSatisfy(snapshot -> {
                assertThat(snapshot.scope()).isEmpty();
                assertThat(snapshot.dueAt()).isEmpty();
                assertThat(snapshot.suspendedAt()).isEmpty();
                assertThat(snapshot.stepAttempts()).isZero();
                assertThat(snapshot.traceContext()).isEmpty();
            });
        }

        @Test
        @DisplayName("each of the five takes part in equals and hashCode")
        void takePartInEquality() {
            TraceContext trace = new TraceContext(1L, 2L, 3L, 1, "", 0L, 0L);
            FlowSnapshot base = fourteen();
            List<FlowSnapshot> different = List.of(
                    withScope(ImmutableStorageContext.shared("tenant")),
                    with(Optional.empty(), Optional.of(AT), Optional.empty(), 0, Optional.empty()),
                    with(Optional.empty(), Optional.empty(), Optional.of(AT), 0, Optional.empty()),
                    with(Optional.empty(), Optional.empty(), Optional.empty(), 1, Optional.empty()),
                    with(Optional.empty(), Optional.empty(), Optional.empty(), 0, Optional.of(trace)));

            assertThat(different).isNotEmpty().allSatisfy(snapshot -> {
                assertThat(snapshot).isNotEqualTo(base);
                assertThat(snapshot.hashCode()).isNotEqualTo(base.hashCode());
            });
        }

        @Test
        @DisplayName("toString prints the scope strategy and never its keys or tracestate")
        void toStringHidesKeys() {
            FlowSnapshot snapshot = with(
                    Optional.of(ImmutableStorageContext.separatedSchema("tenant-secret", "schema-secret")
                            .withSharedScope("partition-secret")),
                    Optional.of(AT), Optional.empty(), 2,
                    Optional.of(new TraceContext(1L, 2L, 3L, 1, "vendor=secret", 0L, 0L)));

            assertThat(snapshot.toString())
                    .contains("scope=SEPARATED_SCHEMA", "stepAttempts=2", "dueAt=" + AT)
                    .doesNotContain("secret");
            assertThat(fourteen().toString()).contains("scope=none");
        }

        @Test
        @DisplayName("a context that carries no scope is held as empty, and attributes are dropped")
        void normalisesScope() {
            assertThat(withScope(ImmutableStorageContext.GLOBAL).scope()).isEmpty();
            assertThat(withScope(ImmutableStorageContext.shared("", Map.of("k", "v"))).scope()).isEmpty();
            assertThat(withScope(ImmutableStorageContext.shared("tenant", Map.of("k", "v"))).scope())
                    .contains(ImmutableStorageContext.shared("tenant"));
        }

        @Test
        @DisplayName("refuses negative attempts and null components")
        void validates() {
            assertThatThrownBy(() -> with(Optional.empty(), Optional.empty(), Optional.empty(), -1,
                    Optional.empty())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> with(null, Optional.empty(), Optional.empty(), 0, Optional.empty()))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Nested
    @DisplayName("A store that implements none of the operations")
    class Defaults {

        private final FlowSnapshotStore store = new FlowSnapshotStore() {
            @Override public void save(FlowSnapshot snapshot) {
                throw new AssertionError("not called");
            }

            @Override public Optional<FlowSnapshot> load(long most, long least) {
                return Optional.empty();
            }

            @Override public void delete(long most, long least) {
                throw new AssertionError("not called");
            }

            @Override public boolean exists(long most, long least) {
                return false;
            }
        };

        @Test
        @DisplayName("reports no durable execution and refuses every operation")
        void refusesEveryOperation() {
            UUID owner = UUID.randomUUID();
            Duration lease = Duration.ofSeconds(30);

            assertThat(store.supportsDurableExecution()).isFalse();
            List<Runnable> operations = List.of(
                    () -> store.create(fourteen(), owner, lease),
                    () -> store.claim(1L, 2L, owner, lease, AT),
                    () -> store.checkpoint(fourteen(), owner),
                    () -> store.resume(fourteen(), owner),
                    () -> store.release(1L, 2L, owner, 1L, Optional.empty()),
                    () -> store.renew(owner, lease, List.of()),
                    () -> store.signalWake(1L, 2L),
                    () -> store.listResumable(List.of("saga"), AT, Optional.empty(), 1));
            assertThat(operations).isNotEmpty().allSatisfy(operation -> assertThatThrownBy(operation::run)
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("does not support durable execution"));
        }
    }
}
