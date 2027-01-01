/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.core.http.http2.Http2FrameType;
import eu.exeris.kernel.spi.exceptions.http.StreamClosedException;
import eu.exeris.kernel.spi.exceptions.transport.TransportStreamClosedException;
import eu.exeris.kernel.spi.http.HttpExchange;
import eu.exeris.kernel.spi.http.HttpHandler;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpResponseBodyEncoderRegistry;
import eu.exeris.kernel.spi.http.HttpStatus;
import eu.exeris.kernel.spi.http.HttpStreamHandler;
import eu.exeris.kernel.spi.http.StreamEvent;
import eu.exeris.kernel.spi.http.StreamMatch;
import eu.exeris.kernel.spi.http.StreamRouteResolver;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportStream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Community: an exception from a handler is logged and recorded")
class CommunityHttpHandlerFailureTest {

    private static final String EVENT_NAME = "eu.exeris.kernel.http.HandlerFailure";
    private static final String TARGET = "/orders/7?token=query-secret";
    private static final String HEADER_SECRET = "header-secret";

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());

    @TempDir
    /* default */ Path recordingDir;

    private record Observed(List<LogRecord> logs, List<RecordedEvent> events, byte[] written) {
    }

    @AfterAll
    static void closeAllocator() {
        ALLOCATOR.close();
    }

    @Test
    void http11FailureIsAnsweredWithAnEmpty500AndReportedOnce() throws IOException {
        IllegalStateException failure = new IllegalStateException("x");

        Observed observed = observe(http1Request(), exchange -> {
            throw failure;
        });

        assertThat(new String(observed.written(), StandardCharsets.US_ASCII))
                .startsWith("HTTP/1.1 500 ")
                .contains("Content-Length: 0")
                .endsWith("\r\n\r\n");
        assertReported(observed, failure, "HTTP_1_1", false);
    }

    @Test
    void http11FailureAfterTheResponseIsStillReported() throws IOException {
        IllegalStateException failure = new IllegalStateException("after respond");

        Observed observed = observe(http1Request(), exchange -> {
            exchange.respond(HttpStatus.OK);
            throw failure;
        });

        assertThat(new String(observed.written(), StandardCharsets.US_ASCII))
                .startsWith("HTTP/1.1 200 ")
                .containsOnlyOnce("HTTP/1.1 ");
        assertReported(observed, failure, "HTTP_1_1", true);
    }

    @Test
    void http2FailureIsAnsweredWithAnEmpty500AndReportedOnce() throws IOException {
        IllegalStateException failure = new IllegalStateException("x");

        Observed observed = observe(http2Request(), exchange -> {
            throw failure;
        });

        // ":status 500" is entry 14 of the HPACK static table; flag 0x1 is END_STREAM, so no body follows.
        byte[] head = responseHeadersFrame(observed.written());
        assertThat(head[4] & 0x1).isEqualTo(1);
        assertThat(head[9]).isEqualTo((byte) 0x8E);
        assertReported(observed, failure, "HTTP_2", false);
    }

    @Test
    void http2FailureAfterTheResponseIsStillReported() throws IOException {
        IllegalStateException failure = new IllegalStateException("after respond");

        Observed observed = observe(http2Request(), exchange -> {
            exchange.respond(HttpStatus.OK);
            throw failure;
        });

        // ":status 200" is entry 8 of the HPACK static table.
        assertThat(responseHeadersFrame(observed.written())[9]).isEqualTo((byte) 0x88);
        assertReported(observed, failure, "HTTP_2", true);
    }

    @Test
    void peerGoneAfterTheResponseIsRecordedButNotLogged() throws IOException {
        Observed observed = observe(http1Request(), exchange -> {
            exchange.respond(HttpStatus.OK);
            throw TransportStreamClosedException.peerClosed();
        });

        assertThat(observed.logs()).isEmpty();
        assertThat(observed.events()).hasSize(1);
    }

    private static void assertReported(Observed observed, Throwable failure, String protocol,
                                       boolean alreadyResponded) {
        assertThat(observed.logs()).hasSize(1);
        LogRecord logged = observed.logs().getFirst();
        assertThat(logged.getThrown()).isSameAs(failure);
        assertThat(logged.getMessage())
                .isEqualTo("Community HTTP request handler failed: GET /orders/7");

        assertThat(observed.events()).hasSize(1);
        RecordedEvent event = observed.events().getFirst();
        assertThat(event.getString("method")).isEqualTo("GET");
        assertThat(event.getString("path")).isEqualTo("/orders/7");
        assertThat(event.getString("protocol")).isEqualTo(protocol);
        assertThat(event.getString("exceptionClass")).isEqualTo(IllegalStateException.class.getName());
        assertThat(event.getBoolean("alreadyResponded")).isEqualTo(alreadyResponded);
        assertThat(event.toString()).doesNotContain("query-secret", HEADER_SECRET);
    }

    @Test
    void controlCharactersInAnHttp2PathDoNotReachTheLogRecord() throws IOException {
        String path = "/orders/7\r\nforged entry\u0000\u007f?token=query-secret";

        byte[] request = Http2Frames.concat(
                Http2Frames.PREFACE,
                Http2Frames.emptySettings(),
                Http2Frames.headers(1, Http2Frames.hostileRequestBlock(path), true));

        Observed observed = observe(request, exchange -> {
            throw new IllegalStateException("x");
        });

        assertThat(observed.logs()).hasSize(1);
        assertThat(observed.logs().getFirst().getMessage())
                .isEqualTo("Community HTTP request handler failed: GET /orders/7??forged entry??");
        assertThat(observed.events()).hasSize(1);
        assertThat(observed.events().getFirst().getString("path")).isEqualTo("/orders/7??forged entry??");
    }

    @Test
    void http11StreamHandlerFailureIsReportedOnceWithItsRoute() throws IOException {
        IllegalStateException failure = new IllegalStateException("stream defect");

        Observed observed = observe(http1Request(), streaming(exchange -> {
            exchange.emit(StreamEvent.of("before the failure"));
            throw failure;
        }));

        assertThat(new String(observed.written(), StandardCharsets.US_ASCII)).startsWith("HTTP/1.1 200 ");
        assertReported(observed, failure, "HTTP_1_1", true);
    }

    @Test
    void http2StreamHandlerFailureIsReportedOnceWithItsRoute() throws IOException {
        IllegalStateException failure = new IllegalStateException("stream defect");

        Observed observed = observeHttp2Stream(exchange -> {
            exchange.emit(StreamEvent.of("before the failure"));
            throw failure;
        });

        assertReported(observed, failure, "HTTP_2", true);
    }

    @Test
    void aClosedSignalFromSomethingElseThanTheOpenStreamIsAStreamHandlerFailure() throws IOException {
        TransportStreamClosedException upstream = TransportStreamClosedException.peerClosed();

        Observed observed = observe(http1Request(), streaming(exchange -> {
            throw upstream;
        }));

        assertThat(observed.logs()).hasSize(1);
        assertThat(observed.logs().getFirst().getThrown()).isSameAs(upstream);
        assertThat(observed.events()).hasSize(1);
    }

    @Test
    void aStreamClientThatDisconnectedIsNotReported() throws IOException {
        Observed observed = observe(http1Request(), true, streaming(exchange ->
                exchange.emit(StreamEvent.of("to a peer that is gone"))));

        assertThat(observed.logs()).isEmpty();
        assertThat(observed.events()).isEmpty();
    }

    @Test
    void aDisconnectTheStreamHandlerWrappedIsNotReported() throws IOException {
        Observed observed = observe(http1Request(), true, streaming(exchange -> {
            try {
                exchange.emit(StreamEvent.of("to a peer that is gone"));
            } catch (StreamClosedException gone) {
                throw new IllegalStateException("producer stopped", gone);
            }
        }));

        assertThat(observed.logs()).isEmpty();
        assertThat(observed.events()).isEmpty();
    }

    /** A root handler whose every route is a stream served by {@code stream}. */
    private static HttpHandler streaming(HttpStreamHandler stream) {
        class Streaming implements HttpHandler, StreamRouteResolver {
            @Override
            public void handle(HttpExchange exchange) {
                throw new AssertionError("a stream route was dispatched respond-once");
            }

            @Override
            public StreamMatch resolveStream(HttpMethod method, String path) {
                return StreamMatch.exact(stream);
            }
        }
        return new Streaming();
    }

    private static byte[] http1Request() {
        return ("GET " + TARGET + " HTTP/1.1\r\nHost: localhost\r\nX-Api-Key: " + HEADER_SECRET
                + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] http2Request() {
        return Http2Frames.concat(
                Http2Frames.PREFACE,
                Http2Frames.emptySettings(),
                Http2Frames.headers(1, Http2Frames.requestBlock(ALLOCATOR, "GET", TARGET), true));
    }

    /** The first HEADERS frame written, nine-byte frame header included. */
    private static byte[] responseHeadersFrame(byte[] written) {
        int offset = 0;
        while (offset + 9 <= written.length) {
            int length = ((written[offset] & 0xFF) << 16)
                    | ((written[offset + 1] & 0xFF) << 8)
                    | (written[offset + 2] & 0xFF);
            if (written[offset + 3] == 0x1) {
                return Arrays.copyOfRange(written, offset, offset + 9 + length);
            }
            offset += 9 + length;
        }
        throw new AssertionError("no HEADERS frame was written");
    }

    private Observed observe(byte[] inbound, HttpHandler handler) throws IOException {
        return observe(inbound, false, handler);
    }

    private Observed observe(byte[] inbound, boolean peerGoneOnQueuedWrite, HttpHandler handler)
            throws IOException {
        ScriptedStream stream = new ScriptedStream(inbound, peerGoneOnQueuedWrite);
        Captured captured = capture(() -> new CommunityHttpRequestProcessor(
                ALLOCATOR, HttpResponseBodyEncoderRegistry.empty()).process(stream, handler));
        return new Observed(captured.logs(), captured.events(), stream.written());
    }

    /**
     * Opens a stream over HTTP/2 and keeps the connection open until the stream is reset, so the
     * handler runs on a live stream.
     */
    private Observed observeHttp2Stream(HttpStreamHandler handler) throws IOException {
        Http2ScriptedTransport transport = new Http2ScriptedTransport();
        transport.feed(http2Request());
        Captured captured = capture(() -> {
            Thread connection = Thread.ofVirtual().start(() -> new CommunityHttpRequestProcessor(
                    ALLOCATOR, HttpResponseBodyEncoderRegistry.empty()).process(transport, streaming(handler)));
            try {
                transport.awaitFrame(frame -> frame.type() == Http2FrameType.RST_STREAM.code(),
                        Duration.ofSeconds(10));
            } finally {
                transport.feedEof();
                join(connection);
            }
        });
        return new Observed(captured.logs(), captured.events(), new byte[0]);
    }

    private static void join(Thread thread) {
        try {
            assertThat(thread.join(Duration.ofSeconds(10))).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private record Captured(List<LogRecord> logs, List<RecordedEvent> events) {
    }

    /** Runs {@code exchange}, keeping what the HTTP package logged at WARNING or above, and the events. */
    private Captured capture(Runnable exchange) throws IOException {
        List<LogRecord> logs = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord logged) {
                if (logged.getLevel().intValue() >= Level.WARNING.intValue()) {
                    logs.add(logged);
                }
            }

            @Override
            public void flush() {
                // nothing is buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        Logger logger = Logger.getLogger(CommunityHttpHandlerFailures.class.getPackageName());
        boolean parentHandlers = logger.getUseParentHandlers();
        logger.addHandler(capture);
        logger.setUseParentHandlers(false);
        Path dump = recordingDir.resolve("handler-failure.jfr");
        try (Recording recording = new Recording()) {
            recording.enable(EVENT_NAME);
            recording.start();
            exchange.run();
            recording.stop();
            recording.dump(dump);
        } finally {
            logger.removeHandler(capture);
            logger.setUseParentHandlers(parentHandlers);
        }
        List<RecordedEvent> events = RecordingFile.readAllEvents(dump).stream()
                .filter(event -> EVENT_NAME.equals(event.getEventType().getName()))
                .toList();
        return new Captured(logs, events);
    }

    /** Delivers the scripted bytes, then end of stream, and keeps what is written. */
    private static final class ScriptedStream implements TransportStream {
        private final byte[] inbound;
        private final ByteArrayOutputStream writes = new ByteArrayOutputStream();
        private final boolean peerGoneOnQueuedWrite;
        private int readOffset;

        private ScriptedStream(byte[] inbound, boolean peerGoneOnQueuedWrite) {
            this.inbound = inbound;
            this.peerGoneOnQueuedWrite = peerGoneOnQueuedWrite;
        }

        @Override
        public int read(MemorySegment target, int maxBytes) {
            if (readOffset >= inbound.length) {
                return -1;
            }
            int count = Math.min(maxBytes, inbound.length - readOffset);
            MemorySegment.copy(MemorySegment.ofArray(inbound), ValueLayout.JAVA_BYTE, readOffset,
                    target, ValueLayout.JAVA_BYTE, 0, count);
            readOffset += count;
            return count;
        }

        @Override
        public void write(MemorySegment source, int length) {
            writes.writeBytes(source.asSlice(0, length).toArray(ValueLayout.JAVA_BYTE));
        }

        @Override
        public void queueWrite(LoanedBuffer buffer, int length) {
            if (peerGoneOnQueuedWrite) {
                // The buffer stays the caller's when a write is refused.
                throw TransportStreamClosedException.peerClosed();
            }
            try (buffer) {
                write(buffer.segment(), length);
            }
        }

        @Override
        public long streamId() {
            return 1L;
        }

        @Override
        public boolean isBidirectional() {
            return true;
        }

        @Override
        public boolean isClientInitiated() {
            return true;
        }

        @Override
        public TransportConnection connection() {
            throw new UnsupportedOperationException("no handler here asks for the peer");
        }

        @Override
        public boolean hasPendingData() {
            return false;
        }

        @Override
        public void close() {
            // what was written stays readable
        }

        private byte[] written() {
            return writes.toByteArray();
        }
    }
}
