/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import eu.exeris.kernel.spi.telemetry.TraceContext;

import java.util.List;
import java.util.Optional;

/**
 * The kernel's one reader of W3C {@code traceparent} and {@code tracestate} values.
 *
 * <p>Every input is caller-controlled, so the parser is total: it answers for any argument and
 * throws for none. It neither logs the text it is given nor puts it in an event.
 *
 * <p>A {@code traceparent} that is invalid or repeated is ignored together with
 * {@code tracestate}. A {@code tracestate} holding a member outside the grammar, or a key twice, is
 * dropped whole; one that is merely over the size limits of {@link TraceContext} is cut down by
 * whole members, those over 128 characters first and then from the end.
 *
 * <p><b>Allocation:</b> allocates (the result, and working collections when a {@code tracestate}
 * is present)
 * <p><b>Thread confinement:</b> any thread
 *
 * @since 1.0
 */
public final class TraceContextParser {

    private static final int TRACEPARENT_CHARS = 55;
    private static final int TRACE_ID_HIGH_AT = 3;
    private static final int TRACE_ID_LOW_AT = 19;
    private static final int SPAN_ID_AT = 36;
    private static final int FLAGS_AT = 53;
    private static final char SEPARATOR = '-';
    private static final String VERSION_FORBIDDEN = "ff";
    private static final String VERSION_CURRENT = "00";
    private static final int FLAGS_CHARS = 2;
    private static final int HALF_ID_CHARS = 16;

    private TraceContextParser() {
    }

    /**
     * Reads the trace headers of one inbound message into the sender's context.
     *
     * <p>The returned {@code spanId} is the sender's {@code parent-id}, not a span of this process,
     * and the flags are the sender's, unfiltered; a caller derives its own context from them
     * according to its trust policy. The causation id is absent.
     *
     * @param traceparent the values of every {@code traceparent} field, in order; {@code null} or
     *                    empty when there is none
     * @param tracestate  the values of every {@code tracestate} field, in order; {@code null} or
     *                    empty when there is none
     * @return the sender's context, or {@link Optional#empty()} when there is not exactly one valid
     *         {@code traceparent}
     */
    public static Optional<TraceContext> parse(List<String> traceparent, List<String> tracestate) {
        if (traceparent == null || traceparent.size() != 1) {
            return Optional.empty();
        }
        String value = traceparent.getFirst();
        if (value == null || !hasValidLayout(value)) {
            return Optional.empty();
        }
        long traceIdHigh = hex(value, TRACE_ID_HIGH_AT, HALF_ID_CHARS);
        long traceIdLow = hex(value, TRACE_ID_LOW_AT, HALF_ID_CHARS);
        long spanId = hex(value, SPAN_ID_AT, HALF_ID_CHARS);
        if ((traceIdHigh | traceIdLow) == 0L || spanId == 0L) {
            return Optional.empty();
        }
        int flags = (int) hex(value, FLAGS_AT, FLAGS_CHARS);
        return Optional.of(new TraceContext(
                traceIdHigh, traceIdLow, spanId, flags, TraceStateList.normalise(tracestate), 0L, 0L));
    }

    /** Version, field separators, hex digits and length; all-zero ids are judged by the caller. */
    private static boolean hasValidLayout(String value) {
        return value.length() >= TRACEPARENT_CHARS
                && hasSeparators(value)
                && hasHexFields(value)
                && !value.startsWith(VERSION_FORBIDDEN)
                && hasValidTail(value);
    }

    private static boolean hasSeparators(String value) {
        return value.charAt(TRACE_ID_HIGH_AT - 1) == SEPARATOR
                && value.charAt(SPAN_ID_AT - 1) == SEPARATOR
                && value.charAt(FLAGS_AT - 1) == SEPARATOR;
    }

    private static boolean hasHexFields(String value) {
        return isHex(value, 0, TRACE_ID_HIGH_AT - 1)
                && isHex(value, TRACE_ID_HIGH_AT, SPAN_ID_AT - 1)
                && isHex(value, SPAN_ID_AT, FLAGS_AT - 1)
                && isHex(value, FLAGS_AT, TRACEPARENT_CHARS);
    }

    // Only a later version may carry more, and only after a further separator.
    private static boolean hasValidTail(String value) {
        return value.length() == TRACEPARENT_CHARS
                || !value.startsWith(VERSION_CURRENT)
                && value.charAt(TRACEPARENT_CHARS) == SEPARATOR
                && hasNoControlBreak(value);
    }

    private static boolean hasNoControlBreak(String value) {
        return value.indexOf('\r') < 0 && value.indexOf('\n') < 0 && value.indexOf('\0') < 0;
    }

    private static boolean isHex(String value, int from, int end) {
        for (int i = from; i < end; i++) {
            if (digit(value.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    /** The value of a lowercase hex digit, or {@code -1}. */
    private static int digit(char character) {
        if (character >= '0' && character <= '9') {
            return character - '0';
        }
        if (character >= 'a' && character <= 'f') {
            return character - 'a' + 10;
        }
        return -1;
    }

    private static long hex(String value, int from, int chars) {
        long result = 0L;
        for (int i = from; i < from + chars; i++) {
            result = result << 4 | digit(value.charAt(i));
        }
        return result;
    }
}
