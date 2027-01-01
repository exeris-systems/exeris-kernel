/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("Community: the guard of numeric map keys")
class KeyGuardTest {

    private static final int MANY = 5_000_000;
    private static final Duration LIMIT = Duration.ofSeconds(10);

    @Test
    @DisplayName("an over-long key is refused by its length")
    void overLongKeyIsRefusedByItsLength() {
        String digits = "9".repeat(MANY);

        assertTimeoutPreemptively(LIMIT, () -> {
            assertThat(KeyGuard.exceedsByte(digits)).isTrue();
            assertThat(KeyGuard.loses(digits, true)).isTrue();
            assertThat(KeyGuard.loses('-' + digits, false)).isTrue();
        });
    }

    @Test
    @DisplayName("text that is no number is left to the delegate")
    void textIsLeftToTheDelegate() {
        assertThat(KeyGuard.exceedsByte("x1")).isFalse();
        assertThat(KeyGuard.loses("x1", false)).isFalse();
        assertThat(KeyGuard.loses("1.2.3", true)).isFalse();
    }

    @Test
    @DisplayName("leading zeros do not count as digits")
    void leadingZerosDoNotCount() {
        String zeros = "0".repeat(1_000);

        assertThat(KeyGuard.exceedsByte(zeros + "127")).isFalse();
        assertThat(KeyGuard.exceedsByte('-' + zeros + "128")).isFalse();
        assertThat(KeyGuard.exceedsByte(zeros + "128")).isTrue();
        assertThat(KeyGuard.loses(zeros + "16777216", true)).isFalse();
    }

    @Test
    @DisplayName("the largest float and double are held, and ten times as much is not")
    void largestValuesAreHeld() {
        String largestFloat = new BigDecimal(Float.MAX_VALUE).toPlainString();
        String largestDouble = new BigDecimal(Double.MAX_VALUE).toPlainString();

        assertThat(KeyGuard.loses(largestFloat, true)).isFalse();
        assertThat(KeyGuard.loses(largestDouble, false)).isFalse();
        assertThat(KeyGuard.loses(largestFloat + '0', true)).isTrue();
        assertThat(KeyGuard.loses(largestDouble + '0', false)).isTrue();
    }
}
