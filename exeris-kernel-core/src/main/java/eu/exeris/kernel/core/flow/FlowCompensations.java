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
     * Runs the owed compensations, each once, except the one a close interrupts.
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
        if (top >= 0 && closing.getAsBoolean()) {
            return false;
        }
        if (rowOwesRollback) {
            return runUntilClosing(instance, top, closing, onStart);
        }
        runToTheEnd(instance, top, closing, onStart);
        return true;
    }

    private static boolean runUntilClosing(RuntimeFlowInstance instance, int top,
                                           BooleanSupplier closing, Runnable onStart) {
        for (int index = top; index >= 0; index--) {
            if (closing.getAsBoolean()) {
                return false;
            }
            boolean succeeded = runOne(instance, instance.compensationStepAt(index), onStart);
            // One that threw under the interrupt has not been compensated: the next owner repeats it.
            if (!succeeded && closing.getAsBoolean()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Nobody can finish this rollback later, so the interrupt of a close must not cost it anything: the
     * flag is dropped before the next compensation and the closing write, and the one compensation that
     * threw under the interrupt is run again. A close interrupts once, hence one repetition.
     */
    private static void runToTheEnd(RuntimeFlowInstance instance, int top,
                                    BooleanSupplier closing, Runnable onStart) {
        boolean repeated = false;
        for (int index = top; index >= 0; index--) {
            int step = instance.compensationStepAt(index);
            boolean succeeded = runOne(instance, step, onStart);
            if (closing.getAsBoolean()) {
                Thread.interrupted();
                if (!succeeded && !repeated) {
                    repeated = true;
                    runOne(instance, step, onStart);
                }
            }
        }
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
