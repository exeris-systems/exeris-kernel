/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.core.transport.scheduler.PaqsScheduler;

import java.util.Collection;
import java.util.concurrent.locks.LockSupport;

/**
 * The drain phase of {@link NativeTcpCarrier#stop()}, and what teardown does with a stream the drain
 * did not finish.
 *
 * <p>The drain is two waits under one deadline counted from its start: {@link PaqsScheduler#close}
 * until no stream is busy, then until no registered stream holds queued writes. The second is needed because a protocol
 * is done with a response once it has queued it, which for a slow reader is well before the socket
 * has taken it. A peer that has gone fails the send, which discards its queue. A peer that stays and
 * does not read holds the stop until the deadline, or until the idle timeout reclaims the connection.
 *
 * <p><b>Thread confinement:</b> runs on the stopping thread, while the reactors are still flushing;
 * {@link #closeStream} runs after they have been joined.
 * <p><b>Ownership:</b> owns nothing; the carrier owns the streams it is handed.
 */
final class NativeTcpCarrierDrain {

    private static final long MIN_PARK_NANOS = 50_000L;
    /** Longest single park, which bounds how late the wait notices the last queue emptying. */
    private static final long MAX_PARK_NANOS = 10_000_000L;
    /** Advisory reset code of an abandoned queue; the peer observes a RST. */
    private static final long ABANDONED_RESET_CODE = 0L;

    private NativeTcpCarrierDrain() {
        // package-private static utility — never instantiated.
    }

    /**
     * Drains the carrier's streams and records the outcome. Does nothing without a scheduler, as in
     * client mode.
     *
     * @param paqs          the scheduler of the accepted streams, or {@code null}
     * @param engineName    the transport engine name, for the drain event
     * @param channels      the carrier's live view of its registered channels
     * @param timeoutNanos  how long after its start the drain stops waiting for queued writes; the
     *                      busy wait is bounded by {@link PaqsScheduler#DRAIN_DEADLINE_NANOS}
     */
    /* default */ static void await(PaqsScheduler paqs,
                                    String engineName,
                                    Collection<ChannelRuntimeRegistry.ChannelRuntimeState> channels,
                                    long timeoutNanos) {
        long startNanos = System.nanoTime();
        int openAtStart = paqs == null ? 0 : paqs.admissionController().activeStreamCount();
        int busyAtStart = paqs == null ? 0 : paqs.drainCoordinator().busyStreams();
        int busyRemaining = 0;
        int queuedRemaining = 0;
        if (paqs != null) {
            paqs.close();
            // busyAtSeal(), not busyStreams(): close() always leaves the coordinator sealed, and a
            // sealed count reads as 0 by design. The coordinator records what it discarded at the
            // moment it sealed.
            busyRemaining = paqs.drainCoordinator().busyAtSeal();
            queuedRemaining = awaitQueuedWrites(channels, startNanos + timeoutNanos);
        }
        CommunityTransportDrainEvent.emit(engineName, busyAtStart, busyRemaining, openAtStart,
                queuedRemaining, System.nanoTime() - startNanos);
    }

    /**
     * Closes {@code stream} once no reactor is left to serve it. A close with writes still queued is
     * deferred to a reactor, so such a stream is reset instead, which releases the socket and its
     * buffers.
     *
     * @param stream the stream to close
     */
    /* default */ static void closeStream(NativeTcpStream stream) {
        stream.close();
        if (stream.hasPendingData()) {
            stream.reset(ABANDONED_RESET_CODE);
        }
    }

    /**
     * Parks until no stream holds queued writes, or until the deadline.
     *
     * @return how many streams still held queued writes when the wait ended
     */
    private static int awaitQueuedWrites(Collection<ChannelRuntimeRegistry.ChannelRuntimeState> channels,
                                         long deadlineNanos) {
        long parkNanos = MIN_PARK_NANOS;
        boolean interrupted = false;
        int queued = streamsWithQueuedWrites(channels);
        long remaining = deadlineNanos - System.nanoTime();
        while (queued > 0 && remaining > 0) {
            LockSupport.parkNanos(Math.min(parkNanos, remaining));
            parkNanos = Math.min(parkNanos * 2, MAX_PARK_NANOS);
            // Cleared so the next park blocks; restored once the wait is over.
            interrupted |= Thread.interrupted();
            queued = streamsWithQueuedWrites(channels);
            remaining = deadlineNanos - System.nanoTime();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return queued;
    }

    private static int streamsWithQueuedWrites(Collection<ChannelRuntimeRegistry.ChannelRuntimeState> channels) {
        int queued = 0;
        for (ChannelRuntimeRegistry.ChannelRuntimeState runtime : channels) {
            if (runtime.stream().hasPendingData()) {
                queued++;
            }
        }
        return queued;
    }
}
