/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.core.transport.syscall.CoreSyscallLoader;
import eu.exeris.kernel.core.transport.syscall.SyscallHandles;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.transport.TransportStreamClosedException;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A failed {@code send} or {@code recv} on the core-socket seam is classified by the error of that call,
 * whatever the thread runs between the call and the classification.
 *
 * <p>Every socket call here is followed, before it returns to Java, by a second system call that fails
 * with {@code EBADF}. It stands for the allocation, safepoint or deoptimisation that may overwrite
 * {@code errno} at that point. A classification that reads {@code errno} afterwards sees {@code EBADF}.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "Windows streams use the NIO fallback, not the seam")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
@DisplayName("NativeTcpStream: the core-socket seam classifies a failure by the error of that call")
class NativeTcpStreamCapturedErrnoTest {

    private static final MemoryAllocator ALLOCATOR =
            new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
    private static final int CHUNK_BYTES = 4096;
    private static final int SOCKET_BUFFER_BYTES = 4096;
    private static final int MAX_ATTEMPTS = 100_000;
    private static final long AWAIT_MILLIS = 5_000L;
    private static final int ECONNRESET =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac") ? 54 : 104;

    private static final MethodHandle CLOSE = Linker.nativeLinker().downcallHandle(
            Linker.nativeLinker().defaultLookup().find("close").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, JAVA_INT));

    private Arena arena;
    private ServerSocketChannel listener;
    private SocketChannel clientChannel;
    private SocketChannel peerChannel;
    private NativeTcpStream stream;
    private long allocatedBeforeStream;
    private Runnable duringCall = () -> { };

    @AfterAll
    static void releaseAllocator() {
        ALLOCATOR.close();
    }

    @BeforeEach
    void connectLoopbackPair() throws Exception {
        arena = Arena.ofShared();
        listener = ServerSocketChannel.open();
        listener.setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_BYTES);
        listener.bind(new InetSocketAddress("127.0.0.1", 0));
        clientChannel = SocketChannel.open();
        clientChannel.setOption(StandardSocketOptions.SO_SNDBUF, SOCKET_BUFFER_BYTES);
        clientChannel.connect(listener.getLocalAddress());
        peerChannel = listener.accept();
        clientChannel.configureBlocking(false);
        allocatedBeforeStream = allocatedBytes();
        stream = seamStream();
    }

    @AfterEach
    void closeEverything() throws IOException {
        stream.close();
        peerChannel.close();
        clientChannel.close();
        listener.close();
        arena.close();
    }

    @Test
    @DisplayName("a recv with nothing to read is retryable")
    void receiveWithNothingToReadIsRetryable() throws IOException {
        assertThat(stream.readPlainIngress(arena.allocate(CHUNK_BYTES), CHUNK_BYTES)).isZero();
    }

    @Test
    @DisplayName("a send into a full socket is back pressure: the rest of the write is queued")
    void sendIntoAFullSocketIsBackPressure() {
        MemorySegment chunk = arena.allocate(CHUNK_BYTES);

        for (int attempt = 0; attempt < MAX_ATTEMPTS && !stream.hasPendingData(); attempt++) {
            stream.write(chunk, CHUNK_BYTES);
        }

        assertThat(stream.hasPendingData()).as("the socket filled up and the stream queued").isTrue();
        assertThat(stream.isClosed()).isFalse();
    }

    @Test
    @DisplayName("a send to a peer that reset the connection reports the peer code")
    void sendAfterAResetReportsThePeer() throws IOException {
        MemorySegment chunk = arena.allocate(CHUNK_BYTES);
        resetFromThePeer();

        assertThatThrownBy(() -> {
            for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
                stream.write(chunk, CHUNK_BYTES);
            }
        }).isInstanceOfSatisfying(TransportStreamClosedException.class,
                e -> assertThat(e.errorCode()).isEqualTo(KernelErrorCodes.EX_NET_4008));
    }

    @Test
    @DisplayName("a recv on a reset connection reports the reset")
    void receiveAfterAResetReportsTheReset() throws IOException {
        MemorySegment target = arena.allocate(CHUNK_BYTES);
        resetFromThePeer();

        assertThatThrownBy(() -> stream.readPlainIngress(target, CHUNK_BYTES))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("errno=" + ECONNRESET + " ");
    }

    @Test
    @DisplayName("a close during a recv keeps the capture segment until the recv has been classified")
    void closeDuringAReceiveKeepsTheCaptureSegment() throws IOException {
        MemorySegment target = arena.allocate(CHUNK_BYTES);
        long allocatedByStream = allocatedBytes();
        AtomicLong allocatedAfterClose = new AtomicLong();
        duringCall = () -> {
            stream.close();
            allocatedAfterClose.set(allocatedBytes());
        };

        assertThat(stream.readPlainIngress(target, CHUNK_BYTES)).as("nothing to read").isZero();

        assertThat(allocatedByStream).isGreaterThan(allocatedBeforeStream);
        assertThat(allocatedAfterClose.get()).as("held by the running call").isEqualTo(allocatedByStream);
        assertThat(allocatedBytes()).as("released when the call ended").isEqualTo(allocatedBeforeStream);
    }

    @Test
    @DisplayName("a recv after the teardown is refused as a closed channel")
    void receiveAfterTheTeardownIsRefused() {
        MemorySegment target = arena.allocate(CHUNK_BYTES);
        stream.close();

        assertThat(allocatedBytes()).as("the close released the segments").isEqualTo(allocatedBeforeStream);
        assertThatThrownBy(() -> stream.readPlainIngress(target, CHUNK_BYTES))
                .isInstanceOf(ClosedChannelException.class);
    }

    private static long allocatedBytes() {
        return ALLOCATOR.stats().allocatedBytes();
    }

    private void resetFromThePeer() throws IOException {
        peerChannel.setOption(StandardSocketOptions.SO_LINGER, 0);
        peerChannel.close();
        try (Selector selector = Selector.open()) {
            clientChannel.register(selector, SelectionKey.OP_READ);
            assertThat(selector.select(AWAIT_MILLIS)).as("the reset reached the stream's socket").isEqualTo(1);
        }
        // A channel stays registered until its selector processes the cancelled key; closing the
        // selector has done that, so the channel is free for the stream to use.
    }

    private NativeTcpStream seamStream() throws ReflectiveOperationException {
        SyscallHandles real = CoreSyscallLoader.load(arena);
        MethodHandle overwrite = MethodHandles.lookup().findStatic(NativeTcpStreamCapturedErrnoTest.class,
                "failAnotherCall", MethodType.methodType(long.class, long.class));
        MethodHandle interrupt = MethodHandles.lookup().bind(this,
                "runDuringCall", MethodType.methodType(long.class, long.class));
        SyscallHandles handles = new SyscallHandles(
                real.socket(), real.bind(), real.listen(), real.accept(), real.connect(), real.close(),
                MethodHandles.filterReturnValue(real.send(), overwrite),
                MethodHandles.filterReturnValue(MethodHandles.filterReturnValue(real.recv(), interrupt), overwrite),
                real.fcntl(), real.ioctlsocket(), real.socketLastError(), real.wsaCleanup());
        NativeTcpConnection connection = new NativeTcpConnection(1L, "localhost", 80);
        NativeTcpStream created = new NativeTcpStream("test-engine", 1L, clientChannel, connection, ALLOCATOR,
                null, () -> { }, () -> { }, handles);
        connection.bindSingleStream(created);
        created.markRegistrationReady();
        assertThat(created.plainSocketBackendName()).isEqualTo("core-socket-seam");
        return created;
    }

    /** Runs before the call returns to the stream: the point another thread's close can overlap. */
    @SuppressWarnings({"unused", "PMD.UnusedPrivateMethod"})
    private long runDuringCall(long result) {
        duringCall.run();
        return result;
    }

    /** Runs between the socket call and its caller, and leaves {@code EBADF} in the thread's errno. */
    @SuppressWarnings({"unused", "PMD.UnusedPrivateMethod", "PMD.AvoidCatchingThrowable"})
    private static long failAnotherCall(long result) throws Throwable {
        int closed = (int) CLOSE.invokeExact(-1);
        assertThat(closed).isEqualTo(-1);
        return result;
    }
}
