/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.persistence;

/**
 * SPI: whether a connection opened now, on the calling thread, would be one the current scope
 * already holds.
 *
 * <p>Answered by {@link PersistenceEngine#connectionAffinity}. It describes pinning only: it does
 * not say whether a transaction is open on the pinned connection.
 *
 * @since 1.0
 */
public enum ConnectionAffinity {

    /**
     * Opening would return the connection pinned to the current scope, or create the pin that every
     * later open in the scope then shares. A second, independent connection is not to be had
     * through this engine here.
     */
    PINNED,

    /** Opening would return a connection of the caller's own, which its {@code close()} releases. */
    INDEPENDENT,

    /**
     * The engine gives no answer: it does not implement the question, or it cannot tell for the
     * current scope. A caller MUST NOT treat this as {@link #INDEPENDENT}.
     */
    UNKNOWN
}
