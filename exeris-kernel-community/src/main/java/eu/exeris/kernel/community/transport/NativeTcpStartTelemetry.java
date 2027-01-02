/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.core.telemetry.jfr.TelemetryJfrEvents.TransportBindJfrEvent;
import eu.exeris.kernel.spi.exceptions.transport.TransportException;

import java.io.IOException;
import java.nio.channels.ServerSocketChannel;

/** Records in JFR how the start of a {@link NativeTcpCarrier} ended. */
final class NativeTcpStartTelemetry {

    private static final String COMPONENT = "NativeTcpCarrier";

    private NativeTcpStartTelemetry() {
        // Static helper — no instances.
    }

    /** Records the port the listener is bound to, which is not the configured one if that is {@code 0}. */
    /* default */ static void listening(String engineName, ServerSocketChannel listener) {
        TransportBindJfrEvent.emit("", engineName, listener.socket().getLocalPort(), COMPONENT);
    }

    /** Records the failure and returns the exception for the caller to throw. */
    /* default */ static TransportException startFailure(String engineName, int port, IOException cause) {
        TransportException failure = TransportException.engineStartFailure(engineName, port, cause);
        TransportBindJfrEvent.emit(failure.errorCode(), engineName, port, COMPONENT);
        return failure;
    }
}
