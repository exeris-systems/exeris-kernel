/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.config;

import eu.exeris.kernel.spi.config.ConfigProvider.ConfigProviderException;
import eu.exeris.kernel.spi.config.InboundTracePolicy;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;

import java.util.Arrays;
import java.util.Locale;

/**
 * Parses the trace sampling and inbound trust keys. Neither has a compiled default to fall back to:
 * a value that cannot be taken is refused.
 */
final class CommunityTraceSettings {

    /* package */ static final String SAMPLING_RATIO_KEY = "telemetry.traceSamplingRatio";
    /* package */ static final String INBOUND_POLICY_KEY = "telemetry.inboundTracePolicy";

    private CommunityTraceSettings() {
    }

    /* package */ static double samplingRatio(String value) {
        String expected = "a number in [0.0, 1.0]";
        double ratio;
        try {
            ratio = Double.parseDouble(value.strip());
        } catch (NumberFormatException ex) {
            throw invalidValue(SAMPLING_RATIO_KEY, expected, value, ex);
        }
        if (!(ratio >= 0.0d && ratio <= 1.0d)) {
            throw invalidValue(SAMPLING_RATIO_KEY, expected, value, null);
        }
        return ratio;
    }

    /* package */ static InboundTracePolicy inboundPolicy(String value) {
        try {
            return InboundTracePolicy.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw invalidValue(INBOUND_POLICY_KEY,
                    "one of " + Arrays.toString(InboundTracePolicy.values()), value, ex);
        }
    }

    /**
     * {@code EX-CFG-1002} with the key and the value in the message. The {@code rawArgs} layout is
     * that of {@link ConfigProviderException#typeMismatch(String, String, String)}.
     */
    private static ConfigProviderException invalidValue(
            String key, String expected, String value, Throwable cause) {
        return new ConfigProviderException(
                KernelErrorCodes.EX_CFG_1002,
                "Invalid value '" + value + "' for configuration key '" + key + "': expected " + expected,
                cause,
                ConfigProviderException.typeMismatch(key, expected, value).rawArgs());
    }
}
