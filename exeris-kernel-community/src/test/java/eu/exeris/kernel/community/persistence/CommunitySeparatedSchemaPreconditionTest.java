/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.TransactionIsolation;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CommunityPersistenceEngine: SEPARATED_SCHEMA requires persistence.rlsEnabled and an interceptor")
class CommunitySeparatedSchemaPreconditionTest {

    private static final String TENANT = "tenant-key-a";
    private static final String SCHEMA = "schema_a";
    private static final StorageContext SEPARATED = ImmutableStorageContext.separatedSchema(TENANT, SCHEMA);
    private static final String DEDICATED_KEY = "ds-a";

    @Test
    @DisplayName("flag off: refused with EX-PERS-5006, naming the strategy and the key, before any pool is resolved")
    void flagOffRefusesBeforePoolAccess() {
        try (CommunityPersistenceEngine engine = engine(false, true)) {
            assertRefused(() -> engine.openConnection(SEPARATED).close(), "persistence.rlsEnabled");

            assertThat(engine.stats().tenantPoolCount()).as("no tenant pool was created").isZero();
            assertThat(engine.stats().activeConnections()).isZero();
        }
    }

    @Test
    @DisplayName("flag off: refused without waiting on an exhausted pool")
    void flagOffRefusesWithoutAcquiring() {
        try (CommunityPersistenceEngine engine = engine(false, false);
             PersistenceConnection _ = engine.openConnection(ImmutableStorageContext.GLOBAL)) {
            // The pool holds one connection, and it is taken: an acquire would time out as
            // EX-PERS-5002, while the refusal is EX-PERS-5006.
            assertRefused(() -> engine.openConnection(SEPARATED).close(), "persistence.rlsEnabled");
        }
    }

    @Test
    @DisplayName("flag off: refused although an interceptor was registered by hand, which is not invoked")
    void flagOffRefusesDespiteManualInterceptor() {
        AtomicInteger invoked = new AtomicInteger();
        try (CommunityPersistenceEngine engine = engine(false, false)) {
            engine.registerInterceptor((connection, context) -> invoked.incrementAndGet());

            assertRefused(() -> engine.openConnection(SEPARATED).close(), "persistence.rlsEnabled");
            assertThat(invoked).hasValue(0);
        }
    }

