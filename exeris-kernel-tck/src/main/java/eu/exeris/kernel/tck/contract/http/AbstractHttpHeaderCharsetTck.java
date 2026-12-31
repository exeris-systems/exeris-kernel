/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.http;

import eu.exeris.kernel.spi.http.HttpClientEngine;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpExchange;
import eu.exeris.kernel.spi.http.HttpHandler;
import eu.exeris.kernel.spi.http.HttpHeader;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpMode;
import eu.exeris.kernel.spi.http.HttpProvider;
import eu.exeris.kernel.spi.http.HttpRequest;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpServerEngine;
import eu.exeris.kernel.spi.http.HttpStatus;
import eu.exeris.kernel.spi.http.HttpVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: the charset of HTTP header fields, judged on the wire: one char per octet (ISO-8859-1) in both
 * directions, over HTTP/1.1 and HTTP/2.
 *
 * <p>The peer of the engine under test is a raw socket, so the octets sent and received are the
 * suite's own and no codec of the driver stands on both sides. The obs-text value used holds octets
 * that are not valid UTF-8 next to a UTF-8 sequence, so a field decoded or encoded as US-ASCII or
 * UTF-8 does not compare equal. It also holds an {@code HTAB}, the one control character a value may
 * carry, so every case that sends or reads it requires the {@code HTAB} to pass.
 *
 * <p>The cases require that:
 * <ul>
 *   <li>a request header value reaches the handler with {@code value.getBytes(ISO_8859_1)} equal to
 *       the octets sent, on each protocol;</li>
 *   <li>a handler echoing that value puts the same octets on the wire, on each protocol;</li>
 *   <li>{@code respond} refuses, with {@link IllegalArgumentException}, a value holding a char above
 *       {@code U+00FF}, CR, LF, NUL, {@code U+0001} or {@code U+007F}, and a name holding a non-ASCII
 *       char or CR and LF, on each protocol; it releases the refused response's body exactly once,
 *       leaves the exchange unanswered, and leaves an HTTP/2 connection's compression state usable by
 *       the next response;</li>
 *   <li>a client engine sends a request header value one octet per char and reads an obs-text
 *       response header value the same way;</li>
 *   <li>a client engine refuses, with {@link IllegalArgumentException}, a request holding a header
 *       name or value it cannot send, puts no octet of that request on the wire, and neither closes
 *       nor retains the request body.</li>
 * </ul>
 *
 * <h2>Binding obligations</h2>
 * <p>The server engine must accept HTTP/1.1 and cleartext HTTP/2 with prior knowledge under the
 * configuration {@link #serverConfig} builds.
 *
 * @since 1.0
 */
// CouplingBetweenObjects: the wire suite names both engine halves, their carriers and its own raw peers.
@SuppressWarnings("PMD.CouplingBetweenObjects")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public abstract class AbstractHttpHeaderCharsetTck {

    private static final String OBS_HEADER = "x-obs";
    /**
     * {@code a}, a lone {@code 0xE9}, {@code 0x80}, the UTF-8 form of U+00E9, {@code HTAB},
     * {@code 0xFF}, {@code z}.
     */
    private static final byte[] OBS_OCTETS = {
        'a', (byte) 0xE9, (byte) 0x80, (byte) 0xC3, (byte) 0xA9, '\t', (byte) 0xFF, 'z'
    };
    private static final String OBS_VALUE = new String(OBS_OCTETS, StandardCharsets.ISO_8859_1);
    /** Fields that cannot be sent: first by their value, then by their name. */
    private static final List<HttpHeader> UNWRITABLE = List.of(
            new HttpHeader("x-bad", "a\u0100b"),
            new HttpHeader("x-bad", "a\uD83D\uDE00"),
            new HttpHeader("x-bad", "a\rb"),
            new HttpHeader("x-bad", "a\nb"),
            new HttpHeader("x-bad", "a\u0000b"),
            new HttpHeader("x-bad", "a\u0001b"),
            new HttpHeader("x-bad", "a\u007Fb"),
            new HttpHeader("x-b\u00e9d", "1"),
            new HttpHeader("x-b\r\nd", "1"));
    private static final byte[] BODY = "refused".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] CLIENT_PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int FRAME_HEADER_BYTES = 9;
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int TYPE_GOAWAY = 0x7;
    private static final int TYPE_CONTINUATION = 0x9;
    private static final int FLAG_END_STREAM_OR_ACK = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int SOCKET_TIMEOUT_MS = 10_000;

    /**
     * Creates the contract; subclasses supply the provider under test via {@link #createProvider()}.
     */
    public AbstractHttpHeaderCharsetTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Creates the {@link HttpProvider} under test.
     *
     * @return the provider under test; never {@code null}
     */
    protected abstract HttpProvider createProvider();

    /**
     * Returns the loopback address servers bind to and clients dial.
     *
     * @return a loopback host address; defaults to {@code "127.0.0.1"}
     * @implSpec An override exercises a different loopback interface; the value must resolve locally.
     */
    protected String loopbackHost() {
        return "127.0.0.1";
    }

    /**
     * Returns the server configuration a case starts the engine with.
     *
     * @param host the address the server binds to
     * @param port the port the server binds to
     * @return a server-mode configuration negotiating up to {@link HttpVersion#HTTP_2}
     * @implSpec An override keeps HTTP/1.1 and prior-knowledge HTTP/2 both accepted.
     */
    protected HttpConfig serverConfig(String host, int port) {
        return new HttpConfig(HttpMode.SERVER, host, port,
                HttpConfig.DEFAULT_MAX_CONNECTIONS, HttpConfig.DEFAULT_IDLE_TIMEOUT_MS,
                HttpConfig.DEFAULT_MAX_HEADER_COUNT, HttpConfig.DEFAULT_MAX_HEADER_SIZE,
                HttpConfig.DEFAULT_MAX_REQUEST_BODY_BYTES, true, HttpVersion.HTTP_2);
    }

    /**
     * Returns the client configuration the client-side case uses.
     *
     * @param host the host of the client's default peer
     * @param port the port of the client's default peer
     * @return a client-mode HTTP/1.1 configuration whose default authority is {@code host:port}
     * @implSpec An override keeps the default authority at {@code host:port}.
     */
    protected HttpConfig clientConfig(String host, int port) {
        return new HttpConfig(HttpMode.CLIENT, null, -1,
                HttpConfig.DEFAULT_MAX_CONNECTIONS, HttpConfig.DEFAULT_IDLE_TIMEOUT_MS,
                HttpConfig.DEFAULT_MAX_HEADER_COUNT, HttpConfig.DEFAULT_MAX_HEADER_SIZE,
                HttpConfig.DEFAULT_MAX_REQUEST_BODY_BYTES, false, HttpVersion.HTTP_1_1,
                host + ":" + port, HttpConfig.DEFAULT_MAX_HEADER_BLOCK_SIZE,
                HttpConfig.DEFAULT_MAX_HEADER_LIST_SIZE, HttpConfig.DEFAULT_MAX_STRING_LITERAL_SIZE);
    }

    /**
     * Creates the server engine a case runs against.
     *
     * @param provider the provider under test
     * @param config   the server configuration
     * @return a fresh, not-yet-started server engine; never {@code null}
     * @implSpec An override only establishes what a driver needs bound around engine creation.
     */
    protected HttpServerEngine createServerEngine(HttpProvider provider, HttpConfig config) {
        return provider.createServerEngine(config);
    }

    /**
     * Creates the client engine the client-side case runs against.
     *
     * @param provider the provider under test
     * @param config   the client configuration
     * @return a fresh, not-yet-started client engine; never {@code null}
     * @implSpec An override only establishes what a driver needs bound around engine creation.
     */
    protected HttpClientEngine createClientEngine(HttpProvider provider, HttpConfig config) {
        return provider.createClientEngine(config);
    }

    @Test
    @DisplayName("HTTP/1.1: an obs-text request value reaches the handler one char per octet")
    void http1RequestValueIsOneCharPerOctet() throws IOException {
        AtomicReference<String> received = new AtomicReference<>();
        try (Server server = start(capturing(received))) {
            http1Exchange(server.port(), OBS_OCTETS);
        }
        assertThat(received.get()).isNotNull();
        assertThat(received.get().getBytes(StandardCharsets.ISO_8859_1)).isEqualTo(OBS_OCTETS);
    }

    @Test
    @DisplayName("HTTP/2: an obs-text request value reaches the handler one char per octet")
    void http2RequestValueIsOneCharPerOctet() throws IOException {
        AtomicReference<String> received = new AtomicReference<>();
        try (Server server = start(capturing(received));
             H2Client client = new H2Client(loopbackHost(), server.port())) {
            client.get(1, OBS_OCTETS);
        }
        assertThat(received.get()).isNotNull();
        assertThat(received.get().getBytes(StandardCharsets.ISO_8859_1)).isEqualTo(OBS_OCTETS);
    }

    @Test
    @DisplayName("HTTP/1.1: an echoed obs-text value leaves with the octets it arrived with")
    void http1EchoKeepsTheOctets() throws IOException {
        try (Server server = start(echo())) {
            String response = http1Exchange(server.port(), OBS_OCTETS);

            assertThat(response).startsWith("HTTP/1.1 200");
            assertThat(http1Value(response)).isEqualTo(OBS_VALUE);
        }
    }

    @Test
    @DisplayName("HTTP/2: an echoed obs-text value leaves with the octets it arrived with")
    void http2EchoKeepsTheOctets() throws IOException {
        try (Server server = start(echo());
             H2Client client = new H2Client(loopbackHost(), server.port())) {
            // The second response may refer to the entry the first one added to the dynamic table.
            for (int streamId = 1; streamId <= 3; streamId += 2) {
                List<HpackFieldReader.Field> fields = client.get(streamId, OBS_OCTETS);

                assertThat(fields).contains(new HpackFieldReader.Field(":status", "200"),
                        new HpackFieldReader.Field(OBS_HEADER, OBS_VALUE));
            }
        }
    }

    @Test
    @DisplayName("HTTP/1.1: an unwritable field is refused, its body released, the exchange still open")
    void http1RefusesAnUnwritableField() throws IOException {
        List<HttpHeader> accepted = new CopyOnWriteArrayList<>();
        List<CountingRequestBody> bodies = new CopyOnWriteArrayList<>();
        try (Server server = start(refusing(accepted, bodies))) {
            String response = http1Exchange(server.port(), OBS_OCTETS);

            assertThat(accepted).isEmpty();
            assertThat(response).startsWith("HTTP/1.1 200").doesNotContain("x-new: 0");
            assertThat(http1Value(response)).isEqualTo(OBS_VALUE);
        }
        assertReleasedOnce(bodies, UNWRITABLE.size());
    }

    @Test
    @DisplayName("HTTP/2: an unwritable field is refused, its body released, the HPACK state still usable")
    void http2RefusesAnUnwritableField() throws IOException {
        List<HttpHeader> accepted = new CopyOnWriteArrayList<>();
        List<CountingRequestBody> bodies = new CopyOnWriteArrayList<>();
        try (Server server = start(refusing(accepted, bodies));
             H2Client client = new H2Client(loopbackHost(), server.port())) {
            for (int streamId = 1; streamId <= 3; streamId += 2) {
                List<HpackFieldReader.Field> fields = client.get(streamId, OBS_OCTETS);

                assertThat(fields).contains(new HpackFieldReader.Field(":status", "200"),
                        new HpackFieldReader.Field("x-new", "1"),
                        new HpackFieldReader.Field(OBS_HEADER, OBS_VALUE));
            }
            assertThat(accepted).isEmpty();
        }
        assertReleasedOnce(bodies, 2 * UNWRITABLE.size());
    }

    @Test
    @DisplayName("Client: obs-text header values are sent and read one char per octet")
    void clientSendsAndReadsOneCharPerOctet() throws Exception {
        HttpProvider provider = createProvider();
        AtomicReference<String> request = new AtomicReference<>();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName(loopbackHost()));
             HttpClientEngine client =
                     createClientEngine(provider, clientConfig(loopbackHost(), listener.getLocalPort()))) {
            listener.setSoTimeout(SOCKET_TIMEOUT_MS);
            Thread peer = Thread.ofPlatform().daemon().start(() -> answerOnce(listener, request));
            client.start();

            HttpResponse response = client.send(HttpRequest.noBody(HttpMethod.GET, "/", HttpVersion.HTTP_1_1,
                    List.of(new HttpHeader(OBS_HEADER, OBS_VALUE))));
            try (var _ = response.body()) {
                assertThat(response.headers())
                        .filteredOn(header -> header.nameEqualsIgnoreCase(OBS_HEADER))
                        .extracting(HttpHeader::value)
                        .containsExactly(OBS_VALUE);
            }
            peer.join(SOCKET_TIMEOUT_MS);
            assertThat(request.get()).isNotNull();
            assertThat(http1Value(request.get())).isEqualTo(OBS_VALUE);
        }
    }

    @Test
    @DisplayName("Client: an unwritable request header is refused, nothing sent, the body still the caller's")
    void clientRefusesAnUnwritableRequestHeader() throws Exception {
        HttpProvider provider = createProvider();
        AtomicReference<String> firstHead = new AtomicReference<>();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName(loopbackHost()));
             HttpClientEngine client =
                     createClientEngine(provider, clientConfig(loopbackHost(), listener.getLocalPort()))) {
            listener.setSoTimeout(SOCKET_TIMEOUT_MS);
            Thread peer = Thread.ofPlatform().daemon().start(() -> answerFirstRequest(listener, firstHead));
            client.start();

            for (HttpHeader field : UNWRITABLE) {
                try (CountingRequestBody body = CountingRequestBody.of(BODY)) {
                    HttpRequest request = new HttpRequest(HttpMethod.POST, "/refused", HttpVersion.HTTP_1_1,
                            List.of(new HttpHeader(OBS_HEADER, OBS_VALUE), field), body);

                    assertThatThrownBy(() -> client.send(request)).isInstanceOf(IllegalArgumentException.class);
                    body.assertStillOwnedByCaller(BODY, "throws");
                }
            }
            HttpResponse response = client.send(HttpRequest.noBody(HttpMethod.GET, "/accepted",
                    HttpVersion.HTTP_1_1, List.of()));
            try (var _ = response.body()) {
                assertThat(response.status().code()).isEqualTo(HttpStatus.OK.code());
            }
            peer.join(SOCKET_TIMEOUT_MS);
            assertThat(firstHead.get()).startsWith("GET /accepted ");
        }
    }

    // ------------------------------------------------------------------ handlers

    private static HttpHandler capturing(AtomicReference<String> received) {
        return exchange -> {
            received.set(exchange.request().firstHeader(OBS_HEADER).orElse(null));
            exchange.respond(HttpStatus.OK);
        };
    }

    private static HttpHandler echo() {
        return exchange -> answer(exchange,
                List.of(new HttpHeader(OBS_HEADER, exchange.request().firstHeader(OBS_HEADER).orElse(""))));
    }

    /**
     * Offers every unwritable field behind a writable one, each in a response with a body of its own,
     * recording any that {@code respond} did not refuse, then answers with the writable field and the
     * echoed value.
     */
    private static HttpHandler refusing(List<HttpHeader> accepted, List<CountingRequestBody> bodies) {
        return exchange -> {
            for (HttpHeader field : UNWRITABLE) {
                CountingRequestBody body = CountingRequestBody.of(BODY);
                bodies.add(body);
                try {
                    exchange.respond(new HttpResponse(HttpStatus.OK, exchange.request().version(),
                            List.of(new HttpHeader("x-new", "0"), field), body));
                    accepted.add(field);
                    return;
                } catch (IllegalArgumentException _) {
                    // the refusal under test; the next attempt needs the exchange still unanswered
                }
            }
            answer(exchange, List.of(new HttpHeader("x-new", "1"),
                    new HttpHeader(OBS_HEADER, exchange.request().firstHeader(OBS_HEADER).orElse(""))));
        };
    }

    /** A refused response is not the engine's to send, so its body is released, and only once. */
    private static void assertReleasedOnce(List<CountingRequestBody> bodies, int expected) {
        assertThat(bodies).hasSize(expected).allSatisfy(body -> {
            assertThat(body.closeCalls()).as("close() calls on a refused response's body").isEqualTo(1);
            assertThat(body.isAlive()).as("a refused response's body is still held").isFalse();
        });
    }

    private static void answer(HttpExchange exchange, List<HttpHeader> headers) {
        exchange.respond(HttpResponse.noBody(HttpStatus.OK, exchange.request().version(), headers));
    }

    // ------------------------------------------------------------------ raw peers

    private record Server(HttpServerEngine engine, int port) implements AutoCloseable {
        @Override
        public void close() {
            engine.close();
        }
    }

    private Server start(HttpHandler handler) throws IOException {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        HttpServerEngine engine = createServerEngine(createProvider(), serverConfig(loopbackHost(), port));
        engine.setHandler(handler);
        engine.start();
        return new Server(engine, port);
    }

    /** Sends one GET carrying {@code value} and returns the whole response, one char per octet. */
    private String http1Exchange(int port, byte[] value) throws IOException {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.writeBytes(("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" + OBS_HEADER + ": ")
                .getBytes(StandardCharsets.US_ASCII));
        request.writeBytes(value);
        request.writeBytes("\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        try (Socket socket = new Socket(loopbackHost(), port)) {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.getOutputStream().write(request.toByteArray());
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    /** The value of the {@code x-obs} field of an HTTP/1.1 message, without the whitespace around it. */
    private static String http1Value(String message) {
        for (String line : message.split("\r\n")) {
            if (line.regionMatches(true, 0, OBS_HEADER + ":", 0, OBS_HEADER.length() + 1)) {
                int start = OBS_HEADER.length() + 1;
                while (start < line.length() && line.charAt(start) == ' ') {
                    start++;
                }
                return line.substring(start);
            }
        }
        return null;
    }

    private static void answerOnce(ServerSocket listener, AtomicReference<String> request) {
        try (Socket socket = listener.accept()) {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            request.set(readHead(socket.getInputStream()));
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n" + OBS_HEADER + ": ")
                    .getBytes(StandardCharsets.US_ASCII));
            out.write(OBS_OCTETS);
            out.write("\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException _) {
            // The case fails on the missing response or request; nothing to add from this thread.
        }
    }

    /** Answers the first connection that carries any octet, recording what it carried. */
    private static void answerFirstRequest(ServerSocket listener, AtomicReference<String> head) {
        while (head.get() == null) {
            try (Socket socket = listener.accept()) {
                socket.setSoTimeout(SOCKET_TIMEOUT_MS);
                String received = readHead(socket.getInputStream());
                if (!received.isEmpty()) {
                    head.set(received);
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
            } catch (IOException _) {
                return; // The case fails on the missing response or request.
            }
        }
    }

    /** Reads up to the blank line that ends a message head, or to the end of the stream. */
    private static String readHead(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            int next = in.read();
            if (next < 0) {
                break;
            }
            head.append((char) next);
        }
        return head.toString();
    }

    /** A cleartext HTTP/2 client with prior knowledge that writes literal, uncoded field blocks. */
    private static final class H2Client implements AutoCloseable {

        private final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;
        private final HpackFieldReader reader = new HpackFieldReader();

        private H2Client(String host, int port) throws IOException {
            socket = new Socket(host, port);
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            in = new DataInputStream(socket.getInputStream());
            out = socket.getOutputStream();
            out.write(CLIENT_PREFACE);
            writeFrame(TYPE_SETTINGS, 0, 0, new byte[0]);
        }

        /** Sends one GET carrying {@code value} on the stream and returns the response's fields. */
        private List<HpackFieldReader.Field> get(int streamId, byte[] value) throws IOException {
            ByteArrayOutputStream block = new ByteArrayOutputStream();
            block.write(0x82); // :method GET
            block.write(0x86); // :scheme http
            block.write(0x84); // :path /
            block.write(0x01); // :authority, literal without indexing
            writeString(block, "localhost".getBytes(StandardCharsets.US_ASCII));
            block.write(0x00); // literal without indexing, literal name
            writeString(block, OBS_HEADER.getBytes(StandardCharsets.US_ASCII));
            writeString(block, value);
            writeFrame(TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM_OR_ACK, streamId, block.toByteArray());
            return response(streamId);
        }

        private List<HpackFieldReader.Field> response(int streamId) throws IOException {
            ByteArrayOutputStream block = new ByteArrayOutputStream();
            List<String> seen = new ArrayList<>();
            while (true) {
                int length = (in.readUnsignedByte() << 16) | in.readUnsignedShort();
                int type = in.readUnsignedByte();
                int flags = in.readUnsignedByte();
                int stream = in.readInt() & 0x7FFF_FFFF;
                byte[] payload = in.readNBytes(length);
                seen.add(type + "@" + stream);
                if (type == TYPE_SETTINGS && (flags & FLAG_END_STREAM_OR_ACK) == 0) {
                    writeFrame(TYPE_SETTINGS, FLAG_END_STREAM_OR_ACK, 0, new byte[0]);
                }
                assertThat(type == TYPE_GOAWAY || type == TYPE_RST_STREAM && stream == streamId)
                        .as("the request on stream %d is answered; frames read: %s", streamId, seen)
                        .isFalse();
                if (stream == streamId && (type == TYPE_HEADERS || type == TYPE_CONTINUATION)) {
                    block.writeBytes(payload);
                    if ((flags & FLAG_END_HEADERS) != 0) {
                        return reader.decode(block.toByteArray());
                    }
                }
            }
        }

        /** An uncoded string literal shorter than the 7-bit prefix holds. */
        private static void writeString(ByteArrayOutputStream block, byte[] octets) {
            block.write(octets.length);
            block.writeBytes(octets);
        }

        private void writeFrame(int type, int flags, int streamId, byte[] payload) throws IOException {
            ByteArrayOutputStream frame = new ByteArrayOutputStream(FRAME_HEADER_BYTES + payload.length);
            frame.write(payload.length >>> 16);
            frame.write(payload.length >>> 8);
            frame.write(payload.length);
            frame.write(type);
            frame.write(flags);
            frame.write(streamId >>> 24);
            frame.write(streamId >>> 16);
            frame.write(streamId >>> 8);
            frame.write(streamId);
            frame.writeBytes(payload);
            out.write(frame.toByteArray());
            out.flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
