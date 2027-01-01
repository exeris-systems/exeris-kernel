/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.core.http.http1.Http1ResponseEncoder;
import eu.exeris.kernel.core.transport.TransportScopes;
import eu.exeris.kernel.core.transport.scheduler.DrainCoordinator;
import eu.exeris.kernel.spi.http.HttpEncodedBody;
import eu.exeris.kernel.spi.http.HttpExchange;
import eu.exeris.kernel.spi.http.HttpHeader;
import eu.exeris.kernel.spi.http.HttpRequest;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpResponseBodyEncoder;
import eu.exeris.kernel.spi.http.HttpResponseBodyEncoderRegistry;
import eu.exeris.kernel.spi.http.HttpResponseEncodingContext;
import eu.exeris.kernel.spi.http.HttpTypedResponse;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.transport.TransportStream;

import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Community: the HTTP/1.1 {@link HttpExchange} — writes a response straight to the
 * {@link TransportStream} that carried the request, in one buffer per {@link #respond}, and decides
 * whether the connection survives the write.
 *
 * <p>{@link #respond(HttpResponse)} may be called exactly once per instance, enforced by an atomic
 * claim that {@link #isResponded()} exposes; a second call throws {@link IllegalStateException}
 * rather than writing a second time to a socket already told its response.
 *
 * <p>A response whose {@code Connection} header lists {@code close} ends the connection: the stream is
 * closed once the response is written, and {@link #endsConnection()} tells the request loop to read no
 * further request from it (RFC 9112 §9.6).
 *
 * <p>Keep-alive is resolved when the response is written, not when the request was parsed: a
 * connection with a graceful drain bound sees {@link #resolveKeepAlive()} answer {@code false} once
 * the drain starts, so the in-flight response — even one that arrived requesting keep-alive — tells
 * the peer to close instead of leaving it pooled against a connection that will never serve it again.
 */
final class CommunityHttpExchange implements HttpExchange {

    private static final int RESPONSE_HEADROOM_BYTES = 2048;

    private final HttpRequest request;
    private final TransportStream stream;
    private final MemoryAllocator allocator;
    private final boolean requestedKeepAlive;
    private final DrainCoordinator drainCoordinator;
    private final HttpResponseBodyEncoderRegistry encoderRegistry;
    private final boolean licenceMarker;
    private final AtomicBoolean responded = new AtomicBoolean(false);
    private volatile boolean connectionEnding;

    /* default */ CommunityHttpExchange(HttpRequest request,
                          TransportStream stream,
                          MemoryAllocator allocator,
                          boolean keepAlive,
                          HttpResponseBodyEncoderRegistry encoderRegistry) {
        this(request, stream, allocator, keepAlive, encoderRegistry, false);
    }

    /* default */ CommunityHttpExchange(HttpRequest request,
                          TransportStream stream,
                          MemoryAllocator allocator,
                          boolean keepAlive,
                          HttpResponseBodyEncoderRegistry encoderRegistry,
                          boolean licenceMarker) {
        this.licenceMarker = licenceMarker;
        this.request = Objects.requireNonNull(request, "request must not be null");
        this.stream = Objects.requireNonNull(stream, "stream must not be null");
        this.allocator = Objects.requireNonNull(allocator, "allocator must not be null");
        this.requestedKeepAlive = keepAlive;
        // Captured here, not read in respond(): this constructor runs on the stream's own Virtual
        // Thread where the scope is bound, while an application is free to complete its exchange
        // from elsewhere. An unbound slot (a carrier that drains without a coordinator, or a unit
        // test) leaves this null and the connection behaves exactly as the request asked.
        this.drainCoordinator = TransportScopes.DRAIN_COORDINATOR.isBound()
                ? TransportScopes.DRAIN_COORDINATOR.get()
                : null;
        this.encoderRegistry = Objects.requireNonNull(encoderRegistry, "encoderRegistry must not be null");
    }

    @Override
    public HttpRequest request() {
        return request;
    }

    // Read from the connection on each call rather than captured at construction: the connection
    // already holds the peer address as an immutable value, so the exchange adds no field for it.
    @Override
    public String remoteAddress() {
        return stream.connection().remoteAddress();
    }

    @Override
    public int remotePort() {
        return stream.connection().remotePort();
    }

    @Override
    public void respond(HttpResponse response) {
        Objects.requireNonNull(response, "response must not be null");
        claimResponse();
        CommunityHttpResponseFields.requireWritable(response, responded);
        respondInternalClaimed(response);
    }

    @Override
    public void respond(HttpTypedResponse typedResponse) {
        Objects.requireNonNull(typedResponse, "typedResponse must not be null");
        Object payload = typedResponse.payload();
        Class<?> payloadType = payload == null ? Void.class : payload.getClass();
        HttpResponseBodyEncoder encoder = encoderRegistry.resolve(payloadType);
        if (encoder == null) {
            throw new UnsupportedOperationException("No encoder registered for payload type: " + payloadType.getName());
        }
        HttpResponseEncodingContext context = new HttpResponseEncodingContext(request, allocator);
        HttpEncodedBody encoded = encoder.encode(typedResponse.payload(), context);
        List<HttpHeader> mergedHeaders =
                CommunityHttpResponseHeaders.merge(typedResponse.headers(), encoded.headers());
        try {
            respond(new HttpResponse(typedResponse.status(), request.version(), mergedHeaders, encoded.body()));
        } catch (IllegalStateException ex) {
            if (encoded.body() != null) {
                encoded.body().close();
            }
            throw ex;
        }
    }

    /* default */ boolean isResponded() {
        return responded.get();
    }

    /**
     * Whether the response given to this exchange is the last one on its connection.
     *
     * @return {@code true} once a response that closes the connection has been given; {@code false}
     *         before any response and after one that keeps it open
     */
    /* default */ boolean endsConnection() {
        return connectionEnding;
    }

    private void claimResponse() {
        if (!responded.compareAndSet(false, true)) {
            throw new IllegalStateException("respond() already called for this exchange");
        }
    }

    private void respondInternalClaimed(HttpResponse response) {
        LoanedBuffer responseBody = response.body();
        int bodyBytes = responseBody == null ? 0 : (int) responseBody.size();
        int bufferSize = RESPONSE_HEADROOM_BYTES + bodyBytes;
        // Resolved once, here: the header written below and the socket teardown after it must agree,
        // and the drain flag can flip between them.
        boolean keepAlive = resolveKeepAlive()
                && !CommunityHttpResponseHeaders.asksToClose(response.headers());
        connectionEnding = !keepAlive;

        try (LoanedBuffer bodyOwned = responseBody;
             LoanedBuffer outbound = allocator.allocateNetwork(bufferSize)) {
            long position = 0L;
            position = Http1ResponseEncoder.writeStatusLine(
                    outbound.segment(),
                    position,
                    response.status().code(),
                    response.status().reasonPhrase());
            position = CommunityHttpResponseHeaders.write(
                    outbound.segment(), response.headers(), bodyBytes, position, keepAlive, licenceMarker);

            if (bodyOwned != null && bodyBytes > 0) {
                MemorySegment.copy(bodyOwned.segment(), 0, outbound.segment(), position, bodyBytes);
                position += bodyBytes;
            }

            outbound.setSize(position);
            stream.write(outbound.segment(), (int) position);
        }
        if (!keepAlive) {
            stream.close();
        }
    }

    /**
     * Whether this response may keep the connection alive.
     *
     * <p>Asked <em>now</em>, not when the request was parsed. The request that most needs to tell its
     * peer to let go is the one already in flight when graceful shutdown began; answered at parse
     * time it always gets the pre-shutdown answer, so the peer keeps a pooled connection it will
     * never be asked about again and the next shutdown waits on it as idle.
     */
    private boolean resolveKeepAlive() {
        return requestedKeepAlive && (drainCoordinator == null || !drainCoordinator.isDraining());
    }
}
