/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.transport.CommunityAdmissionCeilingResolver;
import eu.exeris.kernel.community.transport.CommunityQueuedWriteBoundResolver;
import eu.exeris.kernel.community.transport.CommunityReactorCountResolver;
import eu.exeris.kernel.community.telemetry.CommunityJfrEventCatalogue;
import eu.exeris.kernel.core.bootstrap.BootstrapProviderSelector;
import eu.exeris.kernel.spi.bootstrap.BootstrapPhase;
import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.transport.TransportException;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportKernelProviders;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportProvider;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * Bootstraps the Community transport engine: selects the highest-priority available
 * {@link TransportProvider}, builds its {@link TransportConfig}, and — unless
 * {@code transport.mode}/{@code network.transportMode} is unset or {@code DISABLED} — creates and
 * starts a {@link TransportEngine}.
 *
 * <p>Depends on {@code memory} and {@code crypto}, and runs in the SERVICES phase: the Community
 * driver requires {@code KernelProviders.MEMORY_ALLOCATOR} to be bound when the engine is created,
 * and separately reads {@code KernelProviders.CRYPTO_PROVIDER} — optionally, since not every
 * transport configuration wants TLS at all.
 *
 * <p>The engine published into kernel scope is a {@link DeferredTransportEngine}: the provider's own is
 * built in {@code start()}. A server-or-dual engine takes the application's handler from
 * {@link TransportKernelProviders#TRANSPORT_STREAM_HANDLER}, and {@code initialize()} refuses the boot
 * when nothing is bound there.
 */
final class CommunityTransportSubsystem extends AbstractCommunitySubsystem {

    private TransportProvider transportProvider;
    private TransportEngine transportEngine;
    private TransportConfig transportConfig;

    @Override
    public String name() {
        return "transport";
    }

    @Override
    public List<String> dependsOn() {
        return List.of("memory", "crypto");
    }

    @Override
    public BootstrapPhase phase() {
        return BootstrapPhase.SERVICES;
    }

    @Override
    public void initialize() {
        ConfigProvider configProvider = KernelProviders.CURRENT_CONFIG.get();
        transportProvider = BootstrapProviderSelector.loadHighestPriority(
                        TransportProvider.class,
                        Comparator.comparingInt(TransportProvider::priority),
                        TransportProvider::isAvailable)
                .orElse(null);

        if (transportProvider == null) {
            return;
        }
        transportConfig = buildTransportConfig(configProvider);
        if (transportConfig.mode() == TransportMode.DISABLED) {
            return;
        }
        transportEngine = new DeferredTransportEngine(transportProvider, transportConfig);
        if (transportConfig.mode() == TransportMode.SERVER || transportConfig.mode() == TransportMode.DUAL) {
            transportEngine.setStreamHandler(TransportKernelProviders.transportStreamHandler()
                    .orElseThrow(() -> noStreamHandler(transportProvider.providerName(), transportConfig.mode())));
        }
    }

    private static TransportException noStreamHandler(String providerName, TransportMode mode) {
        String reason = "transport.mode " + mode + " accepts streams and no handler is bound: "
                + "bind TransportKernelProviders.TRANSPORT_STREAM_HANDLER around boot()";
        // The exception's own message is the generic bootstrap one, so the cause carries the reason into
        // the stack trace an operator reads.
        return TransportException.bootstrapFailure(providerName, reason, new IllegalStateException(reason));
    }

    @Override
    public void start() {
        if (transportEngine == null) {
            return;
        }
        // This driver's hot-path JFR event classes initialise here, on the thread that starts the
        // subsystem: a virtual thread inside a <clinit> pins its carrier for the whole of it.
        CommunityJfrEventCatalogue.warmHotPath(name());
        transportEngine.start();
        markRunning(true);
    }

    @Override
    public void stop() {
        markRunning(false);
        if (transportEngine != null) {
            transportEngine.close();
        }
    }

    @Override
    public UnaryOperator<ScopedValue.Carrier> providerBindings() {
        if (transportProvider == null || transportEngine == null
                || transportConfig == null || transportConfig.mode() == TransportMode.DISABLED) {
            return defaultProviderBindings();
        }
        return CommunityCarrierBindings.operator(
            CommunityCarrierBindings.binding(KernelProviders.TRANSPORT_PROVIDER, transportProvider),
            CommunityCarrierBindings.binding(KernelProviders.TRANSPORT_ENGINE, transportEngine)
        );
    }

    /* default */ static TransportConfig buildTransportConfig(ConfigProvider configProvider) {
        ConfigProvider.KernelSettings settings = configProvider.kernelSettings().get();
        ConfigProvider.NetworkSettings network = settings.network();

        TransportMode mode = resolveMode(configProvider);
        if (mode == TransportMode.DISABLED) {
            return TransportConfig.disabled();
        }

        int reactors = CommunityReactorCountResolver.resolve(configProvider);

        String bindAddress = configProvider.getString("transport.bindAddress")
            .orElse(TransportConfig.DEFAULT_BIND_ADDRESS);

        int port = configProvider.getInt("transport.port")
            .orElse(network.port());

        int maxConnections = configProvider.getInt("transport.maxConnections")
            .orElse(4096);

        long idleTimeoutMillis = configProvider.getLong("transport.idleTimeoutMillis")
            .orElse(30_000L);

        int maxActiveStreams = CommunityAdmissionCeilingResolver.resolve(configProvider);
        int maxQueuedWriteBytes = CommunityQueuedWriteBoundResolver.resolve(configProvider);

        String certPath = configProvider.getString("transport.certPath")
                .orElse(configProvider.getString("network.certPath").orElse(null));
        String keyPath = configProvider.getString("transport.keyPath")
                .orElse(configProvider.getString("network.keyPath").orElse(null));

        return new TransportConfig(
                mode,
            bindAddress,
            port,
                reactors,
                certPath,
                keyPath,
            maxConnections,
            idleTimeoutMillis,
            maxActiveStreams,
            maxQueuedWriteBytes
        );
    }

    private static TransportMode resolveMode(ConfigProvider configProvider) {
        String configuredMode = configProvider.getString("transport.mode")
                .orElse(configProvider.getString("network.transportMode").orElse(null));

        if (configuredMode == null || configuredMode.isBlank()) {
            return TransportMode.DISABLED;
        }

        return switch (configuredMode.strip().toUpperCase(Locale.ROOT)) {
            case "SERVER" -> TransportMode.SERVER;
            case "CLIENT" -> TransportMode.CLIENT;
            case "DUAL" -> TransportMode.DUAL;
            case "DISABLED" -> TransportMode.DISABLED;
            default -> throw new IllegalArgumentException("Unsupported transport.mode: " + configuredMode);
        };
    }
}
