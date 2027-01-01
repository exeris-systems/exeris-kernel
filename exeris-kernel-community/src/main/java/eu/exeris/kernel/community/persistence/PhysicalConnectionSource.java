/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;

/**
 * Package-private capability seam: implemented by engines that can open a physical
 * connection directly, bypassing request-scoped session-box re-entry.
 *
 * <p>Used by {@link PersistenceSessionBox} to acquire a backing connection without
 * depending on {@link CommunityPersistenceEngine} by name.
 *
 * @since 0.6
 */
/* default */ interface PhysicalConnectionSource {

    /**
     * Opens a physical backing connection, bypassing request-scope session checks.
     *
     * @return a new physical {@link PersistenceConnection}
     */
    PersistenceConnection openPhysical();

    /**
     * Refuses when the ambient {@code StorageContext} is one this source cannot serve. A contextless
     * acquire asks it, including one answered from a session already held.
     *
     * @throws eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException
     *         {@code EX-PERS-5006} if the ambient context's isolation cannot be applied
     */
    void requireAmbientContextServable();

    /** Asks {@code engine} {@link #requireAmbientContextServable()} when it is such a source. */
    static void checkAmbientContext(PersistenceEngine engine) {
        if (engine instanceof PhysicalConnectionSource source) {
            source.requireAmbientContextServable();
        }
    }
}
