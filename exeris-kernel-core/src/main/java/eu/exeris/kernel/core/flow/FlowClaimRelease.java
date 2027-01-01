/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.flow.IdempotencyGuard;

/**
 * Releases an instance's step claims without letting the guard decide how the run ends.
 *
 * <p>A guard that outlives the engine does I/O, and a pending interrupt makes that fail: the flag a step
 * restored, or the interrupt of a close that arrives while the guard is at work. A claim kept for that
 * reason makes the next engine skip a step that never finished. So the flag is put aside while the guard
 * works, and a refused release is tried once more.
 */
final class FlowClaimRelease {

    private static final int ATTEMPTS = 2;

    /** Not instantiable; every member here is static. */
    private FlowClaimRelease() {
        // static-only
    }

    /**
     * Releases the claims. A guard that refuses twice is reported through
     * {@link FlowClaimReleaseFailedEvent} and its claims stay.
     *
     * @param guard    the guard that holds the claims
     * @param instance the instance whose claims are released
     */
    /* default */ static void release(IdempotencyGuard guard, RuntimeFlowInstance instance) {
        boolean interrupted = false;
        try {
            for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
                interrupted |= Thread.interrupted();
                try {
                    guard.releaseInstance(instance.key().instanceIdMost(), instance.key().instanceIdLeast());
                    return;
                } catch (RuntimeException refused) { //NOPMD AvoidCatchingGenericException
                    if (attempt == ATTEMPTS) {
                        FlowClaimReleaseFailedEvent.emit(instance.definitionName(), instance.key(), refused);
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
