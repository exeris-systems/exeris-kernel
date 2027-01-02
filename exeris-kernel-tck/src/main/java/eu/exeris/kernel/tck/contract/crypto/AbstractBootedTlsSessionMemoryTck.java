/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.crypto;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.memory.AllocationHint;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryStats;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedKernelTck;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TCK: a TLS connection accepted by a booted kernel draws its session memory from the kernel's
 * allocator and returns it on close.
 *
 * <p>The session memory is read as what {@value #CONNECTIONS} idle TLS connections hold beyond what
 * the transport holds for them anyway. The transport's share is measured on a cleartext listener,
 * and a binding whose TLS connections buffer differently states its own figure through
 * {@link #transportBytesPerTlsConnection}.
 *
 * @since 1.0
 */
public abstract class AbstractBootedTlsSessionMemoryTck extends AbstractBootedKernelTck {

    private static final int CONNECTIONS = 40;
    /**
     * Half a session's allocation. A transport may hold some small memory for one kind of connection and
     * not for the other, and a listener whose sessions are not counted shows none of it.
     */
    private static final long SESSION_EVIDENCE_BYTES = AllocationHint.SESSION.sizeBytes() / 2L;
    private static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final Set<String> SUBSYSTEMS = Set.of("crypto", "http");

    /** What the body needs of the booted listener. */
    @FunctionalInterface
    private interface Body {
        void run(int port) throws Exception;
    }

    private void listening(boolean tls, Body body) throws Exception {
        int port = freePort();
        boot(listenerConfig(port, tls), SUBSYSTEMS, health -> body.run(port));
    }

    /** Creates the contract. */
    public AbstractBootedTlsSessionMemoryTck() {
        super();
    }

    /**
     * Configuration, without a source prefix, under which the booted kernel listens on
     * {@code 127.0.0.1:port}, serving TLS when {@code tls} is {@code true} and cleartext otherwise.
     *
     * @param port the port to listen on
     * @param tls  whether the listener serves TLS
     * @return the configuration
     * @throws Exception if the certificate material cannot be prepared
     */
    protected abstract Map<String, String> listenerConfig(int port, boolean tls) throws Exception;

    /**
     * A client context that trusts the certificate {@link #listenerConfig} configures.
     *
     * @return the context
     * @throws Exception if it cannot be built
     */
    protected abstract SSLContext clientContext() throws Exception;

    /**
     * Kernel-allocator bytes the transport holds for one idle TLS connection besides its session
     * memory. The default is what an idle cleartext connection holds, which is right for a transport
     * that buffers both alike.
     *
     * @param measuredCleartextBytes what one idle cleartext connection was measured to hold
     * @return the bytes to set aside per TLS connection before counting session memory
     */
    protected long transportBytesPerTlsConnection(long measuredCleartextBytes) {
        return measuredCleartextBytes;
    }

    @Test
    @DisplayName("control: the kernel allocator counts a session-sized allocation")
    void allocatorCounts() throws Exception {
        listening(true, port -> {
            MemoryAllocator allocator = KernelProviders.MEMORY_ALLOCATOR.get();
            long before = allocator.stats().allocationCount();
            allocator.allocate(AllocationHint.SESSION).close();
            assertThat(allocator.stats().allocationCount()).isGreaterThan(before);
        });
    }

    private static Socket connect(boolean tls, int port, SSLContext context) throws Exception {
        Socket socket = tls ? context.getSocketFactory().createSocket() : new Socket();
        boolean connected = false;
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            if (socket instanceof SSLSocket secured) {
                secured.startHandshake();
            }
            connected = true;
            return socket;
        } finally {
            if (!connected) {
                socket.close();
            }
        }
    }

    /** The first snapshot after the live bytes have not moved for a while. */
    private static MemoryStats settled(MemoryAllocator allocator) {
        long deadline = System.nanoTime() + DEADLINE_NANOS;
        MemoryStats last = allocator.stats();
        long since = System.nanoTime();
        while (System.nanoTime() - since < QUIET_NANOS && System.nanoTime() < deadline) {
            LockSupport.parkNanos(POLL_NANOS);
            MemoryStats now = allocator.stats();
            if (now.allocatedBytes() != last.allocatedBytes()) {
                since = System.nanoTime();
            }
            last = now;
        }
        return last;
    }

    /** The first snapshot at or below {@code bytes}, or the last one taken before the deadline. */
    private static MemoryStats drainedTo(MemoryAllocator allocator, long bytes) {
        long deadline = System.nanoTime() + DEADLINE_NANOS;
        MemoryStats now = allocator.stats();
        while (now.allocatedBytes() > bytes && System.nanoTime() < deadline) {
            LockSupport.parkNanos(POLL_NANOS);
            now = allocator.stats();
        }
        return now;
    }

    /** Kernel-allocator bytes held by {@link #CONNECTIONS} idle connections, and after they close. */
    private long[] held(boolean tls) throws Exception {
        long[] out = new long[2];
        SSLContext context = tls ? clientContext() : null;
        listening(tls, port -> {
            MemoryAllocator allocator = KernelProviders.MEMORY_ALLOCATOR.get();
            // One connection first, so what a listener builds once is in the baseline.
            connect(tls, port, context).close();
            MemoryStats idle = settled(allocator);
            List<Socket> sockets = new ArrayList<>();
            MemoryStats open;
            try {
                for (int i = 0; i < CONNECTIONS; i++) {
                    sockets.add(connect(tls, port, context));
                }
                open = settled(allocator);
            } finally {
                for (Socket socket : sockets) {
                    socket.close();
                }
            }
            MemoryStats closed = drainedTo(allocator, idle.allocatedBytes());
            out[0] = open.allocatedBytes() - idle.allocatedBytes();
            out[1] = closed.allocatedBytes() - idle.allocatedBytes();
        });
        return out;
    }

    @Test
    @DisplayName("a TLS connection holds its session memory in the kernel allocator until closed")
    void acceptedSessionsUseKernelAllocator() throws Exception {
        long[] cleartext = held(false);
        long[] secured = held(true);
        long transport = CONNECTIONS * transportBytesPerTlsConnection(cleartext[0] / CONNECTIONS);
        assertThat(secured[0] - transport)
                .as("kernel-allocator bytes held by %d TLS connections (%d) beyond the transport's share (%d)",
                        CONNECTIONS, secured[0], transport)
                .isGreaterThan(CONNECTIONS * SESSION_EVIDENCE_BYTES);
        assertThat(secured[1]).as("bytes still held after the connections closed").isLessThanOrEqualTo(0L);
    }
}
