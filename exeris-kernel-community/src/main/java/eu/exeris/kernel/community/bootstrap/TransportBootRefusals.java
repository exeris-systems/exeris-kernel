/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.config.ConfigProvider;
import eu.exeris.kernel.spi.exceptions.transport.TransportException;
import eu.exeris.kernel.spi.http.HttpConfig;
import eu.exeris.kernel.spi.http.HttpMode;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportProvider;

/** The ways {@link CommunityTransportSubsystem} refuses a boot, each saying why in the cause. */
final class TransportBootRefusals {

    private TransportBootRefusals() {
    }

    /* default */ static TransportException noStreamHandler(String providerName, TransportMode mode) {
        String reason = "transport.mode " + mode + " accepts streams and no handler is bound: "
                + "bind TransportKernelProviders.TRANSPORT_STREAM_HANDLER around boot()";
        // The exception's own message is the generic bootstrap one, so the cause carries the reason into
        // the stack trace an operator reads.
        return TransportException.bootstrapFailure(providerName, reason, new IllegalStateException(reason));
    }

    /**
     * Refuses one port for the standalone listener and the HTTP server's own. Judged from the
     * {@code http.*} keys: {@code network.port} alone is both listeners' default, and whether this boot
     * runs the {@code http} subsystem is not known here; such a clash fails the later bind.
     */
    /* default */ static void refuseTheHttpPort(ConfigProvider configProvider, TransportConfig config) {
        if (config.mode() == TransportMode.CLIENT || config.port() == 0
                || configProvider.getString("http.mode").isEmpty() && configProvider.getInt("http.port").isEmpty()) {
            return;
        }
        HttpConfig http = CommunityHttpConfigResolver.buildHttpConfig(configProvider);
        if ((http.mode() == HttpMode.SERVER || http.mode() == HttpMode.DUAL) && http.port() == config.port()) {
            String reason = "transport.port and http.port are both " + config.port()
                    + "; each listener needs a port of its own (both default to network.port)";
            throw TransportException.bootstrapFailure("ExerisCommunity/Transport", reason,
                    new IllegalStateException(reason));
        }
    }

    /** An engine whose start failed is closed here: no one else holds it to close. */
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    /* default */ static void startOrClose(TransportEngine engine, TransportProvider provider,
            TransportConfig config) {
        try {
            engine.start();
        } catch (RuntimeException failure) {
            try {
                engine.close();
            } catch (RuntimeException closing) {
                failure.addSuppressed(closing);
            }
            if (config.mode() == TransportMode.CLIENT) {
                throw failure;
            }
            String reason = "the " + config.mode() + " transport did not start; it listens on "
                    + config.bindAddress() + ':' + config.port()
                    + " (transport.bindAddress; transport.port, which defaults to network.port)";
            throw TransportException.bootstrapFailure(provider.providerName(), reason,
                    new IllegalStateException(reason, failure));
        }
    }
}
