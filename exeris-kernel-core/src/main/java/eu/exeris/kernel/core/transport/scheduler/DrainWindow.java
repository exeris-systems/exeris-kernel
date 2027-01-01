/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.scheduler;

import eu.exeris.kernel.spi.time.TimeSource;

import java.util.concurrent.locks.LockSupport;

/**
 * The wait between a drain beginning and its first attempt to seal, so that a request already on its
 * way to an idle stream can make that stream busy again.
 *
 * <p><b>Allocation:</b> allocates nothing.
 * <p><b>Thread confinement:</b> runs on the closing thread.
 * <p><b>Ownership:</b> owns nothing.
 */
final class DrainWindow {

    private static final long WINDOW_NANOS = 10_000_000L;

    private DrainWindow() {
        // static utility — never instantiated.
    }

    /**
     * Parks once for 10 ms while any stream is open. A spurious wake-up is parked through, and a
     * {@link TimeSource} that has not moved ends the wait, so a held clock does not hold the shutdown.
     *
     * @param openStreams how many streams are open; with none there is nothing on its way
     * @param timeSource  the clock the window is read from
     * @return whether the thread was interrupted meanwhile; the status is cleared
     */
    /* default */ static boolean await(int openStreams, TimeSource timeSource) {
        if (openStreams == 0) {
            return false;
        }
        boolean interrupted = false;
        long start = timeSource.nanoTime();
        long elapsed = 0L;
        do {
            LockSupport.parkNanos(WINDOW_NANOS - elapsed);
            interrupted |= Thread.interrupted();
            elapsed = timeSource.nanoTime() - start;
        } while (elapsed > 0L && elapsed < WINDOW_NANOS);
        return interrupted;
    }
}
