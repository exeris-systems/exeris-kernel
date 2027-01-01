/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.bootstrap.booted;

import eu.exeris.kernel.spi.bootstrap.HealthProbe;
import eu.exeris.kernel.spi.bootstrap.Subsystem;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Base of the suites that judge a normally booted kernel. A binding supplies the boot; the suites
 * bind no provider by hand.
 *
 * <p>{@code eu.exeris.kernel.community.testkit.runtime.BootedKernel} in
 * {@code exeris-kernel-community-testkit} implements {@link #boot(BootSpec)} for any kernel booted by
 * Core's {@code KernelBootstrap}.
 *
 * @since 1.0
 */
public abstract class AbstractBootedKernelTck {

    /** Creates the base contract. */
    public AbstractBootedKernelTck() {
        super();
    }

    /**
     * Boots the implementation's kernel through its public bootstrap, runs {@code spec.kernelMain()}
     * inside it and returns once the kernel has stopped. Failures of the boot and of
     * {@code kernelMain} propagate.
     *
     * @param spec what to boot
     * @throws Exception the boot's or the body's failure
     */
    protected abstract void boot(BootSpec spec) throws Exception;

    /** The application's code inside the booted kernel. */
    @FunctionalInterface
    public interface KernelMain {
        /**
         * Runs inside the booted kernel's scope.
         *
         * @param health the running kernel's probe
         * @throws Exception any failure
         */
        void run(HealthProbe health) throws Exception;
    }

    /**
     * One boot.
     *
     * @param config                configuration keys, without a source prefix
     * @param subsystems            kernel subsystems to select (dependencies follow)
     * @param applicationSubsystems subsystems the application contributes; always selected
     * @param degrade               {@code true} for the DEGRADE failure policy
     * @param kernelMain            the body
     */
    public record BootSpec(Map<String, String> config, Set<String> subsystems,
                           List<Subsystem> applicationSubsystems, boolean degrade,
                           KernelMain kernelMain) {
    }

    /**
     * Fail-fast boot of the named subsystems.
     *
     * @param config     configuration keys, without a source prefix
     * @param subsystems kernel subsystems to select (dependencies follow)
     * @param main       the body
     * @throws Exception the boot's or the body's failure
     */
    protected final void boot(Map<String, String> config, Set<String> subsystems, KernelMain main)
            throws Exception {
        boot(new BootSpec(config, subsystems, List.of(), false, main));
    }

    /**
     * Returns a loopback port that was free a moment ago.
     *
     * @return the port
     * @throws IOException if none can be bound
     */
    protected static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
