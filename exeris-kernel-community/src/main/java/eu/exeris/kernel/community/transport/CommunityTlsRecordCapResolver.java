/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

/**
 * Reads {@code exeris.transport.maxTlsRecordsPerRead}, the number of TLS records a carrier decrypts for
 * one connection before it turns to the next.
 */
final class CommunityTlsRecordCapResolver {

    private static final System.Logger LOG =
            System.getLogger(CommunityTlsRecordCapResolver.class.getName());

    private CommunityTlsRecordCapResolver() {
        // static-only
    }

    /**
     * The configured cap, or 32 when the property is absent, malformed or not positive.
     *
     * @return the number of records, at least 1
     */
    /* default */ static int resolve() {
        String raw = System.getProperty("exeris.transport.maxTlsRecordsPerRead", "32");
        try {
            int parsed = Integer.parseInt(raw);
            // A non-positive cap would silently disable per-readable record draining (the drain loop
            // never iterates), starving every connection on this carrier — reject it like a malformed
            // value rather than honouring the foot-gun.
            if (parsed <= 0) {
                LOG.log(System.Logger.Level.WARNING,
                        "exeris.transport.maxTlsRecordsPerRead must be positive (was \"{0}\"); using default 32", raw);
                return 32;
            }
            return parsed;
        } catch (NumberFormatException _) {
            // A malformed tuning flag must not fail class init — fall back to the documented default.
            LOG.log(System.Logger.Level.WARNING,
                    "Invalid exeris.transport.maxTlsRecordsPerRead=\"{0}\"; using default 32", raw);
            return 32;
        }
    }
}
