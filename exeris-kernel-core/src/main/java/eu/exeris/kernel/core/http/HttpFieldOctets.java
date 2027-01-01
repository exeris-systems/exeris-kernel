/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.http;

import eu.exeris.kernel.spi.http.HttpHeader;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * The charset rule every HTTP field is written under, whatever the protocol version: ISO-8859-1,
 * one octet per char, which is the inverse of how a received field is materialised.
 *
 * <ul>
 *   <li>A field name holds printable ASCII only, {@code U+0020} to {@code U+007E}.</li>
 *   <li>A field value holds {@code HTAB}, {@code U+0020} to {@code U+007E} and the obs-text range
 *       {@code U+0080} to {@code U+00FF} (RFC 9110 &sect;5.5). Every other control character, CR, LF
 *       and NUL among them, and every char above {@code U+00FF} is refused.</li>
 * </ul>
 *
 * <p>A refusal is an {@link IllegalArgumentException} that names the offending code point and index
 * and never the field's content.
 *
 * <p><b>Allocation:</b> no allocation for a field that is accepted
 * <p><b>Thread confinement:</b> none; stateless
 * <p><b>Ownership:</b> holds no resource; the destination segment stays the caller's
 *
 * @since 1.0
 */
public final class HttpFieldOctets {

    private static final int MAX_OCTET = 0xFF;
    private static final int SPACE = 0x20;
    private static final int DELETE = 0x7F;

    private HttpFieldOctets() {
    }

    /**
     * Refuses a field name that cannot be written.
     *
     * @param name field name
     * @throws IllegalArgumentException if a char is outside printable ASCII
     */
    public static void requireName(String name) {
        for (int index = 0; index < name.length(); index++) {
            char codeUnit = name.charAt(index);
            if (codeUnit < SPACE || codeUnit >= DELETE) {
                throw new IllegalArgumentException(codeUnit > DELETE
                        ? "Non-ASCII character (code point " + (int) codeUnit
                                + ") in HTTP field name at index " + index
                        : "ASCII control character (code point " + (int) codeUnit
                                + ") not allowed in HTTP field name at index " + index);
            }
        }
    }

    /**
     * Refuses a field value that cannot be written.
     *
     * @param value field value
     * @throws IllegalArgumentException if a char is above {@code U+00FF} or is a control character
     *                                  other than {@code HTAB}
     */
    public static void requireValue(String value) {
        for (int index = 0; index < value.length(); index++) {
            requireValueChar(value.charAt(index), index);
        }
    }

    /**
     * Refuses a field section before any of it is written, so that an encoder holding state across
     * fields is not left half-way through a block.
     *
     * @param fields header fields
     * @throws IllegalArgumentException if any name or value cannot be written
     */
    public static void requireFields(List<HttpHeader> fields) {
        for (HttpHeader field : fields) {
            requireName(field.name());
            requireValue(field.value());
        }
    }

    /**
     * Writes a value into {@code target}, one octet per char, refusing it as
     * {@link #requireValue(String)} does.
     *
     * @param value  field value
     * @param target destination segment
     * @param offset byte offset to start writing at
     * @return the position just past the last octet written
     * @throws IllegalArgumentException  if the value cannot be written
     * @throws IndexOutOfBoundsException if {@code target} is too small
     */
    public static long writeValue(String value, MemorySegment target, long offset) {
        for (int index = 0; index < value.length(); index++) {
            char codeUnit = value.charAt(index);
            requireValueChar(codeUnit, index);
            target.set(ValueLayout.JAVA_BYTE, offset + index, (byte) codeUnit);
        }
        return offset + value.length();
    }

    private static void requireValueChar(char codeUnit, int index) {
        if (codeUnit > MAX_OCTET) {
            throw new IllegalArgumentException("Character above U+00FF (code point " + (int) codeUnit
                    + ") in HTTP field value at index " + index);
        }
        if (codeUnit < SPACE && codeUnit != '\t' || codeUnit == DELETE) {
            throw new IllegalArgumentException("ASCII control character (code point " + (int) codeUnit
                    + ") not allowed in HTTP field value at index " + index);
        }
    }
}
