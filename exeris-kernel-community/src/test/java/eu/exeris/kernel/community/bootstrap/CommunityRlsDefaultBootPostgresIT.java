/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: a kernel booted on PostgreSQL with persistence.rlsEnabled left unset")
class CommunityRlsDefaultBootPostgresIT {

    private static final String ROLE = "exeris_plain";
    private static final String PASSWORD = "role_pw";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    @BeforeAll
    static void provision() throws SQLException {
        try (Connection admin = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE " + ROLE + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + PASSWORD + "'");
            statement.execute("CREATE SCHEMA tenant_b AUTHORIZATION " + ROLE);
        }
    }

    @Test
    @DisplayName("every connection carries the keys and the search path of its own context")
    void everyContextIsPublished() throws Exception {
        List<String> seen = new ArrayList<>();

        PersistenceBoot.boot(POSTGRES.getJdbcUrl(), ROLE, PASSWORD, null, () -> {
            seen.add(session(ImmutableStorageContext.shared("tenant-a")));
            seen.add(session(ImmutableStorageContext.separatedSchema("tenant-b", "tenant_b")));
            seen.add(session(ImmutableStorageContext.system()));
        });

        assertThat(seen).containsExactly("tenant-a||public", "tenant-b||tenant_b", "||public");
    }

    @Test
    @DisplayName("a superuser is refused with EX-PERS-5009")
    void superuserIsRefused() {
        Throwable refusal = catchThrowable(() -> PersistenceBoot.boot(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), null, () -> { }));

        assertThat(PersistenceBoot.persistenceCause(refusal)).as("the cause chain of %s", refusal)
                .isNotNull()
                .satisfies(failure -> assertThat(failure.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5009));
    }

    /** The tenant key, the shared-scope key and the schema an unqualified name resolves in. */
    private static String session(StorageContext context) {
        try (PersistenceConnection connection = KernelProviders.persistenceEngine().openConnection(context);
             QueryResult result = connection.executeQuery(
                     "SELECT concat_ws('|', current_setting('exeris.tenant_id'), "
                             + "current_setting('exeris.shared_scope'), current_schema())")) {
            assertThat(result.next()).isTrue();
            return result.row().getString(0);
        }
    }
}
