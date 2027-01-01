/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.graph;

import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.graph.model.GraphEdgeDescriptor;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import eu.exeris.kernel.spi.persistence.PersistenceStatement;
import eu.exeris.kernel.spi.persistence.QueryResult;
import eu.exeris.kernel.spi.persistence.RowCursor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Makes sure each SQL/PGQ edge table has an index led by {@code target_id}.
 *
 * <p>The catalog is read before any index DDL, for two reasons: PostgreSQL refuses
 * {@code CREATE INDEX IF NOT EXISTS} from a role that does not own the table even when the index
 * exists, and it locks the table against writes before it finds that out. The table examined is the
 * one {@code to_regclass} resolves, which is the one the unqualified DDL resolves under the
 * connection's {@code search_path}.
 */
final class CommunityGraphTargetIndex {

    private static final System.Logger LOG = System.getLogger(CommunityGraphTargetIndex.class.getName());
    private static final String EDGE_TABLE = "Edge table ";

    /*
     * $1 appears once: the JDBC binding turns every occurrence into a parameter of its own.
     * One row for the table $1 resolves to. An index counts when target_id is its first column, it
     * covers every row and its method answers equality: btree or hash.
     */
    private static final String STATE_QUERY = """
            WITH edge_table AS (SELECT to_regclass($1) AS oid),
            led AS (
                SELECT i.indrelid, i.indisvalid,
                       quote_ident(n.nspname) || '.' || quote_ident(c.relname) AS index_name
                FROM pg_catalog.pg_index i
                JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                JOIN pg_catalog.pg_am m ON m.oid = c.relam
                JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                WHERE i.indrelid = (SELECT oid FROM edge_table)
                  AND a.attname = 'target_id'
                  AND i.indpred IS NULL
                  AND m.amname IN ('btree', 'hash')
            )
            SELECT t.relkind IN ('r', 'p', 'm'),
                   EXISTS (SELECT 1 FROM led WHERE led.indisvalid),
                   (SELECT min(led.index_name) FROM led WHERE NOT led.indisvalid),
                   pg_has_role(t.relowner, 'USAGE') AND has_schema_privilege(t.relnamespace, 'CREATE'),
                   quote_ident(s.nspname) || '.' || quote_ident(t.relname)
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_namespace s ON s.oid = t.relnamespace
            WHERE t.oid = (SELECT oid FROM edge_table)
            """;

    private CommunityGraphTargetIndex() {
    }

    /**
     * Creates the missing {@code target_id} indexes of {@code edges}' tables, which must exist.
     *
     * <p>Logs one warning per table, and continues, when the index is missing and cannot be created
     * by this role, or an index on {@code target_id} is marked invalid.
     *
     * @param conn    connection that scopes the tables; committed per statement
     * @param dialect SQL/PGQ dialect that builds the DDL
     * @param edges   edge descriptors whose tables to index
     * @throws PersistenceProviderException {@code EX-PERS-5003} if a catalog read or an index build
     *                                      fails
     */
    /* default */ static void ensure(PersistenceConnection conn, CommunityGraphDialect dialect,
                                     List<GraphEdgeDescriptor> edges) {
        Map<String, GraphEdgeDescriptor> tables = new LinkedHashMap<>();
        for (GraphEdgeDescriptor edge : edges) {
            tables.putIfAbsent(CommunityGraphDialect.targetIndexName(edge.tableName()), edge);
        }
        for (GraphEdgeDescriptor edge : tables.values()) {
            ensureTable(conn, dialect, edge);
        }
    }

    private static void ensureTable(PersistenceConnection conn, CommunityGraphDialect dialect,
                                    GraphEdgeDescriptor edge) {
        TableState state = readState(conn, edge.tableName());
        if (state == null || !state.indexable() || state.indexed()) {
            return;
        }
        String indexName = CommunityGraphDialect.targetIndexName(edge.tableName());
        String byHand = "CREATE INDEX CONCURRENTLY " + indexName + " ON " + state.table() + " (target_id)";
        if (state.invalidIndex() == null) {
            if (state.mayCreate()) {
                create(conn, dialect, edge);
            } else {
                LOG.log(System.Logger.Level.WARNING,
                        EDGE_TABLE + state.table() + " has no index on target_id, and this role does not have "
                                + "the privilege to create it, so incoming and undirected traversal scan the table. "
                                + "Run as the table owner: " + byHand);
            }
        } else {
            LOG.log(System.Logger.Level.WARNING,
                    EDGE_TABLE + state.table() + " has no usable index on target_id: " + state.invalidIndex()
                            + " is invalid. If no CREATE INDEX CONCURRENTLY is still building it, run: "
                            + "DROP INDEX CONCURRENTLY " + state.invalidIndex() + "; " + byHand);
        }
    }

    private static void create(PersistenceConnection conn, CommunityGraphDialect dialect,
                               GraphEdgeDescriptor edge) {
        try {
            conn.executeUpdate(dialect.buildCreateTargetIndex(edge));
        } catch (PersistenceProviderException failure) {
            // Another process registering the same edge can commit the index between the read and
            // the build, which fails the build on the name. The index being there settles it.
            if (conn.inTransaction()) {
                throw failure;
            }
            conn.rollback();
            TableState after = readState(conn, edge.tableName());
            if (after == null || !after.indexed()) {
                throw failure;
            }
            return;
        }
        TableState after = readState(conn, edge.tableName());
        if (after != null && !after.indexed()) {
            // IF NOT EXISTS skips on any relation of that name, whatever it is an index of.
            LOG.log(System.Logger.Level.WARNING,
                    EDGE_TABLE + after.table() + " has no index on target_id: the name "
                            + CommunityGraphDialect.targetIndexName(edge.tableName())
                            + " is taken by another relation. Create an index on (target_id) under another name.");
        }
    }

    private static TableState readState(PersistenceConnection conn, String tableName) {
        try (PersistenceStatement stmt = conn.prepare(STATE_QUERY)) {
            stmt.bindString(0, tableName);
            try (QueryResult result = stmt.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                RowCursor row = result.row();
                return new TableState(row.getBoolean(0), row.getBoolean(1), row.getString(2),
                        row.getBoolean(3), row.getString(4));
            }
        }
    }

    private record TableState(boolean indexable, boolean indexed, String invalidIndex,
                              boolean mayCreate, String table) {
    }
}
