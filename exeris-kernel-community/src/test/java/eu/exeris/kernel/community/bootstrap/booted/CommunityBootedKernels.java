/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap.booted;

import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.core.bootstrap.SubsystemOrchestrator;
import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.spi.bootstrap.Subsystem;
import eu.exeris.kernel.spi.bootstrap.SubsystemProvider;
import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedKernelTck.BootSpec;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Boots the Community kernel through {@link KernelBootstrap}; configuration goes in as system properties. */
final class CommunityBootedKernels {

    private static volatile List<Subsystem> applicationSubsystems = List.of();

    private CommunityBootedKernels() {
    }

    /** Discovered through a META-INF/services entry written for one boot. */
    public static final class ApplicationSubsystems implements SubsystemProvider {
        @Override
        public List<Subsystem> getSubsystems(ConfigProvider config) {
            return applicationSubsystems;
        }

        @Override
        public String moduleName() {
            return "tck-application";
        }
    }

    static void boot(BootSpec spec) throws Exception {
        Map<String, String> previous = new HashMap<>();
        spec.config().forEach((key, value) -> previous.put(key, System.setProperty("exeris." + key, value)));
        Path services = Files.createTempDirectory("tck-services");
        Path entry = services.resolve("META-INF/services/" + SubsystemProvider.class.getName());
        Files.createDirectories(entry.getParent());
        Files.writeString(entry, ApplicationSubsystems.class.getName() + "\n");
        applicationSubsystems = spec.applicationSubsystems();
        Set<String> names = new HashSet<>(spec.subsystems());
        spec.applicationSubsystems().forEach(subsystem -> names.add(subsystem.name()));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{services.toUri().toURL()},
                CommunityBootedKernels.class.getClassLoader())) {
            KernelBootstrap bootstrap = KernelBootstrap.builder()
                    .classLoader(loader)
                    .selector(BootstrapSelector.forNames(names.toArray(String[]::new)))
                    .failurePolicy(spec.degrade()
                            ? SubsystemOrchestrator.FailurePolicy.DEGRADE
                            : SubsystemOrchestrator.FailurePolicy.FAIL_FAST)
                    .build();
            bootstrap.boot(() -> {
                try {
                    spec.kernelMain().run(bootstrap.healthMonitor());
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
        } finally {
            applicationSubsystems = List.of();
            previous.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty("exeris." + key);
                } else {
                    System.setProperty("exeris." + key, value);
                }
            });
            Files.delete(entry);
        }
        switch (failure.get()) {
            case null -> { }
            case Exception e -> throw e;
            case Error e -> throw e;
            default -> throw new AssertionError(failure.get());
        }
    }
}
