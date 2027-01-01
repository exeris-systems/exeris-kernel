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
import eu.exeris.kernel.spi.transport.TransportKernelProviders;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** A booted standalone listener with certificate material serves TLS through the bound handler. */
class CommunityStandaloneTransportTlsTest {

    private static final List<String> KEYS = List.of("exeris.transport.mode", "exeris.transport.bindAddress",
            "exeris.transport.port", "exeris.transport.certPath", "exeris.transport.keyPath");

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
