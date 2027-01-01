/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;

/**
 * Connections the kernel opens for work of its own. Internal to this module: an application opens its
 * connections through {@link PersistenceEngine}.
 *
 * <p>{@link PersistenceEngine#registerInterceptor} is refused once the first connection has been
 * opened. A host registers its interceptors when it is handed the booted kernel, so a connection the
 * kernel opened before that must not count. The class is public because its callers sit in other
 * packages; {@code CommunityPersistenceArchitectureTest} names them.
 *
 * @since 1.0
 */
public final class KernelConnections {

    private KernelConnections() {
        // static-only
    }

    /**
     * Opens a system-scope connection without ending interceptor registration.
     *
     * <p>The interceptors registered so far run on it, and it never joins a request session. The
     * caller closes it before it returns to the host: back in the pool it is an ordinary pooled
     * connection, and every later checkout runs the interceptors registered by then.
     *
     * @param engine the engine to open from
     * @return a new connection; from an engine that does not distinguish kernel connections, one
     *         from {@link PersistenceEngine#openConnection()}, which does end registration
     */
    public static PersistenceConnection open(PersistenceEngine engine) {
        return engine instanceof KernelConnectionSource source
                ? source.openKernelConnection()
                : engine.openConnection();
    }
}
