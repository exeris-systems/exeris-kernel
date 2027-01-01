/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.persistence.RlsConnectionInterceptor;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Community: the RLS interceptor can be registered on a booted kernel (PostgreSQL)")
class CommunityInterceptorRegistrationAfterBootPostgresIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    @Test
    @DisplayName("every connection of the pool carries its caller's tenant, the one the boot used included")
    void everyConnectionCarriesItsTenant() throws Exception {
        List<String> tenants = new ArrayList<>();

        FlowSchemaBoot.boot(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                Map.of("exeris.flow.persistenceEnabled", "true",
                        "exeris.persistence.runMigrations", "true",
                        "exeris.persistence.rlsAllowBypassRole", "true",
                        "exeris.persistence.maxPoolSize", "2"),
                () -> {
                    PersistenceEngine engine = KernelProviders.persistenceEngine();
                    engine.registerInterceptor(RlsConnectionInterceptor.INSTANCE);
                    try (PersistenceConnection first = engine.openConnection(ImmutableStorageContext.shared("tenant-a"));
                         PersistenceConnection second = engine.openConnection(ImmutableStorageContext.shared("tenant-b"))) {
                        tenants.add(tenantOf(first));
                        tenants.add(tenantOf(second));
                    }
                });

        assertThat(tenants).containsExactly("tenant-a", "tenant-b");
    }

    private static String tenantOf(PersistenceConnection connection) {
        try (PersistenceStatement statement =
                     connection.prepare("SELECT current_setting('exeris.tenant_id', true)");
             QueryResult result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
            return result.row().getString(0);
        }
    }
}
