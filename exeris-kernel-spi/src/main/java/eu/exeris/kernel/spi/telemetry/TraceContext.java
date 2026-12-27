/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.telemetry;

import java.util.HexFormat;
import java.util.Objects;

/**
 * SPI: the W3C trace identity and causation id that a unit of work runs under.
 *
 * <p>The record is the value bound as {@code KernelProviders.TRACE_CONTEXT} and reported by
 * {@code EventPayload.traceContext()}. It identifies work for correlation only: a trace id is chosen
 * by whoever started the trace, so it is never an authorization input and never a metric attribute.
 *
 * <p><b>Allocation:</b> allocates (one instance per context; {@link #toString()} allocates its
 * result)
 * <p><b>Thread confinement:</b> any thread — the record is immutable
 * <p><b>Ownership:</b> nothing to release; it holds no native memory
 *
 * @param traceIdHigh     the high 64 bits of the 128-bit trace id; the two halves are never both
 *                        zero
 * @param traceIdLow      the low 64 bits of the trace id
 * @param spanId          the span the work runs as; never zero
 * @param traceFlags      the W3C trace flags, {@code 0..255}; {@link #FLAG_SAMPLED} is the only bit
 *                        the kernel interprets
 * @param traceState      the W3C {@code tracestate} list, {@code ""} when absent; at most
 *                        {@link #MAX_TRACE_STATE_CHARS} characters of {@code 0x20..0x7E} in at most
 *                        {@link #MAX_TRACE_STATE_MEMBERS} comma-separated members
 * @param causationIdHigh the high 64 bits of the id of what caused the work
 * @param causationIdLow  the low 64 bits of the causation id; both halves zero means no causation id
 * @since 1.0
 */
public record TraceContext(
        long traceIdHigh,
        long traceIdLow,
        long spanId,
        int traceFlags,
        String traceState,
        long causationIdHigh,
        long causationIdLow) {

    /** The trace flag that marks the trace as sampled. */
    public static final int FLAG_SAMPLED = 0x01;

    /** The longest {@code traceState} a context carries, in characters. */
    public static final int MAX_TRACE_STATE_CHARS = 512;

    /** The most comma-separated members a {@code traceState} holds. */
    public static final int MAX_TRACE_STATE_MEMBERS = 32;

    private static final int MAX_TRACE_FLAGS = 0xFF;
    private static final long ABSENT = 0L;
    private static final char FIRST_PRINTABLE = 0x20;
    private static final char LAST_PRINTABLE = 0x7E;
    private static final char MEMBER_SEPARATOR = ',';

    /**
     * Refuses a context that could not be written to the wire.
     *
     * <p>{@code traceState} is checked for its size and its character range only, not for the
     * {@code key=value} grammar of its members.
     *
     * @throws NullPointerException     if {@code traceState} is {@code null}
     * @throws IllegalArgumentException if the trace id or {@code spanId} is zero, if
     *                                  {@code traceFlags} is outside {@code 0..255}, or if
     *                                  {@code traceState} is too long, has too many members or
     *                                  holds a character outside {@code 0x20..0x7E}
     */
    public TraceContext {
        if (traceIdHigh == ABSENT && traceIdLow == ABSENT) {
            throw new IllegalArgumentException("trace id must not be all zero");
        }
        if (spanId == ABSENT) {
            throw new IllegalArgumentException("spanId must not be zero");
        }
        if (traceFlags < 0 || traceFlags > MAX_TRACE_FLAGS) {
            throw new IllegalArgumentException("traceFlags must be in 0..255, was " + traceFlags);
        }
        Objects.requireNonNull(traceState, "traceState must not be null; absent is \"\"");
        requireWireSafe(traceState);
    }

    /**
     * Reports whether the sampled flag is set.
     *
     * @return {@code true} if {@code (traceFlags & FLAG_SAMPLED) != 0}
     */
    public boolean isSampled() {
        return (traceFlags & FLAG_SAMPLED) != 0;
    }

    /**
     * Reports whether a causation id is present.
     *
     * @return {@code true} unless both causation halves are zero
     */
    public boolean hasCausationId() {
        return (causationIdHigh | causationIdLow) != 0L;
    }

    /**
     * Renders the ids and flags in lowercase hex, leaving out {@code traceState}, whose content is
     * vendor data that does not belong in a log.
     *
     * @return the ids and flags of this context
     */
    @Override
    public String toString() {
        HexFormat hex = HexFormat.of();
        return "TraceContext[traceId=" + hex.toHexDigits(traceIdHigh) + hex.toHexDigits(traceIdLow)
                + ", spanId=" + hex.toHexDigits(spanId)
                + ", traceFlags=" + hex.toHexDigits((byte) traceFlags)
                + ", causationId=" + hex.toHexDigits(causationIdHigh) + hex.toHexDigits(causationIdLow)
                + ']';
    }

    // The messages name the limit that was passed and never quote the value.
    private static void requireWireSafe(String traceState) {
        int length = traceState.length();
        if (length > MAX_TRACE_STATE_CHARS) {
            throw new IllegalArgumentException(
                    "traceState longer than " + MAX_TRACE_STATE_CHARS + " characters: " + length);
        }
        int members = countMembers(traceState);
        if (members > MAX_TRACE_STATE_MEMBERS) {
            throw new IllegalArgumentException(
                    "traceState holds more than " + MAX_TRACE_STATE_MEMBERS + " members: " + members);
        }
    }

    private static int countMembers(String traceState) {
        int members = traceState.isEmpty() ? 0 : 1;
        for (int i = 0; i < traceState.length(); i++) {
            char current = traceState.charAt(i);
            if (current < FIRST_PRINTABLE || current > LAST_PRINTABLE) {
                throw new IllegalArgumentException(
                        "traceState holds a character outside 0x20..0x7E at index " + i);
            }
            if (current == MEMBER_SEPARATOR) {
                members++;
            }
        }
        return members;
    }
}
