/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.crypto;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.community.testkit.runtime.BootedKernel;
import eu.exeris.kernel.community.transport.TlsTestCertificate;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The booted TLS session memory contract, plus the Community check that no allocator is built per connection. */
class CommunityBootedTlsSessionMemoryTckTest extends AbstractBootedTlsSessionMemoryTck {

    @TempDir
    Path material;

    private TlsTestCertificate generated;

    @Test
    @DisplayName("accepting a TLS connection builds no allocator")
    void allocatorsBuiltPerAcceptedConnection() throws Exception {
        SSLContext context = clientContext();
        int port = freePort();
        boot(listenerConfig(port, true), Set.of("crypto", "http"), health -> {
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
                try (MemoryAllocator control =
                             new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults())) {
                    assertThat(control).isNotNull();
                }
                recording.stop();
                recording.dump(dump);
            }
            long built = RecordingFile.readAllEvents(dump).stream()
                    .filter(event -> "jdk.MethodTrace".equals(event.getEventType().getName()))
                    .count();
            System.out.println("[tls-memory] connections=5 allocatorsBuilt=" + (built - 1));
            assertThat(built).as("the allocator this test builds, which shows the trace works, and no other").isOne();
        });
    }

    @Override
    protected void boot(BootSpec spec) throws Exception {
        BootedKernel.boot(spec);
    }

    @Override
    protected Map<String, String> listenerConfig(int port, boolean tls) throws Exception {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("http.mode", "SERVER");
        config.put("http.bindHost", "127.0.0.1");
        config.put("http.port", Integer.toString(port));
        if (tls) {
            config.put("transport.certPath", certificate().certificate().toString());
            config.put("transport.keyPath", certificate().privateKey().toString());
        }
        return config;
    }

    @Override
    protected SSLContext clientContext() throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(certificate().certificate())) {
            trust.setCertificateEntry("leaf", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    private TlsTestCertificate certificate() {
        if (generated == null) {
            generated = TlsTestCertificate.generateInto(material);
        }
        return generated;
    }
}
