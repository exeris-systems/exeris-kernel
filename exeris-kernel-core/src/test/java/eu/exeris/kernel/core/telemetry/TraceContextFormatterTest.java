/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("TraceContextFormatter")
class TraceContextFormatterTest {

    @Test
    @DisplayName("writes version 00 and of the flags only the sampled bit")
    void writesVersion00AndTheSampledBit() {
        assertThat(TraceContextFormatter.traceparent(context(0xFF)))
                .isEqualTo("00-000000000000000afedcba9876543210-00000000000000b7-01");
        assertThat(TraceContextFormatter.traceparent(context(0xFE)))
                .isEqualTo("00-000000000000000afedcba9876543210-00000000000000b7-00");
    }

    @Test
    @DisplayName("what is written is read back with the same ids and sampled bit")
    void roundTripsThroughTheParser() {
        Random random = new Random(42L);
        for (int i = 0; i < 1_000; i++) {
            TraceContext written = new TraceContext(random.nextLong(), random.nextLong() | 1,
                    random.nextLong() | 1, random.nextInt(256), "a=1", random.nextLong(), 0);

            TraceContext read = TraceContextParser.parse(
                    List.of(TraceContextFormatter.traceparent(written)),
                    List.of(written.traceState())).orElseThrow();

            assertThat(read).isEqualTo(new TraceContext(written.traceIdHigh(), written.traceIdLow(),
                    written.spanId(), written.traceFlags() & TraceContext.FLAG_SAMPLED, "a=1", 0, 0));
        }
    }

    @Test
    @DisplayName("a null context is refused")
    void refusesNull() {
        assertThatThrownBy(() -> TraceContextFormatter.traceparent(null))
                .isInstanceOf(NullPointerException.class);
    }

    private static TraceContext context(int flags) {
        return new TraceContext(0x0a, 0xfedcba9876543210L, 0xb7, flags, "", 1, 2);
    }
}
