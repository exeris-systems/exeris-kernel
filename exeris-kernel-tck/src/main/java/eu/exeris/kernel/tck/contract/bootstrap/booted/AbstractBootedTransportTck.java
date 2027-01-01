/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.bootstrap.booted;

import eu.exeris.kernel.spi.bootstrap.BootstrapPhase;
import eu.exeris.kernel.spi.bootstrap.Subsystem;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.transport.StreamHandler;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportKernelProviders;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The standalone transport of a booted kernel (transport.md, "Standalone transport"): the application
 * supplies its {@link StreamHandler} through {@link TransportKernelProviders#TRANSPORT_STREAM_HANDLER},
 * bound around the boot.
 *
 * <p>The handler runs with {@link KernelProviders#MEMORY_ALLOCATOR} bound, from the first stream on.
 *
 * <p>A binding's {@code boot} must run the bootstrap on the calling thread, where the slot is bound. The
 * suite passes {@code transport.tls=false} with every boot, and speaks plaintext.
 *
 * @since 1.0
 */
@Timeout(120)
public abstract class AbstractBootedTransportTck extends AbstractBootedKernelTck {

    private static final String PAYLOAD = "exeris";

    /** Creates the contract. */
    public AbstractBootedTransportTck() {
        super();
    }

    private static Map<String, String> transport(String mode) throws IOException {
        return new LinkedHashMap<>(Map.of("transport.mode", mode, "transport.bindAddress", "127.0.0.1",
                "transport.port", Integer.toString(freePort()), "transport.tls", "false"));
    }

    private static int port(Map<String, String> config) {
        return Integer.parseInt(config.get("transport.port"));
    }

    /** Echoes what a stream carries, with buffers of the allocator bound on the stream's thread. */
    private static StreamHandler echo() {
        return stream -> {
            try (TransportStream accepted = stream;
                    LoanedBuffer buffer = KernelProviders.MEMORY_ALLOCATOR.get().allocateNetwork(64)) {
                int read = accepted.read(buffer.segment(), 64);
                while (read > 0) {
                    accepted.write(buffer.segment(), read);
                    read = accepted.read(buffer.segment(), 64);
                }
            }
        };
    }

    private void bootWith(StreamHandler handler, Map<String, String> config, Set<String> subsystems,
            KernelMain main) throws Exception {
        ScopedValue.where(TransportKernelProviders.TRANSPORT_STREAM_HANDLER, handler).call(() -> {
            boot(config, subsystems, main);
            return null;
        });
    }

    private static String roundTrip(int port) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(PAYLOAD.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readNBytes(PAYLOAD.length()), StandardCharsets.US_ASCII);
        }
    }

    private static void assertPortIsFree(int port) throws IOException {
        try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            assertThat(socket.isBound()).isTrue();
        }
    }

    @Test
    @DisplayName("control: with transport.mode unset the kernel boots and binds no engine, handler or not")
    void unsetModeIsInert() throws Exception {
        AtomicBoolean ran = new AtomicBoolean();
        bootWith(TransportStream::close, Map.of(), Set.of("transport"), health -> {
            assertThat(KernelProviders.TRANSPORT_ENGINE.isBound()).isFalse();
            ran.set(true);
        });
        assertThat(ran).isTrue();
    }

    private void servesTheBoundHandler(String mode) throws Exception {
        Map<String, String> config = transport(mode);
        AtomicReference<String> echoed = new AtomicReference<>();
        bootWith(echo(), config, Set.of("transport"), health -> {
            TransportEngine engine = KernelProviders.TRANSPORT_ENGINE.get();
            assertThat(engine.mode()).isEqualTo(TransportMode.valueOf(mode));
            echoed.set(roundTrip(port(config)));
        });
        assertThat(echoed).hasValue(PAYLOAD);
        // The kernel stopped its engine with the boot.
        assertPortIsFree(port(config));
    }

    @Test
    @DisplayName("SERVER: the bound handler receives and answers a stream, and the stop releases the port")
    void serverServesTheBoundHandler() throws Exception {
        servesTheBoundHandler("SERVER");
    }

    @Test
    @DisplayName("DUAL: the bound handler receives and answers a stream")
    void dualServesTheBoundHandler() throws Exception {
        servesTheBoundHandler("DUAL");
    }

    @Test
    @DisplayName("CLIENT: boots with no handler and connects")
    void clientNeedsNoHandler() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(10_000);
            boot(transport("CLIENT"), Set.of("transport"), health -> {
                MemoryAllocator allocator = KernelProviders.MEMORY_ALLOCATOR.get();
                TransportEngine engine = KernelProviders.TRANSPORT_ENGINE.get();
                try (TransportConnection connection = engine.connect("127.0.0.1", server.getLocalPort());
                        Socket accepted = server.accept();
                        TransportStream stream = connection.openStream();
                        LoanedBuffer buffer = allocator.allocateNetwork(64)) {
                    byte[] bytes = PAYLOAD.getBytes(StandardCharsets.US_ASCII);
                    MemorySegment.copy(bytes, 0, buffer.segment(), ValueLayout.JAVA_BYTE, 0L, bytes.length);
                    stream.write(buffer.segment(), bytes.length);
                    accepted.setSoTimeout(10_000);
                    received.set(new String(accepted.getInputStream().readNBytes(bytes.length),
                            StandardCharsets.US_ASCII));
                }
            });
        }
        assertThat(received).hasValue(PAYLOAD);
    }

    private void refusesTheBoot(String mode) throws Exception {
        Map<String, String> config = transport(mode);
        AtomicBoolean ran = new AtomicBoolean();

        assertThatThrownBy(() -> boot(config, Set.of("transport"), health -> ran.set(true)))
                .as("%s with no handler bound", mode)
                .hasStackTraceContaining("TransportKernelProviders.TRANSPORT_STREAM_HANDLER");

        assertThat(ran).isFalse();
        assertPortIsFree(port(config));
    }

    @Test
    @DisplayName("SERVER with no handler bound refuses the boot")
    void serverWithoutHandlerIsRefused() throws Exception {
        refusesTheBoot("SERVER");
    }

    @Test
    @DisplayName("DUAL with no handler bound refuses the boot")
    void dualWithoutHandlerIsRefused() throws Exception {
        refusesTheBoot("DUAL");
    }

    @Test
    @DisplayName("the booted engine is started, so it takes no other handler")
    void theStartedEngineRefusesAnotherHandler() throws Exception {
        AtomicBoolean ran = new AtomicBoolean();
        bootWith(TransportStream::close, transport("SERVER"), Set.of("transport"), health -> {
            TransportEngine engine = KernelProviders.TRANSPORT_ENGINE.get();
            assertThatThrownBy(() -> engine.setStreamHandler(TransportStream::close))
                    .isInstanceOf(IllegalStateException.class);
            ran.set(true);
        });
        assertThat(ran).isTrue();
    }

    @Test
    @DisplayName("the HTTP server keeps its own transport: it answers on its port, the handler on the other")
    void httpServerIsUnaffected() throws Exception {
        Map<String, String> config = transport("SERVER");
        int httpPort = freePort();
        config.put("http.mode", "SERVER");
        config.put("http.bindHost", "127.0.0.1");
        config.put("http.port", Integer.toString(httpPort));
        AtomicReference<String> echoed = new AtomicReference<>();
        AtomicReference<String> statusLine = new AtomicReference<>();
        bootWith(echo(), config, Set.of("transport", "http"), health -> {
            echoed.set(roundTrip(port(config)));
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), httpPort)) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                statusLine.set(new String(socket.getInputStream().readNBytes(8), StandardCharsets.US_ASCII));
            }
        });
        assertThat(echoed).hasValue(PAYLOAD);
        assertThat(statusLine).hasValue("HTTP/1.1");
    }

    /** An application subsystem that talks to the listener while the kernel is still starting. */
    private static final class EarlyClient implements Subsystem {

        private final int port;
        private final AtomicReference<String> received = new AtomicReference<>();

        EarlyClient(int port) {
            this.port = port;
        }

        @Override
        public String name() {
            return "tck-early-client";
        }

        @Override
        public List<String> dependsOn() {
            return List.of("transport");
        }

        @Override
        public BootstrapPhase phase() {
            return BootstrapPhase.SERVICES;
        }

        @Override
        public void initialize() {
            // Nothing to set up.
        }

        @Override
        public void start() {
            try {
                received.set(roundTrip(port));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override
        public void stop() {
            // Nothing to release.
        }
    }

    @Test
    @DisplayName("a stream that arrives before kernelMain is served, with the allocator bound")
    void servesAStreamThatArrivesBeforeKernelMain() throws Exception {
        Map<String, String> config = transport("SERVER");
        EarlyClient client = new EarlyClient(port(config));
        AtomicReference<String> beforeMain = new AtomicReference<>();
        ScopedValue.where(TransportKernelProviders.TRANSPORT_STREAM_HANDLER, echo()).call(() -> {
            boot(new BootSpec(config, Set.of("transport"), List.of(client), false,
                    health -> beforeMain.set(client.received.get())));
            return null;
        });
        assertThat(beforeMain).hasValue(PAYLOAD);
    }

    @Test
    @DisplayName("a port already taken fails the boot, naming the address, the port and its key")
    void takenPortIsNamed() throws Exception {
        Map<String, String> config = transport("SERVER");
        try (ServerSocket taken = new ServerSocket(port(config), 1, InetAddress.getLoopbackAddress())) {
            assertThatThrownBy(() -> bootWith(TransportStream::close, config, Set.of("transport"), health -> { }))
                    .hasStackTraceContaining("127.0.0.1:" + taken.getLocalPort())
                    .hasStackTraceContaining("transport.port");
        }
    }

    @Test
    @DisplayName("the standalone and the HTTP listener on one port are refused before either binds")
    void equalPortsAreRefused() throws Exception {
        Map<String, String> config = transport("SERVER");
        config.put("http.mode", "SERVER");
        config.put("http.port", config.get("transport.port"));
        AtomicBoolean ran = new AtomicBoolean();

        assertThatThrownBy(() -> bootWith(TransportStream::close, config, Set.of("transport", "http"),
                health -> ran.set(true)))
                .hasStackTraceContaining("transport.port and http.port are both " + config.get("http.port"));

        assertThat(ran).isFalse();
        assertPortIsFree(port(config));
    }

}
