/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import eu.exeris.kernel.spi.persistence.ConnectionInterceptor;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The session-key check against a database whose two functions this test supplies. */
@DisplayName("RlsRoleCheck: the database must hold both session keys")
class RlsSessionKeyCheckTest {

    private static final Map<String, String> SETTINGS = new ConcurrentHashMap<>();

    private final JdbcDataSource database = new JdbcDataSource();

    @BeforeEach
    void emptySettings() {
        SETTINGS.clear();
        database.setURL("jdbc:h2:mem:session_keys_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
    }

    @Test
    @DisplayName("a database that returns both keys is accepted")
    void bothKeysHeld() throws SQLException {
        supply("store");

        assertThatCode(this::check).doesNotThrowAnyException();

        assertThat(SETTINGS).containsOnlyKeys(
                ConnectionInterceptor.SESSION_KEY_TENANT_ID, ConnectionInterceptor.SESSION_KEY_SHARED_SCOPE);
    }

    @Test
    @DisplayName("a database that loses one key is refused, and the cause names the setting")
    void oneKeyLost() throws SQLException {
        supply("storeTenantOnly");

        assertRefused("persistence.rlsEnabled=false");
    }

    @Test
    @DisplayName("a database without the functions is refused, and the cause names the setting")
    void functionsMissing() {
        assertRefused("persistence.rlsEnabled=false");
    }

    @Test
    @DisplayName("a database that cannot be reached is reported as such, not as one without the keys")
    void unreachable() {
        database.setURL("jdbc:h2:mem:absent_" + System.nanoTime() + ";IFEXISTS=TRUE");

        assertThatThrownBy(this::check).isInstanceOf(PersistenceProviderException.class)
                .cause().hasMessageNotContaining("persistence.rlsEnabled");
    }

    private void check() {
        RlsRoleCheck.requireSessionKeys(database, "test", database.getURL());
    }

    private void assertRefused(String causeText) {
        assertThatThrownBy(this::check)
                .isInstanceOfSatisfying(PersistenceProviderException.class,
                        failure -> assertThat(failure.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5001))
                .cause().hasMessageContaining(causeText);
    }

    private void supply(String setConfig) throws SQLException {
        String owner = Functions.class.getName();
        try (Connection connection = database.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE ALIAS set_config FOR '" + owner + "." + setConfig + "'");
            statement.execute("CREATE ALIAS current_setting FOR '" + owner + ".read'");
        }
    }

    /** The SQL functions. Public, because H2 calls them by reflection. */
    public static final class Functions {

        private Functions() {
        }

        /** Backs the SQL function {@code set_config}. */
        public static String store(String key, String value, boolean local) {
            SETTINGS.put(key, value);
            return value;
        }

        /** Backs a {@code set_config} that forgets the shared scope. */
        public static String storeTenantOnly(String key, String value, boolean local) {
            return ConnectionInterceptor.SESSION_KEY_TENANT_ID.equals(key) ? store(key, value, local) : value;
        }

        /** Backs the SQL function {@code current_setting}. */
        public static String read(String key, boolean missingOk) {
            return SETTINGS.get(key);
        }
    }
}
