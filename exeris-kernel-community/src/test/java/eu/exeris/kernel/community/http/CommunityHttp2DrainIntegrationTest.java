/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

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
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Graceful shutdown over HTTP/2 waits for open streams, not for connections: a connection with no open
 * stream is sent GOAWAY and released, and one with a request or a stream in flight holds the drain.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@DisplayName("Community HTTP/2: graceful drain")
class CommunityHttp2DrainIntegrationTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    private static final long ACCEPTABLE_SHUTDOWN_SECONDS = 15L;
    private static final long HELD_OBSERVATION_MILLIS = 500L;

    @AfterAll
    static void closeAllocator() {
        ALLOCATOR.close();
    }

    @Test
    @DisplayName("an idle prior-knowledge connection is told GOAWAY and does not hold stop()")
    void idlePriorKnowledgeConnectionIsReleased() {
        assertIdleConnectionReleased(Http2TestClient.Start.PRIOR_KNOWLEDGE, 1);
    }

    @Test
    @DisplayName("an idle connection reached by h2c upgrade is told GOAWAY and does not hold stop()")
    void idleUpgradedConnectionIsReleased() {
        assertIdleConnectionReleased(Http2TestClient.Start.H2C_UPGRADE, 3);
    }

    @Test
    @DisplayName("a connection whose stream has ended does not hold stop()")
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
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos))
                .isLessThan(ACCEPTABLE_SHUTDOWN_SECONDS);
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
        int port = freePort();
        HttpConfig config = new HttpConfig(
                HttpMode.SERVER, "127.0.0.1", port,
                HttpConfig.DEFAULT_MAX_CONNECTIONS, HttpConfig.DEFAULT_IDLE_TIMEOUT_MS,
                HttpConfig.DEFAULT_MAX_HEADER_COUNT, HttpConfig.DEFAULT_MAX_HEADER_SIZE,
                HttpConfig.DEFAULT_MAX_REQUEST_BODY_BYTES, true, HttpVersion.HTTP_2);
        HttpServerEngine[] holder = new HttpServerEngine[1];
        ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, ALLOCATOR)
                .run(() -> holder[0] = new CommunityHttpProvider().createServerEngine(config));
        holder[0].setHandler(routes);
        holder[0].start();
        return new Started(holder[0], port);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to allocate free TCP port", ex);
        }
    }

    private record Started(HttpServerEngine engine, int port) {
    }

    /**
     * {@code /stream} emits one event and closes on {@code release}; {@code /held} is answered on
     * {@code release}; every other path is answered at once.
     */
    private static final class Routes implements HttpHandler, StreamRouteResolver {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void handle(HttpExchange exchange) {
            if ("/held".equals(exchange.request().path())) {
                entered.countDown();
                await(release);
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
