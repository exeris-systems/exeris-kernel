/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.core.transport.syscall.SyscallCallState;
import eu.exeris.kernel.core.transport.syscall.SyscallHandles;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/**
 * What a stream on the core-socket seam calls {@code recv} and {@code send} with: the resolved handles
 * and one capture segment for each direction.
 *
 * <p>The segments belong to the stream and not to a thread. {@code recv} runs on the connection's
 * reactor, but {@code send} runs on whichever thread holds the outbound side, a virtual thread or the
 * reactor, and the two directions run at the same time, so each has its own segment.
 *
 * <p><b>Allocation:</b> once per stream; a socket call allocates nothing.
 * <p><b>Thread confinement:</b> one reader and one writer at a time, the stream's own rule.
 * <p><b>Ownership:</b> the segments are reclaimed by the garbage collector with the stream, not released
 * by its close. A close can overlap a socket call on another thread, and the call writes its segment
 * when it returns, so a pooled segment released by the close could be handed out again and then written.
 *
 * @param handles       the resolved socket handles
 * @param receiveState  the segment {@code recv} captures into
 * @param sendState     the segment {@code send} captures into
 */
/* default */ record CommunityCoreSocket(SyscallHandles handles,
                                         MemorySegment receiveState,
                                         MemorySegment sendState) {

    /* default */ static CommunityCoreSocket open(SyscallHandles handles) {
        Arena arena = Arena.ofAuto();
        return new CommunityCoreSocket(handles,
                SyscallCallState.allocate(arena), SyscallCallState.allocate(arena));
    }
}
