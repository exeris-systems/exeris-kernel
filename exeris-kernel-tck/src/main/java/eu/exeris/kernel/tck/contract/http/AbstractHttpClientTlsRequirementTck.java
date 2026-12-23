/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.http;

import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.http.HttpException;
import eu.exeris.kernel.spi.http.HttpClientEngine;
import eu.exeris.kernel.spi.http.HttpClientTls;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpMode;
import eu.exeris.kernel.spi.http.HttpProvider;
import eu.exeris.kernel.spi.http.HttpRequest;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: a provider that honours a stated {@link HttpClientTls} requirement
 * ({@link HttpProvider#createClientEngine(HttpConfig, HttpClientTls)}).
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li>{@link HttpClientTls#PLAINTEXT} reaches a peer that speaks no TLS, where the provider could
 *       have used TLS, and sends nothing a TLS peer reads as a request.</li>
 *   <li>{@link HttpClientTls#VERIFIED} reaches a trusted TLS peer and never sends a request in clear
 *       text; where the provider cannot verify, no engine is created
 *       ({@code EX-HTTP-4007}).</li>
 *   <li>{@link HttpClientTls#UNSTATED} decides as the one-argument factory does.</li>
 *   <li>The requirement belongs to one engine: engines holding different requirements work side by
 *       side.</li>
 * </ul>
 *
 * <p>A provider that refuses every stated requirement binds {@link AbstractHttpProviderTck} alone.
 *
 * <h2>Binding</h2>
 * <p>A binding supplies the provider, the certificate material, and two scopes: one where the
 * provider can verify a TLS server trusting a given anchor ({@link #inTlsCapableScope}), in which an
 * unstated requirement means TLS, and one where it cannot ({@link #inPlaintextScope}).
 *
 * @since 1.0
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public abstract class AbstractHttpClientTlsRequirementTck {

    private static final String LOOPBACK = "127.0.0.1";
    private static final int STATUS_OK = 200;

    private final Deque<AutoCloseable> opened = new ArrayDeque<>();
    private TlsPeerFixtures material;
    private InetAddress loopback;

    /**
     * Creates the contract; subclasses supply the provider and its scopes.
     */
    public AbstractHttpClientTlsRequirementTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * The provider under test.
     *
     * @return the provider; never {@code null}
     */
    protected abstract HttpProvider createProvider();

    /**
     * Writes the fixtures into {@code directory}, fresh for each case.
     *
     * @param directory an empty directory the case owns
     * @return the material, with the shapes {@link TlsPeerFixtures} describes
     */
    protected abstract TlsPeerFixtures fixtures(Path directory);

    /**
     * Runs {@code creation} where the provider can carry a request over TLS that trusts
     * {@code trustAnchor} alone, and where an unstated requirement therefore means TLS.
     *
     * @param trustAnchor a PEM file holding the only certificate to trust
     * @param creation    creates an engine
     * @return what {@code creation} returned
     */
    protected abstract HttpClientEngine inTlsCapableScope(Path trustAnchor, Supplier<HttpClientEngine> creation);

    /**
     * Runs {@code creation} where the provider cannot verify a TLS server, and where an unstated
     * requirement therefore means plaintext.
     *
     * @param creation creates an engine
     * @return what {@code creation} returned
     */
    protected abstract HttpClientEngine inPlaintextScope(Supplier<HttpClientEngine> creation);

    @BeforeEach
    final void writeFixtures(@TempDir Path directory) throws IOException {
        material = fixtures(directory);
        loopback = InetAddress.getByName(LOOPBACK);
    }

    @AfterEach
    final void closeEverything() throws Exception {
        while (!opened.isEmpty()) {
            opened.pop().close();
        }
    }

    @Test
    @DisplayName("PLAINTEXT and VERIFIED engines of one scope each reach their own kind of peer")
    void engineRequirementsAreIndependent() {
        PlainPeerServer plain = plainPeer();
        TlsPeerServer tls = tlsPeer();
        HttpClientEngine toPlain = capable(HttpClientTls.PLAINTEXT, plain.port());
        HttpClientEngine toTls = capable(HttpClientTls.VERIFIED, tls.port());

        assertThat(statusOf(toPlain)).isEqualTo(STATUS_OK);
        assertThat(statusOf(toTls)).isEqualTo(STATUS_OK);
        assertThat(plain.requestsServed()).isEqualTo(1);
        assertThat(tls.requestsServed()).isEqualTo(1);
    }

    @Test
    @DisplayName("VERIFIED against a peer that speaks no TLS fails the send and sends no clear-text request")
    void verifiedNeverFallsBackToPlaintext() {
        PlainPeerServer plain = plainPeer();
        HttpClientEngine client = capable(HttpClientTls.VERIFIED, plain.port());

        assertThatThrownBy(() -> statusOf(client)).isInstanceOf(RuntimeException.class);
        assertThat(plain.connectionsAccepted()).as("the engine dialled the peer").isPositive();
        assertThat(plain.requestsServed()).as("clear-text requests the peer read").isZero();
    }

    @Test
    @DisplayName("PLAINTEXT against a TLS peer fails the send, and the peer reads no request")
    void plaintextDoesNotUseTls() throws InterruptedException {
        TlsPeerServer tls = tlsPeer();
        HttpClientEngine client = capable(HttpClientTls.PLAINTEXT, tls.port());

        assertThatThrownBy(() -> statusOf(client)).isInstanceOf(RuntimeException.class);
        tls.awaitQuiet(java.time.Duration.ofSeconds(15));
        assertThat(tls.requestsServed()).isZero();
    }

    @Test
    @DisplayName("UNSTATED follows the scope: TLS where the provider can verify, plaintext where it cannot")
    void unstatedFollowsTheScope() {
        TlsPeerServer tls = tlsPeer();
        assertThat(statusOf(capable(HttpClientTls.UNSTATED, tls.port()))).isEqualTo(STATUS_OK);

        PlainPeerServer plain = plainPeer();
        assertThat(statusOf(incapable(HttpClientTls.UNSTATED, plain.port()))).isEqualTo(STATUS_OK);
    }

    @Test
    @DisplayName("PLAINTEXT is met where the provider cannot verify")
    void plaintextNeedsNoTlsSupport() {
        PlainPeerServer plain = plainPeer();

        assertThat(statusOf(incapable(HttpClientTls.PLAINTEXT, plain.port()))).isEqualTo(STATUS_OK);
    }

    @Test
    @DisplayName("VERIFIED where the provider cannot verify creates no engine")
    void verifiedIsRefusedWhereItCannotBeMet() {
        PlainPeerServer plain = plainPeer();

        assertThatThrownBy(() -> incapable(HttpClientTls.VERIFIED, plain.port()))
                .isInstanceOfSatisfying(HttpException.class,
                        refusal -> assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_HTTP_4007));
        assertThat(plain.connectionsAccepted()).isZero();
    }

    private PlainPeerServer plainPeer() {
        PlainPeerServer server = PlainPeerServer.start(loopback);
        opened.push(server);
        return server;
    }

    private TlsPeerServer tlsPeer() {
        TlsPeerServer server = JsseTlsPeerServer.start(material.loopbackAddressLeaf(), loopback);
        opened.push(server);
        return server;
    }

    private HttpClientEngine capable(HttpClientTls tls, int port) {
        HttpProvider provider = createProvider();
        return started(inTlsCapableScope(material.trustedRoot(),
                () -> provider.createClientEngine(config(port), tls)));
    }

    private HttpClientEngine incapable(HttpClientTls tls, int port) {
        HttpProvider provider = createProvider();
        return started(inPlaintextScope(() -> provider.createClientEngine(config(port), tls)));
    }

    private HttpClientEngine started(HttpClientEngine engine) {
        opened.push(engine);
        engine.start();
        return engine;
    }

    private static int statusOf(HttpClientEngine client) {
        HttpResponse response = client.send(
                HttpRequest.noBody(HttpMethod.GET, "/tck/tls-requirement", HttpVersion.HTTP_1_1, List.of()));
        try {
            return response.status().code();
        } finally {
            if (response.body() != null) {
                response.body().close();
            }
        }
    }

    private static HttpConfig config(int port) {
        HttpConfig defaults = HttpConfig.defaultClient();
        return new HttpConfig(HttpMode.CLIENT, null, -1,
                defaults.maxConnections(),
                defaults.idleTimeoutMillis(),
                defaults.maxRequestHeaderCount(),
                defaults.maxRequestHeaderSize(),
                defaults.maxRequestBodyBytes(),
                false,
                HttpVersion.HTTP_1_1,
                LOOPBACK + ":" + port,
                defaults.maxHeaderBlockSize(),
                defaults.maxHeaderListSize(),
                defaults.maxStringLiteralSize(),
                defaults.maxResponseBodyBytes());
    }
}
