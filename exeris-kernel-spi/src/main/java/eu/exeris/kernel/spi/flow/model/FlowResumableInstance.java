/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.flow.model;

import java.util.Objects;

/**
 * One row of {@link FlowSnapshotStore#listResumable listResumable} (ADR-116): an unowned instance
 * that is due.
 *
 * <p><b>Allocation:</b> allocates — one record per listed row, beside its snapshot.
 * <p><b>Thread confinement:</b> any thread — immutable.
 * <p><b>Ownership:</b> nothing to release.
 *
 * @param snapshot the row as it stood when it was listed; listing takes no lease, so
 *                 {@link FlowSnapshotStore#claim claim} decides who runs it
 * @param stranded {@code true} for a {@code COMPENSATING} row that was never leased, of which nobody
 *                 can say how much of the rollback has run: a recovery sweep reports it and does not
 *                 claim it, an explicit {@code schedule} finishes it
 * @since 1.0
 */
public record FlowResumableInstance(FlowSnapshot snapshot, boolean stranded) {

    /**
     * Rejects a missing snapshot.
     *
     * @throws NullPointerException if {@code snapshot} is {@code null}
     */
    public FlowResumableInstance {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
    }
}
