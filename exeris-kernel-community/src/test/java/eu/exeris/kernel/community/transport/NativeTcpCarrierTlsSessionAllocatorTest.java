/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.crypto.CommunityKernelCryptoProvider;
import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.memory.AllocationHint;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Both ends of a TLS connection take their session memory from their own carrier's allocator,
 * whatever the thread that builds the engine has bound, and give it back on close.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@DisplayName("NativeTcpCarrier — TLS engines draw on the carrier's allocator")
class NativeTcpCarrierTlsSessionAllocatorTest {

    @TempDir
    Path material;

    /** A carrier's allocator, with every session buffer it lends kept for inspection. */
    private static final class SessionRecorder implements AutoCloseable {
        private final MemoryAllocator delegate =
                new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
        private final List<LoanedBuffer> sessions = new CopyOnWriteArrayList<>();
        private final MemoryAllocator allocator = (MemoryAllocator) Proxy.newProxyInstance(
                MemoryAllocator.class.getClassLoader(), new Class<?>[] {MemoryAllocator.class},
                (self, method, args) -> {
                    try {
                        Object result = method.invoke(delegate, args);
                        if ("allocate".equals(method.getName()) && args[0] == AllocationHint.SESSION) {
                            sessions.add((LoanedBuffer) result);
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        private boolean allReturned() {
            return sessions.stream().noneMatch(LoanedBuffer::isAlive);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    @Test
    @DisplayName("accepted and dialled engines each borrow one session buffer and return it")
    void bothEndsBorrowFromTheirCarrier() throws Exception {
        CommunityKernelCryptoProvider crypto = new CommunityKernelCryptoProvider();
        TlsTestAuthority authority = TlsTestAuthority.root(material, "allocator-ca");
        TlsTestAuthority.Issued leaf = authority.issue(TlsTestAuthority.ip("127.0.0.1"));
        int port = freePort();

        try (SessionRecorder server = new SessionRecorder();
             SessionRecorder client = new SessionRecorder();
             SessionRecorder caller = new SessionRecorder();
             TransportEngine listener = carrier(new TransportConfig(TransportMode.SERVER, "127.0.0.1", port, 1,
                             leaf.certificate().toString(), leaf.privateKey().toString(), 1024, 30_000),
                     server.allocator, crypto, Map.of());
             TransportEngine dialler = carrier(new TransportConfig(TransportMode.CLIENT, "127.0.0.1", 0, 1,
                             null, null, 1024, 30_000),
                     client.allocator, crypto, Map.of(NativeTcpTransportProvider.CLIENT_TRUST_FILE_KEY,
                             authority.certificate().toString()))) {
            listener.setStreamHandler(stream -> {
                try (stream; Arena arena = Arena.ofConfined()) {
                    MemorySegment inbound = arena.allocate(1);
                    if (stream.read(inbound, 1) == 1) {
                        stream.write(inbound, 1);
                    }
                }
            });
            listener.start();
            dialler.start();

            // The dialling thread has an allocator of its own bound; the carrier's is the one used.
            TransportConnection connection = ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, caller.allocator)
                    .call(() -> dialler.connect("127.0.0.1", port));
            try (TransportStream stream = connection.openStream();
                 Arena arena = Arena.ofConfined()) {
                MemorySegment ping = arena.allocate(1);
                ping.set(ValueLayout.JAVA_BYTE, 0, (byte) 7);
                stream.write(ping, 1);
                assertThat(stream.read(arena.allocate(1), 1)).isEqualTo(1);
            }
            connection.close();

            assertThat(client.sessions).as("the dialled engine").hasSize(1);
            assertThat(server.sessions).as("the accepted engine").hasSize(1);
            assertThat(caller.sessions).isEmpty();
            await(() -> client.allReturned() && server.allReturned());
            assertThat(client.allReturned()).as("client session buffer returned").isTrue();
            assertThat(server.allReturned()).as("server session buffer returned").isTrue();
        }
    }

    private static TransportEngine carrier(TransportConfig config, MemoryAllocator allocator,
                                           CommunityKernelCryptoProvider crypto, Map<String, String> settings) {
        return ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, allocator)
                .where(KernelProviders.CRYPTO_PROVIDER, crypto)
                .where(KernelProviders.CURRENT_CONFIG, new MapConfigProvider(settings, Map.of()))
                .call(() -> new NativeTcpTransportProvider().createEngine(config));
    }

    private interface Condition {
        boolean holds();
    }

    private static void await(Condition condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.holds() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
