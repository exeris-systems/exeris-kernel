/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.bootstrap.booted;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.scheduling.JobDescriptor;
import eu.exeris.kernel.spi.scheduling.JobTrigger;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.security.StorageContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The scheduling subsystem of a booted kernel (scheduling.md, Bootstrap).
 *
 * @since 1.0
 */
public abstract class AbstractBootedSchedulingTck extends AbstractBootedKernelTck {

    /** Creates the contract. */
    public AbstractBootedSchedulingTck() {
        super();
    }

    private static void submit(String name, Runnable body) {
        ScopedValue.where(KernelProviders.STORAGE_CONTEXT, (StorageContext) ImmutableStorageContext.shared("t1"))
                .run(() -> KernelProviders.JOB_SCHEDULER.get()
                        .submit(new JobDescriptor(name, new JobTrigger.OneShot(Duration.ZERO), body)));
    }

    @Test
    @DisplayName("a submitted job runs under the submitter's tenant")
    void submittedJobRuns() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        AtomicReference<Object> tenant = new AtomicReference<>();
        boot(Map.of(), Set.of("scheduling"), health -> {
            assertThat(KernelProviders.JOB_SCHEDULER_PROVIDER.isBound()).isTrue();
            assertThat(KernelProviders.JOB_SCHEDULER.isBound()).isTrue();
            submit("booted", () -> {
                tenant.set(KernelProviders.STORAGE_CONTEXT.get().isolationKey().orElse(null));
                ran.countDown();
            });
            assertThat(ran.await(10, TimeUnit.SECONDS)).isTrue();
        });
        assertThat(String.valueOf(tenant.get())).contains("t1");
    }

    @Test
    @DisplayName("stopping the kernel drains a run in flight")
    void stopDrainsInFlight() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread kernel = Thread.ofPlatform().start(() -> {
            try {
                boot(Map.of(), Set.of("scheduling"), health -> {
                    submit("in-flight", () -> {
                        started.countDown();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        finished.set(true);
                    });
                    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        assertThat(started.await(20, TimeUnit.SECONDS)).isTrue();
        kernel.join(Duration.ofSeconds(1));
        boolean stillStopping = kernel.isAlive();
        release.countDown();
        kernel.join(Duration.ofSeconds(20));
        assertThat(failure.get()).isNull();
        assertThat(stillStopping).as("boot() waits for the run").isTrue();
        assertThat(finished).isTrue();
        assertThat(kernel.isAlive()).isFalse();
    }
}
