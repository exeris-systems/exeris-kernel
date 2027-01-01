/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConnection;

/**
 * Implemented by an engine that can tell the kernel's own connections from the application's.
 *
 * @since 1.0
 */
@FunctionalInterface
/* default */ interface KernelConnectionSource {

    /**
     * Opens a connection that does not count as the first one opened, so interceptor registration
     * stays open. See {@link KernelConnections#open}.
     *
     * @return a new system-scope {@link PersistenceConnection}
     */
    PersistenceConnection openKernelConnection();
}
