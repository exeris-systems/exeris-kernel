/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.http;

import eu.exeris.kernel.spi.exceptions.FaultOrigin;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.http.RequestBodyDecodeException;
import eu.exeris.kernel.spi.http.HttpEncodedBody;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpRequestBodyDecoder;
import eu.exeris.kernel.spi.http.HttpRequestBodyEncoder;
import eu.exeris.kernel.spi.http.HttpRequestDecodingContext;
import eu.exeris.kernel.spi.http.HttpRequestEncodingContext;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.tck.contract.json.AbstractJsonStrictBindingTck;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * TCK: {@link AbstractJsonStrictBindingTck} for request bodies, client encoder to server decoder.
 *
 * <p>A refused value raises {@link RequestBodyDecodeException} ({@code EX-HTTP-4013}), a caller fault,
 * and neither its message, its arguments nor any cause carries a value or a map key of the request.
 *
 * @since 1.0
 */
public abstract class AbstractJsonRequestBodyStrictBindingTck extends AbstractJsonStrictBindingTck {

    /**
     * Creates the contract; subclasses supply the codec pair.
     */
    protected AbstractJsonRequestBodyStrictBindingTck() {
        super();
    }

    /**
     * The request body decoder under test.
     *
     * @return the decoder; never {@code null}
     */
    protected abstract HttpRequestBodyDecoder createDecoder();

    /**
     * The client-side request body encoder of the same driver.
     *
     * @return the encoder; never {@code null}
     */
    protected abstract HttpRequestBodyEncoder createEncoder();

    @Override
    protected final byte[] encode(Object value) {
        HttpEncodedBody encoded = createEncoder()
                .encode(value, new HttpRequestEncodingContext(HttpMethod.POST, "/tck", allocator()));
        return drain(encoded.body());
    }

    @Override
    protected final Object decode(byte[] body, Class<?> target) {
        try (LoanedBuffer buffer = bufferOf(body)) {
            return createDecoder().decode(buffer, target,
                    new HttpRequestDecodingContext(HttpMethod.POST, "/tck", List.of(), allocator()));
        }
    }

    @Override
    protected final void assertRefusal(Throwable refusal, Class<?> target, byte[] body) {
        assertThat(refusal).isInstanceOfSatisfying(RequestBodyDecodeException.class, failure -> {
            assertThat(failure.errorCode()).isEqualTo(KernelErrorCodes.EX_HTTP_4013);
            assertThat(FaultOrigin.classify(failure)).isEqualTo(FaultOrigin.CALLER);
            assertThat(failure.rawArgs()).containsExactly(target.getName(), (long) body.length);
            int depth = 0;
            for (Throwable link = failure; link != null && depth < 16; link = link.getCause(), depth++) {
                if (link.getMessage() != null) {
                    // The digits of the refused values; none of them may appear anywhere in the failure.
                    assertThat(link.getMessage()).doesNotContain("73519", "20000", "12.7", "73.5", "\"73\"");
                }
            }
        });
    }

    @ParameterizedTest(name = "a map key is request content: {0}")
    @ValueSource(strings = {"{\"counts\":{\"hunter2\":12.7}}", "{\"times\":{\"hunter2\":\"hunter2\"}}",
        "{\"numbers\":[\"hunter2\"]}"})
    void doesNotEchoAMapKey(String json) {
        Throwable refusal = catchThrowable(
                () -> decode(json.getBytes(StandardCharsets.UTF_8), Containers.class));

        assertThat(refusal).isInstanceOf(RequestBodyDecodeException.class);
        int depth = 0;
        for (Throwable link = refusal; link != null && depth < 16; link = link.getCause(), depth++) {
            assertThat(String.valueOf(link.getMessage())).doesNotContain("hunter2");
        }
    }
}
