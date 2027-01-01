/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.persistence.PersistenceSessionBox;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Community: interceptors can be registered on a booted kernel (H2)")
class CommunityInterceptorRegistrationAfterBootTest {

    @ParameterizedTest(name = "flow.persistenceEnabled={0}")
    @ValueSource(strings = {"true", "false"})
    @DisplayName("an interceptor registered in the boot body runs on every connection opened after it")
    void interceptorRunsOnEveryConnection(String flowPersistence) throws Exception {
        List<StorageContext> intercepted = new ArrayList<>();
        StorageContext tenant = ImmutableStorageContext.shared("tenant-a");

        boot(flowPersistence, () -> {
            PersistenceEngine engine = KernelProviders.persistenceEngine();
            engine.registerInterceptor((_, context) -> intercepted.add(context));

            try (PersistenceConnection first = engine.openConnection(ImmutableStorageContext.GLOBAL);
                 PersistenceConnection second = engine.openConnection(tenant)) {
                assertThat(first.isOpen()).isTrue();
                assertThat(second.isOpen()).isTrue();
            }
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION,
                            new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false))
                    .run(() -> {
                        openAndClose(engine, tenant);
                        PersistenceSessionBox.currentOrNull().release();
                    });
        });

        assertThat(intercepted).containsExactly(ImmutableStorageContext.GLOBAL, tenant, tenant);
    }

    @Test
    @DisplayName("control: a connection the application opened still ends registration")
    void applicationConnectionEndsRegistration() throws Exception {
        boot("true", () -> {
            PersistenceEngine engine = KernelProviders.persistenceEngine();
            openAndClose(engine, ImmutableStorageContext.GLOBAL);

            assertThatThrownBy(() -> engine.registerInterceptor((_, _) -> { }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("before the first connection is opened");
        });
    }

    private static void openAndClose(PersistenceEngine engine, StorageContext context) {
        try (PersistenceConnection connection = engine.openConnection(context)) {
            assertThat(connection.isOpen()).isTrue();
        }
    }

    /** A pool of two: held together, two connections are the whole pool, the one the boot used included. */
    private static void boot(String flowPersistence, Runnable body) throws Exception {
        FlowSchemaBoot.boot(
                "jdbc:h2:mem:interceptor_boot_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "",
                Map.of("exeris.flow.persistenceEnabled", flowPersistence,
                        "exeris.persistence.runMigrations", "true",
                        "exeris.persistence.maxPoolSize", "2"),
                body);
    }
}
