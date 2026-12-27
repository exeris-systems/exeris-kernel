/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

/**
 * The grammar of one trimmed {@code tracestate} member, {@code key=value}.
 *
 * <p>A key is {@code lcalpha 0*255(keychar)}, or {@code tenant "@" system} with a tenant of
 * {@code (lcalpha / DIGIT) 0*240(keychar)} and a system of {@code lcalpha 0*13(keychar)}. A value is
 * 1 to 256 characters of {@code 0x20..0x7E} other than {@code ,} and {@code =}.
 *
 * <p><b>Allocation:</b> zero-alloc on hot path
 * <p><b>Thread confinement:</b> any thread
 */
final class TraceStateGrammar {

    private static final int MAX_SIMPLE_KEY_CHARS = 256;
    private static final int MAX_TENANT_CHARS = 241;
    private static final int MAX_SYSTEM_CHARS = 14;
    private static final int MAX_VALUE_CHARS = 256;
    private static final String KEY_PUNCTUATION = "_-*/";

    private TraceStateGrammar() {
    }

    /** Whether {@code member[0, end)} is a simple key or a {@code tenant@system} key. */
    /* default */ static boolean isKey(String member, int end) {
        int separator = member.indexOf('@');
        if (separator < 0 || separator >= end) {
            return isKeyPart(member, 0, end, MAX_SIMPLE_KEY_CHARS)
                    && isLowerAlpha(member.charAt(0));
        }
        return isKeyPart(member, 0, separator, MAX_TENANT_CHARS)
                && isKeyPart(member, separator + 1, end, MAX_SYSTEM_CHARS)
                && isLowerAlpha(member.charAt(separator + 1));
    }

    /**
     * Whether {@code member[from, length)} is a value. The member is already trimmed and split at
     * commas, so a value holds no comma and does not end in a space.
     */
    /* default */ static boolean isValue(String member, int from) {
        int length = member.length() - from;
        if (length < 1 || length > MAX_VALUE_CHARS) {
            return false;
        }
        for (int i = from; i < member.length(); i++) {
            char character = member.charAt(i);
            if (character < 0x20 || character > 0x7E || character == '=') {
                return false;
            }
        }
        return true;
    }

    // A lowercase letter or a digit may lead here; a caller that admits no digit says so itself.
    private static boolean isKeyPart(String member, int from, int end, int max) {
        int length = end - from;
        if (length < 1 || length > max || !isAlphanumeric(member.charAt(from))) {
            return false;
        }
        for (int i = from + 1; i < end; i++) {
            char character = member.charAt(i);
            if (!isAlphanumeric(character) && KEY_PUNCTUATION.indexOf(character) < 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAlphanumeric(char character) {
        return isLowerAlpha(character) || character >= '0' && character <= '9';
    }

    private static boolean isLowerAlpha(char character) {
        return character >= 'a' && character <= 'z';
    }
}
