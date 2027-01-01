/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.community.memory.CommunityMemoryProvider;
import eu.exeris.kernel.spi.http.HttpResponseBodyDecoder;
import eu.exeris.kernel.spi.http.HttpResponseBodyEncoder;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryProviderConfig;
import eu.exeris.kernel.tck.contract.http.AbstractJsonResponseBodyStrictBindingTck;

import java.util.Map;

/** Binds the strict-binding contract to the response codecs {@link CommunityHttpProvider} wires. */
class CommunityJsonResponseBodyStrictBindingTckTest extends AbstractJsonResponseBodyStrictBindingTck {

    @Override
    protected HttpResponseBodyDecoder createDecoder() {
        return new CommunityHttpProvider().responseBodyDecoderRegistry().orElseThrow()
                .resolve(Map.class, "application/json");
    }

    @Override
    protected HttpResponseBodyEncoder createEncoder() {
        return new CommunityHttpProvider().responseBodyEncoderRegistry().resolve(Map.class);
    }

    @Override
    protected MemoryAllocator createAllocator() {
        return new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
    }
}
