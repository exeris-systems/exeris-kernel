/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.core.transport.scheduler.PaqsScheduler;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/** How long a graceful stop holds a half-closed socket for a peer that does not close its own side. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@DisplayName("Native TCP carrier: lingering close during a graceful stop")
class NativeTcpCarrierLingerTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    private static final int SMALL_BYTES = 64;
    /** More than the peer's receive buffer holds, and no more than the server's send buffer takes. */
    private static final int BUFFERED_BYTES = 256 * 1024;
    /** Longer than the quiet bound, and far short of the production deadline. */
    private static final long SHORT_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(3L);

    @AfterAll
    static void releaseAllocator() {
        ALLOCATOR.close();
    }

    @Test
    @DisplayName("a connection quiet for the whole bound is released at once, though the peer stays")
    void quietConnectionIsReleasedAtOnce() throws Exception {
        try (Served served = serve(SMALL_BYTES)) {
            assertThat(served.peer().getInputStream().readNBytes(SMALL_BYTES)).hasSize(SMALL_BYTES);
            pause(NativeTcpStreamLingerBounds.QUIET_NANOS + TimeUnit.MILLISECONDS.toNanos(200L));

            assertThat(stopMillis(served.carrier())).isLessThan(500L);
        }
    }

    @Test
    @DisplayName("a peer that stays open after the half-close is released by the quiet bound")
    void silentPeerIsReleasedByTheQuietBound() throws Exception {
        try (Served served = serve(SMALL_BYTES)) {
            assertThat(served.peer().getInputStream().readNBytes(SMALL_BYTES)).hasSize(SMALL_BYTES);

            assertThat(stopMillis(served.carrier())).isBetween(500L, 5_000L);
            assertThat(served.peer().getInputStream().read()).isEqualTo(-1);
        }
    }

    @Test
    @DisplayName("a peer that keeps sending is released by the drained bound")
    void chattyPeerIsReleasedByTheDrainedBound() throws Exception {
        try (Served served = serve(SMALL_BYTES)) {
            assertThat(served.peer().getInputStream().readNBytes(SMALL_BYTES)).hasSize(SMALL_BYTES);

            long startNanos = System.nanoTime();
            Thread stopper = Thread.ofPlatform().start(served.carrier()::stop);
            while (stopper.isAlive() && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(30L)) {
                send(served.peer());
                pause(TimeUnit.MILLISECONDS.toNanos(100L));
            }
            stopper.join(TimeUnit.SECONDS.toMillis(5L));

            assertThat(stopper.isAlive()).isFalse();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos))
                    .isBetween(9_000L, 25_000L);
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @DisplayName("a peer that never reads what the socket holds is held to the drain deadline")
    void peerThatNeverReadsIsHeldToTheDrainDeadline() throws Exception {
        try (Served served = serve(BUFFERED_BYTES, SHORT_DEADLINE_NANOS)) {
            assertThat(stopMillis(served.carrier())).isBetween(2_900L, 20_000L);
            // The close left the kernel delivering: the bytes are still there for a peer that wakes.
            assertThat(served.peer().getInputStream().readNBytes(BUFFERED_BYTES)).hasSize(BUFFERED_BYTES);
        }
    }

    @Test
    @DisplayName("with an unreadable send buffer, a reader that pauses and then sends receives the whole body")
    void pausedReaderReceivesEverythingWhereTheCountIsUnreadable() throws Exception {
        try (Served served = serve(BUFFERED_BYTES, PaqsScheduler.DRAIN_DEADLINE_NANOS,
                stream -> stream.linger().hideSendBufferCount())) {
            Thread stopper = Thread.ofPlatform().start(served.carrier()::stop);
            // Longer than the quiet bound, then input such as a flow-control credit.
            pause(TimeUnit.SECONDS.toNanos(3L));
            send(served.peer());

            assertThat(served.peer().getInputStream().readNBytes(BUFFERED_BYTES)).hasSize(BUFFERED_BYTES);
            served.peer().shutdownOutput();
            assertThat(stopper.join(Duration.ofSeconds(5L))).isTrue();
        }
    }

    /**
     * The reactor may have picked a readable stream just before the stopping thread closes it. The read
     * then meets a socket handle the close has released, which says nothing about the peer.
     */
    @Test
    @DisplayName("a read that a local close overtook does not count as the peer's end")
    void readOvertakenByTheCloseIsNotThePeersEnd() throws Exception {
        AtomicReference<NativeTcpStream> accepted = new AtomicReference<>();
        try (Served served = serve(SMALL_BYTES, PaqsScheduler.DRAIN_DEADLINE_NANOS, accepted::set)) {
            assertThat(served.peer().getInputStream().readNBytes(SMALL_BYTES)).hasSize(SMALL_BYTES);
            NativeTcpStream stream = accepted.get();
            stream.linger().enable();
            awaitNothingQueued(stream);
            stream.close();
            assertThat(stream.linger().isLingering()).isTrue();

            served.carrier().readIngress(stream);

            assertThat(stream.isRemoteClosed()).isFalse();
        }
    }

    private static void awaitNothingQueued(NativeTcpStream stream) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (stream.hasPendingData() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(100_000L);
        }
        assertThat(stream.hasPendingData()).isFalse();
    }

    private static long stopMillis(NativeTcpCarrier carrier) {
        long startNanos = System.nanoTime();
        carrier.stop();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static void send(Socket peer) {
        try {
            peer.getOutputStream().write('x');
        } catch (IOException _) {
            // Released: the loop's condition observes it.
        }
    }

    private static void pause(long nanos) {
        long deadline = System.nanoTime() + nanos;
        while (System.nanoTime() < deadline) {
            LockSupport.parkNanos(deadline - System.nanoTime());
        }
    }

    /** A carrier that answers its one connection with {@code bytes} and leaves the stream open. */
    private static Served serve(int bytes) throws Exception {
        return serve(bytes, PaqsScheduler.DRAIN_DEADLINE_NANOS);
    }

    private static Served serve(int bytes, long drainDeadlineNanos) throws Exception {
        return serve(bytes, drainDeadlineNanos, _ -> { });
    }

    private static Served serve(int bytes, long drainDeadlineNanos, Consumer<NativeTcpStream> accepted)
            throws Exception {
        int port = freePort();
        CountDownLatch written = new CountDownLatch(1);
        NativeTcpCarrier carrier = new NativeTcpCarrier(TransportConfig.serverDefaults(port), ALLOCATOR,
                null, null, NativeTcpClientTls.none());
        carrier.drainDeadlineNanos(drainDeadlineNanos);
        carrier.setStreamHandler(stream -> {
            accepted.accept((NativeTcpStream) stream);
            LoanedBuffer buffer = ALLOCATOR.allocateNetwork(bytes);
            buffer.setSize(bytes);
            stream.queueWrite(buffer, bytes);
            written.countDown();
        });
        carrier.start();
        Socket peer = new Socket();
        peer.setReceiveBufferSize(32 * 1024);
        peer.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        peer.setSoTimeout((int) TimeUnit.SECONDS.toMillis(30L));
        assertThat(written.await(10L, TimeUnit.SECONDS)).isTrue();
        return new Served(carrier, peer);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private record Served(NativeTcpCarrier carrier, Socket peer) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            peer.close();
            carrier.close();
        }
    }
}
