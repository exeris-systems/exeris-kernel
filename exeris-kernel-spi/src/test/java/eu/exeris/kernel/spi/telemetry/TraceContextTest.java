/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.telemetry;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.events.EventPayload;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("TraceContext")
class TraceContextTest {

    @Test
    @DisplayName("the constructor refuses every input that cannot be written to the wire")
    void constructorRefusesInvalidInput() {
        assertThatThrownBy(() -> new TraceContext(0, 0, 1, 0, "", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TraceContext(1, 1, 0, 0, "", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withFlags(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withFlags(256)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withState(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> withState("a".repeat(513)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withState(String.join(",", Collections.nCopies(33, "a"))))
                .isInstanceOf(IllegalArgumentException.class);
        for (String outside : new String[] {"\u001f", "\u007f", "\r", "\n", "\0", "\t", "é"}) {
            assertThatThrownBy(() -> withState("k=v" + outside))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("the values at each limit are accepted")
    void constructorAcceptsTheLimits() {
        assertThatCode(() -> {
            new TraceContext(1, 0, -1, 0, "", 0, 0);
            new TraceContext(0, 1, 1, 255, "", -1, -1);
            withState("a".repeat(512));
            withState(String.join(",", Collections.nCopies(32, "a")));
            withState(" ~");
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the sampled flag is bit 0 and nothing else")
    void sampledReadsBitZero() {
        assertThat(withFlags(TraceContext.FLAG_SAMPLED).isSampled()).isTrue();
        assertThat(withFlags(0xFF).isSampled()).isTrue();
        assertThat(withFlags(0xFE).isSampled()).isFalse();
    }

    @Test
    @DisplayName("a causation id is present when either half is non-zero")
    void causationIdPresence() {
        assertThat(new TraceContext(1, 1, 1, 0, "", 0, 0).hasCausationId()).isFalse();
        assertThat(new TraceContext(1, 1, 1, 0, "", 1, 0).hasCausationId()).isTrue();
        assertThat(new TraceContext(1, 1, 1, 0, "", 0, 1).hasCausationId()).isTrue();
    }

    @Test
    @DisplayName("toString shows ids and flags and never the trace state")
    void toStringLeavesOutTraceState() {
        TraceContext context = new TraceContext(0xab, 0xcd, 0xef, 1, "vendor=secret", 2, 3);

        assertThat(context).hasToString("TraceContext[traceId=00000000000000ab00000000000000cd, "
                + "spanId=00000000000000ef, traceFlags=01, "
                + "causationId=00000000000000020000000000000003]");
    }

    @Test
    @DisplayName("the slot carries the bound context and is unbound outside the scope")
    void slotCarriesTheContext() {
        TraceContext context = withState("");

        ScopedValue.where(KernelProviders.TRACE_CONTEXT, context)
                .run(() -> assertThat(KernelProviders.TRACE_CONTEXT.get()).isSameAs(context));

        assertThat(KernelProviders.TRACE_CONTEXT.isBound()).isFalse();
    }

    @Test
    @DisplayName("the empty payload carries no context")
    void emptyPayloadCarriesNoContext() {
        assertThat(EventPayload.empty().traceContext()).isEmpty();
    }

    private static TraceContext withFlags(int flags) {
        return new TraceContext(1, 1, 1, flags, "", 0, 0);
    }

    private static TraceContext withState(String state) {
        return new TraceContext(1, 1, 1, 0, state, 0, 0);
    }
}
