/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.testkit.runtime;

import eu.exeris.kernel.community.testkit.FixtureBootLock;
import eu.exeris.kernel.community.testkit.SystemPropertySnapshot;
import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.core.bootstrap.SubsystemOrchestrator;
import eu.exeris.kernel.spi.bootstrap.BootstrapSelector;
import eu.exeris.kernel.spi.bootstrap.Subsystem;
import eu.exeris.kernel.spi.bootstrap.SubsystemProvider;
import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedKernelTck.BootSpec;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Boots the kernel of the consumer's classpath through {@link KernelBootstrap}, for the
 * {@code AbstractBooted*Tck} suites. A binding implements {@code boot(BootSpec)} by calling
 * {@link #boot(BootSpec)}.
 *
 * <p>The configuration goes in as system properties and the application's subsystems through a
 * {@code ServiceLoader} entry, both of which are JVM-wide. {@link FixtureBootLock} is therefore held
 * for the whole run, the body included: a second call from another thread, and any other fixture's
 * start, waits until this kernel has stopped. A body must not wait for such a thread.
 *
 * <p>Using this class takes {@code exeris-kernel-tck} on the test classpath, which the testkit does
 * not pass on, and a kernel provider.
 *
 * @since 1.0
 */
@SuppressWarnings({"PMD.SignatureDeclareThrowsException", "PMD.AvoidCatchingGenericException"})
// SignatureDeclareThrowsException: the body is a test's own code, and its failure reaches the test unwrapped.
// AvoidCatchingGenericException: for the same reason whatever the body or the boot throws is carried out of
//   FixtureBootLock's Runnable and thrown again, an AssertionError included.
public final class BootedKernel {

    private static final String PROPERTY_PREFIX = "exeris.";
    private static final String SERVICE_ENTRY = "META-INF/services/" + SubsystemProvider.class.getName();

    /** Read by {@link ApplicationSubsystems}, which the service loader creates and nobody can hand anything. */
    private static final AtomicReference<List<Subsystem>> CONTRIBUTED = new AtomicReference<>(List.of());

    private BootedKernel() {
    }

    /**
     * Runs one boot to its end: publishes the configuration, boots the selected subsystems, runs the
     * body inside the kernel's scope, stops the kernel and restores the system properties.
     *
     * @param spec what to boot; its configuration keys carry no {@code exeris.} prefix
     * @throws Exception the failure of the boot, as {@link KernelBootstrap.BootstrapException}, or the
     *                   body's own, unwrapped
     */
    public static void boot(BootSpec spec) throws Exception {
        Objects.requireNonNull(spec, "spec must not be null");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        FixtureBootLock.bootExclusively(() -> {
            try {
                bootConfigured(spec, failure);
            } catch (Exception bootFailure) {
                // A body that failed explains a stop that failed after it.
                if (!failure.compareAndSet(null, bootFailure)) {
                    failure.get().addSuppressed(bootFailure);
                }
            }
        });
        switch (failure.get()) {
            case null -> {
                // The boot and the body both succeeded.
            }
            case Exception exception -> throw exception;
            case Error error -> throw error;
            case Throwable other -> throw new IllegalStateException("The body failed", other);
        }
    }

    private static void bootConfigured(BootSpec spec, AtomicReference<Throwable> bodyFailure)
            throws KernelBootstrap.BootstrapException {
        Map<String, String> config = spec.config();
        SystemPropertySnapshot previous = SystemPropertySnapshot.capture(
                config.keySet().stream().map(key -> PROPERTY_PREFIX + key).toArray(String[]::new));
        List<Subsystem> outer = CONTRIBUTED.getAndSet(List.copyOf(spec.applicationSubsystems()));
        try {
            config.forEach((key, value) -> System.setProperty(PROPERTY_PREFIX + key, value));
            ClassLoader providers = Thread.currentThread().getContextClassLoader();
            if (spec.applicationSubsystems().isEmpty()) {
                bootFrom(providers, spec, bodyFailure);
            } else {
                bootFrom(new ApplicationSubsystemsLoader(providers), spec, bodyFailure);
            }
        } finally {
            CONTRIBUTED.set(outer);
            previous.restore();
        }
    }

    private static void bootFrom(ClassLoader providers, BootSpec spec, AtomicReference<Throwable> bodyFailure)
            throws KernelBootstrap.BootstrapException {
        Set<String> selected = new LinkedHashSet<>(spec.subsystems());
        spec.applicationSubsystems().forEach(subsystem -> selected.add(subsystem.name()));
        KernelBootstrap bootstrap = KernelBootstrap.builder()
                .classLoader(providers)
                .selector(BootstrapSelector.forNames(selected.toArray(String[]::new)))
                .failurePolicy(spec.degrade()
                        ? SubsystemOrchestrator.FailurePolicy.DEGRADE
                        : SubsystemOrchestrator.FailurePolicy.FAIL_FAST)
                // The caller stops this kernel by returning from the body.
                .registerShutdownHook(false)
                .build();
        bootstrap.boot(() -> runBody(spec, bootstrap, bodyFailure));
    }

    private static void runBody(BootSpec spec, KernelBootstrap bootstrap, AtomicReference<Throwable> bodyFailure) {
        try {
            spec.kernelMain().run(bootstrap.healthMonitor());
        } catch (Throwable thrown) {
            bodyFailure.set(thrown);
        }
    }

    /**
     * Hands the current boot's application subsystems to the kernel's discovery. Public because
     * {@code ServiceLoader} requires it; not for use by tests.
     */
    public static final class ApplicationSubsystems implements SubsystemProvider {

        /** Creates the provider; called by {@code ServiceLoader}. */
        public ApplicationSubsystems() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Override
        public List<Subsystem> getSubsystems(ConfigProvider config) {
            return CONTRIBUTED.get();
        }

        @Override
        public String moduleName() {
            return "tck-application";
        }
    }

    /** Adds the service entry of {@link ApplicationSubsystems} to what its parent finds. */
    private static final class ApplicationSubsystemsLoader extends ClassLoader {

        private ApplicationSubsystemsLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Enumeration<URL> findResources(String name) throws IOException {
            return SERVICE_ENTRY.equals(name)
                    ? Collections.enumeration(List.of(URL.of(URI.create("memory:/" + name), new EntryHandler())))
                    : Collections.emptyEnumeration();
        }
    }

    /** Serves the service entry from memory. */
    private static final class EntryHandler extends URLStreamHandler {

        @Override
        protected URLConnection openConnection(URL url) {
            return new URLConnection(url) {
                @Override
                public void connect() {
                    connected = true;
                }

                @Override
                public InputStream getInputStream() {
                    return new ByteArrayInputStream(
                            ApplicationSubsystems.class.getName().getBytes(StandardCharsets.UTF_8));
                }
            };
        }
    }
}
