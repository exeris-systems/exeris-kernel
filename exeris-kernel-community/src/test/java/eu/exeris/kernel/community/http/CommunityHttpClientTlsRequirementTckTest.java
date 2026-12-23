/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.crypto.CommunityKernelCryptoProvider;
import eu.exeris.kernel.community.transport.MapConfigProvider;
import eu.exeris.kernel.community.transport.NativeTcpTransportProvider;
import eu.exeris.kernel.community.transport.TlsTestAuthority;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.http.HttpClientEngine;
import eu.exeris.kernel.spi.http.HttpProvider;
import eu.exeris.kernel.tck.contract.http.AbstractHttpClientTlsRequirementTck;
import eu.exeris.kernel.tck.contract.http.TlsPeerFixtures;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binds {@link AbstractHttpClientTlsRequirementTck} to the Community HTTP provider. The TLS-capable
 * scope binds a {@link CommunityKernelCryptoProvider} and {@code crypto.tls.client.trustFile}, as a
 * booted kernel does; the plaintext scope binds no crypto provider.
 */
@DisplayName("Community: HttpProvider client TLS requirement TCK")
class CommunityHttpClientTlsRequirementTckTest extends AbstractHttpClientTlsRequirementTck {

    private static CommunityKernelCryptoProvider crypto;

    @BeforeAll
    static void loadOpenSsl() {
        assertThat(System.getProperty("exeris.transport.tls"))
                .as("-Dexeris.transport.tls=false would leave no TLS-capable scope")
                .isNotEqualToIgnoringCase("false");
        crypto = new CommunityKernelCryptoProvider();
    }

    @Override
    protected HttpProvider createProvider() {
        return new CommunityHttpProvider();
    }

    @Override
    protected TlsPeerFixtures fixtures(Path directory) {
        TlsTestAuthority trusted = TlsTestAuthority.root(directory, "tck-trusted-ca");
        TlsTestAuthority untrusted = TlsTestAuthority.root(directory, "tck-untrusted-ca");
        return new TlsPeerFixtures(
                trusted.certificate(),
                leaf(trusted.issue(TlsTestAuthority.dns("localhost"))),
                leaf(trusted.issue(TlsTestAuthority.ip("127.0.0.1"), TlsTestAuthority.ip("::1"))),
                leaf(trusted.issue(TlsTestAuthority.dns("127.0.0.1"))),
                leaf(trusted.issue(TlsTestAuthority.dns("other.invalid"))),
                leaf(trusted.issueWithCommonName("localhost")),
                leaf(untrusted.issue(TlsTestAuthority.dns("localhost"), TlsTestAuthority.ip("127.0.0.1"))));
    }

    @Override
    protected HttpClientEngine inTlsCapableScope(Path trustAnchor, Supplier<HttpClientEngine> creation) {
        MapConfigProvider kernelConfig = new MapConfigProvider(
                Map.of(NativeTcpTransportProvider.CLIENT_TRUST_FILE_KEY, trustAnchor.toString()), Map.of());
        return ScopedValue.where(KernelProviders.CRYPTO_PROVIDER, crypto)
                .where(KernelProviders.CURRENT_CONFIG, kernelConfig)
                .call(creation::get);
    }

    @Override
    protected HttpClientEngine inPlaintextScope(Supplier<HttpClientEngine> creation) {
        assertThat(KernelProviders.CRYPTO_PROVIDER.isBound()).isFalse();
        return creation.get();
    }

    private static TlsPeerFixtures.Leaf leaf(TlsTestAuthority.Issued issued) {
        return new TlsPeerFixtures.Leaf(issued.certificate(), issued.privateKey());
    }
}
