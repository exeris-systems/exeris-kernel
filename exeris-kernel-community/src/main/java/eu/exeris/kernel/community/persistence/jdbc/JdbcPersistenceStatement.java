/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence.jdbc;

import eu.exeris.kernel.core.persistence.PersistenceErrorTranslator;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Community: {@link PersistenceStatement} backed by a JDBC {@link PreparedStatement}.
 *
 * <h2>ADR-010 L0 Fix — Autoboxing Elimination</h2>
 * <p>Replaces the legacy {@code executeQuery(String, Object...)} pattern.
 * Each {@code bind*} method calls the exact typed JDBC setter — no boxing, no varargs.
 *
 * <h2>Parameter Indexing</h2>
 * <p>SPI uses zero-based indices. JDBC is one-based. All methods add {@code 1}.
 *
 * <h2>Standalone writes</h2>
 * <p>Outside an explicit transaction, a write is committed before {@code executeQuery} or
 * {@code executeUpdate} returns. Such a query reads its whole result first: a server-side cursor
 * does not survive the commit.
 *
 * @since 0.5
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.CyclomaticComplexity"})
final class JdbcPersistenceStatement implements PersistenceStatement {

    private final PreparedStatement prepStmt;
    private final String sql;
    private final BooleanSupplier inTransaction;
    private final WriteCompletion writeCompletion;
    private boolean closed;
    private boolean writeResolved;
    private boolean writes;

    /* default */ @FunctionalInterface interface WriteCompletion {
        void afterWrite() throws SQLException;
    }

    /* default */ JdbcPersistenceStatement(PreparedStatement prepStmt,
                                           String sql,
                                           BooleanSupplier inTransaction,
                                           WriteCompletion writeCompletion) {
        this.prepStmt = prepStmt;
        this.sql = sql;
        this.inTransaction = inTransaction;
        this.writeCompletion = writeCompletion;
        this.closed = false;
    }

    @Override
    public PersistenceStatement bindInt(int index, int value) {
        ensureOpen();
        try {
            prepStmt.setInt(index + 1, value);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindLong(int index, long value) {
        ensureOpen();
        try {
            prepStmt.setLong(index + 1, value);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindShort(int index, short value) {
        ensureOpen();
        try {
            prepStmt.setShort(index + 1, value);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindFloat(int index, float value) {
        ensureOpen();
        try {
            prepStmt.setFloat(index + 1, value);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindDouble(int index, double value) {
        ensureOpen();
        try {
            prepStmt.setDouble(index + 1, value);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindBoolean(int index, boolean value) {
        ensureOpen();
        try {
            prepStmt.setBoolean(index + 1, value);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindString(int index, String value) {
        ensureOpen();
        try {
            if (value == null) {
                prepStmt.setNull(index + 1, Types.VARCHAR);
            } else {
                prepStmt.setString(index + 1, value);
            }
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindUuid(int index, UUID value) {
        ensureOpen();
        try {
            if (value == null) {
                prepStmt.setNull(index + 1, Types.OTHER);
            } else {
                prepStmt.setObject(index + 1, value);
            }
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindBytes(int index, byte[] value) {
        ensureOpen();
        try {
            if (value == null) {
                prepStmt.setNull(index + 1, Types.BINARY);
            } else {
                prepStmt.setBytes(index + 1, value);
            }
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindInstant(int index, Instant value) {
        ensureOpen();
        try {
            if (value == null) {
                prepStmt.setNull(index + 1, Types.TIMESTAMP_WITH_TIMEZONE);
            } else {
                prepStmt.setTimestamp(index + 1, Timestamp.from(value));
            }
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public PersistenceStatement bindNull(int index) {
        ensureOpen();
        try {
            prepStmt.setNull(index + 1, Types.NULL);
            return this;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public QueryResult executeQuery() {
        ensureOpen();
        try {
            boolean commitWrite = !inTransaction.getAsBoolean() && isWrite();
            ResultSet resultSet = commitWrite ? executeFetchingAll() : prepStmt.executeQuery();
            JdbcQueryResult result = new JdbcQueryResult(resultSet, null);
            if (commitWrite) {
                result.completeWrite(writeCompletion);
            }
            return result;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public long executeUpdate() {
        ensureOpen();
        try {
            long updated = prepStmt.executeLargeUpdate();
            writeCompletion.afterWrite();
            return updated;
        } catch (SQLException sqlEx) {
            throw mapSql(sqlEx);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            prepStmt.close();
        } catch (SQLException _) {
            // Best-effort — idempotent per SPI contract
        }
    }

    /**
     * Executes with the whole result read at once: a commit destroys the portal a fetch size would
     * open. The statement's own fetch size is restored, so a later execution inside a transaction
     * streams as before.
     */
    private ResultSet executeFetchingAll() throws SQLException {
        int fetchSize = prepStmt.getFetchSize();
        prepStmt.setFetchSize(0);
        try {
            return prepStmt.executeQuery();
        } finally {
            prepStmt.setFetchSize(fetchSize);
        }
    }

    private boolean isWrite() {
        if (!writeResolved) {
            writes = SqlWriteDetector.isWrite(sql);
            writeResolved = true;
        }
        return writes;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("JdbcPersistenceStatement is closed");
        }
    }

    private static PersistenceProviderException mapSql(SQLException sqlEx) {
        return PersistenceErrorTranslator.translate(sqlEx.getSQLState(), sqlEx.getMessage(), sqlEx);
    }
}
