/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.transport.TlsTestCertificate;
import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.transport.StreamHandler;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportKernelProviders;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** The booted standalone transport speaks TLS: as a listener with certificate material, and as a client by default. */
class CommunityStandaloneTransportTlsTest {

    private static final List<String> KEYS = List.of("exeris.transport.mode", "exeris.transport.bindAddress",
            "exeris.transport.port", "exeris.transport.certPath", "exeris.transport.keyPath",
            "exeris.crypto.tls.client.trustFile");

    @TempDir
    private Path material;

    @Test
    @Timeout(120)
    @DisplayName("transport.mode=SERVER with a certificate: a TLS client is answered")
    void bootedListenerSpeaksTls() throws Exception {
        TlsTestCertificate certificate = TlsTestCertificate.generateInto(material);
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        System.setProperty("exeris.transport.mode", "SERVER");
        System.setProperty("exeris.transport.bindAddress", "127.0.0.1");
        System.setProperty("exeris.transport.port", Integer.toString(port));
        System.setProperty("exeris.transport.certPath", certificate.certificate().toString());
        System.setProperty("exeris.transport.keyPath", certificate.privateKey().toString());
        AtomicReference<MemoryAllocator> allocator = new AtomicReference<>();
        AtomicReference<String> echoed = new AtomicReference<>();
        StreamHandler echo = stream -> {
            try (TransportStream accepted = stream;
                    LoanedBuffer buffer = allocator.get().allocateNetwork(64)) {
                int read = accepted.read(buffer.segment(), 64);
                if (read > 0) {
                    accepted.write(buffer.segment(), read);
                }
            }
        };
        try {
            ScopedValue.where(TransportKernelProviders.TRANSPORT_STREAM_HANDLER, echo).call(() -> {
                KernelBootstrap.builder().selector(BootstrapSelector.forNames("transport")).build().boot(() -> {
                    allocator.set(KernelProviders.MEMORY_ALLOCATOR.get());
                    echoed.set(tlsRoundTrip(port, certificate.certificate()));
                });
                return null;
            });
        } finally {
            KEYS.forEach(System::clearProperty);
        }

        assertThat(echoed).hasValue("exeris");
    }

    @Test
    @Timeout(120)
    @DisplayName("transport.mode=CLIENT with the default TLS: the booted engine verifies the server and is answered")
    void bootedClientSpeaksTlsByDefault() throws Exception {
        TlsTestCertificate certificate = TlsTestCertificate.generateInto(material);
        AtomicReference<String> received = new AtomicReference<>();
        AtomicReference<String> answered = new AtomicReference<>();
        System.setProperty("exeris.transport.mode", "CLIENT");
        System.setProperty("exeris.crypto.tls.client.trustFile", certificate.certificate().toString());
        try (SSLServerSocket server = tlsServer(certificate)) {
            Thread answering = Thread.ofPlatform().start(() -> answerOnce(server, received));
            KernelBootstrap.builder().selector(BootstrapSelector.forNames("transport")).build().boot(() -> {
                byte[] bytes = "exeris".getBytes(StandardCharsets.US_ASCII);
                MemoryAllocator allocator = KernelProviders.MEMORY_ALLOCATOR.get();
                try (TransportConnection connection = KernelProviders.TRANSPORT_ENGINE.get()
                        .connect("127.0.0.1", server.getLocalPort());
                        TransportStream stream = connection.openStream();
                        LoanedBuffer buffer = allocator.allocateNetwork(64)) {
                    MemorySegment.copy(bytes, 0, buffer.segment(), ValueLayout.JAVA_BYTE, 0L, bytes.length);
                    stream.write(buffer.segment(), bytes.length);
                    int read = stream.read(buffer.segment(), 64);
                    answered.set(new String(buffer.segment().asSlice(0, Math.max(0, read))
                            .toArray(ValueLayout.JAVA_BYTE), StandardCharsets.US_ASCII));
                }
            });
            answering.join(10_000L);
        } finally {
            KEYS.forEach(System::clearProperty);
        }

        assertThat(received).hasValue("exeris");
        assertThat(answered).hasValue("exeris");
    }

    private static void answerOnce(SSLServerSocket server, AtomicReference<String> received) {
        try (SSLSocket socket = (SSLSocket) server.accept()) {
            socket.setSoTimeout(10_000);
            byte[] bytes = socket.getInputStream().readNBytes(6);
            received.set(new String(bytes, StandardCharsets.US_ASCII));
            socket.getOutputStream().write(bytes);
            socket.getOutputStream().flush();
            // Held open until the client has read, so the answer is not lost to a reset.
            socket.getInputStream().read();
        } catch (IOException failure) {
            received.compareAndSet(null, failure.toString());
        }
    }

    private static SSLServerSocket tlsServer(TlsTestCertificate certificate) throws Exception {
        String pem = Files.readString(certificate.privateKey()).replaceAll("-----[^-]+-----|\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        try (InputStream in = Files.newInputStream(certificate.certificate())) {
            keys.setKeyEntry("server", key, new char[0],
                    new Certificate[] {CertificateFactory.getInstance("X.509").generateCertificate(in)});
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, new char[0]);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress());
        server.setSoTimeout(30_000);
        return server;
    }

    private static String tlsRoundTrip(int port, Path certificate) {
        try (InputStream pem = Files.newInputStream(certificate)) {
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("server", CertificateFactory.getInstance("X.509").generateCertificate(pem));
            TrustManagerFactory trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trusted.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trusted.getTrustManagers(), null);
            try (SSLSocket socket = (SSLSocket) context.getSocketFactory()
                    .createSocket(InetAddress.getLoopbackAddress(), port)) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write("exeris".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                return new String(socket.getInputStream().readNBytes(6), StandardCharsets.US_ASCII);
            }
        } catch (Exception failure) {
            throw new AssertionError("TLS round trip failed", failure);
        }
    }
}
