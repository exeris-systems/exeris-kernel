/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/** A graceful stop waits for queued writes, but only for a peer that may still take them. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@DisplayName("Native TCP carrier: queued writes during a graceful stop")
class NativeTcpCarrierDrainQueuedWritesTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    /** Far more than the two socket buffers of a loopback connection hold. */
    private static final int QUEUED_BYTES = 32 * 1024 * 1024;

    @AfterAll
    static void releaseAllocator() {
        ALLOCATOR.close();
    }

    @Test
    @DisplayName("a peer that never reads holds stop() to the deadline and no longer")
    void peerThatNeverReadsIsBoundedByTheDeadline() throws Exception {
        long deadlineNanos = TimeUnit.SECONDS.toNanos(2L);
        CountDownLatch queued = new CountDownLatch(1);
        int port = freePort();
        NativeTcpCarrier carrier = carrierQueueingOnAccept(port, queued);
        carrier.drainDeadlineNanos(deadlineNanos);
        carrier.start();

        try (Socket peer = connect(port)) {
            assertThat(queued.await(10L, TimeUnit.SECONDS)).isTrue();

            long startNanos = System.nanoTime();
            Thread stopper = Thread.ofPlatform().start(carrier::stop);
            assertThat(awaitState(stopper, Thread.State.TIMED_WAITING)).as("the wait parks").isTrue();
            stopper.join(TimeUnit.SECONDS.toMillis(15L));

            assertThat(stopper.isAlive()).isFalse();
            assertThat(System.nanoTime() - startNanos).isGreaterThanOrEqualTo(deadlineNanos);
            assertThat(endOfConnection(peer)).as("the abandoned stream's socket is closed").isTrue();
        } finally {
            carrier.close();
        }
    }

    @Test
    @DisplayName("a peer that goes away releases a waiting stop()")
    void peerThatGoesAwayDoesNotHoldStop() throws Exception {
        CountDownLatch queued = new CountDownLatch(1);
        int port = freePort();
        NativeTcpCarrier carrier = carrierQueueingOnAccept(port, queued);
        carrier.start();

        try (Socket peer = connect(port)) {
            assertThat(queued.await(10L, TimeUnit.SECONDS)).isTrue();

            Thread stopper = Thread.ofPlatform().start(carrier::stop);
            stopper.join(500L);
            assertThat(stopper.isAlive()).as("stop() waits while the peer is there").isTrue();

            // Zero linger: the close resets the connection, as a peer that died would.
            peer.setSoLinger(true, 0);
            peer.close();
            stopper.join(TimeUnit.SECONDS.toMillis(10L));

            assertThat(stopper.isAlive()).isFalse();
        } finally {
            carrier.close();
        }
    }

    private static NativeTcpCarrier carrierQueueingOnAccept(int port, CountDownLatch queued) {
        NativeTcpCarrier carrier = new NativeTcpCarrier(TransportConfig.serverDefaults(port), ALLOCATOR,
                null, null, NativeTcpClientTls.none());
        carrier.setStreamHandler(stream -> {
            LoanedBuffer buffer = ALLOCATOR.allocateNetwork(QUEUED_BYTES);
            buffer.setSize(QUEUED_BYTES);
            stream.queueWrite(buffer, QUEUED_BYTES);
            queued.countDown();
        });
        return carrier;
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(32 * 1024);
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        return socket;
    }

    /** Reads what the peer was sent until the connection ends; false if it stays open and silent. */
    private static boolean endOfConnection(Socket peer) throws IOException {
        peer.setSoTimeout((int) TimeUnit.SECONDS.toMillis(5L));
        byte[] sink = new byte[64 * 1024];
        try {
            while (peer.getInputStream().read(sink) >= 0) {
                // Discarded: only the end of the connection matters.
            }
            return true;
        } catch (SocketTimeoutException stillOpen) {
            return false;
        } catch (SocketException reset) {
            return true;
        }
    }

    private static boolean awaitState(Thread thread, Thread.State state) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L);
        while (thread.getState() != state && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
        return thread.getState() == state;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
