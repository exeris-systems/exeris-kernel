/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The bounds of a lingering close, on supplied times. */
@DisplayName("Native TCP stream: lingering close bounds")
class NativeTcpStreamLingerBoundsTest {

    /** Near the wrap of {@code System.nanoTime()}, so a comparison of absolute values would fail. */
    private static final long START = Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(2L);
    private static final long QUIET = NativeTcpStreamLingerBounds.QUIET_NANOS;
    private static final long DRAINED_LIMIT = NativeTcpStreamLingerBounds.DRAINED_LIMIT_NANOS;
    private static final long UNKNOWN_QUIET = NativeTcpStreamLingerBounds.UNKNOWN_QUIET_NANOS;
    private static final int UNACKNOWLEDGED = 4096;
    private static final int FIN_ONLY = 1;
    private static final int UNKNOWN = -1;

    private final NativeTcpStreamLingerBounds bounds = new NativeTcpStreamLingerBounds();

    @Test
    @DisplayName("no bound passes while bytes are unacknowledged, however long the peer is silent")
    void unacknowledgedBytesHoldTheSocket() {
        assertThat(bounds.passed(START, UNACKNOWLEDGED, START)).isFalse();
        assertThat(bounds.passed(START + seconds(6L), UNACKNOWLEDGED, START)).isFalse();
        assertThat(bounds.passed(START + seconds(3_600L), UNACKNOWLEDGED, START)).isFalse();
    }

    @Test
    @DisplayName("the quiet bound counts from the last time the send buffer held bytes")
    void quietCountsFromTheLastNonEmptyBuffer() {
        long emptied = START + seconds(6L);
        assertThat(bounds.passed(emptied, UNACKNOWLEDGED, START)).isFalse();

        assertThat(bounds.passed(emptied + QUIET - 1L, FIN_ONLY, START)).isFalse();
        assertThat(bounds.passed(emptied + QUIET, FIN_ONLY, START)).isTrue();
    }

    @Test
    @DisplayName("a send buffer that was never seen holding bytes is quiet since the last byte moved")
    void quietCountsFromTheLastByte() {
        assertThat(bounds.passed(START + QUIET - 1L, 0, START)).isFalse();
        assertThat(bounds.passed(START + QUIET, 0, START)).isTrue();
    }

    @Test
    @DisplayName("an unreadable send buffer is released only after the longer quiet bound")
    void unreadableBufferNeverCountsAsEmpty() {
        assertThat(bounds.passed(START + QUIET, UNKNOWN, START)).isFalse();
        assertThat(bounds.passed(START + UNKNOWN_QUIET - 1L, UNKNOWN, START)).isFalse();
        assertThat(bounds.passed(START + UNKNOWN_QUIET, UNKNOWN, START)).isTrue();
    }

    @Test
    @DisplayName("with an unreadable send buffer, a peer that keeps sending is held past the drained limit")
    void unreadableBufferHasNoDrainedLimit() {
        for (long second = 0L; second <= 60L; second++) {
            long now = START + seconds(second);
            assertThat(bounds.passed(now, UNKNOWN, now)).isFalse();
        }
    }

    @Test
    @DisplayName("with an unreadable send buffer, a connection already quiet is released at the first look")
    void unreadableBufferReleasesAQuietConnectionAtOnce() {
        assertThat(bounds.passed(START, UNKNOWN, START - UNKNOWN_QUIET)).isTrue();
    }

    @Test
    @DisplayName("a count that becomes unreadable is quiet since the send buffer last held bytes")
    void lostCountKeepsTheLastNonEmptyBuffer() {
        long lastSeen = START + seconds(6L);
        assertThat(bounds.passed(lastSeen, UNACKNOWLEDGED, START)).isFalse();

        assertThat(bounds.passed(lastSeen + UNKNOWN_QUIET - 1L, UNKNOWN, START)).isFalse();
        assertThat(bounds.passed(lastSeen + UNKNOWN_QUIET, UNKNOWN, START)).isTrue();
    }

    @Test
    @DisplayName("a peer that keeps sending is released once the buffer has been empty for the drained limit")
    void drainedLimitReleasesAChattyPeer() {
        assertThat(bounds.passed(START, FIN_ONLY, START)).isFalse();

        long almost = START + DRAINED_LIMIT - 1L;
        assertThat(bounds.passed(almost, FIN_ONLY, almost)).isFalse();
        assertThat(bounds.passed(START + DRAINED_LIMIT, FIN_ONLY, START + DRAINED_LIMIT)).isTrue();
    }

    @Test
    @DisplayName("the drained limit restarts when the send buffer holds bytes again")
    void drainedLimitRestartsOnNewBytes() {
        assertThat(bounds.passed(START, FIN_ONLY, START)).isFalse();
        assertThat(bounds.passed(START + seconds(9L), UNACKNOWLEDGED, START)).isFalse();

        long afterwards = START + DRAINED_LIMIT;
        assertThat(bounds.passed(afterwards, FIN_ONLY, afterwards)).isFalse();
    }

    private static long seconds(long seconds) {
        return TimeUnit.SECONDS.toNanos(seconds);
    }
}
