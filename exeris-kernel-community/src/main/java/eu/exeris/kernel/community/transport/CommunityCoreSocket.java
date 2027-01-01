/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.core.transport.syscall.SyscallCallState;
import eu.exeris.kernel.core.transport.syscall.SyscallHandles;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.nio.channels.ClosedChannelException;

/**
 * What a stream on the core-socket seam calls {@code recv} and {@code send} with: the resolved handles
 * and one capture segment for each direction.
 *
 * <p>The segments belong to the stream and not to a thread. {@code recv} runs on the connection's
 * reactor, but {@code send} runs on whichever thread holds the outbound side, a virtual thread or the
 * reactor, and the two directions run at the same time, so each has its own segment.
 *
 * <p><b>Allocation:</b> one buffer per stream; a socket call allocates nothing.
 * <p><b>Thread confinement:</b> one reader and one writer at a time, the stream's own rule.
 * <p><b>Ownership:</b> the stream holds one reference to the buffer and its teardown releases it. The
 * teardown can overlap a socket call on another thread, and the call writes its segment when it returns,
 * so every call holds a reference of its own from {@link #beginCall} to {@link #endCall}. The buffer goes
 * back to the pool after the last of them.
 *
 * @param handles       the resolved socket handles
 * @param captureBuffer the buffer both segments are slices of
 * @param receiveState  the segment {@code recv} captures into
 * @param sendState     the segment {@code send} captures into
 */
/* default */ record CommunityCoreSocket(SyscallHandles handles,
                                         LoanedBuffer captureBuffer,
                                         MemorySegment receiveState,
                                         MemorySegment sendState) {

    /** Room for one capture segment on every platform, and a cache line, so the directions do not share one. */
    private static final long BYTES_PER_DIRECTION = 64;

    /* default */ static CommunityCoreSocket open(SyscallHandles handles, MemoryAllocator allocator) {
        LoanedBuffer buffer = allocator.allocateInfrastructure(2 * BYTES_PER_DIRECTION);
        MemorySegment segment = buffer.segment();
        return new CommunityCoreSocket(handles, buffer,
                captureSegment(segment.asSlice(0, BYTES_PER_DIRECTION)),
                captureSegment(segment.asSlice(BYTES_PER_DIRECTION, BYTES_PER_DIRECTION)));
    }

    /**
     * Keeps the capture segments alive for one socket call. Pair with {@link #endCall}.
     *
     * @throws ClosedChannelException if the stream's teardown has released them
     */
    /* default */ void beginCall() throws ClosedChannelException {
        try {
            captureBuffer.retain();
        } catch (IllegalStateException released) {
            ClosedChannelException closed = new ClosedChannelException();
            closed.initCause(released);
            throw closed;
        }
    }

    /* default */ void endCall() {
        captureBuffer.close();
    }

    /** Gives up the stream's own reference. Called once, by the stream's teardown. */
    /* default */ void release() {
        captureBuffer.close();
    }

    private static MemorySegment captureSegment(MemorySegment room) {
        return SyscallCallState.allocate(SegmentAllocator.prefixAllocator(room));
    }
}
