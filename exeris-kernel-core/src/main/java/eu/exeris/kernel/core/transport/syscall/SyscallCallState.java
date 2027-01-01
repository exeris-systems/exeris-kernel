/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.syscall;

import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.StructLayout;
import java.util.Locale;
import java.util.Objects;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * The segment a socket downcall leaves its error in. {@code send} and {@code recv} of
 * {@link SyscallHandles} are linked with {@link Linker.Option#captureCallState}: the downcall stub
 * copies {@code errno} ({@code WSAGetLastError} on Windows) into the segment given as the first
 * argument before the thread runs any Java code again. Reading the error with a second downcall cannot
 * give that, because an allocation, a safepoint or a deoptimisation between the two calls can
 * overwrite it.
 *
 * <p>The value belongs to the call only when it failed, and only until the next call that is given the
 * same segment.
 *
 * <p><b>Allocation:</b> {@link #allocate} once per caller; {@link #error} allocates nothing.
 * <p><b>Thread confinement:</b> a segment serves one call at a time. A virtual thread may change its
 * carrier between the call and the read, because the value lives in the segment and not in the thread.
 *
 * @since 1.0
 */
public final class SyscallCallState {

    private static final String STATE_NAME =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                    ? "WSAGetLastError"
                    : "errno";

    private static final StructLayout LAYOUT = Linker.Option.captureStateLayout();
    private static final long ERROR_OFFSET =
            LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement(STATE_NAME));
    private static final Linker.Option CAPTURE = Linker.Option.captureCallState(STATE_NAME);

    private SyscallCallState() {
    }

    /**
     * Allocates a capture segment.
     *
     * @param allocator owns the segment, which must stay alive during every call that is given it
     * @return a segment to pass as the first argument of {@code send} or {@code recv}
     */
    public static MemorySegment allocate(SegmentAllocator allocator) {
        Objects.requireNonNull(allocator, "allocator must not be null");
        return allocator.allocate(LAYOUT);
    }

    /**
     * Returns the error the last call given {@code state} left in it.
     *
     * @param state a segment from {@link #allocate}
     * @return the captured {@code errno} or Winsock error; meaningful only after a failed call
     */
    public static int error(MemorySegment state) {
        return state.get(JAVA_INT, ERROR_OFFSET);
    }

    /* default */ static Linker.Option captureOption() {
        return CAPTURE;
    }
}
