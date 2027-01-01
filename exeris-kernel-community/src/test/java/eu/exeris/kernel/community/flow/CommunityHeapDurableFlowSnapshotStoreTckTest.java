/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.time.TimeSource;
import eu.exeris.kernel.tck.contract.flow.AbstractDurableFlowSnapshotStoreTck;
import org.junit.jupiter.api.DisplayName;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

@DisplayName("Community: heap FlowSnapshotStore durable-execution TCK")
class CommunityHeapDurableFlowSnapshotStoreTckTest extends AbstractDurableFlowSnapshotStoreTck {

    private final AtomicReference<Instant> wall = new AtomicReference<>(Instant.parse("2030-01-01T00:00:00Z"));

    @Override
    protected FlowSnapshotStore createStore() {
        return new CommunityFlowSnapshotStore(new TimeSource() {
            @Override
            public long nanoTime() {
                return 0L;
            }

            @Override
            public Instant wallTime() {
                return wall.get();
            }
        });
    }

    @Override
    protected void advanceStoreTime(FlowSnapshotStore target, Duration elapsed) {
        wall.updateAndGet(current -> current.plus(elapsed));
    }
}
