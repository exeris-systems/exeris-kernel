/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow.tck;

import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.FlowEngine;
import eu.exeris.kernel.spi.flow.FlowEngineCapabilities;
import eu.exeris.kernel.spi.flow.FlowEngineStats;
import eu.exeris.kernel.spi.flow.FlowExecutionPlanFactory;
import eu.exeris.kernel.spi.flow.FlowRegistry;
import eu.exeris.kernel.spi.flow.FlowScheduler;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

/**
 * An engine with one slot that keeps a wake until the slot is free, as ADR-116 obligations 3.9 and 4.2
 * ask, where the engine under it refuses or drops one.
 */
final class KeptWakeFlowEngine implements FlowEngine {

    private final FlowEngine delegate;
    private final Set<UUID> kept = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    KeptWakeFlowEngine(FlowEngine delegate) {
        this.delegate = delegate;
    }

    @Override
    public void start() {
        delegate.start();
        Thread.ofPlatform().daemon().start(() -> {
            while (!closed) {
                // Only while nothing runs: the delegate would drop a wake it records for a live run.
                for (UUID id : kept) {
                    if (!closed && delegate.stats().activeFlows() == 0 && deliver(id)) {
                        kept.remove(id);
                    }
                }
                LockSupport.parkNanos(200_000L);
            }
        });
    }

    private boolean deliver(UUID id) {
        try {
            delegate.scheduler().wake(id.getMostSignificantBits(), id.getLeastSignificantBits());
            return true;
        } catch (FlowEngineException _) {
            return false;
        }
    }

    @Override
    public void close() {
        closed = true;
        delegate.close();
    }

    @Override
    public FlowScheduler scheduler() {
        FlowScheduler scheduler = delegate.scheduler();
        return new FlowScheduler() {

            @Override
            public void schedule(FlowExecutionPlan plan, FlowContext context) {
                scheduler.schedule(plan, context);
            }

            @Override
            public void park(FlowContext context) {
                scheduler.park(context);
            }

            @Override
            public void wake(FlowContext context) {
                wake(context.instanceIdMost(), context.instanceIdLeast());
            }

            @Override
            public void wake(long instanceIdMost, long instanceIdLeast) {
                kept.add(new UUID(instanceIdMost, instanceIdLeast));
            }

            @Override
            public Optional<FlowContext> lookupParked(long instanceIdMost, long instanceIdLeast) {
                return scheduler.lookupParked(instanceIdMost, instanceIdLeast);
            }
        };
    }

    @Override
    public FlowExecutionPlanFactory plans() {
        return delegate.plans();
    }

    @Override
    public FlowRegistry registry() {
        return delegate.registry();
    }

    @Override
    public FlowEngineCapabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public FlowEngineStats stats() {
        return delegate.stats();
    }
}
