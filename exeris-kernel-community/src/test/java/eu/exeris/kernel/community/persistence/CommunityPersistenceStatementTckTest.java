/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.tck.contract.persistence.AbstractPersistenceStatementTck;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The statement contract on H2, plus the Community binding's own out-of-range case. */
class CommunityPersistenceStatementTckTest extends AbstractPersistenceStatementTck {

    @Override
    protected PersistenceEngine createEngine() {
        String url = "jdbc:h2:mem:tck_data_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        return new CommunityPersistenceProvider().createEngine(new PersistenceConfig(url, "sa", "", 2, 2, 5_000L, 60_000L, 600_000L, false, false, false, 0, Map.of()));
    }

    @Test
    @DisplayName("binding a number no placeholder names fails and leaves the named parameter as bound")
    void unnamedIndexDoesNotOverwriteAnotherParameter() {
        try (PersistenceEngine engine = createEngine();
             PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare("SELECT CAST($1 AS INT), CAST($1 AS INT)")) {
            stmt.bindInt(0, 1);
            assertThatThrownBy(() -> stmt.bindInt(1, 2)).isInstanceOf(PersistenceProviderException.class);
            assertThatThrownBy(() -> stmt.bindInt(-1, 2)).isInstanceOf(PersistenceProviderException.class);
            try (QueryResult result = stmt.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.row().getInt(0)).isEqualTo(1);
                assertThat(result.row().getInt(1)).isEqualTo(1);
            }
        }
    }
}
