/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** A connection accepted as the carrier stops is served or closed, never left open and unowned. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@DisplayName("Native TCP carrier: a connection accepted as a stop begins")
class NativeTcpCarrierAcceptAtStopTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    @AfterAll
    static void releaseAllocator() {
        ALLOCATOR.close();
    }

    @Test
    @DisplayName("the accept pass closes a channel it took after the carrier stopped running")
    void channelAcceptedAfterRunningClearedIsClosed() throws Exception {
        int port = freePort();
        NativeTcpCarrier carrier = new NativeTcpCarrier(TransportConfig.serverDefaults(port), ALLOCATOR,
                null, null, NativeTcpClientTls.none());
        carrier.setStreamHandler(stream -> { });
        AtomicBoolean running = (AtomicBoolean) field("running").get(carrier);
        AtomicReference<Socket> late = new AtomicReference<>();
        // Runs on the acceptor inside the first connection's pass: the second connection is then in the
        // backlog for that pass to take, and the flag a stop clears first is already clear.
        carrier.beforeAcceptedRegistration(() -> {
            if (late.get() == null) {
                late.set(connect(port));
                running.set(false);
            }
        });
        carrier.start();
        Thread acceptor = (Thread) field("acceptorThread").get(carrier);

        try (Socket first = connect(port)) {
            acceptor.join(TimeUnit.SECONDS.toMillis(10L));
            assertThat(acceptor.isAlive()).as("the accept loop has ended").isFalse();

            assertThat(endsWithin(late.get())).as("the late connection is closed").isTrue();
        } finally {
            // Set back, so that close() runs the stop the flag would otherwise make it skip.
            running.set(true);
            carrier.close();
            if (late.get() != null) {
                late.get().close();
            }
        }
    }

    private static boolean endsWithin(Socket peer) throws IOException {
        peer.setSoTimeout((int) TimeUnit.SECONDS.toMillis(5L));
        try {
            return peer.getInputStream().read() < 0;
        } catch (SocketTimeoutException stillOpen) {
            return false;
        } catch (SocketException reset) {
            return true;
        }
    }

    private static Socket connect(int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return socket;
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = NativeTcpCarrier.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
