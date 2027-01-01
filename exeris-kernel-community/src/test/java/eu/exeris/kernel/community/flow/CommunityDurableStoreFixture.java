/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.community.persistence.CommunityPersistenceProvider;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;

import java.time.Duration;
import java.util.Map;

/** The database side of the durable store TCK bindings. */
final class CommunityDurableStoreFixture {

    private CommunityDurableStoreFixture() {
    }

    static PersistenceEngine engine(String url, String username, String password) {
        return new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                url, username, password, 8, 1, 5_000L, 60_000L, 600_000L,
                false, false, false, 0, Map.of("run.migrations", "true")));
    }

    static void truncate(PersistenceEngine engine) {
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.executeUpdate("TRUNCATE TABLE exeris_saga_state");
        }
    }

    /** Shifts every lease into the past, which is what the database clock moving on looks like. */
    static void advanceStoreTime(PersistenceEngine engine, Duration elapsed) {
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(
                     "UPDATE exeris_saga_state SET lease_until = lease_until "
                             + "- CAST(? AS DOUBLE PRECISION) * INTERVAL '1' SECOND "
                             + "WHERE lease_until IS NOT NULL")) {
            stmt.bindDouble(0, elapsed.toMillis() / 1000d);
            stmt.executeUpdate();
        }
    }

    /** Inserts a row naming only the columns that existed before ADR-116. */
    static void insertWithOlderColumns(PersistenceEngine engine, FlowSnapshot snapshot) {
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(
                     "INSERT INTO exeris_saga_state (instance_id_most, instance_id_least, "
                             + "definition_name, current_step, state, last_update, timeout_at, "
                             + "compensation_stack, stack_pointer, opaque_state, step_name, "
                             + "definition_version, compensation_step_names, schema_version) "
                             + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            stmt.bindLong(0, snapshot.instanceIdMost());
            stmt.bindLong(1, snapshot.instanceIdLeast());
            stmt.bindString(2, snapshot.definitionName());
            stmt.bindInt(3, snapshot.currentStep());
            stmt.bindString(4, snapshot.state().name());
            stmt.bindInstant(5, snapshot.lastUpdate());
            stmt.bindInstant(6, snapshot.timeout());
            stmt.bindBytes(7, JdbcFlowSnapshotCodec.packCompensationStack(snapshot));
            stmt.bindInt(8, snapshot.stackPointer());
            stmt.bindBytes(9, snapshot.opaqueState());
            stmt.bindString(10, snapshot.currentStepName().orElse(null));
            stmt.bindInt(11, snapshot.definitionVersion());
            stmt.bindBytes(12, JdbcFlowSnapshotCodec.packCompensationStepNames(snapshot));
            stmt.bindLong(13, snapshot.schemaVersion() + 1L);
            stmt.executeUpdate();
        }
    }
}
