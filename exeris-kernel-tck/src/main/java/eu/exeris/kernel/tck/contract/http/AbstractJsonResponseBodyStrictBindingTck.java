/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.http;

import eu.exeris.kernel.spi.http.HttpEncodedBody;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpRequest;
import eu.exeris.kernel.spi.http.HttpResponseBodyDecoder;
import eu.exeris.kernel.spi.http.HttpResponseBodyEncoder;
import eu.exeris.kernel.spi.http.HttpResponseDecodingContext;
import eu.exeris.kernel.spi.http.HttpResponseEncodingContext;
import eu.exeris.kernel.spi.http.HttpVersion;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.tck.contract.json.AbstractJsonStrictBindingTck;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TCK: {@link AbstractJsonStrictBindingTck} for response bodies, server encoder to client decoder.
 *
 * <p>A refused value raises {@link IllegalStateException}, the failure
 * {@link HttpResponseBodyDecoder} documents; {@code KernelWebClient} reports it as a
 * {@code WebClientException}.
 *
 * @since 1.0
 */
public abstract class AbstractJsonResponseBodyStrictBindingTck extends AbstractJsonStrictBindingTck {

    /**
     * Creates the contract; subclasses supply the codec pair.
     */
    protected AbstractJsonResponseBodyStrictBindingTck() {
        super();
    }

    /**
     * The response body decoder under test.
     *
     * @return the decoder; never {@code null}
     */
    protected abstract HttpResponseBodyDecoder createDecoder();

    /**
     * The server-side response body encoder of the same driver.
     *
     * @return the encoder; never {@code null}
     */
    protected abstract HttpResponseBodyEncoder createEncoder();

    @Override
    protected final byte[] encode(Object value) {
        HttpRequest request = HttpRequest.noBody(HttpMethod.GET, "/tck", HttpVersion.HTTP_1_1, List.of());
        HttpEncodedBody encoded = createEncoder()
                .encode(value, new HttpResponseEncodingContext(request, allocator()));
        return drain(encoded.body());
    }

    @Override
    protected final Object decode(byte[] body, Class<?> target) {
        try (LoanedBuffer buffer = bufferOf(body)) {
            return createDecoder().decode(buffer, target,
                    new HttpResponseDecodingContext(200, List.of(), allocator()));
        }
    }

    @Override
    protected final void assertRefusal(Throwable refusal, Class<?> target, byte[] body) {
        assertThat(refusal).isInstanceOf(IllegalStateException.class);
    }
}
