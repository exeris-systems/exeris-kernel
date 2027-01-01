/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events;

import eu.exeris.kernel.community.events.jfr.EventLogAppendConflictEvent;
import eu.exeris.kernel.community.events.jfr.EventLogAppendFailedEvent;
import eu.exeris.kernel.spi.events.AppendResult;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventStreamAppender;
import eu.exeris.kernel.spi.events.StreamId;
import eu.exeris.kernel.spi.exceptions.events.EventEngineException;
import eu.exeris.kernel.spi.exceptions.events.EventStreamAppendConflictException;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;

import java.sql.SQLException;
import java.util.Objects;

/**
 * Community JDBC binding of {@link EventStreamAppender} (ADR-049) backed by the
 * {@code exeris_event_log} table (V0.10.0 migration).
 *
 * <h2>Per-Stream Ordering + Optimistic Concurrency (ADR-049)</h2>
 * <p>The durable log owns the ordering / optimistic-concurrency boundary. Each stream has a 1-based
 * monotonic {@code committed_sequence} (its head); the composite primary key
 * {@code (stream_id_high, stream_id_low, committed_sequence)} is both the replay order and the
 * uniqueness constraint the OCC append relies on. An append reads the current head
 * ({@code SELECT COALESCE(MAX(committed_sequence), 0)}) and inserts at {@code head + 1}:
 * <ul>
 *   <li>{@link EventStreamAppender#ANY_VERSION} — append unconditionally; on a concurrent race
 *       (SQLSTATE 23505 on the PK) retry at the new head for as long as the head has advanced.
 *       A head that advanced is another writer's commit, so the stream as a whole makes progress and
 *       no attempt count applies. A head that stood still means the duplicate was not a lost race,
 *       and the append fails, as it does at once for any other integrity violation.</li>
 *   <li>{@code expectedVersion >= 0} — require the head to equal {@code expectedVersion}; on
 *       mismatch (or a lost INSERT race) fail closed with
 *       {@link EventStreamAppendConflictException} ({@code EX-EVENT-6008}), leaving the head
 *       unchanged.</li>
 * </ul>
 *
 * <h2>SPI-Routed Connection Acquisition (ADR-022)</h2>
 * <p>Connections are acquired through the {@link PersistenceEngine} SPI, mirroring
 * {@code JdbcFlowSnapshotStore}. The read-head + INSERT run in one {@code READ_COMMITTED}
 * transaction; a fresh transaction is used per {@code ANY_VERSION} retry because a constraint
 * violation aborts the current transaction on PostgreSQL.
 *
 * <h2>The Wall</h2>
 * <p>Depends only on the SPI persistence contracts and the Community heap payload — no JDBC type
 * escapes into SPI/Core. Portable across Postgres and H2 (no {@code RETURNING} / {@code ON CONFLICT}).
 *
 * <h2>RAII Ownership</h2>
 * <p>The appender takes ownership of the supplied {@link EventPayload}: it copies the bytes and
 * closes the payload exactly once (success or failure).
 *
 * <h2>Isolation Ordinal (ADR-101)</h2>
 * <p>The row records {@link EventDescriptor#isolationOrdinal()} as the caller supplied it. The
 * appender does not resolve or refuse it: stamping happens where a publication enters the bus, and
 * the log persists what the descriptor already carries.
 *
 * @since 0.10
 */
public final class JdbcEventStreamAppender implements EventStreamAppender {

    private static final String SQL_HEAD =
            "SELECT COALESCE(MAX(committed_sequence), 0) FROM exeris_event_log "
                    + "WHERE stream_id_high = ? AND stream_id_low = ?";

    private static final String SQL_INSERT =
            "INSERT INTO exeris_event_log ("
                    + "stream_id_high, stream_id_low, committed_sequence, "
                    + "event_id_high, event_id_low, event_type_ordinal, event_flags, occurred_at, payload, "
                    + "isolation_ordinal) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    // The SQLSTATE of a duplicate key in PostgreSQL and H2. On this table it means that a concurrent
    // writer inserted at the same sequence first. No other integrity violation is a lost race.
    private static final String SQLSTATE_DUPLICATE_KEY = "23505";
    private static final String SQLSTATE_UNKNOWN = "UNKNOWN";
    private static final long EMPTY_HEAD = 0L;
    /** No insert has been refused yet; below every head, the empty one included. */
    private static final long NO_REFUSAL = -1L;

    private final PersistenceEngine engine;
    private final String engineName;

