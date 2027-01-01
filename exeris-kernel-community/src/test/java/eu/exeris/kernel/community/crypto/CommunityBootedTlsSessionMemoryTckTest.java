/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.crypto;

import eu.exeris.kernel.community.transport.TlsTestCertificate;
import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.tck.contract.crypto.AbstractBootedTlsSessionMemoryTck;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The booted TLS session memory contract, plus the Community check that no allocator is built per connection. */
class CommunityBootedTlsSessionMemoryTckTest extends AbstractBootedTlsSessionMemoryTck {

    @TempDir
    Path material;

    @Test
    @DisplayName("accepting a TLS connection builds no allocator")
    void allocatorsBuiltPerAcceptedConnection() throws Exception {
        runBooted(true, (port, context) -> {
            Path dump = material.resolve("trace.jfr");
            try (Recording recording = new Recording()) {
                recording.enable("jdk.MethodTrace").with("filter",
                        "eu.exeris.kernel.community.memory.CommunityMemoryProvider::createAllocator");
                recording.start();
                for (int i = 0; i < 5; i++) {
                    try (SSLSocket socket = (SSLSocket) context.getSocketFactory()
                            .createSocket("127.0.0.1", port)) {
                        socket.setSoTimeout(5_000);
                        socket.startHandshake();
                    }
                }
                // An engine is built before its handshake can complete, so the calls are all recorded.
                recording.stop();
                recording.dump(dump);
            }
            long built = RecordingFile.readAllEvents(dump).stream()
                    .filter(event -> "jdk.MethodTrace".equals(event.getEventType().getName()))
                    .count();
            System.out.println("[tls-memory] connections=5 allocatorsBuilt=" + built);
            assertThat(built).isZero();
        });
    }

    @Override
    protected void runBooted(boolean tls, Listener body) throws Exception {
        TlsTestCertificate certificate =
                TlsTestCertificate.generateInto(Files.createTempDirectory(material, "tls"));
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(certificate.certificate())) {
            trust.setCertificateEntry("leaf", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("exeris.http.mode", "SERVER");
        settings.put("exeris.http.bindHost", "127.0.0.1");
        settings.put("exeris.http.port", Integer.toString(port));
        if (tls) {
            settings.put("exeris.transport.certPath", certificate.certificate().toString());
            settings.put("exeris.transport.keyPath", certificate.privateKey().toString());
        }
        settings.forEach(System::setProperty);
        Throwable[] failure = new Throwable[1];
        try {
            KernelBootstrap.builder()
                    .selector(BootstrapSelector.forNames("crypto", "http"))
                    .build()
                    .boot(() -> {
                        try {
                            body.accept(port, context);
                        } catch (Throwable t) {
                            failure[0] = t;
                        }
                    });
        } finally {
            settings.keySet().forEach(System::clearProperty);
        }
        if (failure[0] instanceof Error error) {
            throw error;
        }
        if (failure[0] != null) {
            throw new IllegalStateException(failure[0]);
        }
    }
}
