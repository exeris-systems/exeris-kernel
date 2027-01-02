/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events;

import eu.exeris.kernel.community.persistence.CommunityPersistenceProvider;
import eu.exeris.kernel.spi.events.EventStreamAppender;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.tck.contract.events.AbstractEventStreamAppenderTck;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;

import java.util.Map;

/**
 * The appender contract on H2. A lost insert race surfaces differently there than on PostgreSQL,
 * and the retry rule reads it, so both engines carry the contract.
 */
@DisplayName("Community: JdbcEventStreamAppender TCK (H2, ADR-049)")
class CommunityJdbcEventStreamAppenderTckTest extends AbstractEventStreamAppenderTck {

    private static PersistenceEngine engine;

    @BeforeAll
    static void bootstrap() {
        String url = "jdbc:h2:mem:event_log_tck;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        engine = new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                url, "sa", "", 8, 1, 30_000L, 60_000L, 600_000L, false, false, false, 0,
                Map.of("run.migrations", "true")));
    }

    @AfterAll
    static void teardown() {
        if (engine != null) {
            engine.close();
            engine = null;
        }
    }

    @Override
    protected EventStreamAppender createAppender() {
        return new JdbcEventStreamAppender(engine, "tck-event-appender-h2");
    }
}
