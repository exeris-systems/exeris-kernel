/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.http.HttpRequestBodyDecoder;
import eu.exeris.kernel.spi.http.HttpRequestBodyEncoder;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.tck.contract.http.AbstractJsonRequestBodyStrictBindingTck;

import java.util.Map;

/** Binds the strict-binding contract to the request codecs {@link CommunityHttpProvider} wires. */
class CommunityJsonRequestBodyStrictBindingTckTest extends AbstractJsonRequestBodyStrictBindingTck {

    @Override
    protected HttpRequestBodyDecoder createDecoder() {
        return new CommunityHttpProvider().requestBodyDecoderRegistry().orElseThrow()
                .resolve(Map.class, "application/json");
    }

    @Override
    protected HttpRequestBodyEncoder createEncoder() {
        return new CommunityHttpProvider().requestBodyEncoderRegistry().orElseThrow().resolve(Map.class);
    }

    @Override
    protected MemoryAllocator createAllocator() {
        return new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
    }
}
