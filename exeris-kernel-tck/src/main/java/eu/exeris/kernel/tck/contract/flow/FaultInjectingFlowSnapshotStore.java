/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.flow;

import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link FlowSnapshotStore} that refuses a chosen number of writes of one {@link FlowState} and
 * delegates everything else.
 *
 * @since 1.0
 */
public final class FaultInjectingFlowSnapshotStore implements FlowSnapshotStore {

    private final FlowSnapshotStore delegate;
    private final FlowState failingState;
    private final AtomicInteger remaining;
    private final AtomicInteger refused = new AtomicInteger();

    /**
     * Creates the store.
     *
     * @param delegate     the store that takes accepted writes and answers reads
     * @param failingState the state whose writes are refused
     * @param failures     how many writes of that state are refused
     */
    public FaultInjectingFlowSnapshotStore(FlowSnapshotStore delegate, FlowState failingState, int failures) {
        this.delegate = delegate;
        this.failingState = failingState;
        this.remaining = new AtomicInteger(failures);
    }

    /**
     * Returns how many writes were refused.
     *
     * @return the number of refused writes
     */
    public int refusedWrites() {
        return refused.get();
    }

    @Override
    public void save(FlowSnapshot snapshot) {
        if (snapshot.state() == failingState && remaining.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            refused.incrementAndGet();
            throw new FlowEngineException("Injected snapshot write failure for " + failingState);
        }
        delegate.save(snapshot);
    }

    @Override
    public Optional<FlowSnapshot> load(long instanceIdMost, long instanceIdLeast) {
        return delegate.load(instanceIdMost, instanceIdLeast);
    }

    @Override
    public void delete(long instanceIdMost, long instanceIdLeast) {
        delegate.delete(instanceIdMost, instanceIdLeast);
    }

    @Override
    public boolean exists(long instanceIdMost, long instanceIdLeast) {
        return delegate.exists(instanceIdMost, instanceIdLeast);
    }

    @Override
    public List<FlowSnapshot> listParked() {
        return delegate.listParked();
    }
}
