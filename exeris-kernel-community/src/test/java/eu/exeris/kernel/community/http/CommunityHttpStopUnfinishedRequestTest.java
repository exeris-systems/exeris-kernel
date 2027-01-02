/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.crypto.CommunityKernelCryptoProvider;
import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.community.transport.MapConfigProvider;
import eu.exeris.kernel.community.transport.TlsTestCertificate;
import eu.exeris.kernel.community.websocket.CommunityWebSocketProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpMode;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpServerEngine;
import eu.exeris.kernel.spi.http.HttpStatus;
import eu.exeris.kernel.spi.http.HttpVersion;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.websocket.WebSocketConfig;
import eu.exeris.kernel.spi.websocket.WebSocketServerEngine;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A graceful stop waits for requests whose head has arrived, and for nothing less: a connection that
 * has sent nothing, or part of a request head, is released at once.
 *
 * <p>Each release case asserts the wall time of the stop and the {@code busyAtStart} of the drain
 * event, which is what the stop waited on.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
@DisplayName("Community: graceful stop and connections without a request in flight")
class CommunityHttpStopUnfinishedRequestTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    /** Under the 30 s idle timeout and the 60 s drain deadline, over an unblocked stop. */
    private static final long PROMPT_MILLIS = 10_000L;

    /** Long enough for the server to read what was sent. */
    private static final long SETTLE_MILLIS = 500L;

    private static final String DRAIN_EVENT = "eu.exeris.kernel.transport.CommunityTransportDrain";

    private static final String H2_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";
    private static final byte[] EMPTY_SETTINGS = {0, 0, 0, 4, 0, 0, 0, 0, 0};
    /** A HEADERS frame header announcing 32 bytes, of which 3 follow. */
    private static final byte[] PARTIAL_HEADERS_FRAME = {0, 0, 32, 1, 4, 0, 0, 0, 1, 1, 2, 3};
    /** A HEADERS frame with END_STREAM and without END_HEADERS, so a CONTINUATION is still owed. */
    private static final byte[] HEADERS_AWAITING_CONTINUATION = {0, 0, 1, 1, 1, 0, 0, 0, 1, (byte) 0x82};

    /** The rest of that block: {@code :path /} and {@code :scheme http}, with END_HEADERS. */
    private static final byte[] CONTINUATION = {0, 0, 2, 9, 4, 0, 0, 0, 1, (byte) 0x84, (byte) 0x86};

    /** {@code POST /} with END_HEADERS and no END_STREAM, then its body in two DATA frames. */
    private static final byte[] POST_HEADERS = {0, 0, 3, 1, 4, 0, 0, 0, 1, (byte) 0x83, (byte) 0x84, (byte) 0x86};
    private static final byte[] HALF_BODY = {0, 0, 4, 0, 0, 0, 0, 0, 1, 'h', 'a', 'l', 'f'};
    private static final byte[] REST_OF_BODY = {0, 0, 4, 0, 1, 0, 0, 0, 1, 'r', 'e', 's', 't'};
    private static final int FRAME_HEADERS = 1;
    private static final int FRAME_GOAWAY = 7;

    /* default */ @TempDir
    static Path directory;

    private static CommunityKernelCryptoProvider crypto;
    private static TlsTestCertificate certificate;
    private static SSLContext clientTrust;

    @BeforeAll
    static void tlsMaterial() throws Exception {
        crypto = new CommunityKernelCryptoProvider();
        certificate = TlsTestCertificate.generateInto(directory);
        clientTrust = Http2TestClient.trusting(certificate.certificate());
    }

    @AfterAll
    static void closeAllocator() {
        ALLOCATOR.close();
    }

    @Nested
    @DisplayName("cleartext")
    class Cleartext {

        @ParameterizedTest
        @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
        @DisplayName("a connection that has sent nothing")
        void silent(HttpVersion maxVersion) throws Exception {
            assertReleased(maxVersion, "");
        }

        @ParameterizedTest
        @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
        @DisplayName("part of a request line")
        void partialRequestLine(HttpVersion maxVersion) throws Exception {
            assertReleased(maxVersion, "GET /a HT");
        }

        @ParameterizedTest
        @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
        @DisplayName("a request line and part of the header block")
        void partialHeaderBlock(HttpVersion maxVersion) throws Exception {
            assertReleased(maxVersion, "POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\n");
        }

        @Test
        @DisplayName("part of the HTTP/2 client preface")
        void partialPreface() throws Exception {
            assertReleased(HttpVersion.HTTP_2, H2_PREFACE.substring(0, 18));
        }

        @Test
        @DisplayName("a request whose head has arrived and whose body has not is served")
        void headReceivedIsServed() throws Exception {
            Server server = plain(HttpVersion.HTTP_1_1);
            try (server; Socket client = server.connect()) {
                assertServedAcrossStop(server, client);
            }
        }

        @Test
        @DisplayName("a later request on a keep-alive connection, head arrived and body not, is served")
        void laterRequestHeadReceivedIsServed() throws Exception {
            Server server = plain(HttpVersion.HTTP_1_1);
            try (server; Socket client = server.connect()) {
                send(client, "GET /a HTTP/1.1\r\nHost: x\r\n\r\n");
                assertThat(readHead(client.getInputStream())).startsWith("HTTP/1.1 200");
                assertServedAcrossStop(server, client);
            }
        }
    }

    @Nested
    @DisplayName("HTTP/2")
    class Http2 {

        @Test
        @DisplayName("part of a HEADERS frame")
        void partialHeadersFrame() throws Exception {
            assertH2Released(PARTIAL_HEADERS_FRAME);
        }

        @Test
        @DisplayName("a header block that still owes its CONTINUATION")
        void headerBlockAwaitingContinuation() throws Exception {
            assertH2Released(HEADERS_AWAITING_CONTINUATION);
        }

        @Test
        @DisplayName("a CONTINUATION that completes a header block after the drain GOAWAY is not served")
        void continuationAfterGoAwayIsNotServed() throws Exception {
            AtomicInteger bodiless = new AtomicInteger();
            Server server = start(HttpVersion.HTTP_2,
                    ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR), bodiless);
            try (server; Socket inFlight = server.connect(); Socket h2 = server.connect()) {
                h2.setSoTimeout((int) PROMPT_MILLIS);
                send(h2, H2_PREFACE);
                h2.getOutputStream().write(EMPTY_SETTINGS);
                h2.getOutputStream().write(HEADERS_AWAITING_CONTINUATION);
                h2.getOutputStream().flush();
                // Holds the drain open, so the h2 connection is not torn down under the test.
                send(inFlight, "POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\nhalf");
                pause(SETTLE_MILLIS);
                Thread stopper = Thread.ofPlatform().start(server::close);

                awaitGoAway(h2.getInputStream());
                h2.getOutputStream().write(CONTINUATION);
                h2.getOutputStream().flush();
                closeAtEndOfStream(h2);

                assertThat(bodiless).as("requests without a body that were served").hasValue(0);
                send(inFlight, "rest");
                assertThat(readHead(inFlight.getInputStream())).startsWith("HTTP/1.1 200");
                inFlight.close();
                stopper.join(PROMPT_MILLIS);
                assertThat(stopper.isAlive()).isFalse();
            }
        }

        @Test
        @DisplayName("a request whose body is still arriving holds the stop and is served")
        void bodyStillArrivingHoldsTheStop() throws Exception {
            Server server = plain(HttpVersion.HTTP_2);
            try (server; Socket client = server.connect()) {
                client.setSoTimeout((int) PROMPT_MILLIS);
                send(client, H2_PREFACE);
                client.getOutputStream().write(EMPTY_SETTINGS);
                client.getOutputStream().write(POST_HEADERS);
                client.getOutputStream().write(HALF_BODY);
                client.getOutputStream().flush();
                pause(SETTLE_MILLIS);

                Thread stopper = Thread.ofPlatform().start(server::close);
                stopper.join(SETTLE_MILLIS);
                client.getOutputStream().write(REST_OF_BODY);
                client.getOutputStream().flush();

                assertThat(framesUpTo(client.getInputStream(), FRAME_HEADERS))
                        .as("the response HEADERS, with no GOAWAY ahead of them")
                        .isNotEmpty()
                        .doesNotContain(FRAME_GOAWAY);
                client.close();
                stopper.join(PROMPT_MILLIS);
                assertThat(stopper.isAlive()).isFalse();
            }
        }

        /** The types of the frames read, up to and including the first of {@code type}. */
        private List<Integer> framesUpTo(InputStream in, int type) throws IOException {
            List<Integer> seen = new ArrayList<>();
            while (!seen.contains(type)) {
                byte[] header = in.readNBytes(9);
                assertThat(header).as("the connection ended after frames %s", seen).hasSize(9);
                in.readNBytes(((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF));
                seen.add((int) header[3]);
            }
            return seen;
        }

        private void awaitGoAway(InputStream in) throws IOException {
            while (true) {
                byte[] header = in.readNBytes(9);
                assertThat(header).as("the connection ended before a GOAWAY").hasSize(9);
                in.readNBytes(((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF));
                if (header[3] == 7) {
                    return;
                }
            }
        }

        private void assertH2Released(byte[] unfinished) throws Exception {
            Server server = plain(HttpVersion.HTTP_2);
            try (server; Socket client = server.connect()) {
                send(client, H2_PREFACE);
                client.getOutputStream().write(EMPTY_SETTINGS);
                client.getOutputStream().write(unfinished);
                client.getOutputStream().flush();
                pause(SETTLE_MILLIS);
                // Closes on the end of the stream, as a client that honours GOAWAY does.
                Thread reader = Thread.ofPlatform().daemon(true).start(() -> closeAtEndOfStream(client));
                assertPromptStop(server);
                reader.join(PROMPT_MILLIS);
            }
        }
    }

    @Nested
    @DisplayName("TLS")
    class Tls {

        @ParameterizedTest
        @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
        @DisplayName("nothing sent before the handshake")
        void silentBeforeHandshake(HttpVersion maxVersion) throws Exception {
            Server server = tls(maxVersion);
            try (server; Socket _ = server.connect()) {
                pause(SETTLE_MILLIS);
                assertPromptStop(server);
            }
        }

        @Test
        @DisplayName("part of a ClientHello")
        void partialClientHello() throws Exception {
            Server server = tls(HttpVersion.HTTP_2);
            try (server; Socket client = server.connect()) {
                client.getOutputStream().write(new byte[] {0x16, 0x03, 0x01, 0x02, 0x00, 0x01});
                client.getOutputStream().flush();
                pause(SETTLE_MILLIS);
                assertPromptStop(server);
            }
        }

        @Test
        @DisplayName("nothing sent after the handshake, HTTP/1.1")
        void silentAfterHandshake() throws Exception {
            assertReleasedAfterHandshake(HttpVersion.HTTP_1_1, "http/1.1", "");
        }

        @Test
        @DisplayName("nothing sent after the handshake, ALPN h2")
        void silentAfterHandshakeH2() throws Exception {
            assertReleasedAfterHandshake(HttpVersion.HTTP_2, "h2", "");
        }

        @Test
        @DisplayName("part of a request line after the handshake")
        void partialLineAfterHandshake() throws Exception {
            assertReleasedAfterHandshake(HttpVersion.HTTP_1_1, "http/1.1", "GET /a HT");
        }

        @ParameterizedTest
        @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
        @DisplayName("a request in flight holds the stop and is served")
        void requestInFlightIsServed(HttpVersion maxVersion) throws Exception {
            Server server = tls(maxVersion);
            try (server; SSLSocket client = (SSLSocket) clientTrust.getSocketFactory().createSocket()) {
                client.connect(new InetSocketAddress("127.0.0.1", server.port()), 5_000);
                SSLParameters parameters = client.getSSLParameters();
                parameters.setApplicationProtocols(new String[] {"http/1.1"});
                client.setSSLParameters(parameters);
                client.startHandshake();
                assertServedAcrossStop(server, client);
            }
        }

        private void assertReleasedAfterHandshake(HttpVersion maxVersion, String protocol, String sent)
                throws Exception {
            Server server = tls(maxVersion);
            try (server; SSLSocket client = (SSLSocket) clientTrust.getSocketFactory().createSocket()) {
                client.connect(new InetSocketAddress("127.0.0.1", server.port()), 5_000);
                SSLParameters parameters = client.getSSLParameters();
                parameters.setApplicationProtocols(new String[] {protocol});
                client.setSSLParameters(parameters);
                client.startHandshake();
                assertThat(client.getApplicationProtocol()).isEqualTo(protocol);
                if (!sent.isEmpty()) {
                    send(client, sent);
                }
                pause(SETTLE_MILLIS);
                assertPromptStop(server);
            }
        }
    }

    @Nested
    @DisplayName("WebSocket")
    class WebSocketUpgrade {

        @Test
        @DisplayName("a connection that has sent nothing")
        void silent() throws Exception {
            assertWebSocketReleased("");
        }

        @Test
        @DisplayName("part of an upgrade request")
        void partialUpgrade() throws Exception {
            assertWebSocketReleased("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\n");
        }

        private void assertWebSocketReleased(String sent) throws Exception {
            WebSocketServerEngine[] holder = new WebSocketServerEngine[1];
            WebSocketConfig config = WebSocketConfig.defaultServer("127.0.0.1", 0, List.of());
            ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR)
                    .run(() -> holder[0] = new CommunityWebSocketProvider().createServerEngine(config));
            holder[0].setHandler(exchange -> {
                while (exchange.receive() != null) {
                    // nothing is sent
                }
            });
            holder[0].start();
            try (WebSocketServerEngine engine = holder[0];
                 Socket client = new Socket("127.0.0.1", engine.boundPort())) {
                if (!sent.isEmpty()) {
                    send(client, sent);
                }
                pause(SETTLE_MILLIS);
                assertPromptStop(engine::close);
            }
        }
    }

    private static void assertReleased(HttpVersion maxVersion, String sent) throws Exception {
        Server server = plain(maxVersion);
        try (server; Socket client = server.connect()) {
            if (!sent.isEmpty()) {
                send(client, sent);
            }
            pause(SETTLE_MILLIS);
            assertPromptStop(server);
        }
    }

    private static void assertServedAcrossStop(Server server, Socket client) throws Exception {
        client.setSoTimeout((int) PROMPT_MILLIS);
        send(client, "POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\nhalf");
        pause(SETTLE_MILLIS);

        Thread stopper = Thread.ofPlatform().start(server::close);
        stopper.join(SETTLE_MILLIS);
        assertThat(stopper.isAlive()).as("the stop waits for the request").isTrue();

        send(client, "rest");
        assertThat(readHead(client.getInputStream())).startsWith("HTTP/1.1 200");
        client.close();
        stopper.join(PROMPT_MILLIS);
        assertThat(stopper.isAlive()).isFalse();
    }

    private static void assertPromptStop(Server server) throws Exception {
        assertPromptStop(server::close);
    }

    private static void assertPromptStop(Runnable stop) throws Exception {
        Path dump = Files.createTempFile(directory, "drain", ".jfr");
        long millis;
        try (Recording recording = new Recording()) {
            recording.enable(DRAIN_EVENT);
            recording.start();
            long startNanos = System.nanoTime();
            stop.run();
            millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recording.stop();
            recording.dump(dump);
        }
        List<RecordedEvent> drains = RecordingFile.readAllEvents(dump).stream()
                .filter(event -> DRAIN_EVENT.equals(event.getEventType().getName()))
                .toList();
        assertThat(drains).hasSize(1);
        assertThat(drains.getFirst().getInt("busyAtStart")).as("streams the stop waited for").isZero();
        assertThat(millis).as("stop() wall time, ms").isLessThan(PROMPT_MILLIS);
    }

    private static Server plain(HttpVersion maxVersion) {
        return start(maxVersion, ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR));
    }

    private static Server tls(HttpVersion maxVersion) {
        MapConfigProvider kernelConfig = new MapConfigProvider(
                Map.of("transport.certPath", certificate.certificate().toString(),
                        "transport.keyPath", certificate.privateKey().toString()),
                Map.of());
        return start(maxVersion, ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR)
                .where(KernelProviders.CRYPTO_PROVIDER, crypto)
                .where(KernelProviders.CURRENT_CONFIG, kernelConfig));
    }

    private static Server start(HttpVersion maxVersion, ScopedValue.Carrier scope) {
        return start(maxVersion, scope, new AtomicInteger());
    }

    private static Server start(HttpVersion maxVersion, ScopedValue.Carrier scope, AtomicInteger bodiless) {
        int port = freePort();
        HttpConfig config = new HttpConfig(
                HttpMode.SERVER, "127.0.0.1", port,
                HttpConfig.DEFAULT_MAX_CONNECTIONS, HttpConfig.DEFAULT_IDLE_TIMEOUT_MS,
                HttpConfig.DEFAULT_MAX_HEADER_COUNT, HttpConfig.DEFAULT_MAX_HEADER_SIZE,
                HttpConfig.DEFAULT_MAX_REQUEST_BODY_BYTES, maxVersion.supportsMultiplexing(), maxVersion);
        HttpServerEngine[] holder = new HttpServerEngine[1];
        scope.run(() -> holder[0] = new CommunityHttpProvider().createServerEngine(config));
        holder[0].setHandler(exchange -> {
            if (exchange.request().body() == null) {
                bodiless.incrementAndGet();
            }
            exchange.respond(HttpResponse.noBody(HttpStatus.OK, exchange.request().version()));
        });
        holder[0].start();
        return new Server(holder[0], port);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to allocate free TCP port", ex);
        }
    }

    private record Server(HttpServerEngine engine, int port) implements AutoCloseable {

        Socket connect() throws IOException {
            return new Socket("127.0.0.1", port);
        }

        @Override
        public void close() {
            engine.close();
        }
    }

    private static void send(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) {
                break;
            }
            head.write(next);
        }
        return head.toString(StandardCharsets.US_ASCII);
    }

    private static void closeAtEndOfStream(Socket client) {
        try (client) {
            client.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException _) {
            // The server's teardown may reset instead of ending the stream.
        }
    }

    private static void pause(long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            LockSupport.parkNanos(deadline - System.nanoTime());
        }
    }
}
