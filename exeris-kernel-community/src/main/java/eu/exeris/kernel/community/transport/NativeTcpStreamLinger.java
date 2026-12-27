/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.crypto.SocketChannelFdAccess;
import eu.exeris.kernel.core.transport.syscall.SocketSendQueue;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The lingering close of one stream: once a stopping carrier's stream with nothing queued is closed to
 * the application, it half-closes its output and keeps its socket until the peer is finished with it.
 *
 * <p>Closing a socket that holds unread input, or that receives input afterwards, makes the kernel
 * answer with a reset and drop what its send buffer still holds. A peer that is reading a response may
 * send at any time, so the socket stays open and its input is read and thrown away until the peer ends
 * its side, one of the {@link NativeTcpStreamLingerBounds} passes, or the carrier's drain deadline does.
 *
 * <p>A stream that has sent no application byte has no response to lose and does not linger. No bound
 * observes the peer's application, so a peer can still be reset, and lose what it has not read. Which
 * peer depends on whether the send buffer's count of unacknowledged bytes can be read, which takes
 * Linux and {@code --add-opens} of {@code java.base/sun.nio.ch} and {@code java.base/java.io}:
 * <ul>
 *   <li><b>known count:</b> one that has everything delivered, leaves part of it unread and first sends
 *       again after more than {@link NativeTcpStreamLingerBounds#QUIET_NANOS} of quiet; one still
 *       sending when {@link NativeTcpStreamLingerBounds#DRAINED_LIMIT_NANOS} passes; or one not
 *       finished when the drain deadline passes;</li>
 *   <li><b>unknown count:</b> one that sends nothing for longer than
 *       {@link NativeTcpStreamLingerBounds#UNKNOWN_QUIET_NANOS} and then sends while part of the
 *       response is unread, however steadily it reads; or one not finished when the drain deadline
 *       passes. A connection that has just answered and whose peer stays open costs the stop
 *       up to {@code UNKNOWN_QUIET_NANOS}.</li>
 * </ul>
 *
 * <p><b>Allocation:</b> one scratch buffer per discard, and at most one native word per evaluation of
 * the bounds; neither happens outside a carrier stop.
 * <p><b>Thread confinement:</b> {@link #endIfDue} belongs to the stopping thread; every other method may
 * be called from any thread.
 * <p><b>Ownership:</b> closes the stream's channel, once, and then runs the stream's close callback.
 */
@SuppressWarnings({
    "PMD.CyclomaticComplexity", // the sum of many small guarded steps of one socket's close.
    "PMD.TooManyMethods"        // one small method per event that moves that close along.
})
final class NativeTcpStreamLinger {

    private static final int DISCARD_CHUNK_BYTES = 16 * 1024;
    /** Bound on one call, so a peer that floods cannot keep a reactor from its other streams. */
    private static final int DISCARD_READS_PER_CALL = 16;

    private final SocketChannel channel;
    private final MemoryAllocator allocator;
    private final AtomicBoolean abortive;
    private final Runnable release;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean ended = new AtomicBoolean();
    // Volatile: each is written by one thread and read by another.
    private volatile boolean enabled;
    private volatile boolean sentBytes;
    private volatile long lastByteNanos;
    private volatile boolean countHidden;

    private final NativeTcpStreamLingerBounds bounds = new NativeTcpStreamLingerBounds();

    /**
     * Creates the lingering close of one stream; it does nothing until the carrier stops.
     *
     * @param channel   the stream's channel
     * @param allocator allocator for the word the send-buffer query writes into
     * @param abortive  the stream's reset flag; a reset stream does not linger
     * @param release   unregisters the stream, after its channel is closed
     */
    /* default */ NativeTcpStreamLinger(SocketChannel channel,
                                        MemoryAllocator allocator,
                                        AtomicBoolean abortive,
                                        Runnable release) {
        this.channel = channel;
        this.allocator = allocator;
        this.abortive = abortive;
        this.release = release;
    }

    /** Makes a later graceful close linger. */
    /* default */ void enable() {
        enabled = true;
    }

    /** Test seam: makes the send buffer unreadable, as it is where the descriptor cannot be resolved. */
    /* default */ void hideSendBufferCount() {
        countHidden = true;
    }

    /** Records that an application byte left the socket. */
    /* default */ void noteSent() {
        if (!sentBytes) {
            sentBytes = true;
        }
    }

    /** Whether an application byte has left the socket, so that there is a response to lose. */
    /* default */ boolean hasSent() {
        return sentBytes;
    }

    /**
     * Ends the stream's use of its socket: lingers when a response may still be on its way, and closes
     * the channel otherwise. The caller has finished every other use of the descriptor, because any
     * thread may release it from here on.
     *
     * @param peerMaySend       whether the peer's end has not been observed
     * @param lastActivityNanos when the stream last moved a byte
     */
    /* default */ void startOrRelease(boolean peerMaySend, long lastActivityNanos) {
        if (peerMaySend && enabled && sentBytes && !abortive.get() && channel.isOpen()) {
            start(lastActivityNanos);
        } else {
            release();
        }
    }

    /** Whether the stream half-closed and its input is to be discarded, or was until it was released. */
    /* default */ boolean isLingering() {
        return started.get();
    }

    /**
     * Reads and drops what the peer has sent, and releases the socket once the peer's side is over.
     * Never blocks: the channel is non-blocking.
     */
    /* default */ void discardInput() {
        if (isPeerDone()) {
            end();
        }
    }

    /**
     * Releases the socket of a lingering stream if a bound has passed or its peer's end was observed.
     * No bound passes while the send buffer holds unacknowledged bytes; where it cannot be read, only
     * {@link NativeTcpStreamLingerBounds#UNKNOWN_QUIET_NANOS} of quiet does.
     */
    /* default */ void endIfDue(long nowNanos, boolean peerEnded) {
        if (started.get() && !ended.get()
                && (peerEnded || bounds.passed(nowNanos, unacknowledgedBytes(), lastByteNanos))) {
            end();
        }
    }

    /** Releases the socket of a lingering stream now; does nothing for any other stream. */
    /* default */ void end() {
        if (started.get() && ended.compareAndSet(false, true)) {
            if (!abortive.get()) {
                isPeerDone();
            }
            release();
        }
    }

    private void start(long lastActivityNanos) {
        NativeTcpStreamTeardown.shutdownOutputQuietly(channel);
        lastByteNanos = lastActivityNanos;
        started.set(true);
        // A reset that arrived before the line above found nothing to end.
        if (abortive.get()) {
            end();
        }
    }

    private void release() {
        NativeTcpStreamTeardown.closeChannelQuietly(channel, abortive.get());
        release.run();
    }

    private int unacknowledgedBytes() {
        if (countHidden || !channel.isOpen() || !SocketChannelFdAccess.canResolveFd(channel)) {
            return SocketSendQueue.UNKNOWN;
        }
        try (LoanedBuffer word = allocator.allocateNetwork(Integer.BYTES)) {
            return SocketSendQueue.unacknowledgedBytes(SocketChannelFdAccess.requireFd(channel), word.segment());
        }
    }

    /** Discards what can be read now; {@code true} once the peer's side ended or failed. */
    private boolean isPeerDone() {
        ByteBuffer scratch = ByteBuffer.allocate(DISCARD_CHUNK_BYTES);
        boolean heard = false;
        boolean over = false;
        try {
            for (int reads = 0; reads < DISCARD_READS_PER_CALL && !over; reads++) {
                scratch.clear();
                int read = channel.read(scratch);
                if (read == 0) {
                    break;
                }
                over = read < 0;
                heard |= read > 0;
            }
        } catch (IOException _) {
            over = true;
        }
        if (heard) {
            lastByteNanos = System.nanoTime();
        }
        return over;
    }
}
