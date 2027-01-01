/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.events;

import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.codec.EventCodecContext;
import eu.exeris.kernel.spi.events.codec.EventPayloadCodec;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.tck.contract.json.AbstractJsonStrictBindingTck;

import java.lang.foreign.MemorySegment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TCK: {@link AbstractJsonStrictBindingTck} for event payloads, so for an event read from a stream or a
 * broker as well as one just published.
 *
 * <p>A refused value raises {@link IllegalStateException} to whoever called
 * {@link EventPayloadCodec#decode}.
 *
 * @since 1.0
 */
public abstract class AbstractJsonEventPayloadStrictBindingTck extends AbstractJsonStrictBindingTck {

    /**
     * Creates the contract; subclasses supply the codec.
     */
    protected AbstractJsonEventPayloadStrictBindingTck() {
        super();
    }

    /**
     * The event payload codec under test.
     *
     * @return the codec; never {@code null}
     */
    protected abstract EventPayloadCodec createCodec();

    @Override
    protected final byte[] encode(Object value) {
        try (EventPayload payload = createCodec().encode(value, EventCodecContext.json("tck"))) {
            byte[] bytes = new byte[payload.length()];
            MemorySegment.copy(payload.segment(), 0L, MemorySegment.ofArray(bytes), 0L, bytes.length);
            return bytes;
        }
    }

    @Override
    protected final Object decode(byte[] body, Class<?> target) {
        try (EventPayload payload = payloadOf(bufferOf(body))) {
            return createCodec().decode(payload, target, EventCodecContext.json("tck"));
        }
    }

    @Override
    protected final void assertRefusal(Throwable refusal, Class<?> target, byte[] body) {
        assertThat(refusal).isInstanceOf(IllegalStateException.class);
    }

    private static EventPayload payloadOf(LoanedBuffer buffer) {
        return new EventPayload() {
            @Override
            public MemorySegment segment() {
                return buffer.segment().asSlice(0L, buffer.size());
            }

            @Override
            public int length() {
                return Math.toIntExact(buffer.size());
            }

            @Override
            public int refCount() {
                return buffer.refCount();
            }

            @Override
            public void retain() {
                buffer.retain();
            }

            @Override
            public boolean isAlive() {
                return buffer.isAlive();
            }

            @Override
            public void close() {
                buffer.close();
            }
        };
    }
}
