/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import com.zaxxer.hikari.HikariDataSource;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import eu.exeris.kernel.spi.exceptions.ExerisKernelException;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import eu.exeris.kernel.spi.persistence.PersistenceConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The first-use build of a dedicated pool, against a JDBC driver over H2 whose connects a test can
 * hold, fail and count. A connect made on a request thread is one pool build: HikariCP opens the
 * fail-fast connection on the constructing thread and every later one on a thread of its own.
 */
@DisplayName("Community persistence — first-use build of a dedicated pool")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CommunityDedicatedPoolBuildTest {

    private static final String REQUEST_THREAD = "dedicated-request-";
    private static final String CLOSED_MESSAGE = "CommunityPersistenceEngine is closed";
    private static final int BURST = 8;
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long GATE_SECONDS = 30;
    private static final GateDriver DRIVER = new GateDriver();

    private final List<Database> databases = new ArrayList<>();

    @BeforeAll
    static void registerDriver() throws SQLException {
        DriverManager.registerDriver(DRIVER);
    }

    @AfterAll
    static void deregisterDriver() throws SQLException {
        DriverManager.deregisterDriver(DRIVER);
    }

    @AfterEach
    void releaseGates() {
        databases.forEach(database -> database.gate.countDown());
    }

    @Test
    @DisplayName("a burst of first requests for one key builds one pool")
    void burstBuildsOnePool() {
        Database dedicated = database("burst");
        try (CommunityPersistenceEngine engine = engine(Map.of("a", dedicated))) {
            List<Request> requests = requests(engine, dedicated("a"), BURST);
            awaitParkedInRegistry(dedicated, requests);
            dedicated.gate.countDown();

            requests.forEach(request -> assertThat(request.outcome()).isNull());
            assertThat(dedicated.builds.get()).as("pools built").isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a build blocked for one key blocks no other key, tenant pool or shared pool")
    void blockedBuildBlocksNothingElse() {
        Database slow = database("slow");
        Database other = database("other");
        other.gate.countDown();
        try (CommunityPersistenceEngine engine = engine(Map.of("slow", slow, "other", other))) {
            List<Request> blocked = requests(engine, dedicated("slow"), 2);
            awaitParkedInRegistry(slow, blocked);

            assertThat(requests(engine, dedicated("other"), 1).getFirst().outcome()).isNull();
            assertThat(requests(engine, ImmutableStorageContext.separatedSchema("t", "PUBLIC"), 1)
                    .getFirst().outcome()).isNull();
            assertThat(requests(engine, eu.exeris.kernel.spi.context.KernelProviders.storageContextOrSystem(), 1).getFirst().outcome()).isNull();
            assertThat(blocked).allMatch(request -> request.thread.isAlive());

            slow.gate.countDown();
            blocked.forEach(request -> assertThat(request.outcome()).isNull());
        }
    }

    @Test
    @DisplayName("close() returns during a build, and the pool built under it is closed")
    void closeDuringBuildLeaksNothing() throws InterruptedException {
        Database dedicated = database("closing");
        CommunityPersistenceEngine engine = engine(Map.of("a", dedicated));
        List<Request> requests = requests(engine, dedicated("a"), 2);
        awaitParkedInRegistry(dedicated, requests);

        Thread closer = Thread.ofPlatform().start(engine::close);
        closer.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(closer.isAlive()).as("close() does not wait for the build").isFalse();
        dedicated.gate.countDown();

        requests.forEach(request -> assertThat(request.outcome())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(CLOSED_MESSAGE));
        await(() -> dedicated.open.get() == 0, "every connection of the late pool is closed");
    }

    @Test
    @DisplayName("a burst against a bypassing role probes one pool, and the refusal is remembered")
    void burstAgainstBypassingRoleIsRefusedOnce() {
        Database dedicated = database("bypass");
        dedicated.bypassingPostgres.set(true);
        try (CommunityPersistenceEngine engine = engine(Map.of("a", dedicated))) {
            engine.registerInterceptor(RlsConnectionInterceptor.INSTANCE);
            List<Request> requests = requests(engine, dedicated("a"), BURST);
            awaitParkedInRegistry(dedicated, requests);
            dedicated.gate.countDown();

            requests.forEach(request -> assertRefusal(request.outcome()));
            assertRefusal(requests(engine, dedicated("a"), 1).getFirst().outcome());
            assertThat(dedicated.builds.get()).as("pools built").isEqualTo(1);
            await(() -> dedicated.open.get() == 0, "the refused pool is closed");
        }
    }

    @Test
    @DisplayName("waiting requests share a build failure, and the next request builds again")
    void failedBuildIsSharedAndNotRemembered() {
        Database dedicated = database("failing");
        dedicated.failing.set(true);
        try (CommunityPersistenceEngine engine = engine(Map.of("a", dedicated))) {
            List<Request> requests = requests(engine, dedicated("a"), BURST);
            awaitParkedInRegistry(dedicated, requests);
            dedicated.gate.countDown();

            requests.forEach(request -> assertThat(request.outcome())
                    .isInstanceOf(PersistenceProviderException.class));
            assertThat(dedicated.builds.get()).as("attempts for the burst").isEqualTo(1);

            dedicated.failing.set(false);
            assertThat(requests(engine, dedicated("a"), 1).getFirst().outcome()).isNull();
            assertThat(dedicated.builds.get()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("a dedicated pool is named after its datasource key")
    void dedicatedPoolIsNamedAfterItsKey() {
        Database dedicated = database("named");
        dedicated.gate.countDown();
        PersistenceConfig config = config(h2Url("named_shared"), Map.of("ds-eu", config(dedicated.url(), Map.of())));
        try (HikariDataSource shared = CommunityHikariSupport.buildPool(config, null)) {
            CommunityTenantPoolRegistry registry = new CommunityTenantPoolRegistry(
                    "test", config, new Object(), shared, () -> false, false);
            try {
                HikariDataSource pool = registry.resolvePoolForTenant(
                        CommunityPersistenceConstants.DEDICATED_KEY_PREFIX + "ds-eu",
                        () -> { }, () -> false, () -> 0);

                assertThat(pool.getPoolName()).isEqualTo("exeris-community-dedicated-ds-eu");
                assertThat(pool.getMinimumIdle()).isEqualTo(config.minIdleConnections());
            } finally {
                registry.close(registry.prepareShutdownPlan());
            }
        }
    }

    @Test
    @DisplayName("a failed role probe names the datasource key and nothing from the URL")
    void probeFailureCarriesNoUrl() {
        Database dedicated = database("probe_failure");
        dedicated.parameters = "?password=planted-secret";
        DRIVER.databases.put(dedicated.url(), dedicated);
        dedicated.probeFailing.set(true);
        dedicated.gate.countDown();
        try (CommunityPersistenceEngine engine = engine(Map.of("ds-eu", dedicated))) {
            engine.registerInterceptor(RlsConnectionInterceptor.INSTANCE);

            Throwable outcome = requests(engine, dedicated("ds-eu"), 1).getFirst().outcome();

            assertThat(outcome).isInstanceOfSatisfying(PersistenceProviderException.class, failure -> {
                assertThat(failure.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5001);
                assertThat(failure.rawArgs()).contains("dedicated datasource ds-eu");
            });
            for (Throwable link = outcome; link != null; link = link.getCause()) {
                assertThat(link.toString()).doesNotContain("planted-secret", "jdbc:");
                if (link instanceof ExerisKernelException kernelFailure) {
                    assertThat(Arrays.toString(kernelFailure.rawArgs())).doesNotContain("planted-secret", "jdbc:");
                }
            }
        }
    }

    private static void assertRefusal(Throwable outcome) {
        assertThat(outcome).isInstanceOfSatisfying(PersistenceProviderException.class,
                refusal -> assertThat(refusal.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5009));
    }

    private Database database(String name) {
        Database database = new Database(name + "_" + System.nanoTime());
        databases.add(database);
        DRIVER.databases.put(database.url(), database);
        return database;
    }

    private static StorageContext dedicated(String key) {
        return ImmutableStorageContext.dedicated("tenant-" + key, key);
    }

    private static CommunityPersistenceEngine engine(Map<String, Database> dedicated) {
        Map<String, PersistenceConfig> configs = new ConcurrentHashMap<>();
        dedicated.forEach((key, database) -> configs.put(key, config(database.url(), Map.of())));
        return new CommunityPersistenceEngine(config(h2Url("shared_" + System.nanoTime()), configs));
    }

    private static String h2Url(String name) {
        return "jdbc:h2:mem:community_dedicated_build_" + name + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    }

    private static PersistenceConfig config(String url, Map<String, PersistenceConfig> dedicated) {
        return new PersistenceConfig(url, "sa", "", 4, 0, 10_000L, 60_000L, 600_000L,
                false, true, false, 16, Map.of(), dedicated);
    }

    private static List<Request> requests(CommunityPersistenceEngine engine, StorageContext context, int count) {
        List<Request> requests = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            requests.add(Request.start(engine, context, i));
        }
        return requests;
    }

    /** Waits until one build is held at its connect and every request is parked behind a build. */
    private static void awaitParkedInRegistry(Database database, List<Request> requests) {
        await(() -> database.builds.get() >= 1 && requests.stream().allMatch(Request::parkedInRegistry),
                "every request is parked");
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what).isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private record Request(Thread thread, AtomicReference<Throwable> failure) {

        static Request start(CommunityPersistenceEngine engine, StorageContext context, int index) {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread thread = Thread.ofPlatform().name(REQUEST_THREAD + index).daemon().start(() -> {
                try (PersistenceConnection ignored = engine.openConnection(context)) {
                    // opening is the whole request
                } catch (RuntimeException ex) {
                    failure.set(ex);
                }
            });
            return new Request(thread, failure);
        }

        boolean parkedInRegistry() {
            Thread.State state = thread.getState();
            if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
                return false;
            }
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().startsWith(CommunityTenantPoolRegistry.class.getName())) {
                    return true;
                }
            }
            return false;
        }

        /** Joins the request and returns what it threw, or {@code null} when it got a connection. */
        Throwable outcome() {
            try {
                thread.join(TimeUnit.NANOSECONDS.toMillis(WAIT_NANOS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            assertThat(thread.isAlive()).as("request finished").isFalse();
            return failure.get();
        }
    }

    private static final class Database {
        private final String name;
        private final CountDownLatch gate = new CountDownLatch(1);
        private final AtomicInteger builds = new AtomicInteger();
        private final AtomicInteger open = new AtomicInteger();
        private final AtomicBoolean failing = new AtomicBoolean();
        private final AtomicBoolean bypassingPostgres = new AtomicBoolean();
        private final AtomicBoolean probeFailing = new AtomicBoolean();
        private String parameters = "";

        private Database(String name) {
            this.name = name;
        }

        private String url() {
            return "jdbc:exerisgate:" + name + parameters;
        }
    }

    private static final class GateDriver implements Driver {
        private final Map<String, Database> databases = new ConcurrentHashMap<>();

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            Database database = databases.get(url);
            if (database == null) {
                return null;
            }
            if (Thread.currentThread().getName().startsWith(REQUEST_THREAD)) {
                database.builds.incrementAndGet();
                try {
                    // Bounded, so a regression that makes a test wait on the build fails it instead of hanging.
                    if (!database.gate.await(GATE_SECONDS, TimeUnit.SECONDS)) {
                        throw new SQLException("the gate was never released");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("interrupted", ex);
                }
            }
            if (database.failing.get()) {
                throw new SQLException("unreachable", "08001");
            }
            Connection real = DriverManager.getConnection(h2Url(database.name), "sa", "");
            database.open.incrementAndGet();
            return counted(database, real);
        }

        private static Connection counted(Database database, Connection real) {
            AtomicBoolean closed = new AtomicBoolean();
            return proxy(Connection.class, (self, method, args) -> {
                if ("close".equals(method.getName()) && closed.compareAndSet(false, true)) {
                    database.open.decrementAndGet();
                }
                if (database.bypassingPostgres.get() || database.probeFailing.get()) {
                    if ("getMetaData".equals(method.getName())) {
                        DatabaseMetaData metaData = real.getMetaData();
                        return proxy(DatabaseMetaData.class, (m, called, values) ->
                                "getDatabaseProductName".equals(called.getName())
                                        ? "PostgreSQL" : invoke(metaData, called, values));
                    }
                    if ("prepareStatement".equals(method.getName()) && ((String) args[0]).contains("pg_roles")) {
                        if (database.probeFailing.get()) {
                            throw new SQLException("the role cannot be read");
                        }
                        return superuserStatement();
                    }
                }
                return invoke(real, method, args);
            });
        }

        private static PreparedStatement superuserStatement() {
            ResultSet rows = proxy(ResultSet.class, (self, method, args) -> switch (method.getName()) {
                case "next", "getBoolean" -> true;
                case "getString" -> "app_owner";
                default -> null;
            });
            return proxy(PreparedStatement.class, (self, method, args) ->
                    "executeQuery".equals(method.getName()) ? rows : null);
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        }

        @Override
        public boolean acceptsURL(String url) {
            return databases.containsKey(url);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }
}
