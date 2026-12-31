/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.tck.contract.persistence.AbstractPersistenceEngineTck;
import org.junit.jupiter.api.DisplayName;

import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;

/**
 * Community concrete TCK for {@link eu.exeris.kernel.spi.persistence.PersistenceEngine}.
 *
 * @since 0.5.0
 */
@DisplayName("Community: PersistenceEngine TCK")
class CommunityPersistenceEngineTckTest extends AbstractPersistenceEngineTck {

    @Override
    protected PersistenceEngine createEngine() {
        return new CommunityPersistenceProvider().createEngine(testConfig());
    }

    /** H2 has no {@code RETURNING}; its data change delta tables return the affected rows. */
    @Override
    protected Optional<String> rowReturningInsertSql(String table, long firstId, int rowCount) {
        StringJoiner rows = new StringJoiner(", ");
        for (int index = 0; index < rowCount; index++) {
            rows.add("(" + (firstId + index) + ")");
        }
        return Optional.of("SELECT id FROM FINAL TABLE (INSERT INTO " + table + " (id) VALUES " + rows + ")");
    }

    @Override
    protected Optional<String> rowReturningDeleteSql(String table, long id) {
        return Optional.of("SELECT id FROM OLD TABLE (DELETE FROM " + table + " WHERE id = " + id + ")");
    }

    @Override
    protected PersistenceEngine createEngineWithDedicatedConfig(String dedicatedKey) {
        PersistenceConfig dedicatedCfg = new PersistenceConfig(
                "jdbc:h2:mem:engine_tck_ded_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 4, 1, 5_000L, 60_000L, 600_000L, false, false, false, 0, Map.of());
        PersistenceConfig mainCfg = new PersistenceConfig(
                "jdbc:h2:mem:engine_tck_main_ded_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 4, 1, 5_000L, 60_000L, 600_000L, false, false, false, 0, Map.of(),
                Map.of(dedicatedKey, dedicatedCfg));
        return new CommunityPersistenceProvider().createEngine(mainCfg);
    }

    @Override
    protected PersistenceEngine createEngineWithDedicatedRlsEnabledConfig(String dedicatedKey) {
        PersistenceConfig dedicatedCfg = new PersistenceConfig(
                "jdbc:h2:mem:engine_tck_ded_rls_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 4, 1, 5_000L, 60_000L, 600_000L, false, false, false, 0, Map.of());
        // rlsEnabled=true — DEDICATED strategy must not require interceptor
        PersistenceConfig mainCfg = new PersistenceConfig(
                "jdbc:h2:mem:engine_tck_main_rls_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 4, 1, 5_000L, 60_000L, 600_000L, true, false, false, 0, Map.of(),
                Map.of(dedicatedKey, dedicatedCfg));
        return new CommunityPersistenceProvider().createEngine(mainCfg);
    }

    private static PersistenceConfig testConfig() {
        return new PersistenceConfig(
                "jdbc:h2:mem:community_persistence_engine_tck_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa",
                "",
                16,
                4,
                5_000L,
                60_000L,
                600_000L,
                false,
                false,
                false,
                0,
                Map.of()
        );
    }
}
