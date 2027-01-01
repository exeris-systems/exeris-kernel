/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.testkit.runtime;

import eu.exeris.kernel.core.bootstrap.KernelBootstrap;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedKernelTck.BootSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** This module has no kernel provider on its classpath, so only the failing boot can be judged here. */
@DisplayName("BootedKernel: a boot that fails")
class BootedKernelTest {

    private static final String KEY = "booted.kernel.test";

    @Test
    @DisplayName("propagates the boot's failure, skips the body and restores the configuration")
    void failedBootPropagatesAndRestores() {
        AtomicBoolean ran = new AtomicBoolean();
        System.setProperty("exeris." + KEY, "outer");
        try {
            BootSpec spec = new BootSpec(Map.of(KEY, "inner"), Set.of("memory"), List.of(), false,
                    health -> ran.set(true));

            assertThatThrownBy(() -> BootedKernel.boot(spec))
                    .isInstanceOf(KernelBootstrap.BootstrapException.class)
                    .hasMessageContaining("EX-CFG-0001");

            assertThat(ran).isFalse();
            assertThat(System.getProperty("exeris." + KEY)).isEqualTo("outer");
        } finally {
            System.clearProperty("exeris." + KEY);
        }
    }
}
