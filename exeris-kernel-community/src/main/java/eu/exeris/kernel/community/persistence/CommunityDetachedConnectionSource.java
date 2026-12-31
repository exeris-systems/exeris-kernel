/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.security.StorageContext;

/**
 * Implemented by an engine that can open a connection of the caller's own while a request-scoped
 * persistence session is bound.
 *
 * <p>For kernel-owned tables, whose writes must neither join a request's transaction nor pin its
 * session.
 *
 * @since 1.0
 */
@FunctionalInterface
public interface CommunityDetachedConnectionSource {

    /**
     * Opens a connection that is never the request session's: the caller owns it and closes it. The
     * engine's connection interceptors run on it for {@code storageContext}.
     *
     * @param storageContext the context the connection is configured and routed for
     * @return a new connection
     */
    PersistenceConnection openDetached(StorageContext storageContext);
}
