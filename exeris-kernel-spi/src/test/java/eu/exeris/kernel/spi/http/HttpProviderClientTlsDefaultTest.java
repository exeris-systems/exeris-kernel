/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.http;

import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.http.HttpException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/**
 * A provider that does not implement the client TLS requirement never ignores one: it creates the
 * engine it always did when nothing is stated, and refuses every stated value.
 */
@DisplayName("HttpProvider: the default createClientEngine(config, tls)")
class HttpProviderClientTlsDefaultTest {

    private final HttpConfig config = HttpConfig.defaultClient();
    private final RequirementUnawareProvider provider = new RequirementUnawareProvider();

    @Test
    @DisplayName("UNSTATED returns the engine of createClientEngine(config)")
    void unstatedDelegates() {
        assertThat(provider.createClientEngine(config, HttpClientTls.UNSTATED)).isSameAs(provider.engine);
        assertThat(provider.requested).containsExactly(config);
    }

    @ParameterizedTest
    @EnumSource(value = HttpClientTls.class, names = "UNSTATED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("a stated requirement is refused with EX-HTTP-4007 and no engine is created")
    void statedIsRefused(HttpClientTls stated) {
        assertThatExceptionOfType(HttpException.class)
                .isThrownBy(() -> provider.createClientEngine(config, stated))
                .satisfies(refusal -> assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_HTTP_4007));
        assertThat(provider.requested).isEmpty();
    }

    @Test
    @DisplayName("a null configuration or requirement is refused")
    void nullsAreRefused() {
        assertThatNullPointerException()
                .isThrownBy(() -> provider.createClientEngine(null, HttpClientTls.UNSTATED));
        assertThatNullPointerException().isThrownBy(() -> provider.createClientEngine(config, null));
        assertThat(provider.requested).isEmpty();
    }

    private static final class RequirementUnawareProvider implements HttpProvider {

        private final List<HttpConfig> requested = new ArrayList<>();
        private final HttpClientEngine engine = (HttpClientEngine) Proxy.newProxyInstance(
                HttpClientEngine.class.getClassLoader(), new Class<?>[] {HttpClientEngine.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        @Override
        public HttpServerEngine createServerEngine(HttpConfig config) {
            throw new UnsupportedOperationException("not used by this test");
        }

        @Override
        public HttpClientEngine createClientEngine(HttpConfig config) {
            requested.add(config);
            return engine;
        }

        @Override
        public String providerId() {
            return "requirement-unaware";
        }

        @Override
        public String providerName() {
            return "RequirementUnaware";
        }
    }
}
