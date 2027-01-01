/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.http.http1;

import eu.exeris.kernel.core.http.HttpFieldOctets;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * RFC 9112 — HTTP/1.1 Response Encoder.
 *
 * <h2>Contract</h2>
 * <p>Writes HTTP/1.1 status-line and header fields directly into a
 * {@link MemorySegment} — no intermediate String concatenation on the hot path.
 *
 * <p>A header field is written one octet per char (ISO-8859-1), under the rule of
 * {@link HttpFieldOctets}. The reason phrase is ASCII.
 *
 * @since 0.5
 */
public final class Http1ResponseEncoder {

    private static final int HTTP_STATUS_MIN = 100;
    private static final int HTTP_STATUS_MAX = 599;
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] COLON_SPACE = {':', ' '};
    private static final byte[] HTTP_11_PREFIX = "HTTP/1.1 ".getBytes(StandardCharsets.US_ASCII);
    private static final int ASCII_CONTROL_MAX = 0x1F;
    private static final int MAX_ASCII_CODEPOINT = 0x7F;

    private Http1ResponseEncoder() {
    }

    /**
     * Writes an HTTP/1.1 status-line — {@code HTTP/1.1 <statusCode> <reasonPhrase>\r\n} —
     * into the segment at {@code offset}.
     *
     * @param seg        destination segment
     * @param offset     byte offset
     * @param statusCode HTTP status code (e.g. 200)
     * @param reasonPhrase reason phrase (e.g. "OK")
     * @return new byte position after the status-line CRLF
     * @throws NullPointerException     if {@code reasonPhrase} is {@code null}
     * @throws IllegalArgumentException if {@code statusCode} is not a 3-digit value in
     *                                  {@code [100, 599]}, or {@code reasonPhrase} carries a
     *                                  non-ASCII or ASCII control character
     */
    @SuppressWarnings("PMD.AssignmentInOperand")
    public static long writeStatusLine(MemorySegment seg, long offset,
                                       int statusCode, String reasonPhrase) {
        Objects.requireNonNull(reasonPhrase, "HTTP/1.1 reason phrase must not be null");
        long pos = offset;
        pos = writeBytes(seg, pos, HTTP_11_PREFIX);
        pos = writeAsciiInt(seg, pos, statusCode);
        seg.set(ValueLayout.JAVA_BYTE, pos++, (byte) ' ');
        pos = writeAscii(seg, pos, reasonPhrase);
        pos = writeBytes(seg, pos, CRLF);
        return pos;
    }

    /**
     * Writes one HTTP/1.1 header field — {@code name: value\r\n} — into the segment at
     * {@code offset}.
     *
     * @param seg    destination segment
     * @param offset byte offset
     * @param name   header name
     * @param value  header value
     * @return new byte position after the header CRLF
     * @throws NullPointerException     if {@code name} or {@code value} is {@code null}
     * @throws IllegalArgumentException if {@link HttpFieldOctets} refuses {@code name} or
     *                                  {@code value}
     */
    public static long writeHeader(MemorySegment seg, long offset, String name, String value) {
        Objects.requireNonNull(name, "HTTP header name must not be null");
        Objects.requireNonNull(value, "HTTP header value must not be null");
        long pos = offset;
        HttpFieldOctets.requireName(name);
        pos = writeAscii(seg, pos, name);
        pos = writeBytes(seg, pos, COLON_SPACE);
        pos = HttpFieldOctets.writeValue(value, seg, pos);
        pos = writeBytes(seg, pos, CRLF);
        return pos;
    }

    /**
     * Writes the terminal CRLF that separates headers from the body.
     *
     * @param seg    destination segment
     * @param offset byte offset
     * @return new byte position
     */
    public static long writeHeaderEnd(MemorySegment seg, long offset) {
        return writeBytes(seg, offset, CRLF);
    }

    // =========================================================================
    // Internal
    // =========================================================================

    private static long writeBytes(MemorySegment seg, long pos, byte[] data) {
        MemorySegment.copy(data, 0, seg, ValueLayout.JAVA_BYTE, pos, data.length);
        return pos + data.length;
    }

    private static long writeAscii(MemorySegment seg, long pos, String str) {
        for (int charIdx = 0; charIdx < str.length(); charIdx++) {
            char codeUnit = str.charAt(charIdx);
            if (codeUnit > MAX_ASCII_CODEPOINT) {
                throw new IllegalArgumentException(
                        "Non-ASCII character (code point " + (int) codeUnit + ") " +
                                "in HTTP/1.1 field at index " + charIdx);
            }
            if (codeUnit <= ASCII_CONTROL_MAX || codeUnit == MAX_ASCII_CODEPOINT) {
                throw new IllegalArgumentException(
                        "ASCII control character (code point " + (int) codeUnit + ") " +
                                "not allowed in HTTP/1.1 field at index " + charIdx);
            }
            seg.set(ValueLayout.JAVA_BYTE, pos + charIdx, (byte) codeUnit);
        }
        return pos + str.length();
    }

    private static long writeAsciiInt(MemorySegment seg, long pos, int value) {
        if (value < HTTP_STATUS_MIN || value > HTTP_STATUS_MAX) {
            throw new IllegalArgumentException(
                    "HTTP status code must be a 3-digit value in [100, 599], got: " + value);
        }
        seg.set(ValueLayout.JAVA_BYTE, pos,     (byte) ('0' + value / 100));
        seg.set(ValueLayout.JAVA_BYTE, pos + 1, (byte) ('0' + value / 10 % 10));
        seg.set(ValueLayout.JAVA_BYTE, pos + 2, (byte) ('0' + value % 10));
        return pos + 3;
    }
}
