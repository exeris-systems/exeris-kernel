/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.FlowEngineConfig;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.tck.contract.flow.AbstractSagaRollbackTck;
import org.junit.jupiter.api.DisplayName;

@DisplayName("Community: Saga rollback TCK")
class CommunitySagaRollbackTckTest extends AbstractSagaRollbackTck {

    private final FlowSnapshotStore sharedStore = new CommunityFlowSnapshotStore();

    @Override
    protected FlowEngine createEngine(FlowSnapshotStore store, int maxConcurrentFlows) {
        return engineOver(store, maxConcurrentFlows);
    }

    @Override
    protected FlowSnapshotStore snapshotStore() {
        return sharedStore;
    }

    static FlowEngine engineOver(FlowSnapshotStore store, int maxConcurrentFlows) {
        FlowEngineConfig defaults = FlowEngineConfig.defaults("Community/SagaRollback");
        FlowEngine engine = new CommunityFlowProvider().createEngine(new FlowEngineConfig(
                defaults.engineName(), maxConcurrentFlows, defaults.timeoutDurationNanos(), defaults.maxSteps(),
                defaults.maxTransitions(), defaults.maxExecutionPlans(), defaults.schedulerQueueCapacity(),
                defaults.partitionName(), defaults.partitionBytes(), store != null, true));
        return store == null ? engine : new ScopedStoreFlowEngine(engine, store);
    }
}
