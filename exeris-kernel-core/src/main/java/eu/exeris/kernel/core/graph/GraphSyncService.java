/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.graph;

import eu.exeris.kernel.spi.exceptions.graph.GraphSyncException;
import eu.exeris.kernel.spi.graph.GraphEngine;
import eu.exeris.kernel.spi.graph.GraphSession;
import eu.exeris.kernel.spi.graph.model.GraphEdgeDescriptor;
import eu.exeris.kernel.spi.memory.LoanedBuffer;

import java.util.Objects;
import java.util.UUID;

/**
 * Core: single-write helper that applies one node or edge change to the L2 graph, with failure
 * telemetry.
 *
 * <h2>Responsibility (graph.md §4 Graph Sync)</h2>
 * <p>Each operation runs one write in a {@link GraphSession} it opens for that call. If the
 * write or its commit throws a {@link RuntimeException}, the service calls
 * {@link GraphSession#rollback()} and throws {@link GraphSyncException} (EX-GRPH-5003). A
 * failure to open the session or to begin its transaction propagates as thrown.
 *
 * <p>The service does not coordinate with the relational transaction: it does not enlist the
 * caller's L1 write and does not roll it back. The transaction calls belong to the graph session,
 * and what they cover depends on the backend: a backend may treat them as no-ops, in which case
 * the write takes the transaction boundary of the connection it runs on. If that is the
 * connection of an open L1 transaction, the two commit or roll back together, and a failed graph
 * write can leave that transaction able only to roll back. A caller that needs
 * the relational and graph writes to agree must compensate or retry.
 *
 * <h2>Cross-Subsystem Boundary (The Wall)</h2>
 * <p>This class operates exclusively via SPI contracts:
 * <ul>
 *   <li>{@link GraphEngine} / {@link GraphSession} for the graph write</li>
 *   <li>{@link LoanedBuffer} for zero-copy property payload transfer</li>
 * </ul>
 * <p>It has zero knowledge of JDBC, Bolt, io_uring, or any driver-level class.
 *
 * <h2>JFR-First</h2>
 * <p>Every sync operation that reaches the engine (success and failure) emits a
 * {@link GraphSyncOperationEvent} for JFR telemetry. A failed write or commit additionally
 * triggers a {@link GraphSyncFailedEvent} carrying the edge type or node label and the cause's
 * message.
 *
 * <h2>Thread Safety</h2>
 * <p>This class is stateless and safe to share across all Virtual Threads.
 * Each call opens its own {@link GraphSession} and closes it deterministically
 * via try-with-resources.
 *
 * @since 0.5
 */
// PMD.AvoidCatchingGenericException — suppressed at class level: this class is the L2 sync
// boundary. Driver implementations may throw any RuntimeException (JDBC, Bolt, native).
// Catching RuntimeException here is the architecturally correct boundary translation point:
// a driver exception from the write or its commit is wrapped into GraphSyncException
// (EX-GRPH-5003) after rollback() on the graph session.
@SuppressWarnings("PMD.AvoidCatchingGenericException")
public final class GraphSyncService {

    private final GraphEngine engine;

    /**
     * Binds this sync service to a single {@link GraphEngine}; every operation below opens
     * and closes its own {@link GraphSession} against it.
     *
     * @param engine the active graph engine (must not be {@code null})
     */
    public GraphSyncService(GraphEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
    }

    /**
     * Synchronises a node upsert from L1 Persistence into the L2 graph.
     *
     * <p>For use after a successful relational INSERT or UPDATE, so that the graph node
     * reflects the current state. The caller retains ownership of {@code properties}
     * — this method does NOT close the buffer.
     *
     * @param label      node label (e.g. "User")
     * @param nodeId     node identifier
     * @param properties off-heap properties payload (caller-owned); may be {@code null}
     * @throws GraphSyncException (EX-GRPH-5003) if the graph write fails
     */
    public void syncNodeUpsert(String label, UUID nodeId, LoanedBuffer properties) {
        Objects.requireNonNull(label,  "label must not be null");
        Objects.requireNonNull(nodeId, "nodeId must not be null");
        executeSync("NODE_UPSERT", label, "Node upsert failed during L1→L2 sync",
                session -> session.upsertNode(label, nodeId, properties));
    }

