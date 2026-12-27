/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.config;

import eu.exeris.kernel.spi.config.ConfigProvider.TelemetrySettings;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TelemetrySettingsTest {

    @Test
    void refusalsAndBridgeDefaults() {
        for (double refused : new double[] {
                -0.001d, 1.001d, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            assertThatThrownBy(() -> settings(refused, InboundTracePolicy.CONTINUE))
                    .as("ratio %s", refused)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("traceSamplingRatio");
        }
        assertThatThrownBy(() -> settings(0.5d, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("inboundTracePolicy");

        assertThat(settings(0.0d, InboundTracePolicy.RESTART).traceSamplingRatio()).isZero();
        assertThat(settings(1.0d, InboundTracePolicy.TRUSTED).traceSamplingRatio()).isEqualTo(1.0d);

        assertThat(new TelemetrySettings(false, false, true, "node", "eu"))
                .isEqualTo(new TelemetrySettings(false, false, true, "node", "eu",
                        1.0d, InboundTracePolicy.CONTINUE));
    }

    @Test
    void defaultsSampleEveryTraceAndContinueTheInboundOne() {
        assertThat(TelemetrySettings.defaults())
                .isEqualTo(new TelemetrySettings(true, true, false, "local", "default",
                        1.0d, InboundTracePolicy.CONTINUE));
    }

    private static TelemetrySettings settings(double ratio, InboundTracePolicy policy) {
        return new TelemetrySettings(true, true, false, "local", "default", ratio, policy);
    }
}
