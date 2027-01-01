/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Community: connections the kernel opens for itself")
class CommunityKernelConnectionsTest {

    private final CommunityPersistenceEngine engine = new CommunityPersistenceEngine(new PersistenceConfig(
            "jdbc:h2:mem:kernel_connections_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "",
            2, 1, 5_000L, 60_000L, 600_000L, false, false, false, 0, Map.of(), Map.of()));

    private final List<StorageContext> intercepted = new ArrayList<>();

    @AfterEach
    void close() {
        engine.close();
    }

    @Test
    @DisplayName("the interceptors registered so far run on it, in the system scope, and registration stays open")
    void runsRegisteredInterceptorsAndKeepsRegistrationOpen() {
        engine.registerInterceptor((_, context) -> intercepted.add(context));

        try (PersistenceConnection connection = KernelConnections.open(engine)) {
            assertThat(connection.isOpen()).isTrue();
        }
        engine.registerInterceptor((_, context) -> intercepted.add(context));
        try (PersistenceConnection connection = engine.openConnection()) {
            assertThat(connection.isOpen()).isTrue();
        }

        assertThat(intercepted).containsExactly(
                ImmutableStorageContext.GLOBAL, ImmutableStorageContext.GLOBAL, ImmutableStorageContext.GLOBAL);
    }

    @Test
    @DisplayName("it does not become the connection of the request it is opened in")
    void doesNotJoinARequestSession() {
        engine.registerInterceptor((_, context) -> intercepted.add(context));
        PersistenceSessionBox box = new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);

        ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box).run(() -> {
            try (PersistenceConnection kernel = KernelConnections.open(engine);
                 PersistenceConnection request = engine.openConnection(ImmutableStorageContext.GLOBAL)) {
                assertThat(kernel.isOpen()).isTrue();
                assertThat(request.isOpen()).isTrue();
            } finally {
                box.release();
            }
        });

        assertThat(intercepted).as("one checkout each")
                .containsExactly(ImmutableStorageContext.GLOBAL, ImmutableStorageContext.GLOBAL);
    }

    @Test
    @DisplayName("a closed engine refuses it")
    void closedEngineRefuses() {
        engine.close();

        assertThatThrownBy(() -> KernelConnections.open(engine)).isInstanceOf(IllegalStateException.class);
    }
}
