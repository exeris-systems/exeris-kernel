/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.persistence;

import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: parameters are addressed by number, {@code $1} is index 0 and {@code $2} is index 1, however
 * often and in whatever order the numbers are written.
 *
 * @since 1.0
 */
public abstract class AbstractPersistenceStatementTck {

    /** Creates the contract. */
    public AbstractPersistenceStatementTck() {
        super();
    }

    /**
     * Creates the engine under test, over a database that runs a {@code SELECT} without a table.
     *
     * @return a started engine; the suite closes it
     */
    protected abstract PersistenceEngine createEngine();

    private String run(String sql, int binds) {
        try (PersistenceEngine engine = createEngine();
             PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(sql)) {
            stmt.bindString(0, "first");
            if (binds > 1) {
                stmt.bindString(1, "second");
            }
            try (QueryResult rs = stmt.executeQuery()) {
                assertThat(rs.next()).isTrue();
                StringBuilder out = new StringBuilder(rs.row().getString(0));
                if (rs.row().columnCount() > 1) {
                    out.append(',').append(rs.row().getString(1));
                }
                return out.toString();
            }
        }
    }

    @Test
    @DisplayName("control: placeholders in ascending order take their own index")
    void ascendingOrder() {
        assertThat(run("SELECT CAST($1 AS varchar(20)), CAST($2 AS varchar(20))", 2))
                .isEqualTo("first,second");
    }

    @Test
    @DisplayName("a placeholder written out of order takes the index of its number")
    void outOfOrder() {
        assertThat(run("SELECT CAST($2 AS varchar(20)), CAST($1 AS varchar(20))", 2))
                .isEqualTo("second,first");
    }

    @Test
    @DisplayName("a repeated placeholder takes the one value bound to its number")
    void repeated() {
        assertThat(run("SELECT CAST($1 AS varchar(20)), CAST($1 AS varchar(20))", 1))
                .isEqualTo("first,first");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("binders")
    @DisplayName("every binder fills each occurrence of its number")
    void everyBinderFillsEachOccurrence(String type, Consumer<PersistenceStatement> binder) {
        // $2 sits between the two occurrences of $1, so a binder that fills only one of them leaves a
        // position empty and the statement does not execute.
        String sql = "SELECT CAST($1 AS " + type + "), CAST($2 AS varchar(20)), CAST($1 AS " + type + ")";
        try (PersistenceEngine engine = createEngine();
             PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(sql)) {
            binder.accept(stmt);
            stmt.bindString(1, "between");
            try (QueryResult rs = stmt.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.row().getString(2)).isEqualTo(rs.row().getString(0));
                assertThat(rs.row().getString(1)).isEqualTo("between");
            }
        }
    }

    private static Stream<Arguments> binders() {
        return Stream.of(
                binder("integer", stmt -> stmt.bindInt(0, 7)),
                binder("bigint", stmt -> stmt.bindLong(0, 7_000_000_000L)),
                binder("smallint", stmt -> stmt.bindShort(0, (short) 7)),
                binder("real", stmt -> stmt.bindFloat(0, 1.5f)),
                binder("double precision", stmt -> stmt.bindDouble(0, 2.5d)),
                binder("boolean", stmt -> stmt.bindBoolean(0, true)),
                binder("varchar(20)", stmt -> stmt.bindString(0, "value")),
                binder("uuid", stmt -> stmt.bindUuid(0, UUID.fromString("00000000-0000-0000-0000-000000000007"))),
                binder("bytea", stmt -> stmt.bindBytes(0, new byte[] {1, 2, 3})),
                binder("timestamp with time zone",
                        stmt -> stmt.bindInstant(0, Instant.parse("2026-01-02T03:04:05Z"))),
                binder("varchar(21)", stmt -> stmt.bindNull(0)));
    }

    private static Arguments binder(String type, Consumer<PersistenceStatement> binder) {
        return Arguments.of(type, binder);
    }

    @Test
    @DisplayName("a gap in the numbering is refused with EX-PERS-5003")
    void gapRefused() {
        assertThatThrownBy(() -> run("SELECT CAST($1 AS varchar(20)), CAST($3 AS varchar(20))", 2))
                .isInstanceOfSatisfying(PersistenceProviderException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5003));
    }
}
