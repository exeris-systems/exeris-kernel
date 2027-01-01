/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence.jdbc;

/**
 * Community: the lexical rules {@link SqlWriteDetector} reads PostgreSQL text with: where a word,
 * a comment, a literal or a quoted identifier ends. An unterminated one runs to the end of the text.
 *
 * <p><b>Allocation:</b> none.
 */
// The class total is the sum of one small scanner per lexical form; the forms share the cursor rules.
@SuppressWarnings("PMD.CyclomaticComplexity")
final class SqlLexemes {

    private static final char SINGLE_QUOTE = '\'';
    private static final char DOUBLE_QUOTE = '"';
    private static final char BACKSLASH = '\\';
    private static final char DOLLAR = '$';
    private static final char DASH = '-';
    private static final char SLASH = '/';
    private static final char STAR = '*';
    private static final char UNDERSCORE = '_';
    private static final int FIRST_NON_ASCII = 128;
    private static final int ASCII_LOWER_CASE_BIT = 0x20;

    private SqlLexemes() {
    }

    /* default */ static boolean isWordChar(char value) {
        return value >= FIRST_NON_ASCII || value == UNDERSCORE || Character.isLetterOrDigit(value);
    }

    /** End of the word that starts at {@code start}; a {@code $} inside a word belongs to it. */
    /* default */ static int wordEnd(String sql, int start) {
        int cursor = start + 1;
        while (cursor < sql.length() && (isWordChar(sql.charAt(cursor)) || sql.charAt(cursor) == DOLLAR)) {
            cursor++;
        }
        return cursor;
    }

    /** Index after the whitespace character or comment at {@code cursor}, or {@code cursor} if neither. */
    /* default */ static int skipTrivia(String sql, int cursor) {
        char current = sql.charAt(cursor);
        if (Character.isWhitespace(current)) {
            return cursor + 1;
        }
        if (current == DASH && charAt(sql, cursor + 1) == DASH) {
            return skipLineComment(sql, cursor);
        }
        if (current == SLASH && charAt(sql, cursor + 1) == STAR) {
            return skipBlockComment(sql, cursor);
        }
        return cursor;
    }

    private static int skipLineComment(String sql, int start) {
        int cursor = start + 2;
        while (cursor < sql.length() && sql.charAt(cursor) != '\n' && sql.charAt(cursor) != '\r') {
            cursor++;
        }
        return cursor;
    }

    /** Block comments nest in PostgreSQL. */
    private static int skipBlockComment(String sql, int start) {
        int depth = 1;
        int cursor = start + 2;
        while (cursor < sql.length() && depth > 0) {
            if (sql.charAt(cursor) == SLASH && charAt(sql, cursor + 1) == STAR) {
                depth++;
                cursor += 2;
            } else if (sql.charAt(cursor) == STAR && charAt(sql, cursor + 1) == SLASH) {
                depth--;
                cursor += 2;
            } else {
                cursor++;
            }
        }
        return cursor;
    }

    /** Index after the literal, quoted identifier, dollar-quoted body or single character at {@code cursor}. */
    /* default */ static int skipSymbol(String sql, int cursor) {
        char current = sql.charAt(cursor);
        if (current == SINGLE_QUOTE && followsEscapePrefix(sql, cursor)) {
            return skipEscapeString(sql, cursor);
        }
        if (current == SINGLE_QUOTE || current == DOUBLE_QUOTE) {
            return skipQuoted(sql, cursor, current);
        }
        if (current == DOLLAR) {
            return skipDollarQuoted(sql, cursor);
        }
        return cursor + 1;
    }

    /** A doubled quote closes and reopens, which skips the same text as treating it as escaped. */
    private static int skipQuoted(String sql, int start, char quote) {
        int close = sql.indexOf(quote, start + 1);
        return close < 0 ? sql.length() : close + 1;
    }

    /** Whether the quote at {@code quoteIndex} is preceded by an {@code E} that is a word of its own. */
    private static boolean followsEscapePrefix(String sql, int quoteIndex) {
        if (quoteIndex == 0 || (sql.charAt(quoteIndex - 1) | ASCII_LOWER_CASE_BIT) != 'e') {
            return false;
        }
        int before = quoteIndex - 2;
        return before < 0 || !isWordChar(sql.charAt(before)) && sql.charAt(before) != DOLLAR;
    }

    /** Skips the body of {@code E'...'}, where a backslash and a doubled quote both escape. */
    private static int skipEscapeString(String sql, int quoteIndex) {
        int cursor = quoteIndex + 1;
        while (cursor < sql.length()) {
            char current = sql.charAt(cursor);
            if (current == BACKSLASH || current == SINGLE_QUOTE && charAt(sql, cursor + 1) == SINGLE_QUOTE) {
                cursor += 2;
            } else if (current == SINGLE_QUOTE) {
                return cursor + 1;
            } else {
                cursor++;
            }
        }
        return cursor;
    }

    /**
     * Skips {@code $tag$...$tag$}. A {@code $} that opens no such delimiter, as in the placeholder
     * {@code $1}, is one character: a tag never starts with a digit.
     */
    private static int skipDollarQuoted(String sql, int start) {
        int tagEnd = start + 1;
        if (Character.isDigit(charAt(sql, tagEnd))) {
            return start + 1;
        }
        while (tagEnd < sql.length() && isWordChar(sql.charAt(tagEnd))) {
            tagEnd++;
        }
        if (charAt(sql, tagEnd) != DOLLAR) {
            return start + 1;
        }
        int delimiterLength = tagEnd + 1 - start;
        for (int cursor = tagEnd + 1; cursor + delimiterLength <= sql.length(); cursor++) {
            if (sql.regionMatches(cursor, sql, start, delimiterLength)) {
                return cursor + delimiterLength;
            }
        }
        return sql.length();
    }

    private static char charAt(String sql, int index) {
        return index < sql.length() ? sql.charAt(index) : '\0';
    }
}
