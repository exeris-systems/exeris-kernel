/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.flow.FlowEngineCapabilities;
import eu.exeris.kernel.spi.flow.FlowEngineConfig;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;
import eu.exeris.kernel.spi.flow.model.FlowOutcome;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Core: a write from a restored instance keeps the ADR-116 snapshot components")
class CoreFlowRuntimeSnapshotCarryTest {

    private static final String DEFINITION = "carry-saga";

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("the migrated write and the terminal write carry what the loaded row held")
    void migratedAndTerminalWritesCarryTheComponents() throws InterruptedException {
        RecordingStore store = new RecordingStore();
        UUID id = UUID.randomUUID();
        FlowSnapshot parked = new FlowSnapshot(
                id.getMostSignificantBits(), id.getLeastSignificantBits(), DEFINITION, 1, 0,
                Optional.of("wait"), FlowState.PARKED, Instant.now(), Instant.now().plusSeconds(60L),
                new int[0], new String[0], 0, new byte[0], FlowSnapshot.SCHEMA_VERSION_INITIAL,
                Optional.of(ImmutableStorageContext.shared("tenant-a")),
                Optional.of(Instant.parse("2026-05-02T10:00:00Z")),
                Optional.of(Instant.parse("2026-05-02T09:00:00Z")),
                2,
                Optional.of(new TraceContext(1L, 2L, 3L, 1, "vendor=a", 0L, 4L)));
        store.save(parked);
        store.writes.clear();

        CoreFlowEngine engine = engine();
        ScopedValue.where(KernelProviders.FLOW_SNAPSHOT_STORE, store).run(engine::start);
        try {
            engine.plans().registerMigration(DEFINITION, 1, state -> state);
            FlowExecutionPlan plan = engine.plans().compile(engine.plans().newDefinition(DEFINITION)
                    .step("wait", _ -> FlowOutcome.PARK, null)
                    .step("finish", _ -> FlowOutcome.COMPLETE, null)
                    .transition(0, 1)
                    .version(2)
                    .build());
            assertThat(plan.definitionVersion()).isEqualTo(2);

            engine.scheduler().wake(context(id));
            assertThat(store.completed.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            engine.close();
        }

        assertThat(store.writes).extracting(FlowSnapshot::state)
                .containsSubsequence(FlowState.PARKED, FlowState.COMPLETED);
        assertThat(store.writes).allSatisfy(write -> {
            assertThat(write.scope()).isEqualTo(parked.scope());
            assertThat(write.dueAt()).isEqualTo(parked.dueAt());
            assertThat(write.suspendedAt()).isEqualTo(parked.suspendedAt());
            assertThat(write.stepAttempts()).isEqualTo(parked.stepAttempts());
            assertThat(write.traceContext()).isEqualTo(parked.traceContext());
        });
    }

    private static CoreFlowEngine engine() {
        FlowEngineConfig defaults = FlowEngineConfig.defaults("SnapshotCarry");
        return new CoreFlowEngine(
                new FlowEngineConfig(
                        defaults.engineName(), defaults.maxConcurrentFlows(), defaults.timeoutDurationNanos(),
                        defaults.maxSteps(), defaults.maxTransitions(), defaults.maxExecutionPlans(),
                        defaults.schedulerQueueCapacity(), defaults.partitionName(), defaults.partitionBytes(),
                        true, defaults.compensationEnabled()),
                FlowEngineCapabilities.COMMUNITY.withProvider("snapshot-carry"));
    }

    private static FlowContext context(UUID id) {
        return new FlowContext() {
            @Override public long instanceIdMost() {
                return id.getMostSignificantBits();
            }

            @Override public long instanceIdLeast() {
                return id.getLeastSignificantBits();
            }

            @Override public String definitionName() {
                return DEFINITION;
            }

            @Override public int currentStep() {
                return 0;
            }

            @Override public FlowState state() {
                return FlowState.PARKED;
            }

            @Override public long timeoutNanos() {
                return System.nanoTime() + TimeUnit.SECONDS.toNanos(30L);
            }
        };
    }

    /** Keeps every write and answers a load with the latest one, the seeded row included. */
    private static final class RecordingStore implements FlowSnapshotStore {
        private final List<FlowSnapshot> writes = new CopyOnWriteArrayList<>();
        private final AtomicReference<FlowSnapshot> row = new AtomicReference<>();
        private final CountDownLatch completed = new CountDownLatch(1);

        @Override
        public void save(FlowSnapshot snapshot) {
            row.set(snapshot);
            writes.add(snapshot);
            if (snapshot.state() == FlowState.COMPLETED) {
                completed.countDown();
            }
        }

        @Override
        public Optional<FlowSnapshot> load(long most, long least) {
            return Optional.ofNullable(row.get());
        }

        @Override
        public void delete(long most, long least) {
            row.set(null);
        }

        @Override
        public boolean exists(long most, long least) {
            return row.get() != null;
        }
    }
}
