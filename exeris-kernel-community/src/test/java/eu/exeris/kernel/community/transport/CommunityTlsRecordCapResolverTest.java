/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("exeris.transport.maxTlsRecordsPerRead")
class CommunityTlsRecordCapResolverTest {

    private static final String KEY = "exeris.transport.maxTlsRecordsPerRead";

    private String previous;

    @BeforeEach
    void clear() {
        previous = System.clearProperty(KEY);
    }

    @AfterEach
    void restore() {
        if (previous == null) {
            System.clearProperty(KEY);
        } else {
            System.setProperty(KEY, previous);
        }
    }

    @Test
    @DisplayName("is 32 when it is not set")
    void defaultCap() {
        assertThat(CommunityTlsRecordCapResolver.resolve()).isEqualTo(32);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "7", "4096"})
    @DisplayName("takes a positive number")
    void positiveIsTaken(String value) {
        System.setProperty(KEY, value);

        assertThat(CommunityTlsRecordCapResolver.resolve()).isEqualTo(Integer.parseInt(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "", "many", "99999999999"})
    @DisplayName("falls back to 32, so that reading never stops")
    void unusableFallsBack(String value) {
        System.setProperty(KEY, value);

        assertThat(CommunityTlsRecordCapResolver.resolve()).isEqualTo(32);
    }
}
