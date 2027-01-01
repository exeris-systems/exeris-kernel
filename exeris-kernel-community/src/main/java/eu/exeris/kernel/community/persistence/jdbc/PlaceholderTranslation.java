/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence.jdbc;

/**
 * A statement translated from {@code $N} placeholders to JDBC {@code ?} markers, with the parameter
 * number each JDBC position stands for.
 *
 * <p>JDBC addresses a parameter by where its marker stands, the SPI by the number written in the
 * SQL. The two agree when the placeholders are written {@code $1, $2, ...} once each in that order,
 * and only then is no map kept.
 *
 * <p><b>Thread confinement:</b> immutable, shared by every statement prepared from the same SQL.
 */
final class PlaceholderTranslation {

    private final String sql;
    private final int[] numberAt;

    /**
     * Keeps a copy of the map, so that the shared translation cannot change.
     *
     * @param sql      the SQL to hand to the driver
     * @param numberAt the parameter number at each JDBC position, or {@code null} when the number
     *                 equals the position
     */
    /* default */ PlaceholderTranslation(String sql, int... numberAt) {
        this.sql = sql;
        this.numberAt = numberAt == null ? null : numberAt.clone();
    }

    /* default */ String sql() {
        return sql;
    }

    /**
     * The first one-based JDBC position that takes the value bound at the zero-based {@code index}.
     * An index no placeholder names answers a position the driver rejects, never one that belongs to
     * another parameter.
     */
    /* default */ int firstPosition(int index) {
        if (numberAt == null) {
            return index + 1;
        }
        int found = nextPosition(index, 0);
        return found == 0 ? numberAt.length + 1 : found;
    }

    /** The next position after {@code position} that takes the same value, or {@code 0} if none does. */
    /* default */ int nextPosition(int index, int position) {
        if (numberAt == null) {
            return 0;
        }
        for (int i = position; i < numberAt.length; i++) {
            if (numberAt[i] == index + 1) {
                return i + 1;
            }
        }
        return 0;
    }
}
