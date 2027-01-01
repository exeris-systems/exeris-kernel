/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.community.persistence.KernelConnections;
import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.flow.model.FlowResumableInstance;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.flow.model.FlowWakeResult;
import eu.exeris.kernel.spi.flow.model.FlowWriteResult;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Durable JDBC implementation of {@link FlowSnapshotStore} backed by the
 * {@code exeris_saga_state} table (see ADR-013, FLOW-103).
 *
 * <h2>SPI-Routed Connection Acquisition (ADR-022)</h2>
 * <p>This implementation acquires connections through the {@link PersistenceEngine}
 * SPI rather than a raw {@code javax.sql.DataSource}. The engine owns request-scoped
 * session reuse, RLS interceptors, and tenant-pool resolution; the snapshot store
 * itself is a pure SPI consumer. Every operation calls {@link PersistenceEngine#openConnection()},
 * so it follows the context bound on the calling thread and, inside a request, uses the request's
 * connection.
 *
 * <h2>Transactions</h2>
 * <p>{@code save}, {@code claim}, {@code checkpoint}, {@code resume}, {@code release} and
 * {@code signalWake} run in a transaction the store begins and ends. On a connection that already
 * carries one, beginning it is refused ({@code 25001}) before any statement runs, and that
 * transaction is neither committed nor rolled back. The other operations issue their statements on
 * the connection as it is: inside a caller's transaction they commit or roll back with it, and a
 * {@code create} that finds the row present leaves a PostgreSQL transaction aborted.
 *
 * <h2>Durable execution (ADR-116)</h2>
 * <p>Implements every lease operation of {@link FlowSnapshotStore}. Leases are written and compared
 * with the database's {@code CURRENT_TIMESTAMP}, the one clock all engines on a store share. Each
 * multi-statement operation runs in its own transaction and holds the row lock from its first
 * statement, so two operations on one row never interleave. Timestamps are kept to the column's
 * microsecond precision.
 *
 * <h2>Optimistic Concurrency (ADR-013 §5)</h2>
 * <p>{@link #save(FlowSnapshot)} attempts an UPDATE guarded by the incoming
 * {@link FlowSnapshot#schemaVersion()}. On affected-rows = 0 the implementation
 * distinguishes "row absent" (→ INSERT) from "row present with different version"
 * (→ {@link FlowEngineException#optimisticLockConflict(String, long)} carrying
 * {@code phase=OPTIMISTIC_LOCK_CONFLICT}, {@code reasonCode=STALE_VERSION}).
 *
 * <h2>Cross-Database Portability</h2>
 * <p>The implementation does not rely on Postgres-specific constructs
 * ({@code ON CONFLICT ... DO UPDATE}, {@code INT[]}). The two-step UPDATE/INSERT
 * pattern works on any JDBC backend that supports composite primary keys and
 * transactional isolation. {@code compensation_stack} is packed into {@code BYTEA}
 * (4 bytes per int, big-endian, length {@code stackPointer * 4}) for the same
 * reason — H2 does not support native {@code INT[]} columns.
 *
 * <h2>Thread Safety</h2>
 * <p>This class is thread-safe by virtue of using a fresh SPI connection per call.
 * The contract assumes {@code engine.openConnection()} returns either a fresh
 * physical connection or a request-scoped session-box wrapper; callers MUST NOT
 * share a single physical connection across concurrent invocations.
 *
 * <h2>Hot-path Discipline (ADR-013 §7)</h2>
 * <ul>
 *   <li>No {@code ThreadLocal} for context propagation.</li>
 *   <li>{@link PersistenceEngine} ownership stays with the bootstrapper that
 *       constructed this store.</li>
 * </ul>
 *
 * <h2>HikariCP Statement-Cache Requirement</h2>
 * <p>This store relies on the underlying {@link PersistenceEngine}'s JDBC pool
 * having driver-side prepared-statement caching enabled. The two-step UPSERT
 * re-prepares the same {@code SQL_UPDATE_OCC} + {@code SQL_INSERT} statements
 * on every saga write; without statement caching each save pays the SQL parse
 * cost twice (UPDATE then INSERT on first-writer) and PostgreSQL never
 * promotes them to server-side prepared form. The Community Hikari binding
 * sets these as opt-out defaults in
 * {@code CommunityHikariSupport.applyDataSourceProperties}:
 * <ul>
 *   <li>{@code cachePrepStmts=true}  — enable the cache (HARD requirement).</li>
 *   <li>{@code prepStmtCacheSize=250} — entries; covers OCC + outbox + RLS paths.</li>
 *   <li>{@code prepStmtCacheSqlLimit=2048} — per-statement SQL length cap.</li>
 * </ul>
 * Operators can override via {@code PersistenceConfig.properties()} (e.g., dial
 * sizes down for memory-constrained deployments) but must keep
 * {@code cachePrepStmts=true} — turning it off changes the OCC contract's
 * performance envelope dramatically. See {@code docs/subsystems/flow.md}
 * Persistence section.
 *
 * @since 0.7
 */
// QA-017 extracted JdbcFlowSnapshotCodec (binding + BYTEA compensation-stack pack/unpack +
// row decoder). Residual store retains the FlowSnapshotStore SPI surface, the two-step
// UPDATE-then-INSERT OCC orchestration (ADR-013 §5), the integrity-violation race remapping,
// and the JFR-091 generic-failure diagnostics (extractSqlState + emit FlowSnapshotSaveFailedEvent).
// Splitting further would fragment the transactional boundary the OCC contract hangs on.
//
// TooManyMethods retained: JFR-091 added FlowSnapshotSaveFailedEvent + extractSqlState helper,
// pushing the method count back over the PMD threshold that QA-017 had closed. Acceptable cost
// for the operator-facing diagnostic surface.
// GodClass, CouplingBetweenObjects: the statements of one table and the transactions over them, one
// method per operation of the FlowSnapshotStore contract.
@SuppressWarnings({"PMD.CyclomaticComplexity", "PMD.TooManyMethods", "PMD.GodClass",
        "PMD.CouplingBetweenObjects"})
public final class JdbcFlowSnapshotStore implements FlowSnapshotStore {

    private static final String SNAPSHOT_ARG = "snapshot";

    private static final String OWNER_ARG = "ownerId";

    private static final String SELECT = "SELECT ";

    private static final String PAYLOAD_COLUMNS =
            "definition_name, current_step, state, last_update, timeout_at, compensation_stack, "
                    + "stack_pointer, opaque_state, step_name, definition_version, compensation_step_names, "
                    + "isolation_strategy, isolation_key, isolation_schema, isolation_datasource_key, "
                    + "shared_scope_key, trace_parent, trace_state, causation_id, due_at, suspended_at, "
                    + "step_attempts";

    // The column order JdbcFlowSnapshotCodec.readSnapshot reads.
    private static final String SELECT_COLUMNS =
            "instance_id_most, instance_id_least, definition_name, current_step, "
                    + "state, last_update, timeout_at, compensation_stack, stack_pointer, "
                    + "opaque_state, step_name, schema_version, definition_version, "
                    + "compensation_step_names, isolation_strategy, isolation_key, isolation_schema, "
                    + "isolation_datasource_key, shared_scope_key, trace_parent, trace_state, "
                    + "causation_id, due_at, suspended_at, step_attempts";

    private static final List<String> READ_COLUMNS =
            List.of((SELECT_COLUMNS + ", lease_owner, lease_until, wake_pending").split(", "));

    private static final String BY_PK = " WHERE instance_id_most = ? AND instance_id_least = ?";

    private static final String LEASE_EXPIRY =
            "CURRENT_TIMESTAMP + CAST(? AS DOUBLE PRECISION) * INTERVAL '1' SECOND";

    private static final String UNOWNED = "(lease_owner IS NULL OR lease_until <= CURRENT_TIMESTAMP)";

    private static final String EXECUTING = "state IN ('RUNNING', 'CREATED', 'COMPENSATING')";

    private static final String SQL_INSERT =
            "INSERT INTO exeris_saga_state (instance_id_most, instance_id_least, " + PAYLOAD_COLUMNS
                    + ", schema_version) VALUES ("
                    + placeholders(2 + JdbcFlowSnapshotCodec.PAYLOAD_PARAMETERS + 1) + ')';

    private static final String SQL_CREATE =
            "INSERT INTO exeris_saga_state (instance_id_most, instance_id_least, " + PAYLOAD_COLUMNS
                    + ", schema_version, lease_owner, lease_until, wake_pending) VALUES ("
                    + placeholders(2 + JdbcFlowSnapshotCodec.PAYLOAD_PARAMETERS + 2)
                    + ", " + LEASE_EXPIRY + ", FALSE)";

    private static final String SQL_UPDATE_OCC = updateSql("");

    private static final String SQL_UPDATE_FREEING_LEASE =
            updateSql(", lease_owner = NULL, lease_until = CURRENT_TIMESTAMP");

    private static final String SQL_RESUME_KEEPING_LEASE = updateSql(", wake_pending = FALSE");

    private static final String SQL_RESUME_FREEING_LEASE =
            updateSql(", wake_pending = FALSE, lease_owner = NULL, lease_until = CURRENT_TIMESTAMP");

    private static final String SQL_SELECT_BY_PK =
            SELECT + SELECT_COLUMNS + " FROM exeris_saga_state" + BY_PK;

    private static final String SQL_LOCK_FOR_WRITE =
            "SELECT state, schema_version, lease_owner, wake_pending FROM exeris_saga_state" + BY_PK
                    + " FOR UPDATE";

    private static final String SQL_LOCK_STATE =
            "SELECT state FROM exeris_saga_state" + BY_PK + " FOR UPDATE";

    private static final String SQL_SIGNAL_WAKE =
            "UPDATE exeris_saga_state SET wake_pending = TRUE" + BY_PK;

    private static final String SQL_CLAIM =
            "UPDATE exeris_saga_state SET lease_owner = ?, lease_until = " + LEASE_EXPIRY
                    + ", schema_version = schema_version + 1" + BY_PK
                    + " AND " + UNOWNED
                    + " AND NOT (state = 'COMPENSATING' AND lease_until IS NULL)"
                    + " AND (" + EXECUTING
                    + " OR (state = 'PARKED' AND (wake_pending OR due_at <= ?)))";

    private static final String SQL_RELEASE =
            "UPDATE exeris_saga_state SET lease_owner = NULL, lease_until = CURRENT_TIMESTAMP, "
                    + "schema_version = schema_version + 1" + BY_PK
                    + " AND lease_owner = ? AND schema_version = ?";

    private static final String SQL_RELEASE_SUSPENDING =
            "UPDATE exeris_saga_state SET lease_owner = NULL, lease_until = CURRENT_TIMESTAMP, "
                    + "schema_version = schema_version + 1, "
                    + "suspended_at = CASE WHEN suspended_at IS NULL AND " + EXECUTING
                    + " THEN ? ELSE suspended_at END" + BY_PK
                    + " AND lease_owner = ? AND schema_version = ?";

    private static final String SQL_RENEW =
            "UPDATE exeris_saga_state SET lease_until = " + LEASE_EXPIRY + BY_PK + " AND lease_owner = ?";

    private static final String SQL_DELETE =
            "DELETE FROM exeris_saga_state" + BY_PK;

    private static final String SQL_EXISTS =
            "SELECT 1 FROM exeris_saga_state" + BY_PK;

    private static final String SQL_SCHEMA_PROBE = probeSql(String.join(", ", READ_COLUMNS));

    private static final String SQL_LIST_PARKED =
            SELECT + SELECT_COLUMNS + " FROM exeris_saga_state "
                    + "WHERE state = '" + /* FlowState.PARKED.name() */ "PARKED" + "'";

    // SQLSTATE class 23 covers ANSI integrity-constraint violations (unique, FK, not-null,
    // check, exclusion). Matches Postgres 23505 (unique_violation), H2 23505, and any
    // spec-conformant driver — used to disambiguate concurrent-INSERT race-loser from
    // genuine error during the two-step UPDATE-then-INSERT pattern (ADR-013 §5 TOCTOU
    // resolution).
    private static final String SQLSTATE_CLASS_INTEGRITY = "23";

    // create() answers "exists" only for a duplicate key, not for another constraint.
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    // "Undefined table": PostgreSQL reports 42P01; H2 reports 42S02, 42S03 when it can suggest a
    // similarly named table, and 42S04 when the database holds no table at all.
    private static final Set<String> SQLSTATES_UNDEFINED_TABLE = Set.of("42P01", "42S02", "42S03", "42S04");

    // "Undefined column": PostgreSQL reports 42703, H2 42S22.
    private static final Set<String> SQLSTATES_UNDEFINED_COLUMN = Set.of("42703", "42S22");

    private static final double NANOS_PER_SECOND = 1_000_000_000d;

    /**
     * Affected-row count returned by {@code PersistenceStatement.executeUpdate()} when
     * the optimistic UPDATE-CAS did not match any row — either the row is absent or its
     * {@code schema_version} no longer matches the incoming snapshot. The save path
     * distinguishes the two cases via {@link #existsInTransaction}; see ADR-013 §5.
     */
    private static final long NO_ROWS_AFFECTED = 0L;

    private final PersistenceEngine engine;
    private final String engineName;

    /**
     * Wires this store to the persistence engine it acquires connections from.
     *
     * @param engine the persistence engine used to open connections for every operation
     * @param engineName human-readable engine name recorded in the JFR events this store emits
     * @throws NullPointerException if {@code engine} or {@code engineName} is {@code null}
     */
    public JdbcFlowSnapshotStore(PersistenceEngine engine, String engineName) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.engineName = Objects.requireNonNull(engineName, "engineName");
    }

    /**
     * Verifies that {@code exeris_saga_state} can be queried with every column this store reads.
     *
     * <p>Runs a row-less {@code SELECT} on a connection from the {@link PersistenceEngine}, so the
     * unqualified table name resolves through the connection's schema or {@code search_path} as the
     * store's statements do, and no DDL or catalog right is needed. Only when that fails for an
     * undefined column is each column asked for on its own, to name the missing ones. The
     * connection is the kernel's own ({@link KernelConnections#open}), so a host can still register a
     * connection interceptor.
     *
     * @throws FlowEngineException ({@code EX-FLOW-7002}) if the query fails. The message says the
     *         table is not visible only when the database reported an undefined table, which
     *         PostgreSQL also does for a role without {@code USAGE} on the table's schema; it names
     *         the missing columns when the database reported an undefined column; any other failure,
     *         a refused connection or a missing {@code SELECT} included, is reported as a table that
     *         could not be verified
     * @since 1.0
     */
    public void verifySchema() {
        try {
            probe(SQL_SCHEMA_PROBE);
        } catch (PersistenceProviderException ppe) {
            String sqlState = extractSqlState(ppe);
            if (SQLSTATES_UNDEFINED_TABLE.contains(sqlState)) {
                throw new FlowEngineException(
                        "Flow snapshot table exeris_saga_state is not visible to the persistence "
                                + "connection: it does not exist, is outside the connection's schema or "
                                + "search_path, or the role lacks USAGE on its schema. If it does not exist, "
                                + "set persistence.runMigrations=true or apply the kernel migrations",
                        ppe);
            }
            if (SQLSTATES_UNDEFINED_COLUMN.contains(sqlState)) {
                throw new FlowEngineException(
                        "Flow snapshot table exeris_saga_state lacks the column(s) "
                                + String.join(", ", missingColumns())
                                + ": set persistence.runMigrations=true or apply the kernel migrations",
                        ppe);
            }
            throw new FlowEngineException("Could not verify the flow snapshot table exeris_saga_state", ppe);
        }
    }

    private void probe(String sql) {
        try (PersistenceConnection conn = KernelConnections.open(engine);
             PersistenceStatement stmt = conn.prepare(sql);
             QueryResult result = stmt.executeQuery()) {
            result.next();
        }
    }

    private List<String> missingColumns() {
        List<String> missing = new ArrayList<>();
        for (String column : READ_COLUMNS) {
            try {
                probe(probeSql(column));
            } catch (PersistenceProviderException ppe) {
                if (!SQLSTATES_UNDEFINED_COLUMN.contains(extractSqlState(ppe))) {
                    throw new FlowEngineException(
                            "Could not verify the flow snapshot table exeris_saga_state", ppe);
                }
                missing.add(column);
            }
        }
        return missing;
    }

    private static String probeSql(String columns) {
        return SELECT + columns + " FROM exeris_saga_state WHERE 1 = 0";
    }

    private static String updateSql(String leaseAssignments) {
        return "UPDATE exeris_saga_state SET "
                + PAYLOAD_COLUMNS.replace(", ", " = ?, ")
                + " = ?, schema_version = schema_version + 1" + leaseAssignments
                + BY_PK + " AND schema_version = ?";
    }

    private static String placeholders(int count) {
        return "?" + ", ?".repeat(count - 1);
    }

    // The two-step UPSERT (UPDATE-CAS → distinguish absent vs stale → INSERT) plus
    // commit/rollback ladder yields ~7 decision points; splitting further fragments
    // the transactional boundary that ADR-013 §5 hangs the OCC contract on. The class-level
    // `PMD.CyclomaticComplexity` suppression covers this method.
    //
    // `catch (FlowEngineException occ)` is intentional: the OCC failure raised by
    // `optimisticLockConflict` MUST trigger rollback and re-throw without wrapping.
    // This is transactional control flow, not error-control-flow misuse.
    /**
     * Persists {@code snapshot} through a two-step UPDATE-then-INSERT optimistic-concurrency
     * upsert (ADR-013 §5): an UPDATE guarded by {@link FlowSnapshot#schemaVersion()} first, and
     * only when it matches no row, an INSERT — remapping a concurrent first-writer's
     * integrity-constraint violation into the same conflict outcome as a stale-version UPDATE.
     *
     * <p>Runs inside its own transaction on a connection opened from the configured
     * {@link PersistenceEngine}; committed on success, and rolled back when the inner
     * try-block catches a {@link FlowEngineException} or {@code PersistenceProviderException}.
     * A failure while opening the connection or beginning the transaction, or any other
     * exception type, exits without an explicit rollback call.
     *
     * @param snapshot the snapshot to persist
     * @throws NullPointerException if {@code snapshot} is {@code null}
     * @throws FlowEngineException ({@code EX-FLOW-7002}, phase {@code OPTIMISTIC_LOCK_CONFLICT})
     *         if a concurrent writer already advanced or created the row for this instance
     * @throws FlowEngineException ({@code EX-FLOW-7002}) if the inner transactional try-block
     *         catches a {@code PersistenceProviderException} for any other reason
     * @throws PersistenceProviderException if opening the connection or beginning the
     *         transaction fails; this propagates unwrapped, without emitting
     *         {@link FlowSnapshotSaveFailedEvent}
     */
    @Override
    @SuppressWarnings("PMD.ExceptionAsFlowControl")
    public void save(FlowSnapshot snapshot) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.beginTransaction();
            try {
                long affected = tryOptimisticUpdate(conn, snapshot);
                if (affected == NO_ROWS_AFFECTED) {
                    if (existsInTransaction(conn, snapshot.instanceIdMost(), snapshot.instanceIdLeast())) {
                        OptimisticLockConflictEvent.emit(
                                engineName,
                                OptimisticLockConflictEvent.PHASE_UPDATE_STALE,
                                snapshot.schemaVersion());
                        throw FlowEngineException.optimisticLockConflict(engineName, snapshot.schemaVersion());
                    }
                    insertOrRemapPkConflict(conn, snapshot);
                }
                conn.commit();
            } catch (FlowEngineException occ) {
                conn.rollback();
                throw occ;
            } catch (PersistenceProviderException ppe) {
                conn.rollback();
                // JFR-091: post-mortem trail for non-OCC save failures (driver timeout,
                // deadlock, connection lost, schema drift, etc.). OCC race losers already
                // emit OptimisticLockConflictEvent on the FlowEngineException catch above.
                FlowSnapshotSaveFailedEvent.emit(
                        engineName,
                        extractSqlState(ppe),
                        ppe.getClass().getName(),
                        String.valueOf(ppe.getMessage()));
                throw new FlowEngineException("Failed to save flow snapshot", ppe);
            }
        }
    }

    /**
     * Performs the INSERT and remaps a concurrent-INSERT race on the composite PK to
     * {@code OPTIMISTIC_LOCK_CONFLICT}. Between the {@code existsInTransaction} probe
     * and this call, a concurrent first-writer may commit a row for the same instance;
     * the resulting integrity-constraint violation (SQLState class {@code 23}) is the
     * indistinguishable race-loser signal, so it surfaces under the same OCC contract
     * documented in ADR-013 §5 — the loser of an INSERT race observes the same failure
     * mode as the loser of a stale-version UPDATE race.
     */
    private void insertOrRemapPkConflict(PersistenceConnection conn, FlowSnapshot snapshot) {
        try {
            insertSnapshot(conn, snapshot);
        } catch (PersistenceProviderException ppe) {
            if (isIntegrityConstraintViolation(ppe)) {
                OptimisticLockConflictEvent.emit(
                        engineName,
                        OptimisticLockConflictEvent.PHASE_INSERT_TOCTOU,
                        snapshot.schemaVersion());
                throw FlowEngineException.optimisticLockConflict(
                        engineName, snapshot.schemaVersion(), ppe);
            }
            throw ppe;
        }
    }

    /**
     * Returns {@code true} if the given exception (or any cause in its chain) carries a
     * SQLState in the ANSI integrity-constraint class (prefix {@code 23}). Walks the
     * cause chain because the SPI wraps the original {@code SQLException} inside a
     * {@code PersistenceProviderException}.
     */
    private static boolean isIntegrityConstraintViolation(Throwable thrown) {
        for (Throwable current = thrown; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.startsWith(SQLSTATE_CLASS_INTEGRITY)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Extracts the first non-null SQLSTATE found while walking the cause chain.
     * Used by {@link FlowSnapshotSaveFailedEvent} (JFR-091) for operator-facing
     * diagnostics and by {@link #verifySchema()}. Returns {@link FlowSnapshotSaveFailedEvent#SQLSTATE_UNKNOWN}
     * when no {@link SQLException} carries a SQLSTATE — keeps the JFR field
     * present (never null) for analyser tooling.
     */
    private static String extractSqlState(Throwable thrown) {
        for (Throwable current = thrown; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && !state.isBlank()) {
                    return state;
                }
            }
        }
        return FlowSnapshotSaveFailedEvent.SQLSTATE_UNKNOWN;
    }

    /**
     * Loads the row for the given flow instance, decoding it via {@link JdbcFlowSnapshotCodec}.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return the stored snapshot, or empty if no row exists for this instance
     * @throws FlowEngineException ({@code EX-FLOW-7002}) if the underlying persistence call fails
     */
    @Override
    public Optional<FlowSnapshot> load(long instanceIdMost, long instanceIdLeast) {
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(SQL_SELECT_BY_PK)) {
            stmt.bindLong(0, instanceIdMost);
            stmt.bindLong(1, instanceIdLeast);
            try (QueryResult result = stmt.executeQuery()) {
                if (result.next()) {
                    return Optional.of(JdbcFlowSnapshotCodec.readSnapshot(result.row()));
                }
                return Optional.empty();
            }
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to load flow snapshot", ppe);
        }
    }

    /**
     * Deletes the row for the given flow instance, if one exists.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @throws FlowEngineException ({@code EX-FLOW-7002}) if the underlying persistence call fails
     */
    @Override
    public void delete(long instanceIdMost, long instanceIdLeast) {
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(SQL_DELETE)) {
            stmt.bindLong(0, instanceIdMost);
            stmt.bindLong(1, instanceIdLeast);
            stmt.executeUpdate();
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to delete flow snapshot", ppe);
        }
    }

    /**
     * Returns {@code true} if a row exists for the given flow instance.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return whether a row is stored for this instance
     * @throws FlowEngineException ({@code EX-FLOW-7002}) if the underlying persistence call fails
     */
    @Override
    public boolean exists(long instanceIdMost, long instanceIdLeast) {
        try (PersistenceConnection conn = engine.openConnection()) {
            return existsInTransaction(conn, instanceIdMost, instanceIdLeast);
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to query snapshot existence", ppe);
        }
    }

    /**
     * Loads every row whose {@code state} is {@code PARKED}, decoding each via
     * {@link JdbcFlowSnapshotCodec}.
     *
     * @return the parked snapshots; empty if none are stored
     * @throws FlowEngineException ({@code EX-FLOW-7002}) if the underlying persistence call fails
     */
    @Override
    public List<FlowSnapshot> listParked() {
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(SQL_LIST_PARKED);
             QueryResult result = stmt.executeQuery()) {
            List<FlowSnapshot> parked = new ArrayList<>();
            while (result.next()) {
                parked.add(JdbcFlowSnapshotCodec.readSnapshot(result.row()));
            }
            return parked;
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to enumerate parked snapshots", ppe);
        }
    }

    private long tryOptimisticUpdate(PersistenceConnection conn, FlowSnapshot snapshot) {
        return update(conn, SQL_UPDATE_OCC, snapshot);
    }

    private static long update(PersistenceConnection conn, String sql, FlowSnapshot snapshot) {
        try (PersistenceStatement stmt = conn.prepare(sql)) {
            // SET clause: the payload columns. WHERE clause: the key, then schema_version.
            JdbcFlowSnapshotCodec.bindSnapshotPayload(stmt, snapshot, 0);
            int where = JdbcFlowSnapshotCodec.PAYLOAD_PARAMETERS;
            stmt.bindLong(where, snapshot.instanceIdMost());
            stmt.bindLong(where + 1, snapshot.instanceIdLeast());
            stmt.bindLong(where + 2, snapshot.schemaVersion());
            return stmt.executeUpdate();
        }
    }

    private void insertSnapshot(PersistenceConnection conn, FlowSnapshot snapshot) {
        try (PersistenceStatement stmt = conn.prepare(SQL_INSERT)) {
            bindRow(stmt, snapshot);
            stmt.executeUpdate();
        }
    }

    // Binds the key, the payload and the version; returns the next free parameter index.
    private static int bindRow(PersistenceStatement stmt, FlowSnapshot snapshot) {
        stmt.bindLong(0, snapshot.instanceIdMost());
        stmt.bindLong(1, snapshot.instanceIdLeast());
        JdbcFlowSnapshotCodec.bindSnapshotPayload(stmt, snapshot, 2);
        int version = 2 + JdbcFlowSnapshotCodec.PAYLOAD_PARAMETERS;
        // ADR-013 §5: advance the on-disk version by exactly one on every accepted
        // write — INSERT and UPDATE share this semantic, so the caller can blindly
        // bump its local schemaVersion by 1 after any successful save.
        stmt.bindLong(version, snapshot.schemaVersion() + 1L);
        return version + 1;
    }

    private static boolean existsInTransaction(PersistenceConnection conn,
                                               long instanceIdMost, long instanceIdLeast) {
        try (PersistenceStatement stmt = conn.prepare(SQL_EXISTS)) {
            stmt.bindLong(0, instanceIdMost);
            stmt.bindLong(1, instanceIdLeast);
            try (QueryResult result = stmt.executeQuery()) {
                return result.next();
            }
        }
    }

    @Override
    public boolean supportsDurableExecution() {
        return true;
    }

    @Override
    public boolean create(FlowSnapshot snapshot, UUID ownerId, Duration leaseDuration) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        Objects.requireNonNull(ownerId, OWNER_ARG);
        double leaseSeconds = seconds(leaseDuration);
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(SQL_CREATE)) {
            int next = bindRow(stmt, snapshot);
            stmt.bindString(next, ownerId.toString());
            stmt.bindDouble(next + 1, leaseSeconds);
            stmt.executeUpdate();
            return true;
        } catch (PersistenceProviderException ppe) {
            if (SQLSTATE_UNIQUE_VIOLATION.equals(extractSqlState(ppe))) {
                return false;
            }
            throw new FlowEngineException("Failed to create flow snapshot", ppe);
        }
    }

    @Override
    public Optional<FlowSnapshot> claim(long instanceIdMost, long instanceIdLeast,
                                        UUID ownerId, Duration leaseDuration, Instant now) {
        Objects.requireNonNull(ownerId, OWNER_ARG);
        Objects.requireNonNull(now, "now");
        double leaseSeconds = seconds(leaseDuration);
        return inTransaction("claim", conn -> {
            try (PersistenceStatement stmt = conn.prepare(SQL_CLAIM)) {
                stmt.bindString(0, ownerId.toString());
                stmt.bindDouble(1, leaseSeconds);
                stmt.bindLong(2, instanceIdMost);
                stmt.bindLong(3, instanceIdLeast);
                stmt.bindInstant(4, now);
                if (stmt.executeUpdate() == NO_ROWS_AFFECTED) {
                    return Optional.empty();
                }
            }
            try (PersistenceStatement stmt = conn.prepare(SQL_SELECT_BY_PK)) {
                stmt.bindLong(0, instanceIdMost);
                stmt.bindLong(1, instanceIdLeast);
                try (QueryResult result = stmt.executeQuery()) {
                    return result.next()
                            ? Optional.of(JdbcFlowSnapshotCodec.readSnapshot(result.row()))
                            : Optional.empty();
                }
            }
        });
    }

    @Override
    public FlowWriteResult checkpoint(FlowSnapshot snapshot, UUID ownerId) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        Objects.requireNonNull(ownerId, OWNER_ARG);
        return inTransaction("checkpoint", conn -> {
            LockedRow row = lock(conn, snapshot);
            if (row == null) {
                return FlowWriteResult.CONFLICT;
            }
            if (row.holdsWrite(snapshot, ownerId)) {
                return FlowWriteResult.ACCEPTED;
            }
            if (!row.fencedBy(ownerId, snapshot.schemaVersion())) {
                return FlowWriteResult.CONFLICT;
            }
            if (snapshot.state() == FlowState.PARKED && row.wakePending()) {
                return FlowWriteResult.WAKE_PENDING;
            }
            return written(conn, snapshot,
                    freesLease(snapshot.state()) ? SQL_UPDATE_FREEING_LEASE : SQL_UPDATE_OCC);
        });
    }

    @Override
    public FlowWriteResult resume(FlowSnapshot snapshot, UUID ownerId) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        Objects.requireNonNull(ownerId, OWNER_ARG);
        if (snapshot.state() != FlowState.RUNNING && snapshot.state() != FlowState.COMPLETED) {
            throw new IllegalArgumentException(
                    "resume takes a RUNNING or COMPLETED snapshot, got " + snapshot.state());
        }
        return inTransaction("resume", conn -> {
            LockedRow row = lock(conn, snapshot);
            if (row == null) {
                return FlowWriteResult.CONFLICT;
            }
            if (row.holdsWrite(snapshot, ownerId)) {
                return FlowWriteResult.ACCEPTED;
            }
            if (!row.fencedBy(ownerId, snapshot.schemaVersion()) || !row.resumable()) {
                return FlowWriteResult.CONFLICT;
            }
            return written(conn, snapshot,
                    freesLease(snapshot.state()) ? SQL_RESUME_FREEING_LEASE : SQL_RESUME_KEEPING_LEASE);
        });
    }

    @Override
    public boolean release(long instanceIdMost, long instanceIdLeast, UUID ownerId,
                           long schemaVersion, Optional<Instant> suspendedAt) {
        Objects.requireNonNull(ownerId, OWNER_ARG);
        Objects.requireNonNull(suspendedAt, "suspendedAt");
        return inTransaction("release", conn -> {
            String sql = suspendedAt.isPresent() ? SQL_RELEASE_SUSPENDING : SQL_RELEASE;
            try (PersistenceStatement stmt = conn.prepare(sql)) {
                int next = 0;
                if (suspendedAt.isPresent()) {
                    stmt.bindInstant(next, suspendedAt.get());
                    next++;
                }
                stmt.bindLong(next, instanceIdMost);
                stmt.bindLong(next + 1, instanceIdLeast);
                stmt.bindString(next + 2, ownerId.toString());
                stmt.bindLong(next + 3, schemaVersion);
                return stmt.executeUpdate() != NO_ROWS_AFFECTED;
            }
        });
    }

    // One transaction per row (autocommit), so a batch never holds one row lock while waiting on
    // another. A caller that already holds a transaction on the connection gets one for the batch.
    @Override
    public Set<UUID> renew(UUID ownerId, Duration leaseDuration, Collection<UUID> instanceIds) {
        Objects.requireNonNull(ownerId, OWNER_ARG);
        Objects.requireNonNull(instanceIds, "instanceIds");
        double leaseSeconds = seconds(leaseDuration);
        Set<UUID> renewed = new HashSet<>();
        if (instanceIds.isEmpty()) {
            return Set.of();
        }
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(SQL_RENEW)) {
            for (UUID instanceId : instanceIds) {
                stmt.bindDouble(0, leaseSeconds);
                stmt.bindLong(1, instanceId.getMostSignificantBits());
                stmt.bindLong(2, instanceId.getLeastSignificantBits());
                stmt.bindString(3, ownerId.toString());
                if (stmt.executeUpdate() != NO_ROWS_AFFECTED) {
                    renewed.add(instanceId);
                }
            }
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to renew flow snapshot leases", ppe);
        }
        return Set.copyOf(renewed);
    }

    @Override
    public FlowWakeResult signalWake(long instanceIdMost, long instanceIdLeast) {
        return inTransaction("signal a wake on", conn -> {
            FlowState state;
            try (PersistenceStatement stmt = conn.prepare(SQL_LOCK_STATE)) {
                stmt.bindLong(0, instanceIdMost);
                stmt.bindLong(1, instanceIdLeast);
                try (QueryResult result = stmt.executeQuery()) {
                    if (!result.next()) {
                        return FlowWakeResult.REFUSED;
                    }
                    state = FlowState.valueOf(result.row().getString(0));
                }
            }
            if (state.isTerminal()) {
                return FlowWakeResult.FINISHED;
            }
            if (state == FlowState.COMPENSATING) {
                return FlowWakeResult.REFUSED;
            }
            try (PersistenceStatement stmt = conn.prepare(SQL_SIGNAL_WAKE)) {
                stmt.bindLong(0, instanceIdMost);
                stmt.bindLong(1, instanceIdLeast);
                stmt.executeUpdate();
            }
            return FlowWakeResult.RECORDED;
        });
    }

    @Override
    public List<FlowResumableInstance> listResumable(Collection<String> definitionNames, Instant now,
                                                     Optional<UUID> after, int limit) {
        Objects.requireNonNull(definitionNames, "definitionNames");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(after, "after");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive, was " + limit);
        }
        List<String> names = List.copyOf(definitionNames);
        if (names.isEmpty()) {
            return List.of();
        }
        String sql = listResumableSql(names.size(), after.isPresent());
        try (PersistenceConnection conn = engine.openConnection();
             PersistenceStatement stmt = conn.prepare(sql)) {
            int next = 0;
            for (String name : names) {
                stmt.bindString(next, name);
                next++;
            }
            stmt.bindInstant(next, now);
            stmt.bindInstant(next + 1, now);
            next += 2;
            if (after.isPresent()) {
                stmt.bindLong(next, after.get().getMostSignificantBits());
                stmt.bindLong(next + 1, after.get().getMostSignificantBits());
                stmt.bindLong(next + 2, after.get().getLeastSignificantBits());
                next += 3;
            }
            stmt.bindInt(next, limit);
            try (QueryResult result = stmt.executeQuery()) {
                List<FlowResumableInstance> page = new ArrayList<>();
                while (result.next()) {
                    FlowSnapshot snapshot = JdbcFlowSnapshotCodec.readSnapshot(result.row());
                    boolean stranded = snapshot.state() == FlowState.COMPENSATING
                            && result.row().getInstant(JdbcFlowSnapshotCodec.SNAPSHOT_COLUMNS) == null;
                    page.add(new FlowResumableInstance(snapshot, stranded));
                }
                return page;
            }
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to list resumable flow snapshots", ppe);
        }
    }

    private static String listResumableSql(int names, boolean afterKey) {
        String keyPredicate = afterKey
                ? " AND (instance_id_most > ? OR (instance_id_most = ? AND instance_id_least > ?))"
                : "";
        return SELECT + SELECT_COLUMNS + ", lease_until FROM exeris_saga_state"
                + " WHERE definition_name IN (" + placeholders(names) + ')'
                + " AND " + UNOWNED
                + " AND ((" + EXECUTING + " AND (due_at IS NULL OR due_at <= ?))"
                + " OR (state = 'PARKED' AND (wake_pending OR due_at <= ?)))"
                + keyPredicate
                + " ORDER BY instance_id_most, instance_id_least LIMIT ?";
    }

    // beginTransaction stays outside the inner try: where it is refused, the transaction on the
    // connection belongs to the caller and the rollback below must not reach it.
    private <T> T inTransaction(String operation, Function<PersistenceConnection, T> work) {
        try (PersistenceConnection conn = engine.openConnection()) {
            conn.beginTransaction();
            boolean committed = false;
            try {
                T result = work.apply(conn);
                conn.commit();
                committed = true;
                return result;
            } finally {
                if (!committed) {
                    conn.rollback();
                }
            }
        } catch (PersistenceProviderException ppe) {
            throw new FlowEngineException("Failed to " + operation + " a flow snapshot", ppe);
        }
    }

    // Takes the row lock the rest of the transaction writes under; null when there is no row.
    private static LockedRow lock(PersistenceConnection conn, FlowSnapshot snapshot) {
        try (PersistenceStatement stmt = conn.prepare(SQL_LOCK_FOR_WRITE)) {
            stmt.bindLong(0, snapshot.instanceIdMost());
            stmt.bindLong(1, snapshot.instanceIdLeast());
            try (QueryResult result = stmt.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new LockedRow(
                        FlowState.valueOf(result.row().getString(0)),
                        result.row().getLong(1),
                        result.row().getString(2),
                        result.row().getBoolean(3));
            }
        }
    }

    private static FlowWriteResult written(PersistenceConnection conn, FlowSnapshot snapshot, String sql) {
        return update(conn, sql, snapshot) == NO_ROWS_AFFECTED
                ? FlowWriteResult.CONFLICT
                : FlowWriteResult.ACCEPTED;
    }

    private static boolean freesLease(FlowState state) {
        return state == FlowState.PARKED || state.isTerminal();
    }

    private static double seconds(Duration leaseDuration) {
        Objects.requireNonNull(leaseDuration, "leaseDuration");
        if (!leaseDuration.isPositive()) {
            throw new IllegalArgumentException("leaseDuration must be positive, was " + leaseDuration);
        }
        return leaseDuration.toNanos() / NANOS_PER_SECOND;
    }

    private record LockedRow(FlowState state, long schemaVersion, String leaseOwner, boolean wakePending) {

        private boolean fencedBy(UUID ownerId, long heldVersion) {
            return ownerId.toString().equals(leaseOwner) && schemaVersion == heldVersion;
        }

        // The same write, committed earlier: no other writer leaves this combination.
        private boolean holdsWrite(FlowSnapshot written, UUID ownerId) {
            return schemaVersion == written.schemaVersion() + 1
                    && state == written.state()
                    && Objects.equals(leaseOwner, freesLease(written.state()) ? null : ownerId.toString());
        }

        private boolean resumable() {
            return state == FlowState.PARKED
                    || wakePending && (state == FlowState.RUNNING || state == FlowState.CREATED);
        }
    }
}
