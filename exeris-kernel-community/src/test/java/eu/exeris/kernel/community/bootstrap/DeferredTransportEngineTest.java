/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.transport.NativeTcpTransportProvider;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportStats;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the deferred engine answers before the provider's engine exists. No allocator is bound here. */
class DeferredTransportEngineTest {

    private static DeferredTransportEngine engine() {
        return new DeferredTransportEngine(new NativeTcpTransportProvider(),
                TransportConfig.serverDefaults(1));
    }

    @Test
    @DisplayName("before start: configured mode, empty stats, handlers accepted, connect refused")
    void answersWithoutADelegate() {
        try (DeferredTransportEngine engine = engine()) {
            engine.setStreamHandler(TransportStream::close);
            engine.setConnectionHandler(connection -> { });

            assertThat(engine.mode()).isEqualTo(TransportMode.SERVER);
            assertThat(engine.stats()).isEqualTo(TransportStats.EMPTY);
            assertThat(engine.engineName()).endsWith("/bootstrap");
            assertThatThrownBy(() -> engine.connect("127.0.0.1", 1)).isInstanceOf(IllegalStateException.class);
            engine.stop();
        }
    }

    @Test
    @DisplayName("a closed engine does not start")
    void closedEngineRefusesStart() {
        DeferredTransportEngine engine = engine();
        engine.close();

        assertThatThrownBy(engine::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("Engine is closed");
    }
}
