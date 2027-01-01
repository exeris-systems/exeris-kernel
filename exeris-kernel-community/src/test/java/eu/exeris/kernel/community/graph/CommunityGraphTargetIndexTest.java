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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What {@link CommunityGraphTargetIndex} does for each answer of the catalog. That the catalog query
 * answers correctly is {@link CommunityGraphTargetIndexPostgresIT}'s to show.
 */
@DisplayName("Community: decision on the edge target_id index")
class CommunityGraphTargetIndexTest {

    private static final GraphEdgeDescriptor FOLLOWS = GraphEdgeDescriptor.create("User", "FOLLOWS", "User");
    private static final CommunityGraphDialect DIALECT = new CommunityGraphDialect("postgresql");
    private static final String DDL =
            "CREATE INDEX IF NOT EXISTS follows_edges_target_id_idx ON follows_edges (target_id)";
    private static final String BY_HAND =
            "CREATE INDEX CONCURRENTLY follows_edges_target_id_idx ON public.follows_edges (target_id)";
    private static final String INVALID_INDEX = "public.follows_old_idx";

    private static final CatalogRow INDEXED = new CatalogRow(true, true, null, true);
    private static final CatalogRow MISSING = new CatalogRow(true, false, null, true);
    private static final CatalogRow MISSING_FOREIGN = new CatalogRow(true, false, null, false);
    private static final CatalogRow INVALID = new CatalogRow(true, false, INVALID_INDEX, true);
    private static final CatalogRow NOT_INDEXABLE = new CatalogRow(false, false, null, true);

    private final PersistenceConnection conn = mock(PersistenceConnection.class);
    private final Queue<QueryResult> catalog = new ArrayDeque<>();
    private final Logger logger = Logger.getLogger(CommunityGraphTargetIndex.class.getName());
    private final WarningCapture warnings = new WarningCapture();

    @BeforeEach
    void setUp() {
        PersistenceStatement statement = mock(PersistenceStatement.class);
        when(conn.prepare(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(call -> catalog.remove());
        logger.addHandler(warnings);
    }

    @AfterEach
    void tearDown() {
        logger.removeHandler(warnings);
    }

    @Test
    @DisplayName("an indexed table, an unindexable relation and an unresolved table get no DDL")
    void nothingToDo() {
        for (QueryResult answer : List.of(row(INDEXED), row(NOT_INDEXABLE), noRow())) {
            catalog.add(answer);
            ensure(FOLLOWS);
        }

        verify(conn, never()).executeUpdate(anyString());
        assertThat(warnings.messages).isEmpty();
    }

    @Test
    @DisplayName("a missing index is created")
    void created() {
        answers(MISSING, INDEXED);

        ensure(FOLLOWS);

        verify(conn).executeUpdate(DDL);
        assertThat(warnings.messages).isEmpty();
    }

    @Test
    @DisplayName("two spellings of one table are examined once")
    void sameTableOnce() {
        answers(MISSING, INDEXED);

        ensure(FOLLOWS, new GraphEdgeDescriptor("User", "FOLLOWS", "User", 1.0, false,
                GraphEdgeDescriptor.Direction.OUTGOING, "Follows_Edges"));

        verify(conn, times(1)).executeUpdate(anyString());
    }

    @Test
    @DisplayName("a role without the privilege gets the statement to run and no DDL is issued")
    void notPermitted() {
        answers(MISSING_FOREIGN);

        ensure(FOLLOWS);

        verify(conn, never()).executeUpdate(anyString());
        assertThat(warnings.messages).singleElement().asString().contains("public.follows_edges", BY_HAND);
    }

    @Test
    @DisplayName("an invalid index is named and left alone")
    void invalid() {
        answers(INVALID);

        ensure(FOLLOWS);

        verify(conn, never()).executeUpdate(anyString());
        assertThat(warnings.messages).singleElement().asString()
                .contains("DROP INDEX CONCURRENTLY " + INVALID_INDEX, BY_HAND);
    }

    @Test
    @DisplayName("an index name another relation holds is reported")
    void nameTaken() {
        answers(MISSING, MISSING);

        ensure(FOLLOWS);

        assertThat(warnings.messages).singleElement().asString()
                .contains("follows_edges_target_id_idx", "taken by another relation");
    }

    @Test
    @DisplayName("a failed build is accepted when another process has created the index")
    void lostRace() {
        when(conn.executeUpdate(DDL)).thenThrow(buildFailure());
        answers(MISSING, INDEXED);

        assertThatCode(() -> ensure(FOLLOWS)).doesNotThrowAnyException();

        verify(conn).rollback();
    }

    @Test
    @DisplayName("a failed build that leaves no index is thrown")
    void failedBuild() {
        PersistenceProviderException failure = buildFailure();
        when(conn.executeUpdate(DDL)).thenThrow(failure);
        answers(MISSING, MISSING);

        assertThatThrownBy(() -> ensure(FOLLOWS)).isSameAs(failure);
    }

    @Test
    @DisplayName("inside a caller's transaction a failed build is thrown and nothing is rolled back")
    void failedBuildInTransaction() {
        PersistenceProviderException failure = buildFailure();
        when(conn.executeUpdate(DDL)).thenThrow(failure);
        when(conn.inTransaction()).thenReturn(true);
        answers(MISSING);

        assertThatThrownBy(() -> ensure(FOLLOWS)).isSameAs(failure);

        verify(conn, never()).rollback();
    }

    private void ensure(GraphEdgeDescriptor... edges) {
        CommunityGraphTargetIndex.ensure(conn, DIALECT, List.of(edges));
    }

    private void answers(CatalogRow... rows) {
        for (CatalogRow answer : rows) {
            catalog.add(row(answer));
        }
    }

    private static QueryResult row(CatalogRow answer) {
        RowCursor cursor = mock(RowCursor.class);
        when(cursor.getBoolean(0)).thenReturn(answer.indexable());
        when(cursor.getBoolean(1)).thenReturn(answer.indexed());
        when(cursor.getString(2)).thenReturn(answer.invalidIndex());
        when(cursor.getBoolean(3)).thenReturn(answer.mayCreate());
        when(cursor.getString(4)).thenReturn("public.follows_edges");
        QueryResult result = mock(QueryResult.class);
        when(result.next()).thenReturn(true);
        when(result.row()).thenReturn(cursor);
        return result;
    }

    private static QueryResult noRow() {
        return mock(QueryResult.class);
    }

    private static PersistenceProviderException buildFailure() {
        return PersistenceProviderException.queryFailed("23505", "duplicate key", null);
    }

    private record CatalogRow(boolean indexable, boolean indexed, String invalidIndex, boolean mayCreate) {
    }

    private static final class WarningCapture extends Handler {

        private final List<String> messages = new CopyOnWriteArrayList<>();

        @Override
        public void publish(LogRecord logged) {
            if (logged.getLevel().intValue() >= Level.WARNING.intValue()) {
                messages.add(logged.getMessage());
            }
        }

        @Override
        public void flush() {
            // nothing is buffered
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
