/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.flow.model;

/**
 * The outcome of a fenced write on a {@link FlowSnapshotStore}
 * ({@link FlowSnapshotStore#checkpoint checkpoint} and {@link FlowSnapshotStore#resume resume},
 * ADR-116).
 *
 * <p><b>Allocation:</b> zero-alloc — enum constants.
 * <p><b>Thread confinement:</b> any thread — immutable.
 * <p><b>Ownership:</b> nothing to release.
 *
 * @since 1.0
 */
public enum FlowWriteResult {

    /** The row holds the snapshot, written by this call or by an earlier identical one. */
    ACCEPTED,

    /**
     * A {@code PARKED} checkpoint met a recorded wake: nothing was written, and the owner resumes
     * instead of parking. Only {@link FlowSnapshotStore#checkpoint checkpoint} returns this.
     */
    WAKE_PENDING,

    /** The row is not the caller's at the version it holds: nothing was written. */
    CONFLICT
}
