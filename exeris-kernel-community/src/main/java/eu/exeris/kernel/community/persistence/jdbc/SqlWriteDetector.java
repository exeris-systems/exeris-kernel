/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence.jdbc;

/**
 * Community: tells whether a statement's text shows that it modifies data.
 *
 * <p>A statement run through {@code executeQuery} outside an explicit transaction is committed only
 * when this says so, because rows alone do not tell a write from a read. The answer is read off the
 * text: {@code INSERT INTO}, {@code MERGE INTO}, {@code DELETE FROM}, an {@code UPDATE} that is not
 * a {@code FOR UPDATE} or {@code FOR NO KEY UPDATE} locking clause, or a {@code CALL} that opens a
 * statement. Literals, quoted identifiers and comments are skipped ({@link SqlLexemes}). A write the
 * text does not show, such as a function called from a {@code SELECT}, is not detected.
 *
 * <p>A wrong {@code true} costs one commit and a buffered result, so the rules lean that way where
 * they cannot be exact: an unquoted column named {@code update} counts.
 *
 * <p><b>Allocation:</b> none; one pass over the text.
 */
final class SqlWriteDetector {

    private static final char SEMICOLON = ';';
    private static final int ASCII_LOWER_CASE_BIT = 0x20;

    /** What a token means to the rules; {@code START} stands for the beginning of a statement. */
    private enum Token { START, INSERT, MERGE, DELETE, INTO, FROM, UPDATE, CALL, FOR, KEY, OTHER }

    /** The words the rules read, in lower case, each at the index of its {@link #KEYWORD_TOKENS}. */
    private static final String[] KEYWORDS =
            {"insert", "merge", "delete", "into", "from", "update", "call", "for", "key"};
    private static final Token[] KEYWORD_TOKENS = {
        Token.INSERT, Token.MERGE, Token.DELETE, Token.INTO, Token.FROM,
        Token.UPDATE, Token.CALL, Token.FOR, Token.KEY,
    };

    private SqlWriteDetector() {
    }

    /**
     * Whether {@code sql} is recognisably data-modifying.
     *
     * @param sql statement text; {@code null} is not a write
     * @return {@code true} when the text shows a data modification
     */
    /* default */ static boolean isWrite(String sql) {
        if (sql == null) {
            return false;
        }
        Token previous = Token.START;
        int cursor = 0;
        while (cursor < sql.length()) {
            int afterTrivia = SqlLexemes.skipTrivia(sql, cursor);
            if (afterTrivia > cursor) {
                cursor = afterTrivia;
            } else if (SqlLexemes.isWordChar(sql.charAt(cursor))) {
                int end = SqlLexemes.wordEnd(sql, cursor);
                Token word = classify(sql, cursor, end);
                if (completesWrite(previous, word)) {
                    return true;
                }
                previous = word;
                cursor = end;
            } else {
                previous = sql.charAt(cursor) == SEMICOLON ? Token.START : Token.OTHER;
                cursor = SqlLexemes.skipSymbol(sql, cursor);
            }
        }
        return false;
    }

    private static boolean completesWrite(Token previous, Token word) {
        return switch (word) {
            case INTO -> previous == Token.INSERT || previous == Token.MERGE;
            case FROM -> previous == Token.DELETE;
            case UPDATE -> previous != Token.FOR && previous != Token.KEY;
            case CALL -> previous == Token.START;
            default -> false;
        };
    }

    private static Token classify(String sql, int start, int end) {
        for (int index = 0; index < KEYWORDS.length; index++) {
            if (KEYWORDS[index].length() == end - start && matches(sql, start, KEYWORDS[index])) {
                return KEYWORD_TOKENS[index];
            }
        }
        return Token.OTHER;
    }

    /**
     * ASCII case-insensitive match of a keyword at {@code start}. {@code keyword} is made of lower
     * case ASCII letters only, so setting the case bit cannot turn another character into one.
     */
    private static boolean matches(String sql, int start, String keyword) {
        for (int index = 0; index < keyword.length(); index++) {
            if ((sql.charAt(start + index) | ASCII_LOWER_CASE_BIT) != keyword.charAt(index)) {
                return false;
            }
        }
        return true;
    }
}
