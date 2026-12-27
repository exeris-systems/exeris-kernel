/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.transport.MapConfigProvider;
import eu.exeris.kernel.community.transport.TlsTestCertificate;
import eu.exeris.kernel.community.crypto.CommunityKernelCryptoProvider;
import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpExchange;
import eu.exeris.kernel.spi.http.HttpHandler;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpMode;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpServerEngine;
import eu.exeris.kernel.spi.http.HttpStatus;
import eu.exeris.kernel.spi.http.HttpVersion;
import eu.exeris.kernel.spi.http.StreamEvent;
import eu.exeris.kernel.spi.http.StreamMatch;
import eu.exeris.kernel.spi.http.StreamRouteResolver;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Graceful shutdown over HTTP/2 waits for open streams, not for connections: a connection with no open
 * stream is sent GOAWAY and released, after at most the quiet second if its peer ignores the GOAWAY, and
 * one with a request or a stream in flight holds the drain.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@DisplayName("Community HTTP/2: graceful drain")
class CommunityHttp2DrainIntegrationTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    private static final long ACCEPTABLE_SHUTDOWN_SECONDS = 15L;
    private static final long HELD_OBSERVATION_MILLIS = 500L;
    private static final int LARGE_BODY_BYTES = 8 * 1024 * 1024;
    /** Under the second a lingering close waits for a peer that says nothing. */
    private static final long PROMPT_MILLIS = 900L;
    /** The quiet second, with room for the rest of the stop on a loaded machine. */
    private static final long IGNORED_GOAWAY_STOP_MILLIS = 5_000L;

    /** More than the peer's receive buffer holds, and no more than the server's send buffer takes. */
    private static final int BUFFERED_BODY_BYTES = 256 * 1024;
    /** Longer than the bounds that apply to an empty send buffer, several times over. */
    private static final long READER_PAUSE_MILLIS = 6_000L;

    @TempDir
    /* default */ static Path tlsMaterialDir;

    private SSLContext clientTrust;

    @AfterAll
    static void closeAllocator() {
        ALLOCATOR.close();
    }

    @Test
    @DisplayName("an idle prior-knowledge connection that ignores GOAWAY holds stop() for at most the quiet second")
    void idlePriorKnowledgeConnectionIsReleased() {
        assertIdleConnectionReleased(Http2TestClient.Start.PRIOR_KNOWLEDGE, 1);
    }

    @Test
    @DisplayName("an idle h2c-upgraded connection that ignores GOAWAY holds stop() for at most the quiet second")
    void idleUpgradedConnectionIsReleased() {
        assertIdleConnectionReleased(Http2TestClient.Start.H2C_UPGRADE, 3);
    }

    @Test
    @DisplayName("after its stream ends, a connection that ignores GOAWAY holds stop() for at most the quiet second")
    void connectionWithAFinishedStreamIsReleased() {
        Routes routes = new Routes();
        routes.release.countDown();
        Started server = startServer(routes);
        try (Http2TestClient client = Http2TestClient.connectPlain(
                server.port(), "/stream", 65_535, Http2TestClient.Start.PRIOR_KNOWLEDGE)) {
            assertThat(client.awaitEndOfStream()).isTrue();

            assertClosesPromptly(server.engine());
            assertThat(client.awaitGoAway()).isEqualTo(1);
        } finally {
            server.engine().close();
        }
    }

    @Test
    @DisplayName("an open stream holds the drain, and its end releases it")
    void openStreamHoldsShutdown() {
        Routes routes = new Routes();
        Started server = startServer(routes);
        Thread stopper = null;
        try (Http2TestClient client = Http2TestClient.connectPlain(
                server.port(), "/stream", 65_535, Http2TestClient.Start.PRIOR_KNOWLEDGE)) {
            assertThat(client.awaitEvents(1)).hasSize(1);

            stopper = Thread.ofPlatform().start(server.engine()::close);
            join(stopper, HELD_OBSERVATION_MILLIS);
            assertThat(stopper.isAlive()).as("the drain waits for the open stream").isTrue();
            assertThat(client.goAwayReceived()).as("no GOAWAY while a stream is open").isFalse();

            routes.release.countDown();
            assertThat(client.awaitEndOfStream()).isTrue();
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
            assertThat(client.awaitGoAway()).isEqualTo(1);
        } finally {
            routes.release.countDown();
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    @Test
    @DisplayName("a request in flight holds the drain until it is answered")
    void inFlightRequestHoldsShutdown() {
        Routes routes = new Routes();
        Started server = startServer(routes);
        Thread stopper = null;
        try (Http2TestClient client = Http2TestClient.connectPlain(
                server.port(), "/held", 65_535, Http2TestClient.Start.PRIOR_KNOWLEDGE)) {
            assertThat(await(routes.entered)).isTrue();

            stopper = Thread.ofPlatform().start(server.engine()::close);
            join(stopper, HELD_OBSERVATION_MILLIS);
            assertThat(stopper.isAlive()).as("the drain waits for the request").isTrue();

            routes.release.countDown();
            assertThat(client.awaitHead()).isNotNull();
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
            assertThat(client.awaitGoAway()).isEqualTo(1);
        } finally {
            routes.release.countDown();
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    @Test
    @DisplayName("a slow reader with a large window receives the whole body across close()")
    void slowReaderReceivesTheWholeBody() {
        Routes routes = new Routes();
        Started server = startServer(routes);
        Thread stopper = null;
        try (Http2TestClient client = Http2TestClient.connectSlowReader(server.port(), "/large")) {
            assertThat(await(routes.responded)).isTrue();

            stopper = Thread.ofPlatform().start(server.engine()::close);
            join(stopper, HELD_OBSERVATION_MILLIS);
            client.startReading();

            assertThat(client.awaitEndOfStream()).as("END_STREAM after %s bytes", client.bodyBytes()).isTrue();
            assertThat(client.bodyBytes()).isEqualTo(LARGE_BODY_BYTES);
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
        } finally {
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    @Test
    @DisplayName("a reader that pauses with the response unacknowledged still receives all of it and END_STREAM")
    void pausedReaderReceivesTheWholeBody() {
        Routes routes = new Routes();
        Started server = startServer(routes);
        Thread stopper = null;
        try (Http2TestClient client = Http2TestClient.connectSlowReader(server.port(), "/buffered")) {
            assertThat(await(routes.responded)).isTrue();

            stopper = Thread.ofPlatform().start(server.engine()::close);
            pause(READER_PAUSE_MILLIS);
            client.startReadingAndReturningCredit();

            assertThat(client.awaitEndOfStream()).as("END_STREAM after %s bytes", client.bodyBytes()).isTrue();
            assertThat(client.bodyBytes()).isEqualTo(BUFFERED_BODY_BYTES);
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
        } finally {
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    @Test
    @DisplayName("a slow reader that returns credit while it reads receives the whole body")
    void slowReaderReturningCreditReceivesTheWholeBody() {
        assertSlowReaderGetsEverything(startServer(new Routes()), false);
    }

    @Test
    @DisplayName("over TLS, a slow reader that returns credit while it reads receives the whole body")
    void slowTlsReaderReturningCreditReceivesTheWholeBody() throws Exception {
        CommunityKernelCryptoProvider crypto = new CommunityKernelCryptoProvider();
        TlsTestCertificate certificate = TlsTestCertificate.generateInto(tlsMaterialDir);
        clientTrust = Http2TestClient.trusting(certificate.certificate());
        MapConfigProvider kernelConfig = new MapConfigProvider(
                Map.of("transport.certPath", certificate.certificate().toString(),
                        "transport.keyPath", certificate.privateKey().toString()),
                Map.of());
        assertSlowReaderGetsEverything(startServer(new Routes(), ScopedValue
                .where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR)
                .where(KernelProviders.CRYPTO_PROVIDER, crypto)
                .where(KernelProviders.CURRENT_CONFIG, kernelConfig)), true);
    }

    @Test
    @DisplayName("an idle connection whose peer closes on EOF is released without waiting out the quiet bound")
    void idleConnectionWithAClosingPeerIsReleasedAtOnce() {
        Started server = startServer(new Routes());
        try (Http2TestClient client = Http2TestClient.connectPlain(
                server.port(), "/ping", 65_535, Http2TestClient.Start.PRIOR_KNOWLEDGE)) {
            client.closeWhenConnectionEnds();
            assertThat(client.awaitHead()).isNotNull();

            long startNanos = System.nanoTime();
            server.engine().close();

            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos))
                    .isLessThan(PROMPT_MILLIS);
        } finally {
            server.engine().close();
        }
    }

    @Test
    @DisplayName("a stream opened after the drain GOAWAY is not served and ends the connection")
    void headersAfterTheDrainGoAwayAreNotServed() {
        Routes routes = new Routes();
        Started server = startServer(routes);
        Thread stopper = null;
        try (Http2TestClient idle = Http2TestClient.connectPlain(
                     server.port(), "/ping", 65_535, Http2TestClient.Start.PRIOR_KNOWLEDGE);
             Http2TestClient holder = Http2TestClient.connectPlain(
                     server.port(), "/held", 65_535, Http2TestClient.Start.PRIOR_KNOWLEDGE)) {
            assertThat(idle.awaitHead()).isNotNull();
            assertThat(await(routes.entered)).isTrue();

            stopper = Thread.ofPlatform().start(server.engine()::close);
            assertThat(idle.awaitGoAway()).isEqualTo(1);
            idle.sendRequest(3, "/ping");

            assertThat(idle.awaitConnectionEnd()).isTrue();
            assertThat(idle.headCount()).as("only the request before the GOAWAY is answered").isEqualTo(1);
            assertThat(routes.pings.get()).isEqualTo(1);
            assertThat(stopper.isAlive()).as("the other connection still holds the drain").isTrue();

            routes.release.countDown();
            assertThat(holder.awaitHead()).isNotNull();
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
        } finally {
            routes.release.countDown();
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    @Test
    @DisplayName("a preface after an HTTP/1.1 request leaves the connection busy while it serves")
    void prefaceAfterHttp1RequestHoldsShutdown() throws IOException {
        Routes routes = new Routes();
        Started server = startServer(routes);
        Thread stopper = null;
        try (Socket client = new Socket("127.0.0.1", server.port())) {
            client.setSoTimeout((int) TimeUnit.SECONDS.toMillis(30L));
            OutputStream out = client.getOutputStream();
            out.write("GET /ping HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = client.getInputStream();
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) {
                int next = in.read();
                assertThat(next).isNotNegative();
                head.append((char) next);
            }
            // One write, so the frame loop finds the request already buffered and serves it unread.
            out.write(Http2TestClient.prefaceAndRequest("/held"));
            out.flush();
            assertThat(await(routes.entered)).isTrue();

            stopper = Thread.ofPlatform().start(server.engine()::close);
            join(stopper, HELD_OBSERVATION_MILLIS);
            assertThat(stopper.isAlive()).as("the drain waits for the request").isTrue();

            routes.release.countDown();
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
        } finally {
            routes.release.countDown();
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    private void assertSlowReaderGetsEverything(Started server, boolean tls) {
        Thread stopper = null;
        try (Http2TestClient client = tls
                ? Http2TestClient.connectSlowReaderTls(server.port(), clientTrust, "/large")
                : Http2TestClient.connectSlowReader(server.port(), "/large")) {
            assertThat(await(server.routes().responded)).isTrue();

            stopper = Thread.ofPlatform().start(server.engine()::close);
            join(stopper, HELD_OBSERVATION_MILLIS);
            client.startReadingAndReturningCredit();

            assertThat(client.awaitEndOfStream()).as("END_STREAM after %s bytes", client.bodyBytes()).isTrue();
            assertThat(client.bodyBytes()).isEqualTo(LARGE_BODY_BYTES);
            join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            assertThat(stopper.isAlive()).isFalse();
        } finally {
            if (stopper != null) {
                join(stopper, TimeUnit.SECONDS.toMillis(ACCEPTABLE_SHUTDOWN_SECONDS));
            }
            server.engine().close();
        }
    }

    private static void assertIdleConnectionReleased(Http2TestClient.Start start, int lastStreamId) {
        Started server = startServer(new Routes());
        try (Http2TestClient client = Http2TestClient.connectPlain(server.port(), "/ping", 65_535, start)) {
            assertThat(client.awaitHead()).isNotNull();

            assertClosesPromptly(server.engine());
            assertThat(client.awaitGoAway()).isEqualTo(lastStreamId);
        } finally {
            server.engine().close();
        }
    }

    private static void assertClosesPromptly(HttpServerEngine engine) {
        long startNanos = System.nanoTime();
        engine.close();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos))
                .isLessThan(IGNORED_GOAWAY_STOP_MILLIS);
    }

    private static void pause(long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = deadline - System.nanoTime(); left > 0; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }

    private static void join(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while joining", e);
        }
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(30L, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Started startServer(Routes routes) {
        return startServer(routes, ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR));
    }

    private static Started startServer(Routes routes, ScopedValue.Carrier scope) {
        int port = freePort();
        HttpConfig config = new HttpConfig(
                HttpMode.SERVER, "127.0.0.1", port,
                HttpConfig.DEFAULT_MAX_CONNECTIONS, HttpConfig.DEFAULT_IDLE_TIMEOUT_MS,
                HttpConfig.DEFAULT_MAX_HEADER_COUNT, HttpConfig.DEFAULT_MAX_HEADER_SIZE,
                HttpConfig.DEFAULT_MAX_REQUEST_BODY_BYTES, true, HttpVersion.HTTP_2);
        HttpServerEngine[] holder = new HttpServerEngine[1];
        scope.run(() -> holder[0] = new CommunityHttpProvider().createServerEngine(config));
        holder[0].setHandler(routes);
        holder[0].start();
        return new Started(holder[0], port, routes);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to allocate free TCP port", ex);
        }
    }

    private record Started(HttpServerEngine engine, int port, Routes routes) {
    }

    /**
     * {@code /stream} emits one event and closes on {@code release}; {@code /held} is answered on
     * {@code release}; {@code /large} and {@code /buffered} are answered at once with a body; every other
     * path is answered at once without one.
     */
    private static final class Routes implements HttpHandler, StreamRouteResolver {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch responded = new CountDownLatch(1);
        private final AtomicInteger pings = new AtomicInteger();

        @Override
        public void handle(HttpExchange exchange) {
            if ("/held".equals(exchange.request().path())) {
                entered.countDown();
                await(release);
            }
            if ("/ping".equals(exchange.request().path())) {
                pings.incrementAndGet();
            }
            int bodyBytes = switch (exchange.request().path()) {
                case "/large" -> LARGE_BODY_BYTES;
                case "/buffered" -> BUFFERED_BODY_BYTES;
                default -> 0;
            };
            if (bodyBytes > 0) {
                LoanedBuffer body = ALLOCATOR.allocateNetwork(bodyBytes);
                body.segment().asSlice(0, bodyBytes).fill((byte) 'x');
                body.setSize(bodyBytes);
                exchange.respond(new HttpResponse(HttpStatus.OK, exchange.request().version(), List.of(), body));
                responded.countDown();
                return;
            }
            exchange.respond(HttpResponse.noBody(HttpStatus.OK, exchange.request().version()));
        }

        @Override
        public StreamMatch resolveStream(HttpMethod method, String path) {
            if (!"/stream".equals(path)) {
                return null;
            }
            return StreamMatch.exact(exchange -> {
                exchange.emit(StreamEvent.of("tick", "0"));
                await(release);
                exchange.close();
            });
        }
    }
}
