/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;

import java.util.LinkedHashMap;
import java.util.Map;

/** Boots a kernel with the {@code persistence} subsystem alone. */
final class PersistenceBoot {

    private PersistenceBoot() {
    }

    /**
     * Boots, runs {@code body} in the kernel's scope, stops, and restores the system properties.
     *
     * @param rlsEnabled the value of {@code persistence.rlsEnabled}, or {@code null} to leave it unset
     */
    static void boot(String jdbcUrl, String username, String password, String rlsEnabled, Runnable body)
            throws Exception {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("exeris.persistence.jdbcUrl", jdbcUrl);
        properties.put("exeris.persistence.username", username);
        properties.put("exeris.persistence.password", password);
        properties.put("exeris.persistence.maxPoolSize", "2");
        properties.put("exeris.persistence.rlsEnabled", rlsEnabled);

        Map<String, String> previous = new LinkedHashMap<>();
        properties.forEach((key, value) -> previous.put(key, set(key, value)));
        try {
            KernelBootstrap.builder()
                    .selector(BootstrapSelector.forNames("persistence"))
                    .build()
                    .boot(body::run);
        } finally {
            previous.forEach(PersistenceBoot::set);
        }
    }

    /** The first {@link PersistenceProviderException} in the cause chain, or {@code null}. */
    static PersistenceProviderException persistenceCause(Throwable failure) {
        Throwable current = failure;
        while (current != null && !(current instanceof PersistenceProviderException)) {
            current = current.getCause();
        }
        return (PersistenceProviderException) current;
    }

    private static String set(String key, String value) {
        return value == null ? System.clearProperty(key) : System.setProperty(key, value);
    }
}
