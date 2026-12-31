/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.syscall;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

/**
 * Child-JVM entry point for {@link SyscallErrnoFreshJvmTest}: loads the handles, makes a send on an
 * invalid descriptor fail, and reports the error that send captured. Exits {@code 0} when it is the
 * call's own ({@code EBADF} on POSIX, {@code WSAENOTSOCK} on Windows), {@code 1} otherwise.
 */
public final class SyscallErrnoFreshJvmProbe {

    private static final int EBADF = 9;
    private static final int WSAENOTSOCK = 10_038;
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    private SyscallErrnoFreshJvmProbe() {
        // entry point only
    }

    /**
     * Runs the probe.
     *
     * @param args unused
     * @throws Throwable if the downcall fails
     */
    public static void main(String[] args) throws Throwable {
        try (Arena arena = Arena.ofShared()) {
            SyscallHandles handles = CoreSyscallLoader.load(arena);
            MemorySegment state = SyscallCallState.allocate(arena);
            MethodHandle send = handles.send();
            // Winsock types the descriptor and the length differently from POSIX.
            Object descriptor = WINDOWS ? (Object) (-1L) : (Object) (-1);
            Object length = WINDOWS ? (Object) 0 : (Object) 0L;
            long result = (long) send.invokeWithArguments(state, descriptor, MemorySegment.NULL, length, 0);
            int error = SyscallCallState.error(state);
            System.out.println("send=" + result + " error=" + error);
            System.exit(result < 0 && error == (WINDOWS ? WSAENOTSOCK : EBADF) ? 0 : 1);
        }
    }
}
