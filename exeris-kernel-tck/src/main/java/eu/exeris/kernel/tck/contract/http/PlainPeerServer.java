/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A server that speaks HTTP/1.1 without TLS: it answers a clear-text request head with {@code 200},
 * and closes a connection whose first byte cannot start a request, as a TLS record's cannot.
 */
final class PlainPeerServer implements AutoCloseable {

    private static final int SOCKET_TIMEOUT_MILLIS = 10_000;
    private static final int MAX_HEAD_BYTES = 16 * 1024;
    private static final int END_OF_HEAD = 0x0D0A0D0A;
    private static final byte[] RESPONSE =
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".getBytes(StandardCharsets.US_ASCII);

    private final ServerSocket listener;
    private final Thread acceptor;
    private final AtomicInteger accepted = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();

    private PlainPeerServer(ServerSocket listener) {
        this.listener = listener;
        this.acceptor = Thread.ofPlatform().daemon().name("tck-plain-peer-server").unstarted(this::acceptAll);
    }

    static PlainPeerServer start(InetAddress bindAddress) {
        try {
            PlainPeerServer server = new PlainPeerServer(new ServerSocket(0, 16, bindAddress));
            server.acceptor.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException("the plain peer server could not start", e);
        }
    }

    int port() {
        return listener.getLocalPort();
    }

    /** The connections accepted since the server started. */
    int connectionsAccepted() {
        return accepted.get();
    }

    /** The clear-text request heads read in full since the server started. */
    int requestsServed() {
        return requests.get();
    }

    @Override
    public void close() {
        try {
            listener.close();
        } catch (IOException _) {
            // Closing is best effort: the accepting thread ends on the resulting SocketException.
        }
        try {
            acceptor.join(TimeUnit.MILLISECONDS.toMillis(SOCKET_TIMEOUT_MILLIS * 2L));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private void acceptAll() {
        while (!listener.isClosed()) {
            try (Socket socket = listener.accept()) {
                accepted.incrementAndGet();
                serve(socket);
            } catch (IOException _) {
                // The listener closed, or a peer went away: not a request.
            }
        }
    }

    private void serve(Socket socket) throws IOException {
        socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
        if (readRequestHead(socket.getInputStream())) {
            requests.incrementAndGet();
            OutputStream out = socket.getOutputStream();
            out.write(RESPONSE);
            out.flush();
        }
    }

    private static boolean readRequestHead(InputStream in) throws IOException {
        int next = in.read();
        if (next < 'A' || next > 'Z') {
            return false;
        }
        int tail = next;
        for (int read = 1; read < MAX_HEAD_BYTES; read++) {
            next = in.read();
            if (next < 0) {
                return false;
            }
            tail = tail << 8 | next;
            if (tail == END_OF_HEAD) {
                return true;
            }
        }
        return false;
    }
}
