/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import com.zaxxer.hikari.HikariDataSource;
import eu.exeris.kernel.spi.persistence.PersistenceConfig;
import org.h2.tools.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A dedicated datasource whose server accepts TCP and says nothing, reached through the real
 * PostgreSQL driver. Once told to answer, the same address forwards to H2's PostgreSQL protocol
 * server.
 */
@DisplayName("Community persistence — a dedicated datasource that accepts and stays silent")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CommunityDedicatedPoolSilentServerTest {

    private static final long RELEASE_MILLIS = TimeUnit.SECONDS.toMillis(8);

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final AtomicBoolean answering = new AtomicBoolean();
    private ServerSocket front;
    private Server backend;

    @BeforeEach
    void startServers() throws IOException, SQLException {
        backend = Server.createPgServer("-pgPort", "0", "-ifNotExists").start();
        front = new ServerSocket(0, 100, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().start(this::accept);
    }

    @AfterEach
    void stopServers() throws IOException {
        front.close();
        for (Socket socket : sockets) {
            socket.close();
        }
        backend.stop();
    }

    @Test
    @DisplayName("the default login limit releases every request, and a later one builds once the server answers")
    void silentServerReleasesEveryRequestAndIsRetried() throws Exception {
        try (Registry registry = registry(url(""), Map.of(), 1)) {
            List<Attempt> attempts = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                attempts.add(registry.attempt());
            }

            List<Throwable> failures = attempts.stream().map(Attempt::failure).toList();
            assertThat(failures).doesNotContainNull();

            answering.set(true);
            Attempt later = registry.attempt();
            assertThat(later.failure()).isNull();
            try (Connection connection = later.pool.get().getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT 1")) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    @Test
    @DisplayName("a loginTimeout in the URL wins over the default")
    void urlLoginTimeoutWins() {
        try (Registry registry = registry(url("?loginTimeout=1"), Map.of(), 40)) {
            assertThat(registry.attempt().failure()).isNotNull();
        }
    }

    @Test
    @DisplayName("a configured loginTimeout property wins over the default")
    void configuredLoginTimeoutWins() {
        try (Registry registry = registry(url(""), Map.of("loginTimeout", "1"), 40)) {
            assertThat(registry.attempt().failure()).isNotNull();
        }
    }

    private String url(String query) {
        return "jdbc:postgresql://127.0.0.1:" + front.getLocalPort() + "/mem:silent" + query;
    }

    private static Registry registry(String url, Map<String, String> properties, int loginTimeoutSeconds) {
        PersistenceConfig dedicated = new PersistenceConfig(url, "sa", "sa", 2, 0, 5_000L, 60_000L, 600_000L,
                false, false, false, 16, properties);
        PersistenceConfig main = new PersistenceConfig("jdbc:h2:mem:silent_shared_" + System.nanoTime(),
                "sa", "", 2, 0, 5_000L, 60_000L, 600_000L, false, false, false, 16, Map.of(),
                Map.of("ds", dedicated));
        HikariDataSource shared = CommunityHikariSupport.buildPool(main, null);
        return new Registry(shared, new CommunityTenantPoolRegistry("test", main, new Object(), shared,
                () -> false, false,
                new CommunityTenantPoolRegistry.DedicatedLimits(loginTimeoutSeconds, Duration.ofSeconds(3))));
    }

    private void accept() {
        try {
            while (true) {
                Socket client = front.accept();
                sockets.add(client);
                if (answering.get()) {
                    Socket server = new Socket(InetAddress.getLoopbackAddress(), backend.getPort());
                    sockets.add(server);
                    pipe(client, server);
                    pipe(server, client);
                }
            }
        } catch (IOException _) {
            // the test closed the listener
        }
    }

    private static void pipe(Socket from, Socket to) throws IOException {
        InputStream in = from.getInputStream();
        OutputStream out = to.getOutputStream();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                byte[] buffer = new byte[8_192];
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    out.write(acceptableToH2(buffer, read));
                }
            } catch (IOException _) {
                // either side closed
            }
        });
    }

    /**
     * H2 reports an old server version, so the driver opens with {@code SET extra_float_digits},
     * which H2 does not parse. It is swapped for a statement of the same length that H2 accepts, so
     * the message framing around it stays valid; every other byte passes unchanged.
     */
    private static byte[] acceptableToH2(byte[] buffer, int length) {
        String bytes = new String(buffer, 0, length, StandardCharsets.ISO_8859_1);
        return bytes.replace("SET extra_float_digits = 2", "SET AUTOCOMMIT TRUE       ")
                .getBytes(StandardCharsets.ISO_8859_1);
    }

    private record Registry(HikariDataSource shared, CommunityTenantPoolRegistry pools) implements AutoCloseable {

        Attempt attempt() {
            AtomicReference<HikariDataSource> pool = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread thread = Thread.ofPlatform().daemon().start(() -> {
                try {
                    pool.set(pools.resolvePoolForTenant(
                            CommunityPersistenceConstants.DEDICATED_KEY_PREFIX + "ds",
                            () -> { }, () -> false, () -> 0));
                } catch (RuntimeException ex) {
                    failure.set(ex);
                }
            });
            return new Attempt(thread, pool, failure);
        }

        @Override
        public void close() {
            pools.close(pools.prepareShutdownPlan());
            shared.close();
        }
    }

    private record Attempt(Thread thread, AtomicReference<HikariDataSource> pool,
                           AtomicReference<Throwable> thrown) {

        /** Joins the request and returns what it threw, or {@code null} when it got a pool. */
        Throwable failure() {
            try {
                thread.join(RELEASE_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            assertThat(thread.isAlive()).as("request released").isFalse();
            return thrown.get();
        }
    }
}
