/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.syscall;

import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Reads how much of a socket's send buffer the peer has not acknowledged, through
 * {@code ioctl(SIOCOUTQ)}. An empty user-space queue says only that the kernel accepted the bytes;
 * this is the kernel's own count of the ones still on their way.
 *
 * <p>Available on Linux; elsewhere the count is reported as unknown.
 *
 * <p><b>Allocation:</b> none; the caller supplies the word the kernel writes into.
 * <p><b>Thread confinement:</b> any thread.
 *
 * @since 1.0
 */
public final class SocketSendQueue {

    /** What {@link #unacknowledgedBytes} returns when the count cannot be read. */
    public static final int UNKNOWN = -1;

    private static final long SIOCOUTQ = 0x5411L;
    private static final MethodHandle IOCTL = resolveIoctl();

    private SocketSendQueue() {
    }

    /**
     * Returns the bytes written to a socket that the peer has not acknowledged, sent or not.
     *
     * @param socketFd the file descriptor of an open socket
     * @param out      at least four bytes of native memory, overwritten by the call
     * @return the count, or {@link #UNKNOWN} where the platform or the descriptor cannot report it
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException") // MethodHandle.invokeExact declares Throwable.
    public static int unacknowledgedBytes(int socketFd, MemorySegment out) {
        if (IOCTL == null) {
            return UNKNOWN;
        }
        try {
            int result = (int) IOCTL.invokeExact(socketFd, SIOCOUTQ, out);
            return result == 0 ? out.get(JAVA_INT, 0) : UNKNOWN;
        } catch (Error error) {
            throw error;
        } catch (Throwable _) {
            return UNKNOWN;
        }
    }

    private static MethodHandle resolveIoctl() {
        // The request number is Linux's; another kernel would read a different ioctl under it.
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux")) {
            return null;
        }
        Linker linker = Linker.nativeLinker();
        SyscallDowncall ioctl = SyscallDowncall.POSIX_IOCTL;
        return linker.defaultLookup().find(ioctl.symbol())
                .map(symbol -> linker.downcallHandle(symbol, ioctl.descriptor(),
                        Linker.Option.firstVariadicArg(ioctl.firstVariadicArg())))
                .orElse(null);
    }
}
