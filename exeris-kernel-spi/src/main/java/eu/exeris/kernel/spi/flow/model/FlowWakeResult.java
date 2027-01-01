/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.flow.model;

/**
 * The outcome of {@link FlowSnapshotStore#signalWake signalWake} (ADR-116).
 *
 * <p><b>Allocation:</b> zero-alloc — enum constants.
 * <p><b>Thread confinement:</b> any thread — immutable.
 * <p><b>Ownership:</b> nothing to release.
 *
 * @since 1.0
 */
public enum FlowWakeResult {

    /** The wake is recorded on the row and stays there until a {@code resume} consumes it. */
    RECORDED,

    /** The row is terminal: nothing was written and there is nothing to wake. */
    FINISHED,

    /** No row, or a {@code COMPENSATING} one, which never executes forward: nothing was written. */
    REFUSED
}