    @Test
    @DisplayName("flag off: the ambient-context overload is refused the same way")
    void flagOffRefusesAmbientOpen() {
        try (CommunityPersistenceEngine engine = engine(false, false)) {
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, SEPARATED)
                    .run(() -> assertRefused(() -> engine.openConnection().close(), "persistence.rlsEnabled"));
        }
    }

    @Test
    @DisplayName("flag off, bound request session: refused without acquiring into the session")
    void flagOffRefusesInsideRequestSession() {
        try (CommunityPersistenceEngine engine = engine(false, false)) {
            PersistenceSessionBox box = box(engine);
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box)
                    .run(() -> assertRefused(() -> engine.openConnection(SEPARATED), "persistence.rlsEnabled"));

            assertThat(engine.stats().activeConnections()).as("the session holds nothing").isZero();
            box.release();
        }
    }

    @Test
    @DisplayName("flag off: a session already held under the schema's scope key does not serve the context")
    void flagOffRefusesBeforeConsultingRequestSession() {
        try (CommunityPersistenceEngine engine = engine(false, false)) {
            PersistenceSessionBox box = box(engine);
            box.getOrAcquireIfScopeMatches(SCHEMA, engine::openPhysical);
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box)
                    .run(() -> assertRefused(() -> engine.openConnection(SEPARATED), "persistence.rlsEnabled"));
            box.release();
        }
    }

    @Test
    @DisplayName("flag off: the request session's contextless acquire is refused under an ambient SEPARATED_SCHEMA")
    void flagOffRefusesSessionFallback() {
        try (CommunityPersistenceEngine engine = engine(false, false)) {
            PersistenceSessionBox box = box(engine);
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, SEPARATED)
                    .run(() -> assertRefused(box::requestScopedConnection, "persistence.rlsEnabled"));
            assertThat(engine.stats().activeConnections()).isZero();

            box.requestScopedConnection();
            ScopedValue.where(KernelProviders.STORAGE_CONTEXT, SEPARATED)
                    .run(() -> assertRefused(box::requestScopedConnection, "persistence.rlsEnabled"));
            box.release();
        }
    }

    @Test
    @DisplayName("flag on, no interceptor: refused before any pool is resolved, also inside a request session")
    void flagOnWithoutInterceptorRefuses() {
        try (CommunityPersistenceEngine engine = engine(true, true)) {
            assertRefused(() -> engine.openConnection(SEPARATED).close(), "ConnectionInterceptor");
            PersistenceSessionBox box = box(engine);
            ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box)
                    .run(() -> assertRefused(() -> engine.openConnection(SEPARATED), "ConnectionInterceptor"));

            assertThat(engine.stats().tenantPoolCount()).isZero();
            assertThat(engine.stats().activeConnections()).isZero();
            box.release();
        }
    }

    @Test
    @DisplayName("flag on with an interceptor: the connection opens and the interceptor runs")
    void flagOnWithInterceptorOpens() {
        AtomicInteger invoked = new AtomicInteger();
        try (CommunityPersistenceEngine engine = engine(true, false)) {
            engine.registerInterceptor((connection, context) -> invoked.incrementAndGet());

            assertThat(engine.connectionAffinity(SEPARATED)).isEqualTo(ConnectionAffinity.INDEPENDENT);
            try (PersistenceConnection connection = engine.openConnection(SEPARATED)) {
                assertThat(connection.isOpen()).isTrue();
            }
            assertThat(invoked).hasValue(1);
        }
    }

    @Test
    @DisplayName("connectionAffinity answers UNKNOWN wherever the open would be refused, and acquires nothing")
    void affinityIsUnknownWhereTheOpenIsRefused() {
        for (boolean rlsEnabled : new boolean[] {false, true}) {
            try (CommunityPersistenceEngine engine = engine(rlsEnabled, false)) {
                assertThat(engine.connectionAffinity(SEPARATED))
                        .as("rlsEnabled=%s, no request session", rlsEnabled)
                        .isEqualTo(ConnectionAffinity.UNKNOWN);
                PersistenceSessionBox box = box(engine);
                ScopedValue.where(PersistenceSessionBox.REQUEST_SESSION, box)
                        .run(() -> assertThat(engine.connectionAffinity(SEPARATED))
                                .as("rlsEnabled=%s, bound request session", rlsEnabled)
                                .isEqualTo(ConnectionAffinity.UNKNOWN));
                assertThat(engine.stats().activeConnections()).isZero();
                box.release();
            }
        }
    }

    @Test
    @DisplayName("flag on, no interceptor: affinity is UNKNOWN for SHARED with a key, not for the system context")
    void affinityIsUnknownForSharedWithoutInterceptor() {
        try (CommunityPersistenceEngine engine = engine(true, false)) {
            assertThat(engine.connectionAffinity(ImmutableStorageContext.shared(TENANT)))
                    .isEqualTo(ConnectionAffinity.UNKNOWN);
            assertThat(engine.connectionAffinity(ImmutableStorageContext.GLOBAL))
                    .isEqualTo(ConnectionAffinity.INDEPENDENT);
        }
    }

    @Test
    @DisplayName("a refused open does not block registering the interceptor; a served one does")
    void refusedOpenLeavesRegistrationPossible() {
        try (CommunityPersistenceEngine engine = engine(true, false)) {
            assertRefused(() -> engine.openConnection(SEPARATED).close(), "ConnectionInterceptor");

            engine.registerInterceptor((connection, context) -> { });
            engine.openConnection(SEPARATED).close();

            assertThatThrownBy(() -> engine.registerInterceptor((connection, context) -> { }))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("flag off: SHARED and DEDICATED open as before")
    void flagOffLeavesOtherStrategiesOpen() {
        try (CommunityPersistenceEngine engine = engine(false, false)) {
            for (StorageContext context : new StorageContext[] {
                    ImmutableStorageContext.shared(TENANT),
                    ImmutableStorageContext.dedicated(TENANT, DEDICATED_KEY)}) {
                assertThat(engine.connectionAffinity(context)).isEqualTo(ConnectionAffinity.INDEPENDENT);
                try (PersistenceConnection connection = engine.openConnection(context)) {
                    assertThat(connection.isOpen()).isTrue();
                }
            }
        }
    }

    private static void assertRefused(ThrowingCallable open, String causeMentions) {
        assertThatThrownBy(open)
                .isInstanceOfSatisfying(PersistenceProviderException.class, refusal -> {
                    assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5006);
                    assertThat(refusal.rawArgs()).containsExactly("RlsConnectionInterceptor", TENANT);
                    assertThat(refusal.getCause())
                            .hasMessageContaining("SEPARATED_SCHEMA")
                            .hasMessageContaining(causeMentions);
                    assertThat(refusal.getCause().getMessage()).doesNotContain(TENANT, SCHEMA);
                });
    }

    private static PersistenceSessionBox box(CommunityPersistenceEngine engine) {
        return new PersistenceSessionBox(engine, TransactionIsolation.READ_COMMITTED, false);
    }

    private static CommunityPersistenceEngine engine(boolean rlsEnabled, boolean perTenantPooling) {
        Map<String, PersistenceConfig> dedicated = Map.of(DEDICATED_KEY, config(false, false, Map.of()));
        return new CommunityPersistenceEngine(config(rlsEnabled, perTenantPooling, dedicated));
    }

    private static PersistenceConfig config(boolean rlsEnabled, boolean perTenantPooling,
                                            Map<String, PersistenceConfig> dedicated) {
        return new PersistenceConfig(
                "jdbc:h2:mem:separated_schema_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 1, 1, 300L, 60_000L, 600_000L,
                rlsEnabled, perTenantPooling, false, 4, Map.of(), dedicated);
    }
}
