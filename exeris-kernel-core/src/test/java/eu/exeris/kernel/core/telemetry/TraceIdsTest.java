/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.random.RandomGenerator;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TraceIds")
class TraceIdsTest {

    @Test
    @DisplayName("zero is drawn again rather than returned")
    void zeroIsDrawnAgain() {
        PrimitiveIterator.OfLong draws = LongStream.of(0L, 0L, 5L).iterator();
        RandomGenerator scripted = draws::nextLong;

        assertThat(TraceIds.nonZero(scripted)).isEqualTo(5L);
    }

    @Test
    @DisplayName("ids do not repeat")
    void idsDoNotRepeat() {
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            seen.add(TraceIds.nextId());
        }
        assertThat(seen).hasSize(10_000).doesNotContain(0L);
    }
}
