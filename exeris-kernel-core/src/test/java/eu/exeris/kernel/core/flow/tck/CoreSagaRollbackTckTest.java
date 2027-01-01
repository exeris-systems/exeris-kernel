/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow.tck;

import eu.exeris.kernel.core.flow.CoreFlowEngine;
import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.FlowEngineCapabilities;
import eu.exeris.kernel.spi.flow.FlowEngineConfig;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.tck.contract.flow.AbstractSagaRollbackTck;
import org.junit.jupiter.api.DisplayName;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@DisplayName("Core: Saga Rollback TCK")
class CoreSagaRollbackTckTest extends AbstractSagaRollbackTck {

    private final FlowSnapshotStore sharedStore = new InMemorySnapshotStore();

    @Override
    protected FlowEngine createEngine(FlowSnapshotStore store, int maxConcurrentFlows) {
        FlowEngineConfig defaults = FlowEngineConfig.defaults("CoreSagaRollback/TCK");
        CoreFlowEngine engine = new CoreFlowEngine(new FlowEngineConfig(
                defaults.engineName(), maxConcurrentFlows, defaults.timeoutDurationNanos(), defaults.maxSteps(),
                defaults.maxTransitions(), defaults.maxExecutionPlans(), defaults.schedulerQueueCapacity(),
                defaults.partitionName(), defaults.partitionBytes(), store != null, true),
                FlowEngineCapabilities.COMMUNITY.withProvider("core-saga-rollback-tck"));
        return store == null ? engine : new ScopedStoreFlowEngine(engine, store);
    }

    @Override
    protected FlowSnapshotStore snapshotStore() {
        return sharedStore;
    }

    private static final class InMemorySnapshotStore implements FlowSnapshotStore {

        private final ConcurrentMap<UUID, FlowSnapshot> rows = new ConcurrentHashMap<>();

        @Override
        public void save(FlowSnapshot snapshot) {
            rows.put(new UUID(snapshot.instanceIdMost(), snapshot.instanceIdLeast()), snapshot);
        }

        @Override
        public Optional<FlowSnapshot> load(long instanceIdMost, long instanceIdLeast) {
            return Optional.ofNullable(rows.get(new UUID(instanceIdMost, instanceIdLeast)));
        }

        @Override
        public void delete(long instanceIdMost, long instanceIdLeast) {
            rows.remove(new UUID(instanceIdMost, instanceIdLeast));
        }

        @Override
        public boolean exists(long instanceIdMost, long instanceIdLeast) {
            return rows.containsKey(new UUID(instanceIdMost, instanceIdLeast));
        }

        @Override
        public List<FlowSnapshot> listParked() {
            return rows.values().stream().filter(row -> row.state() == FlowState.PARKED).toList();
        }
    }
}
