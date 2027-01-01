/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.tck.contract.persistence.AbstractSeparatedSchemaPreconditionTck;
import org.junit.jupiter.api.DisplayName;

import java.util.Map;

/** Community binding of {@link AbstractSeparatedSchemaPreconditionTck} on H2. */
@DisplayName("Community: SEPARATED_SCHEMA precondition contract")
class CommunitySeparatedSchemaPreconditionTckTest extends AbstractSeparatedSchemaPreconditionTck {

    @Override
    protected PersistenceEngine createEngineWithRlsDisabled() {
        return new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                "jdbc:h2:mem:separated_schema_tck_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "", 4, 1, 5_000L, 60_000L, 600_000L, false, false, false, 0, Map.of()));
    }
}
