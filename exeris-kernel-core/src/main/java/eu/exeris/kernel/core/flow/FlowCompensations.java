/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.flow.model.FlowStepDescriptor;

import java.util.function.BooleanSupplier;

/**
 * Walks an instance's compensation stack from the top.
 *
 * <p>A closing engine leaves the walk to a later one where it can. Before the first compensation that
 * is always possible: the instance is as it was last persisted. Once one has run, only a row that says
 * {@code COMPENSATING} lets a later engine finish the rollback; without it the rest would never run,
 * so the closing engine carries on.
 */
final class FlowCompensations {

    /** Not instantiable; every member here is static. */
    private FlowCompensations() {
        // static-only
    }

    /**
     * Runs the owed compensations, each at most once.
     *
     * @param instance        the instance being rolled back
     * @param rowOwesRollback whether the durable row says {@code COMPENSATING}
     * @param closing         whether the engine has begun to close
     * @param onStart         called before each compensation
     * @return {@code true} if the rollback is done, {@code false} if it is left to a later engine
     */
    /* default */ static boolean run(RuntimeFlowInstance instance, boolean rowOwesRollback,
                                     BooleanSupplier closing, Runnable onStart) {
        int top = instance.stackPointer() - 1;
        for (int index = top; index >= 0; index--) {
            if ((index == top || rowOwesRollback) && closing.getAsBoolean()) {
                return false;
            }
            boolean succeeded = runOne(instance, instance.compensationStepAt(index), onStart);
            // One that threw under the interrupt has not been compensated: the next owner repeats it.
            if (!succeeded && rowOwesRollback && closing.getAsBoolean()) {
                return false;
            }
        }
        return true;
    }

    /** Runs one compensation; {@code false} if it threw. */
    private static boolean runOne(RuntimeFlowInstance instance, int step, Runnable onStart) {
        FlowStepDescriptor descriptor = instance.plan().stepAt(step);
        if (!descriptor.hasCompensation()) {
            return true;
        }
        try {
            instance.currentStep(step);
            onStart.run();
            descriptor.compensation().execute(instance.contextView());
            return true;
        // cleanup must continue across all per-step compensation failures (Errors still propagate)
        } catch (Exception compensationCause) { //NOPMD AvoidCatchingGenericException
            FlowStepFailedEvent.emit(
                    instance.definitionName(),
                    step,
                    instance.key().instanceIdMost(),
                    instance.key().instanceIdLeast(),
                    compensationCause);
            return false;
        }
    }
}
