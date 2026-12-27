/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import java.util.concurrent.TimeUnit;

/**
 * When a stopping carrier gives up waiting for the peer of a half-closed socket. Which bounds apply
 * depends on whether the count of unacknowledged bytes in the send buffer can be read, which takes
 * Linux and {@code --add-opens} of {@code java.base/sun.nio.ch} and {@code java.base/java.io}. The
 * peer's end of stream and the caller's drain deadline end the wait in either case.
 *
 * <p><b>Known count.</b> While the send buffer holds unacknowledged response bytes no bound here ends
 * the wait: releasing the socket then would let input the peer sends later, such as flow-control credit
 * after a pause, draw a reset that drops those bytes. Only the drain deadline ends such a wait, so a
 * peer that never reads costs the stop that whole deadline. Once the send buffer is empty, either bound
 * ends it:
 * <ul>
 *   <li>no byte has moved either way for {@link #QUIET_NANOS}: the peer's kernel holds the whole
 *       response and the peer is not answering it;</li>
 *   <li>it has been empty for {@link #DRAINED_LIMIT_NANOS}, however much the peer still sends.</li>
 * </ul>
 *
 * <p><b>Unknown count.</b> Unknown never means empty. The one bound here is that no byte has moved
 * either way for {@link #UNKNOWN_QUIET_NANOS}, and a connection already quiet that long is released at
 * once. The buffer emptying is not seen, so a peer that sends nothing for longer and then sends while
 * part of the response is unread can be truncated, however steadily it reads. A connection that has
 * just answered and whose peer stays open costs the stop that long, and a peer that keeps sending is
 * held to the drain deadline.
 *
 * <p><b>Allocation:</b> none.
 * <p><b>Thread confinement:</b> the stopping thread.
 */
final class NativeTcpStreamLingerBounds {

    /* default */ static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(1L);
    /* default */ static final long DRAINED_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(10L);
    /* default */ static final long UNKNOWN_QUIET_NANOS = TimeUnit.SECONDS.toNanos(10L);

    /** The half-close's FIN takes one sequence number, so it is counted until the peer acknowledges it. */
    private static final int FIN_SEQUENCE_BYTES = 1;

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
        if (unacknowledged < 0) {
            drained = false;
            return nowNanos - quietSince(lastByteNanos) >= UNKNOWN_QUIET_NANOS;
        }
        if (unacknowledged > FIN_SEQUENCE_BYTES) {
            drained = false;
            everNonEmpty = true;
            nonEmptyAtNanos = nowNanos;
            return false;
        }
        if (!drained) {
            drained = true;
            drainedSinceNanos = nowNanos;
        }
        return nowNanos - quietSince(lastByteNanos) >= QUIET_NANOS
                || nowNanos - drainedSinceNanos >= DRAINED_LIMIT_NANOS;
    }

    /** A send buffer that was still emptying was moving bytes, whenever the last call here saw it. */
    private long quietSince(long lastByteNanos) {
        return everNonEmpty && nonEmptyAtNanos - lastByteNanos > 0 ? nonEmptyAtNanos : lastByteNanos;
    }
}
