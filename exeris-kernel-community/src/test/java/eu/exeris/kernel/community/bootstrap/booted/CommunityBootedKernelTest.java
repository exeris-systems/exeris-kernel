/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap.booted;

import eu.exeris.kernel.community.testkit.runtime.BootedKernel;
import eu.exeris.kernel.spi.bootstrap.BootstrapPhase;
import eu.exeris.kernel.spi.bootstrap.Subsystem;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedKernelTck.BootSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("BootedKernel over the Community providers")
class CommunityBootedKernelTest {

    private static final String BUDGET = "memory.offHeapBudgetBytes";
    private static final long BUDGET_BYTES = 64L * 1024L * 1024L;

    @Test
    @DisplayName("applies the configuration for the boot, runs the application's subsystem, stops and restores")
    void configurationAndApplicationSubsystemReachTheKernel() throws Exception {
        RecordingSubsystem application = new RecordingSubsystem();
        AtomicBoolean ran = new AtomicBoolean();

        BootedKernel.boot(spec(List.of(application), () -> {
            assertThat(KernelProviders.MEMORY_ALLOCATOR.get().stats().totalBytes()).isEqualTo(BUDGET_BYTES);
            assertThat(application.isRunning()).isTrue();
            ran.set(true);
        }));

        assertThat(ran).isTrue();
        assertThat(application.isRunning()).as("running after boot() returned").isFalse();
        assertThat(System.getProperty("exeris." + BUDGET)).isNull();
    }

    @Test
    @DisplayName("an application's subsystem belongs to its own boot only")
    void applicationSubsystemIsNotSeenByTheNextBoot() throws Exception {
        BootedKernel.boot(spec(List.of(new RecordingSubsystem()), () -> { }));

        BootedKernel.boot(spec(List.of(), () -> assertThat(KernelProviders.SUBSYSTEMS.get())
                .extracting(Subsystem::name).doesNotContain("application")));
    }

    @Test
    @DisplayName("throws the body's own failure and restores the configuration")
    void bodyFailureIsUnwrapped() {
        AssertionError failure = new AssertionError("the body failed on purpose");

        assertThatThrownBy(() -> BootedKernel.boot(spec(List.of(), () -> {
            throw failure;
        }))).isSameAs(failure);

        assertThat(System.getProperty("exeris." + BUDGET)).isNull();
    }

    @Test
    @DisplayName("a second boot waits until the first kernel has stopped")
    void bootsOfTwoThreadsDoNotOverlap() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch leave = new CountDownLatch(1);
        AtomicBoolean secondRan = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread first = start(failure, () -> {
            inside.countDown();
            assertThat(leave.await(30, TimeUnit.SECONDS)).isTrue();
        });
        assertThat(inside.await(30, TimeUnit.SECONDS)).isTrue();

        Thread second = start(failure, () -> secondRan.set(true));
        boolean overlapped = second.join(Duration.ofSeconds(1)) || secondRan.get();
        leave.countDown();

        assertThat(first.join(Duration.ofSeconds(30)) && second.join(Duration.ofSeconds(30))).isTrue();
        assertThat(failure.get()).isNull();
        assertThat(overlapped).as("the second kernel ran beside the first").isFalse();
        assertThat(secondRan).isTrue();
    }

    private static Thread start(AtomicReference<Throwable> failure, Body body) {
        return Thread.ofPlatform().uncaughtExceptionHandler((_, thrown) -> failure.set(thrown)).start(() -> {
            try {
                BootedKernel.boot(spec(List.of(), body));
            } catch (Exception bootFailure) {
                failure.set(bootFailure);
            }
        });
    }

    private static BootSpec spec(List<Subsystem> application, Body body) {
        return new BootSpec(Map.of(BUDGET, Long.toString(BUDGET_BYTES)), Set.of("memory"), application, false,
                health -> body.run());
    }

    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }

    private static final class RecordingSubsystem implements Subsystem {

        private final AtomicBoolean running = new AtomicBoolean();

        @Override
        public String name() {
            return "application";
        }

        @Override
        public List<String> dependsOn() {
            return List.of();
        }

        @Override
        public BootstrapPhase phase() {
            return BootstrapPhase.SERVICES;
        }

        @Override
        public void initialize() {
            // nothing to prepare
        }

        @Override
        public void start() {
            running.set(true);
        }

        @Override
        public void stop() {
            running.set(false);
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }
    }
}
