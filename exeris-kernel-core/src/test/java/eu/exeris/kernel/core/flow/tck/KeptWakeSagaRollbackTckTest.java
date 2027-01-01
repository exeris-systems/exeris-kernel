/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow.tck;

import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import org.junit.jupiter.api.DisplayName;

/** The suite must also accept an engine that keeps a wake at capacity instead of refusing it. */
@DisplayName("Core: Saga Rollback TCK, over an engine that keeps wakes")
class KeptWakeSagaRollbackTckTest extends CoreSagaRollbackTckTest {

    @Override
    protected FlowEngine createEngine(FlowSnapshotStore store, int maxConcurrentFlows) {
        FlowEngine engine = super.createEngine(store, maxConcurrentFlows);
        return maxConcurrentFlows == 1 ? new KeptWakeFlowEngine(engine) : engine;
    }
}
