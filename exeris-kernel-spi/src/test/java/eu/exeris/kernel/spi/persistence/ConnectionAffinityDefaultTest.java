/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.persistence;

import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/**
 * An engine that says nothing about pinning answers that it cannot tell, and opens nothing to do so.
 */
@DisplayName("PersistenceEngine: the default connectionAffinity()")
class ConnectionAffinityDefaultTest {

    /** Runs default methods and refuses every other call, {@code openConnection} included. */
    private final PersistenceEngine engine = (PersistenceEngine) Proxy.newProxyInstance(
            PersistenceEngine.class.getClassLoader(), new Class<?>[] {PersistenceEngine.class},
            (proxy, method, args) -> {
                if (method.isDefault()) {
                    return InvocationHandler.invokeDefault(proxy, method, args);
                }
                throw new UnsupportedOperationException(method.getName());
            });

    @Test
    @DisplayName("answers UNKNOWN without opening a connection")
    void answersUnknown() {
        assertThat(engine.connectionAffinity(ImmutableStorageContext.GLOBAL)).isEqualTo(ConnectionAffinity.UNKNOWN);
    }

    @Test
    @DisplayName("refuses a null context")
    void refusesNull() {
        assertThatNullPointerException().isThrownBy(() -> engine.connectionAffinity(null));
    }
}