    /**
     * Creates an appender bound to {@code engine}.
     *
     * @param engine     persistence engine used to open connections for every append (non-null)
     * @param engineName human-readable engine name attached to the JFR events this appender
     *                   emits on conflict/failure (non-null)
     */
    public JdbcEventStreamAppender(PersistenceEngine engine, String engineName) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.engineName = Objects.requireNonNull(engineName, "engineName");
    }

    /**
     * Copies {@code payload}'s bytes and closes it (RAII), then inserts the row within the
     * {@code SELECT head} + {@code INSERT} transaction described in the type-level
     * <i>Per-Stream Ordering</i> section, retrying a lost
     * {@link EventStreamAppender#ANY_VERSION} race and failing closed on an
     * {@code expectedVersion} mismatch. How long one caller retries under sustained contention on
     * its stream is not bounded; interrupting the thread ends it.
     *
     * @param streamId        target stream (non-null)
     * @param expectedVersion the stream head the caller expects, or
     *                        {@link EventStreamAppender#ANY_VERSION}
     * @param descriptor      routing metadata (non-null)
     * @param payload         event payload; this call takes ownership and closes it exactly
     *                        once regardless of outcome (non-null)
     * @return the committed per-stream sequence assigned to this event
     * @throws EventStreamAppendConflictException EX-EVENT-6008 if {@code expectedVersion} does
     *         not match the stream head, or a concurrent writer won the insert race while an
     *         explicit version was expected
     * @throws EventEngineException EX-EVENT-6001 for a non-conflict database failure, a
     *         violation of any constraint but a duplicate key included, for a duplicate key that left
     *         the head where it was, or when the thread is
     *         interrupted while an {@link #ANY_VERSION} append is being retried
     */
    @Override
    public AppendResult append(StreamId streamId, long expectedVersion,
                               EventDescriptor descriptor, EventPayload payload) {
        Objects.requireNonNull(streamId, "streamId");
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(payload, "payload");
        final byte[] bytes;
        try (payload) { // RAII: the appender owns the payload and releases it exactly once
            bytes = CommunityHeapEventPayload.copyBytes(payload);
        }
        return appendCopied(streamId, expectedVersion, descriptor, bytes);
    }

    // The read-head + INSERT + duplicate-key race resolution is one transactional unit; the
    // conflict throw and the ANY_VERSION retry are transactional control flow, not error misuse.
    private AppendResult appendCopied(StreamId streamId, long expectedVersion,
                                      EventDescriptor descriptor, byte[] bytes) {
        PersistenceProviderException refusal = null;
        long refusedAtHead = NO_REFUSAL;
        while (true) {
            if (refusal != null && Thread.currentThread().isInterrupted()) {
                throw appendFailed(streamId, "Interrupted while retrying a contended append", refusal);
            }
            try (PersistenceConnection conn = engine.openConnection()) {
                conn.beginTransaction();
                long head = queryHead(conn, streamId);
                requireExpectedHead(conn, streamId, expectedVersion, head);
                if (refusal != null && head <= refusedAtHead) {
                    conn.rollback();
                    throw appendFailed(streamId,
                            "Append refused as a duplicate key while the stream head stood still",
                            refusal);
                }
                long next = head + 1L;
                try {
                    insert(conn, streamId, next, descriptor, bytes);
                    conn.commit();
                    return new AppendResult(next);
                } catch (PersistenceProviderException ppe) {
                    conn.rollback();
                    requireLostRace(streamId, expectedVersion, next, ppe);
                    // ANY_VERSION: retry in a fresh transaction, if the head has moved past this one.
                    refusal = ppe;
                    refusedAtHead = head;
                }
            }
        }
    }

    private void requireExpectedHead(PersistenceConnection conn, StreamId streamId,
                                     long expectedVersion, long head) {
        if (expectedVersion != ANY_VERSION && expectedVersion != head) {
            conn.rollback();
            EventLogAppendConflictEvent.emit(engineName, EventLogAppendConflictEvent.PHASE_HEAD_MISMATCH,
                    streamId.streamType(), expectedVersion, head);
            throw EventStreamAppendConflictException.versionConflict(
                    streamId.streamType(), expectedVersion, head);
        }
    }

    /** Returns only for a lost insert race that an {@code ANY_VERSION} append may retry. */
    private void requireLostRace(StreamId streamId, long expectedVersion, long next,
                                 PersistenceProviderException refused) {
        if (!SQLSTATE_DUPLICATE_KEY.equals(sqlState(refused))) {
            throw appendFailed(streamId, "Failed to append event to stream log", refused);
        }
        if (expectedVersion != ANY_VERSION) {
            // A concurrent writer took the head the OCC caller expected — fail closed,
            // preserving the duplicate-key cause that revealed the lost race.
            EventLogAppendConflictEvent.emit(engineName, EventLogAppendConflictEvent.PHASE_INSERT_TOCTOU,
                    streamId.streamType(), expectedVersion, next);
            throw EventStreamAppendConflictException.versionConflict(
                    streamId.streamType(), expectedVersion, next, refused);
        }
    }

    private EventEngineException appendFailed(StreamId streamId, String message,
                                              PersistenceProviderException cause) {
        EventLogAppendFailedEvent.emit(engineName, streamId.streamType(), sqlState(cause), cause);
        return new EventEngineException(message, cause);
    }

    private long queryHead(PersistenceConnection conn, StreamId streamId) {
        try (PersistenceStatement stmt = conn.prepare(SQL_HEAD)) {
            stmt.bindLong(0, streamId.streamIdHigh());
            stmt.bindLong(1, streamId.streamIdLow());
            try (QueryResult result = stmt.executeQuery()) {
                return result.next() ? result.row().getLong(0) : EMPTY_HEAD;
            }
        }
    }

    private void insert(PersistenceConnection conn, StreamId streamId, long sequence,
                        EventDescriptor descriptor, byte[] bytes) {
        try (PersistenceStatement stmt = conn.prepare(SQL_INSERT)) {
            stmt.bindLong(0, streamId.streamIdHigh());
            stmt.bindLong(1, streamId.streamIdLow());
            stmt.bindLong(2, sequence);
            stmt.bindLong(3, descriptor.eventIdHigh());
            stmt.bindLong(4, descriptor.eventIdLow());
            stmt.bindInt(5, descriptor.eventTypeOrdinal());
            stmt.bindInt(6, descriptor.flags());
            stmt.bindLong(7, descriptor.occurredAtEpochMs());
            stmt.bindBytes(8, bytes);
            stmt.bindInt(9, descriptor.isolationOrdinal());
            stmt.executeUpdate();
        }
    }

    private static String sqlState(Throwable thrown) {
        for (Throwable current = thrown; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && !state.isBlank()) {
                    return state;
                }
            }
        }
        return SQLSTATE_UNKNOWN;
    }
}
