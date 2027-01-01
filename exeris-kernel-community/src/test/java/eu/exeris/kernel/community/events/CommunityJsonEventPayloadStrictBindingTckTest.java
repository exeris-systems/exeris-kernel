/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.events.codec.EventPayloadCodec;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.tck.contract.events.AbstractJsonEventPayloadStrictBindingTck;

import java.util.Map;

/** Binds the strict-binding contract to the codec {@link CommunityEventProvider} wires. */
class CommunityJsonEventPayloadStrictBindingTckTest extends AbstractJsonEventPayloadStrictBindingTck {

    @Override
    protected EventPayloadCodec createCodec() {
        return new CommunityEventProvider().eventPayloadCodecRegistry().orElseThrow()
                .resolve(Map.class, "application/json");
    }

    @Override
    protected MemoryAllocator createAllocator() {
        return new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
    }
}
