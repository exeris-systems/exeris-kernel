/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.spi.context.KernelProviders;

import java.util.LinkedHashMap;
import java.util.Map;

/** Boots the {@code persistence} and {@code flow} subsystems against a given database. */
final class FlowSchemaBoot {

    private FlowSchemaBoot() {
    }

    /**
     * Boots the kernel with the given persistence credentials and {@code persistence.runMigrations}
     * left unset and {@code persistence.rlsEnabled} {@code false} unless {@code extra} sets them, then restores the system properties.
     *
     * @param extra further {@code exeris.*} properties
     * @param body  runs inside the booted kernel
     */
    static void boot(String jdbcUrl, String username, String password,
                     Map<String, String> extra, Runnable body) throws Exception {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("exeris.persistence.jdbcUrl", jdbcUrl);
        properties.put("exeris.persistence.username", username);
        properties.put("exeris.persistence.password", password);
        properties.put("exeris.persistence.maxPoolSize", "4");
        // H2 cannot hold the session keys, and the containers connect as a superuser.
        properties.put("exeris.persistence.rlsEnabled", "false");
        properties.putAll(extra);

        Map<String, String> previous = new LinkedHashMap<>();
        properties.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        try {
            KernelBootstrap.builder()
                    .selector(BootstrapSelector.forNames("persistence", "flow"))
                    .build()
                    .boot(() -> {
                        if (!KernelProviders.FLOW_ENGINE.isBound()) {
                            throw new AssertionError("flow engine is not bound");
                        }
                        body.run();
                    });
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, value);
                }
            });
        }
    }
}
