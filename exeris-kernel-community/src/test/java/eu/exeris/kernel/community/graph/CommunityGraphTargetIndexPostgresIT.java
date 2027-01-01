/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.graph;

import eu.exeris.kernel.community.persistence.CommunityPersistenceProvider;
import eu.exeris.kernel.community.persistence.RlsConnectionInterceptor;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.graph.GraphConfig;
import eu.exeris.kernel.spi.graph.model.GraphEdgeDescriptor;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceEngine;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The {@code target_id} index {@code registerEdges} leaves on each edge table of a live
 * PostgreSQL.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
@DisplayName("Community: edge target_id index on live PostgreSQL")
class CommunityGraphTargetIndexPostgresIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    private static final String APP_ROLE = "graph_app";
    private static final String APP_PASSWORD = "graph_app_pw";
    private static final GraphEdgeDescriptor FOLLOWS = GraphEdgeDescriptor.create("User", "FOLLOWS", "User");
    private static final GraphEdgeDescriptor LIKES = GraphEdgeDescriptor.create("User", "LIKES", "User");
    private static final String FOLLOWS_INDEX = "follows_edges_target_id_idx";
    private static final CommunityGraphDialect DIALECT = new CommunityGraphDialect("postgresql");

    private static PersistenceEngine owner;
    private static PersistenceEngine app;

    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord logged) {
            if (logged.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(logged.getMessage());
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
    };
    private final Logger logger = Logger.getLogger(CommunityGraphTargetIndex.class.getName());

    @BeforeAll
    static void start() throws SQLException {
        sql("CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'");
        owner = engine(POSTGRES.getUsername(), POSTGRES.getPassword(), true, Map.of("rls.allowBypassRole", "true"));
        owner.registerInterceptor(RlsConnectionInterceptor.INSTANCE);
        app = engine(APP_ROLE, APP_PASSWORD, Map.of());
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
        if (owner != null) {
            owner.close();
        }
    }

    @BeforeEach
    void freshSchema() throws SQLException {
        sql("DROP SCHEMA IF EXISTS public CASCADE",
                "DROP SCHEMA IF EXISTS tenant_a CASCADE",
                "CREATE SCHEMA public",
                "CREATE SCHEMA tenant_a",
                "GRANT USAGE, CREATE ON SCHEMA public TO " + APP_ROLE);
        logger.addHandler(capture);
    }

    @AfterEach
    void detach() {
        logger.removeHandler(capture);
    }

    @Test
    @DisplayName("a new table gets the index")
    void newTable() throws SQLException {
        register(owner, FOLLOWS);

        assertThat(targetIndexes("public", "follows_edges")).containsExactly(FOLLOWS_INDEX);
        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("a table that already exists gets the index")
    void existingTable() throws SQLException {
        createTables(FOLLOWS);

        register(owner, FOLLOWS);

        assertThat(targetIndexes("public", "follows_edges")).containsExactly(FOLLOWS_INDEX);
    }

    @Test
    @DisplayName("registering twice, under any spelling of the table, leaves one index")
    void twice() throws SQLException {
        register(owner, FOLLOWS);
        register(owner, FOLLOWS, new GraphEdgeDescriptor(
                "User", "FOLLOWS", "User", 1.0, false, GraphEdgeDescriptor.Direction.OUTGOING, "Follows_Edges"));

        assertThat(targetIndexes("public", "follows_edges")).containsExactly(FOLLOWS_INDEX);
        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("an index led by target_id under another name is not duplicated")
    void prebuiltUnderAnotherName() throws SQLException {
        createTables(FOLLOWS);
        sql("CREATE INDEX CONCURRENTLY by_operator ON follows_edges (target_id, source_id)");

        register(owner, FOLLOWS);

        assertThat(targetIndexes("public", "follows_edges")).containsExactly("by_operator");
    }

    @Test
    @DisplayName("a partial index, or one that only contains target_id, does not count")
    void unsuitableIndexesDoNotCount() throws SQLException {
        createTables(FOLLOWS);
        sql("CREATE INDEX heavy_only ON follows_edges (target_id) WHERE weight > 10",
                "CREATE INDEX by_weight ON follows_edges (weight, target_id)");

        register(owner, FOLLOWS);

        assertThat(targetIndexes("public", "follows_edges")).containsExactly(FOLLOWS_INDEX, "heavy_only");
    }

    @Test
    @DisplayName("two long table names with a common prefix each get their own index")
    void longNames() throws SQLException {
        String prefix = "e".repeat(55);
        GraphEdgeDescriptor first = withTable(prefix + "_first");
        GraphEdgeDescriptor second = withTable(prefix + "_second");

        register(owner, first, second);

        assertThat(targetIndexes("public", first.tableName()))
                .containsExactly(CommunityGraphDialect.targetIndexName(first.tableName()));
        assertThat(targetIndexes("public", second.tableName()))
                .containsExactly(CommunityGraphDialect.targetIndexName(second.tableName()));
    }

    @Test
    @DisplayName("a role that does not own the tables registers, with one warning per unindexed table")
    void nonOwnerWithoutIndex() throws SQLException {
        createTables(FOLLOWS, LIKES);
        sql("GRANT SELECT, INSERT ON follows_edges, likes_edges TO " + APP_ROLE);

        register(app, FOLLOWS, LIKES, FOLLOWS);

        assertThat(targetIndexes("public", "follows_edges")).isEmpty();
        assertThat(warnings).hasSize(2);
        assertThat(warnings.getFirst()).contains("public.follows_edges",
                "CREATE INDEX CONCURRENTLY follows_edges_target_id_idx ON public.follows_edges (target_id)");
        assertThat(warnings.getLast()).contains("public.likes_edges");
    }

    @Test
    @DisplayName("a role that does not own an indexed table registers without a warning")
    void nonOwnerWithIndex() {
        register(owner, FOLLOWS);

        register(app, FOLLOWS);

        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("an invalid index is left alone and named, and the statements in the warning repair it")
    void invalidIndex() throws SQLException {
        createTables(FOLLOWS);
        sql("INSERT INTO follows_edges (source_id, target_id) "
                + "SELECT gen_random_uuid(), '00000000-0000-0000-0000-000000000001' FROM generate_series(1, 2)");
        assertThatThrownBy(() -> sql("CREATE UNIQUE INDEX CONCURRENTLY " + FOLLOWS_INDEX
                + " ON follows_edges (target_id)")).isInstanceOf(SQLException.class);

        register(owner, FOLLOWS);

        assertThat(targetIndexes("public", "follows_edges")).containsExactly(FOLLOWS_INDEX);
        assertThat(warnings).hasSize(1);
        String repair = warnings.getFirst().substring(warnings.getFirst().indexOf("run: ") + 5);
        assertThat(repair).startsWith("DROP INDEX CONCURRENTLY public." + FOLLOWS_INDEX);
        sql(repair.split("; "));
        warnings.clear();

        register(owner, FOLLOWS);

        assertThat(warnings).isEmpty();
        assertThat(validTargetIndexCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("an index name held by another relation is reported")
    void nameTaken() throws SQLException {
        createTables(FOLLOWS);
        sql("CREATE TABLE " + FOLLOWS_INDEX + " (x int)");

        register(owner, FOLLOWS);

        assertThat(warnings).singleElement().asString().contains("public.follows_edges", "is taken");
    }

    @Test
    @DisplayName("an edge table that is a view registers as before")
    void view() throws SQLException {
        sql("CREATE TABLE base (source_id uuid, target_id uuid)", "CREATE VIEW follows_edges AS SELECT * FROM base");

        register(owner, FOLLOWS);

        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("under a tenant search_path the tenant's table is indexed, whatever public holds")
    void separatedSchema() throws SQLException {
        register(owner, FOLLOWS);

        ScopedValue.where(KernelProviders.STORAGE_CONTEXT,
                        ImmutableStorageContext.separatedSchema("tenant-a", "tenant_a"))
                .run(() -> register(owner, FOLLOWS));

        assertThat(targetIndexes("tenant_a", "follows_edges")).containsExactly(FOLLOWS_INDEX);
        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("a build that fails for another reason than privilege is thrown")
    void otherFailureSurfaces() throws SQLException {
        createTables(FOLLOWS);
        sql("ALTER TABLE follows_edges OWNER TO " + APP_ROLE,
                "ALTER ROLE " + APP_ROLE + " SET lock_timeout = '200ms'");
        try (Connection writer = connect()) {
            writer.setAutoCommit(false);
            try (Statement stmt = writer.createStatement()) {
                stmt.execute("LOCK TABLE follows_edges IN ROW EXCLUSIVE MODE");
            }
            try (PersistenceEngine fresh = engine(APP_ROLE, APP_PASSWORD, Map.of())) {
                assertThatThrownBy(() -> register(fresh, FOLLOWS))
                        .isInstanceOf(PersistenceProviderException.class)
                        .hasStackTraceContaining("lock timeout");
            }
            writer.rollback();
        } finally {
            sql("ALTER ROLE " + APP_ROLE + " RESET lock_timeout");
        }
    }

    @Test
    @DisplayName("losing the index to a concurrent registration is not a failure")
    void concurrentRegistration() throws Exception {
        createTables(FOLLOWS);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (Connection other = connect()) {
            other.setAutoCommit(false);
            try (Statement stmt = other.createStatement()) {
                stmt.execute(DIALECT.buildCreateTargetIndex(FOLLOWS));
            }
            Thread registration = Thread.ofPlatform().start(() -> {
                try {
                    register(owner, FOLLOWS);
                } catch (RuntimeException e) {
                    failure.set(e);
                }
            });
            awaitBlockedIndexBuild();
            other.commit();
            registration.join();
        }

        assertThat(failure.get()).isNull();
        assertThat(targetIndexes("public", "follows_edges")).containsExactly(FOLLOWS_INDEX);
    }

    @Test
    @DisplayName("the index serves a lookup by target_id")
    void explain() throws SQLException {
        register(owner, FOLLOWS);

        List<String> plan = new ArrayList<>();
        try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
            stmt.execute("SET enable_seqscan = off");
            try (ResultSet rs = stmt.executeQuery("EXPLAIN SELECT source_id FROM follows_edges "
                    + "WHERE target_id = '00000000-0000-0000-0000-000000000001'")) {
                while (rs.next()) {
                    plan.add(rs.getString(1));
                }
            }
        }

        assertThat(String.join("\n", plan)).contains(FOLLOWS_INDEX, "Index Cond");
    }

    private static PersistenceEngine engine(String user, String password, Map<String, String> options) {
        return engine(user, password, false, options);
    }

    private static PersistenceEngine engine(String user, String password, boolean rlsEnabled,
                                            Map<String, String> options) {
        return new CommunityPersistenceProvider().createEngine(new PersistenceConfig(
                POSTGRES.getJdbcUrl(), user, password,
                2, 0, 5_000L, 60_000L, 600_000L, rlsEnabled, false, false, 0, options, Map.of()));
    }

    private static void register(PersistenceEngine persistence, GraphEdgeDescriptor... edges) {
        try (CommunityGraphEngine graph = new CommunityGraphEngine(GraphConfig.create("postgresql"))) {
            ScopedValue.where(KernelProviders.PERSISTENCE_ENGINE, persistence)
                    .run(() -> graph.registerEdges(List.of(edges)));
        }
    }

    private static GraphEdgeDescriptor withTable(String table) {
        return new GraphEdgeDescriptor(
                "User", "LINK", "User", 1.0, false, GraphEdgeDescriptor.Direction.OUTGOING, table);
    }

    private static void createTables(GraphEdgeDescriptor... edges) throws SQLException {
        for (GraphEdgeDescriptor edge : edges) {
            sql(DIALECT.buildCreateEdgeTable(edge));
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void sql(String... statements) throws SQLException {
        try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
            for (String statement : statements) {
                stmt.execute(statement);
            }
        }
    }

    /* Indexes of the table with target_id as first column, valid or not. */
    private static List<String> targetIndexes(String schema, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection conn = connect(); Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("""
                     SELECT c.relname FROM pg_index i
                     JOIN pg_class c ON c.oid = i.indexrelid
                     JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                     WHERE i.indrelid = to_regclass('%s.%s') AND a.attname = 'target_id'
                     ORDER BY c.relname
                     """.formatted(schema, table))) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    private static int validTargetIndexCount() throws SQLException {
        try (Connection conn = connect(); Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM pg_index WHERE indisvalid "
                     + "AND indexrelid = to_regclass('public." + FOLLOWS_INDEX + "')")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void awaitBlockedIndexBuild() throws SQLException {
        try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                try (ResultSet rs = stmt.executeQuery("SELECT 1 FROM pg_stat_activity "
                        + "WHERE wait_event_type = 'Lock' AND query LIKE 'CREATE INDEX%'")) {
                    if (rs.next()) {
                        return;
                    }
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
            }
        }
        throw new AssertionError("the registration never waited on the concurrent index build");
    }
}
