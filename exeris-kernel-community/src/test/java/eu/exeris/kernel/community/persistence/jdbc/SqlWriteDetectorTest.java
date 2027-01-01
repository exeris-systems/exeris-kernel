/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1 Unit: {@link SqlWriteDetector}, which decides whether a standalone {@code executeQuery} commits.
 */
@DisplayName("SqlWriteDetector")
class SqlWriteDetectorTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO t (v) VALUES (1) RETURNING id",
        "insert into t values ($1) returning *",
        "InSeRt \n\t InTo t VALUES (?) RETURNING id",
        "INSERT /* a /* nested */ comment */ INTO t VALUES (1)",
        "INSERT -- why\nINTO t VALUES (1)",
        "UPDATE t SET v = 1 RETURNING id",
        "UPDATE ONLY t SET v = 1",
        "DELETE FROM t WHERE id = $1 RETURNING v",
        "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN DELETE",
        "WITH x AS (INSERT INTO t VALUES (1) RETURNING id) SELECT id FROM x",
        "WITH x AS (DELETE FROM t RETURNING *) SELECT * FROM x",
        "EXPLAIN ANALYZE INSERT INTO t VALUES (1)",
        "SELECT id FROM FINAL TABLE (INSERT INTO t (id) VALUES (1))",
        "INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET v = 2",
        "CALL do_work(1)",
        "  /* lead */ call do_work()",
        "SELECT 1; CALL do_work()",
        "SELECT 'it''s'; DELETE FROM t",
        "SELECT E'\\'' ; DELETE FROM t",
        "SELECT e'a\\\\' ; DELETE FROM t",
        "SELECT $tag$ x $other$ y $tag$; DELETE FROM t",
        "SELECT a$b$c FROM s; DELETE FROM t",
        "SELECT $1, $2; DELETE FROM t",
        "E'\\'' ; DELETE FROM t",
        "SELECT /* /* */ */ 1; DELETE FROM t",
        "SELECT 1 -- note\r\n; DELETE FROM t",
        "SELECT update FROM t",
        "DELETE FROM t",
        "EXPLAIN ANALYSE DELETE FROM t",
        "EXPLAIN (ANALYZE, BUFFERS) DELETE FROM t",
        "WITH x AS (SELECT 1) DELETE FROM t RETURNING *",
        "SELECT 1, 2; DELETE FROM t"
    })
    @DisplayName("recognises a data modification")
    void recognisesWrites(String sql) {
        assertThat(SqlWriteDetector.isWrite(sql)).as(sql).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM t",
        "WITH x AS (SELECT 1) SELECT * FROM x",
        "SELECT * FROM t FOR UPDATE",
        "SELECT * FROM t for no key update skip locked",
        "SELECT * FROM t FOR /* lock */ UPDATE",
        "SELECT * FROM t FOR KEY SHARE",
        "SELECT 'INSERT INTO t' FROM t",
        "SELECT 'it''s DELETE FROM t' FROM t",
        "SELECT E'\\' DELETE FROM t' FROM t",
        "SELECT E'x'' DELETE FROM t' FROM t",
        "SELECT \"update\" FROM t",
        "SELECT 1 AS \"DELETE FROM\"",
        "SELECT 1 -- DELETE FROM t",
        "SELECT 1 /* DELETE FROM t */",
        "SELECT 1 /* outer /* inner */ DELETE FROM t */",
        "SELECT $$ DELETE FROM t $$",
        "SELECT type'\\' , ' DELETE FROM t' FROM t",
        "SELECT $body$ UPDATE t $$ DELETE FROM t $body$",
        "SELECT updated_at, last_update, insert_into FROM t",
        "SELECT call FROM t",
        "SELECT insert FROM t",
        "SELECT delete, into FROM t",
        "SELECT delete FROM jobs WHERE state = 'new' FOR UPDATE SKIP LOCKED",
        "SELECT t.delete FROM t",
        "SELECT id, delete FROM t",
        "SELECT DISTINCT delete FROM t",
        "SELECT ALL delete FROM t",
        "SELECT set_config('exeris.tenant_id', $1, false)",
        "SELECT writing_fn()",
        "SELECT '",
        "SELECT /*",
        "SELECT $x$",
        ""
    })
    @DisplayName("leaves a read alone")
    void leavesReadsAlone(String sql) {
        assertThat(SqlWriteDetector.isWrite(sql)).as(sql).isFalse();
    }

    @Test
    @DisplayName("null is not a write")
    void nullIsNotAWrite() {
        assertThat(SqlWriteDetector.isWrite(null)).isFalse();
    }

    @Test
    @DisplayName("case is folded for ASCII letters only")
    void foldsAsciiCaseOnly() {
        // U+0131, dotless i, upper-cases to I but is not one to the database.
        assertThat(SqlWriteDetector.isWrite("\u0131nsert into t values (1)")).isFalse();
    }
}
