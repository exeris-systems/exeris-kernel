/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.http.Http2ConnectionWriter.SendOutcome;
import eu.exeris.kernel.community.http.Http2ScriptedTransport.Frame;
import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.core.http.hpack.HpackDecoder;
import eu.exeris.kernel.core.http.hpack.HpackDynamicTable;
import eu.exeris.kernel.core.http.http2.Http2ErrorCode;
import eu.exeris.kernel.core.http.http2.Http2FlowController;
import eu.exeris.kernel.core.http.http2.Http2FrameType;
import eu.exeris.kernel.core.http.sse.SseEventEncoder;
import eu.exeris.kernel.spi.http.HttpHeader;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpStatus;
import eu.exeris.kernel.spi.http.HttpVersion;
import eu.exeris.kernel.spi.http.StreamEvent;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The writer's flow-control and ordering contract, driven directly: a "sender" is a test virtual
 * thread calling {@code sendBody}, and every interleaving of a window change, a reset or a
 * connection end with a sender about to park is forced through the writer's test seams, not through
 * timing.
 */
@DisplayName("Http2ConnectionWriter: flow control and one writer per connection")
class Http2ConnectionWriterTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
    private static final Duration BOUND = Duration.ofSeconds(10);
    private static final int DATA = Http2FrameType.DATA.code();
    private static final int RST_STREAM = Http2FrameType.RST_STREAM.code();
    private static final int PING = Http2FrameType.PING.code();
    private static final int HEADERS = Http2FrameType.HEADERS.code();
    private static final int PING_FRAME_BYTES = 17;

    private Http2ScriptedTransport transport;
    private LeakTrackingAllocator allocator;
    private Http2ConnectionWriter writer;
    private final Semaphore parks = new Semaphore(0);
    private final List<Sender> senders = new ArrayList<>();

    @AfterAll
    @SuppressWarnings("unused")
    static void closeAllocator() {
        ALLOCATOR.close();
    }

    @BeforeEach
    void newWriter() {
        transport = new Http2ScriptedTransport();
        allocator = new LeakTrackingAllocator(ALLOCATOR);
        writer = Http2ConnectionWriter.create(transport, allocator, 100, 64 * 1024);
        writer.beforeParkForTest(parks::release);
    }

    @AfterEach
    void releaseStragglers() {
        for (Sender sender : senders) {
            sender.thread.interrupt();
        }
        closeBodies();
    }

    private void closeBodies() {
        senders.forEach(Sender::closeBody);
    }

    // ------------------------------------------------------------------ the park handshake

    @Test
    @DisplayName("a window update applied between the credit check and the park is not lost")
    void windowUpdateBetweenCheckAndParkIsNotLost() {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream stream = writer.register(1, 0);
        writer.beforeParkForTest(() -> writer.applyStreamWindowUpdate(1, 10));

        Sender sender = sender(stream, body(10), 10).start();

        assertThat(sender.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(dataBytes(1)).isEqualTo(10);
    }

    @Test
    @DisplayName("a parked sender resumes on a stream window update")
    void parkedSenderResumesOnStreamWindowUpdate() throws Exception {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream stream = writer.register(1, 0);
        Sender sender = sender(stream, body(10), 10).start();
        awaitParks(1);

        writer.applyStreamWindowUpdate(1, 10);

        assertThat(sender.join()).isEqualTo(SendOutcome.WRITTEN);
        Frame frame = transport.awaitFrame(f -> f.type() == DATA && f.streamId() == 1, BOUND);
        assertThat(frame.payload()).hasSize(10);
        assertThat(frame.isEndStream()).isTrue();
    }

    // ------------------------------------------------------------------ windows

    @Test
    @DisplayName("the connection window is shared by every stream and never overrun")
    void connectionWindowIsSharedAndNeverOverrun() throws Exception {
        writer.applyInitialWindowSize(1_000_000);
        Http2OutboundStream drain = writer.register(5, 0);
        Http2OutboundStream first = writer.register(1, 0);
        Http2OutboundStream second = writer.register(3, 0);
        LoanedBuffer drainBody = body(Http2FlowController.DEFAULT_WINDOW_SIZE);
        assertThat(sender(drain, drainBody, drainBody.size()).start().join()).isEqualTo(SendOutcome.WRITTEN);

        Sender one = sender(first, body(1000), 1000).start();
        Sender two = sender(second, body(1000), 1000).start();
        awaitParks(2);

        assertThat(writer.applyConnectionWindowUpdate(1000)).isEqualTo(Http2ErrorCode.NO_ERROR);
        // One of the two takes the 1 000 bytes and the other finds none and parks again, so a third
        // park is the signal that the credit has been fully handed out.
        awaitParks(1);
        flush();

        assertThat(dataBytes(1) + dataBytes(3)).as("credit handed out by one update").isEqualTo(1000);

        writer.applyConnectionWindowUpdate(1000);
        assertThat(one.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(two.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(dataBytes(1) + dataBytes(3)).isEqualTo(2000);
    }

    @Test
    @DisplayName("a SETTINGS_INITIAL_WINDOW_SIZE change moves open windows, including below zero")
    void initialWindowDeltaAppliesToOpenStreamsIncludingNegative() throws Exception {
        writer.applyInitialWindowSize(100);
        Http2OutboundStream stream = writer.register(1, 0);
        Sender sender = sender(stream, body(160), 160).start();
        awaitParks(1);
        assertThat(dataBytes(1)).isEqualTo(100);

        writer.applyInitialWindowSize(50);
        awaitParks(1);
        flush();
        assertThat(dataBytes(1)).as("window is -50, nothing may be sent").isEqualTo(100);

        writer.applyStreamWindowUpdate(1, 60);
        awaitParks(1);
        flush();
        assertThat(dataBytes(1)).as("-50 + 60 leaves exactly 10 bytes of credit").isEqualTo(110);

        writer.applyStreamWindowUpdate(1, 1000);
        assertThat(sender.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(dataBytes(1)).isEqualTo(160);
    }

    @Test
    @DisplayName("an initial-window change that overflows an open stream window is a flow-control error")
    void initialWindowDeltaThatOverflowsIsFlowControlError() {
        Http2OutboundStream stream = writer.register(1, 0);
        writer.applyStreamWindowUpdate(1, Http2FlowController.MAX_WINDOW_SIZE
                - Http2FlowController.DEFAULT_WINDOW_SIZE);
        assertThat(stream.sendWindow.windowSize()).isEqualTo(Http2FlowController.MAX_WINDOW_SIZE);

        assertThat(writer.applyInitialWindowSize(Http2FlowController.DEFAULT_WINDOW_SIZE + 1))
                .isEqualTo(Http2ErrorCode.FLOW_CONTROL_ERROR);
        assertThat(writer.applyInitialWindowSize(Http2FlowController.DEFAULT_WINDOW_SIZE))
                .as("a change that fits is applied")
                .isEqualTo(Http2ErrorCode.NO_ERROR);
        assertThat(writer.peerInitialWindowSize()).isEqualTo(Http2FlowController.DEFAULT_WINDOW_SIZE);
    }

    @Test
    @DisplayName("a stream window overflow resets only that stream and writes nothing for it afterwards")
    void streamWindowOverflowResetsOnlyThatStream() throws Exception {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream overflowing = writer.register(1, 0);
        writer.applyStreamWindowUpdate(1, Http2FlowController.MAX_WINDOW_SIZE);
        LoanedBuffer bigBody = body(200_000);
        Sender a = sender(overflowing, bigBody, 200_000).start();
        awaitParks(1);
        assertThat(dataBytes(1)).as("the connection window ran out").isEqualTo(65_535);

        Http2OutboundStream sibling = writer.register(3, 0);
        writer.applyStreamWindowUpdate(3, 100);
        Sender b = sender(sibling, body(100), 100).start();
        awaitParks(1);

        writer.applyStreamWindowUpdate(1, Http2FlowController.DEFAULT_WINDOW_SIZE + 1);
        assertThat(a.join()).isEqualTo(SendOutcome.CLOSED);
        writer.applyConnectionWindowUpdate(1000);
        assertThat(b.join()).isEqualTo(SendOutcome.WRITTEN);
        flush();

        List<Frame> seen = transport.seen();
        int rst = indexOf(seen, f -> f.type() == RST_STREAM && f.streamId() == 1);
        assertThat(rst).as("RST_STREAM for the overflowing stream").isGreaterThanOrEqualTo(0);
        assertThat(Http2Frames.readInt32(seen.get(rst).payload(), 0))
                .isEqualTo(Http2ErrorCode.FLOW_CONTROL_ERROR.code());
        assertThat(seen.subList(rst + 1, seen.size()))
                .noneMatch(f -> f.type() == DATA && f.streamId() == 1);
        assertThat(dataBytes(3)).isEqualTo(100);
        assertThat(seen).noneMatch(f -> f.type() == RST_STREAM && f.streamId() == 3);
    }

    @Test
    @DisplayName("a zero stream increment resets the stream with PROTOCOL_ERROR")
    void zeroStreamIncrementIsStreamProtocolError() {
        writer.register(1, 0);

        writer.applyStreamWindowUpdate(1, 0);

        Frame rst = transport.awaitFrame(f -> f.type() == RST_STREAM && f.streamId() == 1, BOUND);
        assertThat(Http2Frames.readInt32(rst.payload(), 0)).isEqualTo(Http2ErrorCode.PROTOCOL_ERROR.code());
    }

    @Test
    @DisplayName("a zero connection increment is a protocol error")
    void zeroConnectionIncrementIsProtocolError() {
        assertThat(writer.applyConnectionWindowUpdate(0)).isEqualTo(Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    @DisplayName("a connection window overflow is a flow-control error")
    void connectionWindowOverflowIsFlowControlError() {
        assertThat(writer.applyConnectionWindowUpdate(
                Http2FlowController.MAX_WINDOW_SIZE - Http2FlowController.DEFAULT_WINDOW_SIZE))
                .isEqualTo(Http2ErrorCode.NO_ERROR);

        assertThat(writer.applyConnectionWindowUpdate(1)).isEqualTo(Http2ErrorCode.FLOW_CONTROL_ERROR);
    }

    // ------------------------------------------------------------------ teardown

    @Test
    @DisplayName("a peer reset wakes the parked sender with CLOSED and nothing more is written")
    void peerResetWakesParkedSenderWithClosed() throws Exception {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream stream = writer.register(1, 0);
        Sender sender = sender(stream, body(10), 10).start();
        awaitParks(1);

        writer.resetByPeer(1);

        assertThat(sender.join()).isEqualTo(SendOutcome.CLOSED);
        flush();
        assertThat(transport.seen()).noneMatch(f -> f.streamId() == 1);
    }

    @Test
    @DisplayName("ending the connection wakes every parked sender, and later writes are dropped")
    void closeConnectionWakesEveryParkedSender() throws Exception {
        writer.applyInitialWindowSize(0);
        List<Sender> parked = new ArrayList<>();
        for (int id = 1; id <= 5; id += 2) {
            parked.add(sender(writer.register(id, 0), body(10), 10).start());
        }
        awaitParks(3);

        writer.closeConnection();

        for (Sender sender : parked) {
            assertThat(sender.join()).isEqualTo(SendOutcome.CLOSED);
        }
        int before = transport.seen().size();
        writePing();
        assertThat(transport.seen()).hasSize(before);
    }

    @Test
    @DisplayName("a transport failure ends the connection for every sender and closes the failed buffer")
    void transportFailureClosesTheConnectionForEverySender() throws Exception {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream sibling = writer.register(3, 0);
        Sender parkedSibling = sender(sibling, body(10), 10).start();
        awaitParks(1);
        Http2OutboundStream failing = writer.register(1, 0);
        writer.applyStreamWindowUpdate(1, 100);
        transport.failQueueWrites(new IllegalStateException("transport down"));

        Sender failed = sender(failing, body(100), 100).start();

        assertThat(failed.join()).isEqualTo(SendOutcome.CLOSED);
        assertThat(parkedSibling.join()).isEqualTo(SendOutcome.CLOSED);
        closeBodies();
        assertThat(transport.isClosed()).as("the transport is closed, which wakes the frame loop's read").isTrue();
        assertThat(allocator.outstanding()).as("every buffer the writer allocated is closed").isZero();
    }

    // ------------------------------------------------------------------ ordering

    @Test
    @DisplayName("frames from two senders never interleave on the wire")
    void framesFromTwoSendersNeverInterleave() throws Exception {
        Http2OutboundStream first = writer.register(1, 0);
        Http2OutboundStream second = writer.register(3, 0);
        transport.blockWritesMatching(f -> f.type() == DATA && f.streamId() == 1);
        Sender one = sender(first, body(100), 100).start();
        transport.awaitBlockedWrite(BOUND);

        Sender two = sender(second, body(100), 100);
        two.start();
        Http2ScriptedTransport.awaitCondition(
                () -> writer.hasQueuedWriter(two.thread) || transport.overlapObserved(),
                BOUND, "the second sender is queued behind the first, or overlapped it");
        transport.releaseBlockedWrite();

        assertThat(one.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(two.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(transport.overlapObserved()).isFalse();
        List<Frame> seen = transport.seen();
        assertThat(seen).extracting(Frame::streamId).containsExactly(1, 3);
        assertThat(seen).allSatisfy(f -> assertThat(f.payload()).hasSize(100));
    }

    @Test
    @DisplayName("header blocks reach the wire in the order they were encoded")
    void headerBlocksReachTheWireInEncodingOrder() throws Exception {
        Http2OutboundStream first = writer.register(1, 0);
        Http2OutboundStream second = writer.register(3, 0);
        java.util.concurrent.CountDownLatch encoded = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread[] holder = new Thread[1];
        writer.afterHeadEncodedForTest(() -> {
            if (Thread.currentThread() == holder[0]) {
                encoded.countDown();
                awaitUninterruptibly(release);
            }
        });
        holder[0] = Thread.ofVirtual().unstarted(() -> writer.writeStreamHead(first));
        holder[0].start();
        assertThat(encoded.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();

        // The first head is encoded and not yet written. The second head's block refers to the entries the
        // first inserted, so it must not reach the wire before the first does.
        Thread contender = Thread.ofVirtual().start(() -> writer.writeStreamHead(second));
        Http2ScriptedTransport.awaitCondition(
                () -> writer.hasQueuedWriter(contender) || !transport.seen().isEmpty(), BOUND,
                "the second head is queued behind the first, or has overtaken it");
        release.countDown();
        holder[0].join(BOUND);
        contender.join(BOUND);

        HpackDecoder decoder = new HpackDecoder(new HpackDynamicTable(4096), ALLOCATOR, 65_536, 65_536);
        List<Frame> heads = transport.seen().stream()
                .filter(f -> f.type() == Http2FrameType.HEADERS.code()).toList();
        assertThat(heads).extracting(Frame::streamId).containsExactly(1, 3);
        for (Frame head : heads) {
            List<String> fields = new ArrayList<>();
            decoder.decode(MemorySegment.ofArray(head.payload()), 0, head.payload().length,
                    (name, value, sensitive) -> fields.add(name + "=" + value));
            assertThat(fields).containsExactly(":status=200",
                    "content-type=text/event-stream; charset=utf-8", "cache-control=no-cache");
        }
    }

    @Test
    @DisplayName("a refused response leaves the HPACK table in step with the peer")
    void refusedResponseInsertsNothing() {
        HttpResponse refused = HttpResponse.noBody(HttpStatus.OK, HttpVersion.HTTP_2,
                List.of(new HttpHeader("x-new", "1"), new HttpHeader("x-bad", "\u0100")));
        assertThatThrownBy(() -> writer.writeRespondOnce(1, 0, refused))
                .isInstanceOf(IllegalArgumentException.class);

        writer.writeRespondOnce(3, 0, HttpResponse.noBody(HttpStatus.OK, HttpVersion.HTTP_2,
                List.of(new HttpHeader("x-new", "1"))));

        List<Frame> heads = transport.seen().stream()
                .filter(f -> f.type() == Http2FrameType.HEADERS.code()).toList();
        assertThat(heads).extracting(Frame::streamId).containsExactly(3);
        List<String> fields = new ArrayList<>();
        new HpackDecoder(new HpackDynamicTable(4096), ALLOCATOR, 65_536, 65_536)
                .decode(MemorySegment.ofArray(heads.get(0).payload()), 0, heads.get(0).payload().length,
                        (name, value, sensitive) -> fields.add(name + "=" + value));
        assertThat(fields).containsExactly(":status=200", "x-new=1", "content-length=0");
    }

    private static void awaitUninterruptibly(java.util.concurrent.CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("a failed header allocation closes the slice and gives both windows their credit back")
    void failedFrameAllocationClosesTheSliceAndRestoresCredit() {
        FailingHeaderAllocator failing = new FailingHeaderAllocator(allocator);
        Http2ConnectionWriter failingWriter = Http2ConnectionWriter.create(transport, failing, 100, 64 * 1024);
        Http2OutboundStream stream = failingWriter.register(1, 0);
        LoanedBuffer body = body(100);
        failing.failNext = true;

        assertThatThrownBy(() -> failingWriter.sendBody(stream, body, 0, 100, true))
                .isInstanceOf(IllegalStateException.class);

        assertThat(stream.sendWindow.windowSize()).isEqualTo(Http2FlowController.DEFAULT_WINDOW_SIZE);
        Http2OutboundStream sibling = failingWriter.register(3, 0);
        LoanedBuffer full = body(Http2FlowController.DEFAULT_WINDOW_SIZE);
        assertThat(failingWriter.sendBody(sibling, full, 0, Http2FlowController.DEFAULT_WINDOW_SIZE, true))
                .as("the connection window still holds all of its credit")
                .isEqualTo(SendOutcome.WRITTEN);
        body.close();
        full.close();
        assertThat(allocator.outstanding()).as("the slice taken before the failure was closed").isZero();
    }

    // ------------------------------------------------------------------ events

    @Test
    @DisplayName("a transport release between the cap check and the park is not lost")
    void transportReleaseBetweenCheckAndParkIsNotLost() {
        Http2ScriptedTransport holding = new Http2ScriptedTransport(true);
        Http2ConnectionWriter capped = Http2ConnectionWriter.create(holding, allocator, 100, 1);
        Http2OutboundStream stream = capped.register(1, 0);
        assertThat(eventSender(capped, stream, "first").start().join()).isEqualTo(SendOutcome.WRITTEN);
        capped.beforeParkForTest(holding::releaseHeld);

        EventSender second = eventSender(capped, stream, "second").start();

        assertThat(second.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(holding.seen()).filteredOn(f -> f.type() == DATA).hasSize(2);
    }

    @Test
    @DisplayName("an event parks on the transport-outstanding cap while both windows are wide open")
    void emitParksOnTheOutstandingCapWhenThePeerGrantsButDoesNotRead() throws Exception {
        Http2ScriptedTransport holding = new Http2ScriptedTransport(true);
        Http2ConnectionWriter capped = Http2ConnectionWriter.create(holding, allocator, 100, 8);
        capped.beforeParkForTest(parks::release);
        capped.applyConnectionWindowUpdate(Http2FlowController.MAX_WINDOW_SIZE
                - Http2FlowController.DEFAULT_WINDOW_SIZE);
        Http2OutboundStream stream = capped.register(1, 0);
        capped.applyStreamWindowUpdate(1, Http2FlowController.MAX_WINDOW_SIZE
                - Http2FlowController.DEFAULT_WINDOW_SIZE);
        assertThat(eventSender(capped, stream, "first event, larger than the cap").start().join())
                .isEqualTo(SendOutcome.WRITTEN);

        EventSender second = eventSender(capped, stream, "second").start();
        awaitParks(1);
        assertThat(holding.seen()).as("the second event waits for the transport")
                .filteredOn(f -> f.type() == DATA).hasSize(1);

        holding.releaseHeld();

        assertThat(second.join()).isEqualTo(SendOutcome.WRITTEN);
        assertThat(holding.seen()).filteredOn(f -> f.type() == DATA).hasSize(2);
    }

    @Test
    @DisplayName("an event larger than the cap is admitted when the stream is below the cap")
    void anEventLargerThanTheCapIsAdmittedBelowIt() {
        Http2ScriptedTransport holding = new Http2ScriptedTransport(true);
        Http2ConnectionWriter capped = Http2ConnectionWriter.create(holding, allocator, 100, 4);
        Http2OutboundStream stream = capped.register(1, 0);

        assertThat(eventSender(capped, stream, "x".repeat(100)).start().join()).isEqualTo(SendOutcome.WRITTEN);
        holding.releaseHeld();
    }

    @Test
    @DisplayName("an event that fits is one DATA frame holding its SSE framing, and its bytes return to the cap")
    void wholeEventIsOneFrame() throws Exception {
        Http2OutboundStream stream = writer.register(1, 0);
        StreamEvent event = StreamEvent.of("tick", "payload");

        assertThat(eventSender(writer, stream, event).start().join()).isEqualTo(SendOutcome.WRITTEN);

        List<Frame> data = transport.seen().stream().filter(f -> f.type() == DATA).toList();
        assertThat(data).hasSize(1);
        assertThat(data.getFirst().payload()).isEqualTo(SseEventEncoder.encode(event));
        assertThat(data.getFirst().isEndStream()).isFalse();
        assertThat(stream.outstandingBytes.get()).as("the transport released the buffer").isZero();
        assertThat(allocator.outstanding()).isZero();
    }

    @Test
    @DisplayName("an event larger than a frame is cut at 16 KiB from one buffer, contiguous on the wire")
    void largeEventSplitsIntoContiguousFrames() {
        Http2OutboundStream stream = writer.register(1, 0);
        StreamEvent event = StreamEvent.of("x".repeat(40_000));

        assertThat(eventSender(writer, stream, event).start().join()).isEqualTo(SendOutcome.WRITTEN);

        List<Frame> frames = transport.seen();
        assertThat(frames).extracting(f -> f.payload().length)
                .containsExactly(16_384, 16_384, SseEventEncoder.encodedLength(event) - 2 * 16_384);
        java.io.ByteArrayOutputStream joined = new java.io.ByteArrayOutputStream();
        frames.forEach(f -> joined.writeBytes(f.payload()));
        assertThat(joined.toByteArray()).isEqualTo(SseEventEncoder.encode(event));
        assertThat(allocator.outstanding()).isZero();
    }

    @Test
    @DisplayName("an event waiting for credit past its deadline reports DEADLINE and writes nothing")
    void deadlinePassingWhileParkedReportsDeadline() {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream stream = writer.register(1, 0);

        EventSender sender = eventSender(writer, stream, StreamEvent.of("late"),
                System.currentTimeMillis() + 150L).start();

        assertThat(sender.join()).isEqualTo(SendOutcome.DEADLINE);
        assertThat(transport.seen()).noneMatch(f -> f.type() == DATA);
        assertThat(allocator.outstanding()).isZero();
    }

    @Test
    @DisplayName("an interrupted park reports CLOSED and leaves the interrupt flag set")
    void interruptedParkReportsClosed() throws Exception {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream stream = writer.register(1, 0);
        EventSender sender = eventSender(writer, stream, StreamEvent.of("x")).start();
        awaitParks(1);

        sender.thread.interrupt();

        assertThat(sender.join()).isEqualTo(SendOutcome.CLOSED);
        assertThat(sender.interruptedAfter).isTrue();
    }

    @Test
    @DisplayName("the stream head is HEADERS with END_HEADERS and without END_STREAM, and only while open")
    void streamHeadIsHeadersWithoutEndStream() {
        Http2OutboundStream stream = writer.register(1, 0);

        assertThat(writer.writeStreamHead(stream)).isTrue();

        Frame head = transport.awaitFrame(f -> f.type() == Http2FrameType.HEADERS.code(), BOUND);
        assertThat(head.streamId()).isEqualTo(1);
        assertThat(head.flags()).isEqualTo(0x04);
        writer.resetByPeer(1);
        assertThat(writer.writeStreamHead(stream)).as("a stream the peer reset gets no head").isFalse();
    }

    @Test
    @DisplayName("ending a stream writes an empty DATA frame with END_STREAM once, without credit")
    void endStreamWritesOneEmptyDataFrameWithoutCredit() {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream stream = writer.register(1, 0);

        writer.endStream(stream);
        writer.endStream(stream);

        List<Frame> frames = transport.seen();
        assertThat(frames).hasSize(1);
        assertThat(frames.getFirst().type()).isEqualTo(DATA);
        assertThat(frames.getFirst().payload()).isEmpty();
        assertThat(frames.getFirst().isEndStream()).isTrue();
        assertThat(stream.state).isEqualTo(Http2OutboundStream.State.END_STREAM_SENT);
    }

    @Test
    @DisplayName("a stream refused for a full table gets RST_STREAM(REFUSED_STREAM)")
    void registerOnAFullTableRefusesTheStream() {
        Http2ConnectionWriter small = Http2ConnectionWriter.create(transport, allocator, 1, 64 * 1024);
        assertThat(small.register(1, 0)).isNotNull();

        assertThat(small.register(3, 0)).isNull();

        Frame rst = transport.awaitFrame(f -> f.type() == RST_STREAM && f.streamId() == 3, BOUND);
        assertThat(Http2Frames.readInt32(rst.payload(), 0)).isEqualTo(Http2ErrorCode.REFUSED_STREAM.code());
    }

    @Test
    @DisplayName("a response on a stream goes out as HEADERS then the body, parking for credit, and closes the body")
    void respondOnStreamParksForCreditAndClosesTheBody() throws Exception {
        writer.applyInitialWindowSize(100);
        Http2OutboundStream stream = writer.register(1, 0);
        LoanedBuffer body = body(250);
        Thread thread = Thread.ofVirtual().unstarted(() -> writer.respondOnStream(stream,
                new HttpResponse(HttpStatus.UNAUTHORIZED, HttpVersion.HTTP_2, List.of(), body)));
        thread.start();
        awaitParks(1);
        assertThat(dataBytes(1)).isEqualTo(100);

        writer.applyStreamWindowUpdate(1, 150);
        thread.join(BOUND);

        assertThat(thread.isAlive()).isFalse();
        assertThat(dataBytes(1)).isEqualTo(250);
        Frame last = transport.awaitFrame(f -> f.type() == DATA && f.isEndStream(), BOUND);
        assertThat(last.streamId()).isEqualTo(1);
        assertThat(allocator.outstanding()).as("the body is closed by respondOnStream").isZero();
    }

    // ------------------------------------------------------------------ every frame goes through queueWrite

    @Test
    @DisplayName("every frame the writer sends under its lock reaches the transport through queueWrite, in order")
    void everyFrameIsQueuedInOrder() {
        Http2OutboundStream head = writer.register(1, 0);
        Http2OutboundStream reset = writer.register(3, 0);
        Http2OutboundStream released = writer.register(5, 0);
        Http2OutboundStream respond = writer.register(7, 0);

        writePing();
        assertThat(writer.writeStreamHead(head)).isTrue();
        writer.endStream(head);
        writer.resetLocal(reset, Http2ErrorCode.CANCEL);
        writer.release(released);
        writer.respondOnStream(respond,
                new HttpResponse(HttpStatus.OK, HttpVersion.HTTP_2, List.of(), body(20)));
        flush();

        List<Frame> frames = transport.seen();
        assertThat(frames).extracting(Frame::type, Frame::streamId, Frame::flags).containsExactly(
                tuple(PING, 0, 0),
                tuple(HEADERS, 1, 0x04),
                tuple(DATA, 1, 0x01),
                tuple(RST_STREAM, 3, 0),
                tuple(RST_STREAM, 5, 0),
                tuple(HEADERS, 7, 0x04),
                tuple(DATA, 7, 0x01),
                tuple(PING, 0, 0));
        assertThat(frames.get(2).payload()).isEmpty();
        assertThat(Http2Frames.readInt32(frames.get(3).payload(), 0)).isEqualTo(Http2ErrorCode.CANCEL.code());
        assertThat(frames.get(6).payload()).hasSize(20);
        assertThat(transport.queuedWrites()).as("one queueWrite per response, one per frame elsewhere").isEqualTo(7);
        assertThat(allocator.outstanding()).as("every buffer the writer allocated is released").isZero();
    }

    @Test
    @DisplayName("a buffer handed to queueWrite stays alive until the transport releases it, and is freed once")
    void handedOverBufferStaysAliveUntilTheTransportReleasesIt() {
        Http2ScriptedTransport holding = new Http2ScriptedTransport(true);
        Http2ConnectionWriter held = Http2ConnectionWriter.create(holding, allocator, 100, 64 * 1024);
        Http2OutboundStream head = held.register(1, 0);
        Http2OutboundStream reset = held.register(3, 0);
        Http2OutboundStream respond = held.register(5, 0);

        try (LoanedBuffer ping = pingBuffer()) {
            held.writeFrame(ping, PING_FRAME_BYTES);
        }
        assertThat(held.writeStreamHead(head)).isTrue();
        held.endStream(head);
        held.resetLocal(reset, Http2ErrorCode.CANCEL);
        held.respondOnStream(respond, new HttpResponse(HttpStatus.OK, HttpVersion.HTTP_2, List.of(), body(20)));

        assertThat(holding.heldCount()).isEqualTo(5);
        assertThat(allocator.outstanding()).as("only the transport's reference keeps each buffer alive").isEqualTo(5);

        holding.releaseHeld();

        assertThat(allocator.outstanding()).isZero();
    }

    @Test
    @DisplayName("a response larger than the window goes out coalesced with the credit available, then continues")
    void partialResponseIsCoalescedThenContinued() throws Exception {
        writer.applyInitialWindowSize(100);
        Http2OutboundStream stream = writer.register(1, 0);
        Thread thread = Thread.ofVirtual().unstarted(() -> writer.respondOnStream(stream,
                new HttpResponse(HttpStatus.OK, HttpVersion.HTTP_2, List.of(), body(250))));
        thread.start();
        awaitParks(1);

        assertThat(transport.seen()).extracting(Frame::type, Frame::flags)
                .containsExactly(tuple(HEADERS, 0x04), tuple(DATA, 0));
        assertThat(transport.queuedWrites()).as("headers and the first DATA share one buffer").isEqualTo(1);

        writer.applyStreamWindowUpdate(1, 150);
        thread.join(BOUND);

        assertThat(thread.isAlive()).isFalse();
        assertThat(transport.seen()).extracting(Frame::type, Frame::flags)
                .containsExactly(tuple(HEADERS, 0x04), tuple(DATA, 0), tuple(DATA, 0x01));
        assertThat(allocator.outstanding()).isZero();
    }

    @Test
    @DisplayName("a failed queueWrite of a stream head rethrows, ends the connection and leaks no buffer")
    void failedStreamHeadRethrows() {
        Http2OutboundStream stream = writer.register(1, 0);
        transport.failQueueWrites(new IllegalStateException("transport down"));

        assertThatThrownBy(() -> writer.writeStreamHead(stream)).isInstanceOf(IllegalStateException.class);

        assertConnectionEnded();
    }

    @Test
    @DisplayName("a failed queueWrite of an end-of-stream frame rethrows, ends the connection and leaks no buffer")
    void failedEndStreamRethrows() {
        Http2OutboundStream stream = writer.register(1, 0);
        transport.failQueueWrites(new IllegalStateException("transport down"));

        assertThatThrownBy(() -> writer.endStream(stream)).isInstanceOf(IllegalStateException.class);

        assertConnectionEnded();
    }

    @Test
    @DisplayName("a failed queueWrite of a control frame rethrows, ends the connection and leaks no buffer")
    void failedControlFrameRethrows() {
        transport.failQueueWrites(new IllegalStateException("transport down"));

        assertThatThrownBy(this::writePing).isInstanceOf(IllegalStateException.class);

        assertConnectionEnded();
    }

    @Test
    @DisplayName("a failed queueWrite of a response rethrows, ends the connection and leaks no buffer")
    void failedResponseRethrows() {
        Http2OutboundStream stream = writer.register(1, 0);
        LoanedBuffer body = body(20);
        transport.failQueueWrites(new IllegalStateException("transport down"));

        assertThatThrownBy(() -> writer.respondOnStream(stream,
                new HttpResponse(HttpStatus.OK, HttpVersion.HTTP_2, List.of(), body)))
                .isInstanceOf(IllegalStateException.class);

        assertConnectionEnded();
    }

    @Test
    @DisplayName("a failed queueWrite of a local reset ends the connection without rethrowing")
    void failedLocalResetIsSwallowed() {
        Http2OutboundStream stream = writer.register(1, 0);
        transport.failQueueWrites(new IllegalStateException("transport down"));

        assertThatCode(() -> writer.resetLocal(stream, Http2ErrorCode.CANCEL)).doesNotThrowAnyException();

        assertConnectionEnded();
    }

    private void assertConnectionEnded() {
        assertThat(transport.isClosed()).as("the transport is closed, which wakes the frame loop's read").isTrue();
        assertThat(transport.seen()).isEmpty();
        assertThat(allocator.outstanding()).as("every buffer the writer allocated is released").isZero();
    }

    // ------------------------------------------------------------------ slots

    @Test
    @DisplayName("release frees a slot once, and the table stays searchable after the swap")
    void releaseFreesTheSlotOnlyOnce() {
        writer.applyInitialWindowSize(0);
        Http2OutboundStream first = writer.register(1, 0);
        Http2OutboundStream second = writer.register(3, 0);
        assertThat(writer.openStreamCount()).isEqualTo(2);

        writer.release(first);
        writer.release(first);

        assertThat(writer.openStreamCount()).isEqualTo(1);
        writer.applyStreamWindowUpdate(3, 10);
        assertThat(second.sendWindow.windowSize()).as("stream 3 is still found after the swap").isEqualTo(10);
        assertThat(sender(second, body(10), 10).start().join()).isEqualTo(SendOutcome.WRITTEN);
    }

    // ------------------------------------------------------------------ support

    private Sender sender(Http2OutboundStream stream, LoanedBuffer body, long length) {
        Sender sender = new Sender(stream, body, (int) length);
        senders.add(sender);
        return sender;
    }

    private EventSender eventSender(Http2ConnectionWriter target, Http2OutboundStream stream, String data) {
        return eventSender(target, stream, StreamEvent.of(data), 0L);
    }

    private EventSender eventSender(Http2ConnectionWriter target, Http2OutboundStream stream, StreamEvent event) {
        return eventSender(target, stream, event, 0L);
    }

    private EventSender eventSender(Http2ConnectionWriter target, Http2OutboundStream stream, StreamEvent event,
                                    long deadlineEpochMillis) {
        return new EventSender(target, stream, event, deadlineEpochMillis);
    }

    private LoanedBuffer body(int length) {
        LoanedBuffer buffer = allocator.allocateNetwork(length);
        MemorySegment segment = buffer.segment();
        for (int i = 0; i < length; i++) {
            segment.set(ValueLayout.JAVA_BYTE, i, (byte) (i * 31 + 7));
        }
        buffer.setSize(length);
        return buffer;
    }

    private void awaitParks(int count) throws InterruptedException {
        assertThat(parks.tryAcquire(count, BOUND.toSeconds(), TimeUnit.SECONDS))
                .as("%d sender park(s) within the bound", count)
                .isTrue();
    }

    /** Writes a PING and waits for it: every write queued before it has reached the transport. */
    private void flush() {
        writePing();
        transport.awaitFrame(f -> f.type() == PING, BOUND);
    }

    private void writePing() {
        try (LoanedBuffer ping = pingBuffer()) {
            writer.writeFrame(ping, PING_FRAME_BYTES);
        }
    }

    private LoanedBuffer pingBuffer() {
        byte[] bytes = Http2Frames.frame(PING, 0, 0, new byte[8]);
        LoanedBuffer buffer = allocator.allocateNetwork(bytes.length);
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0, buffer.segment(), 0, bytes.length);
        buffer.setSize(bytes.length);
        return buffer;
    }

    private int dataBytes(int streamId) {
        return transport.seen().stream()
                .filter(f -> f.type() == DATA && f.streamId() == streamId)
                .mapToInt(f -> f.payload().length)
                .sum();
    }

    private static int indexOf(List<Frame> frames, Predicate<Frame> match) {
        for (int i = 0; i < frames.size(); i++) {
            if (match.test(frames.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Fails the next 9-byte allocation, the size of a frame header, and forwards everything else. */
    private static final class FailingHeaderAllocator implements MemoryAllocator {
        private final MemoryAllocator delegate;
        private volatile boolean failNext;

        private FailingHeaderAllocator(MemoryAllocator delegate) {
            this.delegate = delegate;
        }

        @Override
        public LoanedBuffer allocate(eu.exeris.kernel.spi.memory.AllocationHint hint) {
            return delegate.allocate(hint);
        }

        @Override
        public LoanedBuffer allocateNetwork(int estimatedBytes) {
            if (failNext && estimatedBytes == 9) {
                failNext = false;
                throw new IllegalStateException("allocation refused");
            }
            return delegate.allocateNetwork(estimatedBytes);
        }

        @Override
        public LoanedBuffer allocateCarrierSlab(int carrierIndex) {
            return delegate.allocateCarrierSlab(carrierIndex);
        }

        @Override
        public LoanedBuffer allocateInfrastructure(long sizeBytes) {
            return delegate.allocateInfrastructure(sizeBytes);
        }

        @Override
        public eu.exeris.kernel.spi.memory.MemoryStats stats() {
            return delegate.stats();
        }

        @Override
        public void close() {
            // The delegate is owned by the test.
        }
    }

    /** A virtual thread calling {@code sendEvent} for one event. */
    private final class EventSender {
        private final Thread thread;
        private volatile SendOutcome outcome;
        private volatile boolean interruptedAfter;

        private EventSender(Http2ConnectionWriter target, Http2OutboundStream stream, StreamEvent event,
                            long deadlineEpochMillis) {
            this.thread = Thread.ofVirtual().unstarted(() -> {
                outcome = target.sendEvent(stream, event, SseEventEncoder.encodedLength(event),
                        deadlineEpochMillis, 0L, allocator);
                interruptedAfter = Thread.currentThread().isInterrupted();
            });
        }

        private EventSender start() {
            thread.start();
            senders.add(new Sender(thread));
            return this;
        }

        private SendOutcome join() {
            try {
                thread.join(BOUND);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            assertThat(thread.isAlive()).as("sender finished within the bound").isFalse();
            return outcome;
        }
    }

    /** A virtual thread calling {@code sendBody} for one whole body. */
    private final class Sender {
        private final Thread thread;
        private final LoanedBuffer body;
        private volatile SendOutcome outcome;

        private Sender(Http2OutboundStream stream, LoanedBuffer body, int length) {
            this.body = body;
            this.thread = Thread.ofVirtual().unstarted(
                    () -> outcome = writer.sendBody(stream, body, 0, length, true));
        }

        private Sender(Thread thread) {
            this.body = null;
            this.thread = thread;
        }

        private Sender start() {
            thread.start();
            return this;
        }

        private SendOutcome join() {
            try {
                thread.join(BOUND);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            assertThat(thread.isAlive()).as("sender finished within the bound").isFalse();
            return outcome;
        }

        private void closeBody() {
            if (body != null) {
                body.close();
            }
        }
    }
}
