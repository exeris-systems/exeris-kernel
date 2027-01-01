/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.persistence;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionAffinity;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: an engine whose configuration has {@code rlsEnabled=false} refuses a
 * {@link StorageContext.IsolationStrategy#SEPARATED_SCHEMA} context, and serves {@code SHARED}
 * and system contexts.
 *
 * <p>The strategy arrives with each {@code StorageContext}, so the refusal is a property of opening a
 * connection and not of booting the engine. No case is skipped by an assumption: every persistence
 * engine accepts a context of this strategy, so every binding has to answer for it.
 *
 * <p>The suite sees the pool only through {@link PersistenceEngine#stats()}: after a refusal it
 * asserts that no connection is reported active. It cannot tell whether one was taken and returned,
 * so it does not assert how early the refusal happens.
 *
 * @since 1.0
 */
public abstract class AbstractSeparatedSchemaPreconditionTck {

    private static final StorageContext SEPARATED =
            ImmutableStorageContext.separatedSchema("tck-tenant", "tck_schema");
    private static final StorageContext SHARED = ImmutableStorageContext.shared("tck-tenant");

    private PersistenceEngine engine;

    /** Creates the contract; subclasses supply the engine via {@link #createEngineWithRlsDisabled()}. */
    public AbstractSeparatedSchemaPreconditionTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Creates an engine whose {@code PersistenceConfig} has {@code rlsEnabled=false}, with no
     * {@code ConnectionInterceptor} registered. The suite closes it.
     *
     * @return the engine; never {@code null}
     */
    protected abstract PersistenceEngine createEngineWithRlsDisabled();

    @BeforeEach
    final void setUpEngine() {
        engine = createEngineWithRlsDisabled();
        assertThat(engine).as("the binding supplies an engine").isNotNull();
    }

    @AfterEach
    final void tearDownEngine() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    @DisplayName("a SEPARATED_SCHEMA context is refused with EX-PERS-5006")
    void assert_separated_schema_is_refused() {
        assertRefused(() -> engine.openConnection(SEPARATED).close());
    }

    @Test
    @DisplayName("a registered interceptor does not change the refusal, and is not invoked")
    void assert_registered_interceptor_does_not_lift_the_refusal() {
        AtomicInteger invoked = new AtomicInteger();
        engine.registerInterceptor((connection, context) -> invoked.incrementAndGet());

        assertRefused(() -> engine.openConnection(SEPARATED).close());
        assertThat(invoked).hasValue(0);
    }

    @Test
    @DisplayName("an ambient SEPARATED_SCHEMA context is refused by the contextless overload")
    void assert_ambient_separated_schema_is_refused() {
        ScopedValue.where(KernelProviders.STORAGE_CONTEXT, SEPARATED)
                .run(() -> assertRefused(() -> engine.openConnection().close()));
    }

    @Test
    @DisplayName("SHARED and system contexts are served after the refusal")
    void assert_other_contexts_are_served_after_the_refusal() {
        assertRefused(() -> engine.openConnection(SEPARATED).close());

        assertServed(SHARED);
        assertServed(ImmutableStorageContext.GLOBAL);
    }

    @Test
    @DisplayName("connectionAffinity answers UNKNOWN for a SEPARATED_SCHEMA context")
    void assert_affinity_is_unknown() {
        assertThat(engine.connectionAffinity(SEPARATED)).isEqualTo(ConnectionAffinity.UNKNOWN);
    }

    private void assertRefused(Runnable open) {
        assertThatThrownBy(open::run)
                .isInstanceOfSatisfying(PersistenceProviderException.class, refusal ->
                        assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5006));
        assertThat(engine.stats().activeConnections()).as("a refusal leaves no connection active").isZero();
    }

    private void assertServed(StorageContext context) {
        try (PersistenceConnection connection = engine.openConnection(context)) {
            assertThat(connection.isOpen()).isTrue();
        }
    }
}
