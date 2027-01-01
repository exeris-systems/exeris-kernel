/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.community.transport.MapConfigProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.transport.TransportException;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportKernelProviders;
import eu.exeris.kernel.spi.transport.TransportStream;
import eu.exeris.kernel.spi.transport.StreamHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The engine of a transport subsystem whose start failed. */
class CommunityTransportSubsystemFailedStartTest {

    @Test
    @DisplayName("a failed start closes the engine")
    void failedStartClosesTheEngine() throws Exception {
        try (MemoryAllocator allocator = new CommunityMemoryProvider()
                        .createAllocator(MemoryProviderConfig.defaults());
                ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            MapConfigProvider config = new MapConfigProvider(Map.of("transport.mode", "SERVER",
                    "transport.bindAddress", "127.0.0.1"), Map.of("transport.port", taken.getLocalPort()));
            CommunityTransportSubsystem subsystem = new CommunityTransportSubsystem();
            ScopedValue.where(KernelProviders.CURRENT_CONFIG, config)
                    .where(KernelProviders.MEMORY_ALLOCATOR, allocator)
                    .where(TransportKernelProviders.TRANSPORT_STREAM_HANDLER, (StreamHandler) TransportStream::close)
                    .run(() -> {
                        subsystem.initialize();
                        assertThatThrownBy(subsystem::start).isInstanceOf(TransportException.class);
                        subsystem.providerBindings()
                                .apply(ScopedValue.where(KernelProviders.CURRENT_CONFIG, config))
                                .run(() -> {
                                    TransportEngine engine = KernelProviders.TRANSPORT_ENGINE.get();
                                    assertThatThrownBy(engine::start).isInstanceOf(IllegalStateException.class)
                                            .hasMessage("Engine is closed");
                                });
                    });
        }
    }
}
