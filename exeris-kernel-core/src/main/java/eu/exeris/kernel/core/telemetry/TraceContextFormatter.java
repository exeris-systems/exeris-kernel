/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import eu.exeris.kernel.spi.telemetry.TraceContext;

import java.util.Objects;

/**
 * The kernel's one writer of the W3C {@code traceparent} value.
 *
 * <p>The {@code tracestate} value needs no formatting: it is {@link TraceContext#traceState()},
 * sent only when non-empty.
 *
 * <p><b>Allocation:</b> allocates (the returned string and its working array)
 * <p><b>Thread confinement:</b> any thread
 *
 * @since 1.0
 */
public final class TraceContextFormatter {

    private static final int TRACEPARENT_CHARS = 55;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private TraceContextFormatter() {
    }

    /**
     * Writes a context as a version {@code 00} {@code traceparent}, naming its span as the parent
     * of whatever receives it.
     *
     * <p>Of the flags only the sampled bit is written, because it is the only one whose meaning
     * this version defines.
     *
     * @param context the context to write; non-null
     * @return the 55-character value
     * @throws NullPointerException if {@code context} is {@code null}
     */
    public static String traceparent(TraceContext context) {
        Objects.requireNonNull(context, "context");
        char[] out = new char[TRACEPARENT_CHARS];
        out[0] = '0';
        out[1] = '0';
        out[2] = '-';
        writeHex(out, 3, context.traceIdHigh());
        writeHex(out, 19, context.traceIdLow());
        out[35] = '-';
        writeHex(out, 36, context.spanId());
        out[52] = '-';
        out[53] = '0';
        out[54] = context.isSampled() ? '1' : '0';
        return new String(out);
    }

    private static void writeHex(char[] out, int offset, long value) {
        for (int i = 0; i < 16; i++) {
            out[offset + i] = HEX[(int) (value >>> (60 - 4 * i)) & 0xF];
        }
    }
}
