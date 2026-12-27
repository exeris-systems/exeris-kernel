/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence.jdbc;

import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Tells whether PostgreSQL has aborted the transaction a connection is in.
 *
 * <p>A failed statement aborts the transaction, and PostgreSQL answers the {@code COMMIT} that follows
 * with a rollback and no error, which the driver does not report. The driver tracks the state from the
 * server's replies, so asking it costs no round trip.
 *
 * <p><b>Allocation:</b> none.
 */
final class PostgresTransactionState {

    /** The driver is an optional dependency, so its types are touched only where it is present. */
    private static final boolean DRIVER_PRESENT = driverPresent();

    private PostgresTransactionState() {
    }

    /**
     * Whether the transaction can only be rolled back.
     *
     * @param conn the JDBC connection, pooled or not
     * @return {@code false} also where the connection is not one of the PostgreSQL driver
     * @throws SQLException if the pool refuses to unwrap the connection
     */
    /* default */ static boolean isAborted(Connection conn) throws SQLException {
        return DRIVER_PRESENT && Driver.isAborted(conn);
    }

    private static boolean driverPresent() {
        try {
            Class.forName("org.postgresql.core.BaseConnection");
            return true;
        } catch (ClassNotFoundException _) {
            return false;
        }
    }

    /** Holds every reference to a driver type, so that it is linked only when the driver is present. */
    private static final class Driver {

        // LawOfDemeter: the state is the driver's own, and unwrapping is JDBC's way to reach the driver.
        @SuppressWarnings("PMD.LawOfDemeter")
        private static boolean isAborted(Connection conn) throws SQLException {
            return conn.isWrapperFor(BaseConnection.class)
                    && conn.unwrap(BaseConnection.class).getTransactionState() == TransactionState.FAILED;
        }
    }
}
