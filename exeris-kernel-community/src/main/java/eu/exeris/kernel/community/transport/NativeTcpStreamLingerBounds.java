/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import java.util.concurrent.TimeUnit;

/**
 * When a stopping carrier gives up waiting for the peer of a half-closed socket. Any one bound ends
 * the wait:
 * <ul>
 *   <li>the send buffer is empty and no byte has moved either way for {@link #QUIET_NANOS}: the peer's
 *       kernel holds the whole response and the peer is not answering it;</li>
 *   <li>the send buffer has been empty for {@link #DRAINED_LIMIT_NANOS}, however much the peer still
 *       sends;</li>
 *   <li>the send buffer has not shrunk for {@link #STALL_NANOS}: the peer is not taking the rest.</li>
 * </ul>
 *
 * <p>Where the send buffer cannot be read, the first two decide alone.
 *
 * <p><b>Allocation:</b> none.
 * <p><b>Thread confinement:</b> the stopping thread.
 */
final class NativeTcpStreamLingerBounds {

    /* default */ static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(1L);
    /* default */ static final long STALL_NANOS = TimeUnit.SECONDS.toNanos(5L);
    /* default */ static final long DRAINED_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(10L);

    /** The half-close's FIN takes one sequence number, so it is counted until the peer acknowledges it. */
    private static final int FIN_SEQUENCE_BYTES = 1;

    private int lowestUnacknowledged = Integer.MAX_VALUE;
    private long shrankAtNanos;
    private long nonEmptyAtNanos;
    private boolean everNonEmpty;
    private boolean drained;
    private long drainedSinceNanos;

    /**
     * Whether a bound has passed.
     *
     * @param nowNanos       the current {@code System.nanoTime()}
     * @param unacknowledged bytes left in the send buffer, or a negative value where that is unknown
     * @param lastByteNanos  when a byte last moved through the socket in either direction
     */
    /* default */ boolean passed(long nowNanos, int unacknowledged, long lastByteNanos) {
        if (unacknowledged > FIN_SEQUENCE_BYTES) {
            drained = false;
            everNonEmpty = true;
            nonEmptyAtNanos = nowNanos;
            if (unacknowledged < lowestUnacknowledged) {
                lowestUnacknowledged = unacknowledged;
                shrankAtNanos = nowNanos;
            }
            return nowNanos - shrankAtNanos >= STALL_NANOS;
        }
        if (!drained) {
            drained = true;
            drainedSinceNanos = nowNanos;
        }
        // A send buffer that was still emptying was moving bytes, whenever the last call here saw it.
        long quietSince = everNonEmpty && nonEmptyAtNanos - lastByteNanos > 0 ? nonEmptyAtNanos : lastByteNanos;
        return nowNanos - quietSince >= QUIET_NANOS || nowNanos - drainedSinceNanos >= DRAINED_LIMIT_NANOS;
    }
}
