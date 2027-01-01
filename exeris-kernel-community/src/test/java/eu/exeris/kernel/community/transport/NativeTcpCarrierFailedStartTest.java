/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.transport.TransportException;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a listener that could not bind leaves behind. */
class NativeTcpCarrierFailedStartTest {

    @Test
    @DisplayName("a failed bind closes the listening channel")
    void failedBindReleasesTheChannel() throws Exception {
        try (MemoryAllocator allocator = new CommunityMemoryProvider()
                        .createAllocator(MemoryProviderConfig.defaults());
                ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("0.0.0.0"))) {
            ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, allocator).run(() -> {
                try (NativeTcpCarrier carrier = (NativeTcpCarrier) new NativeTcpTransportProvider()
                        .createEngine(TransportConfig.serverDefaults(taken.getLocalPort()))) {
                    carrier.setStreamHandler(TransportStream::close);

                    assertThatThrownBy(carrier::start).isInstanceOf(TransportException.class);
                    assertThat(carrier.listenerOpen()).isFalse();
                }
            });
        }
    }
}
