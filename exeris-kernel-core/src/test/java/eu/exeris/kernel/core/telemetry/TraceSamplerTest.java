/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TraceSampler")
class TraceSamplerTest {

    @Test
    @DisplayName("the decision moves with the span id at a fixed ratio")
    void decidesFromTheSpanIdNotTheTraceId() {
        assertThat(TraceSampler.isSampled(true, 0.5, 1L)).isTrue();
        assertThat(TraceSampler.isSampled(true, 0.5, -1L)).isFalse();
        assertThat(TraceSampler.isSampled(true, 0.25, 0x3FFF_FFFF_FFFF_FFFFL)).isTrue();
        assertThat(TraceSampler.isSampled(true, 0.25, 0x4000_0000_0000_0000L)).isFalse();
    }

    @Test
    @DisplayName("ratio 1.0 samples every span id and ratio 0.0 none")
    void endsOfTheRange() {
        Random random = new Random(7L);
        for (long spanId : new long[] {1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, random.nextLong()}) {
            assertThat(TraceSampler.isSampled(true, 1.0, spanId)).isTrue();
            assertThat(TraceSampler.isSampled(true, 0.0, spanId)).isFalse();
            assertThat(TraceSampler.isSampled(true, Double.NaN, spanId)).isFalse();
        }
    }

    @Test
    @DisplayName("the sampled share follows the ratio")
    void shareFollowsTheRatio() {
        Random random = new Random(11L);
        int sampled = 0;
        for (int i = 0; i < 100_000; i++) {
            if (TraceSampler.isSampled(true, 0.1, random.nextLong())) {
                sampled++;
            }
        }
        assertThat(sampled).isBetween(9_500, 10_500);
    }

    @Test
    @DisplayName("nothing is sampled while tracing is off")
    void offSamplesNothing() {
        assertThat(TraceSampler.isSampled(false, 1.0, 1L)).isFalse();
    }
}