    /**
     * Synchronises a node deletion from L1 Persistence into the L2 graph.
     *
     * @param label  node label
     * @param nodeId node identifier
     * @throws GraphSyncException (EX-GRPH-5003) if the graph write fails
     */
    public void syncNodeDelete(String label, UUID nodeId) {
        Objects.requireNonNull(label,  "label must not be null");
        Objects.requireNonNull(nodeId, "nodeId must not be null");
        executeSync("NODE_DELETE", label, "Node delete failed during L1→L2 sync",
                session -> session.deleteNode(label, nodeId));
    }

    /**
     * Synchronises an edge upsert from L1 Persistence into the L2 graph.
     *
     * @param edge       edge descriptor
     * @param sourceId   source node identifier
     * @param targetId   target node identifier
     * @param weight     edge weight
     * @param properties JSON edge properties (may be {@code null})
     * @throws GraphSyncException (EX-GRPH-5003) if the graph write fails
     */
    public void syncEdgeUpsert(GraphEdgeDescriptor edge, UUID sourceId, UUID targetId,
                               double weight, String properties) {
        Objects.requireNonNull(edge,     "edge must not be null");
        Objects.requireNonNull(sourceId, "sourceId must not be null");
        Objects.requireNonNull(targetId, "targetId must not be null");
        String edgeType = edge.edgeType();
        executeSync("EDGE_UPSERT", edgeType, "Edge upsert failed during L1→L2 sync",
                session -> session.upsertEdge(edge, sourceId, targetId, weight, properties));
    }

    /**
     * Synchronises an edge deletion from L1 Persistence into the L2 graph.
     *
     * @param edge     edge descriptor
     * @param sourceId source node identifier
     * @param targetId target node identifier
     * @throws GraphSyncException (EX-GRPH-5003) if the graph write fails
     */
    public void syncEdgeDelete(GraphEdgeDescriptor edge, UUID sourceId, UUID targetId) {
        Objects.requireNonNull(edge,     "edge must not be null");
        Objects.requireNonNull(sourceId, "sourceId must not be null");
        Objects.requireNonNull(targetId, "targetId must not be null");
        String edgeType = edge.edgeType();
        executeSync("EDGE_DELETE", edgeType, "Edge delete failed during L1→L2 sync",
                session -> session.deleteEdge(edge, sourceId, targetId));
    }

    /**
     * Runs {@code action} between {@code beginTransaction()} and {@code commit()} on a freshly
     * opened {@link GraphSession}, emitting a {@link GraphSyncOperationEvent} for the attempt
     * and, if the action or the commit throws, calling {@code rollback()} and emitting a
     * {@link GraphSyncFailedEvent} before wrapping the cause in a {@link GraphSyncException}.
     *
     * @param operationType one of {@code NODE_UPSERT}, {@code NODE_DELETE}, {@code EDGE_UPSERT},
     *                       {@code EDGE_DELETE} — recorded on the JFR event
     * @param label          the node label or edge type being synchronised
     * @param failureMessage message attached to {@link GraphSyncException} on failure
     * @param action         the single write to run against the open session
     * @throws GraphSyncException (EX-GRPH-5003) if {@code action} or the commit throws
     */
    private void executeSync(String operationType, String label, String failureMessage, SessionAction action) {
        final long startNs = System.nanoTime();
        boolean success = false;
        try (GraphSession session = engine.openSession()) {
            session.beginTransaction();
            try {
                action.execute(session);
                session.commit();
                success = true;
            } catch (RuntimeException cause) {
                try {
                    session.rollback();
                } catch (RuntimeException rollbackFailure) {
                    cause.addSuppressed(rollbackFailure);
                }
                GraphSyncFailedEvent.emit(label, cause.getMessage());
                throw new GraphSyncException(label, failureMessage, cause);
            }
        } finally {
            GraphSyncOperationEvent.emit(operationType, label, success, startNs);
        }
    }

    /** One write against an open {@link GraphSession}, run by {@link #executeSync}. */
    @FunctionalInterface
    private interface SessionAction {
        void execute(GraphSession session);
    }
}
