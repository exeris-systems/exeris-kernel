/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.syscall;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The error captured by the first failed socket call of a JVM is the call's own. Linking and class
 * initialisation run on a first use and overwrite errno, so the case runs in a fresh child JVM where
 * nothing has happened before the first failure.
 */
@DisplayName("SyscallCallState: the first failed socket call of a JVM captures its own error")
class SyscallErrnoFreshJvmTest {

    @Test
    @DisplayName("a send that fails first in a fresh JVM captures its own error")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void firstFailedSendCapturesItsOwnError() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        ProcessBuilder builder = new ProcessBuilder(
                java.toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"),
                SyscallErrnoFreshJvmProbe.class.getName());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            String output = new String(process.getInputStream().readAllBytes());
            assertThat(process.waitFor()).as("child output: " + output).isZero();
        } finally {
            process.destroyForcibly();
        }
    }
}
