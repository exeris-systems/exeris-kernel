/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

/**
 * Generates trace and span ids.
 *
 * <p>The ids correlate work and grant nothing, so they come from a fast non-cryptographic
 * generator.
 *
 * <p><b>Allocation:</b> zero-alloc on hot path
 * <p><b>Thread confinement:</b> any thread
 *
 * @since 1.0
 */
public final class TraceIds {

    private TraceIds() {
    }

    /**
     * Returns a random non-zero 64-bit id, usable as a span id or as either half of a trace id.
     *
     * @return a value other than zero
     */
    public static long nextId() {
        return nonZero(ThreadLocalRandom.current());
    }

    /* default */ static long nonZero(RandomGenerator random) {
        long candidate = random.nextLong();
        while (candidate == 0L) {
            candidate = random.nextLong();
        }
        return candidate;
    }
}
