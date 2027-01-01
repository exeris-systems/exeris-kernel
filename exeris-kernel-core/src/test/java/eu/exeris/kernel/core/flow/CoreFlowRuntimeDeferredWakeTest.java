/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.FlowEngineCapabilities;
import eu.exeris.kernel.spi.flow.FlowEngineConfig;
import eu.exeris.kernel.spi.flow.model.FlowContext;
import eu.exeris.kernel.spi.flow.model.FlowExecutionPlan;
import eu.exeris.kernel.spi.flow.model.FlowOutcome;
import eu.exeris.kernel.spi.flow.model.FlowState;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What this engine does with a recorded wake whose run finds no slot: it drops the wake and says so.
 *
 * <p>The TCK allows an engine to keep that wake, so the exact behaviour is pinned here.
 */
@DisplayName("CoreFlowRuntime - a recorded wake that finds no slot is dropped and reported")
class CoreFlowRuntimeDeferredWakeTest {

    private static final String DROPPED = "eu.exeris.kernel.flow.DeferredWakeFailed";
    private static final int BLOCKERS = 3;

    /** The case is a race between the saga's own re-launch and a blocker, so rounds repeat until one is lost. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("the next wake passes one park, and the event names the instance")
    void droppedWakeIsReportedAndPassesNoPark(@TempDir Path directory) throws Exception {
        List<UUID> dropped = new ArrayList<>();
        Path file = directory.resolve("dropped.jfr");

        try (Recording recording = new Recording(); CoreFlowEngine engine = startedWithOneSlot()) {
            recording.enable(DROPPED);
            recording.start();
            for (int round = 0; round < 400 && dropped.size() < 3; round++) {
                Saga saga = new Saga(engine, round);
                if (saga.losesItsSlot()) {
                    dropped.add(saga.id);
                    assertThat(saga.secondPark).as("the recorded wake is not kept").hasValue(0);
                    saga.wake();
                    assertThat(eventually(() -> saga.secondPark.get() == 1)).isTrue();
                    awaitIdle(engine);
                    assertThat(saga.post).as("one wake passes one park").hasValue(0);
                }
            }
            recording.dump(file);
        }

        assertThat(dropped).as("the race was lost at least once").isNotEmpty();
        assertThat(reported(file)).containsExactlyElementsOf(dropped);
    }

    private static List<UUID> reported(Path file) throws IOException {
        return RecordingFile.readAllEvents(file).stream()
                .filter(event -> event.getEventType().getName().equals(DROPPED))
                .sorted(Comparator.comparing(RecordedEvent::getStartTime))
                .map(event -> new UUID(event.getLong("instanceIdMost"), event.getLong("instanceIdLeast")))
                .toList();
    }

    private static CoreFlowEngine startedWithOneSlot() {
        FlowEngineConfig defaults = FlowEngineConfig.defaults("CoreFlowRuntimeDeferredWakeTest");
        CoreFlowEngine engine = new CoreFlowEngine(
                new FlowEngineConfig(
                        defaults.engineName(), 1, defaults.timeoutDurationNanos(),
                        defaults.maxSteps(), defaults.maxTransitions(), defaults.maxExecutionPlans(),
                        defaults.schedulerQueueCapacity(), defaults.partitionName(), defaults.partitionBytes(),
                        false, defaults.compensationEnabled()),
                FlowEngineCapabilities.COMMUNITY.withProvider("core-flow-runtime-deferred-wake-test"));
        engine.start();
        return engine;
    }

    private static void awaitIdle(CoreFlowEngine engine) {
        assertThat(eventually(() -> engine.stats().activeFlows() == 0)).as("the slot is free").isTrue();
    }

    private static boolean eventually(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        return condition.getAsBoolean();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean tryWake(CoreFlowEngine engine, UUID id) {
        try {
            engine.scheduler().wake(id.getMostSignificantBits(), id.getLeastSignificantBits());
            return true;
        } catch (FlowEngineException _) {
            return false;
        }
    }

    private static FlowContext context(UUID id) {
        return new HeapFlowContext(id.getMostSignificantBits(), id.getLeastSignificantBits(),
                "deferred", 0, FlowState.CREATED, 0L);
    }

    /** A saga with two parks, woken while its first step runs, and parked blockers that want its slot. */
    private static final class Saga {

        private final CoreFlowEngine engine;
        private final UUID id = UUID.randomUUID();
        private final FlowExecutionPlan plan;
        private final FlowExecutionPlan blocker;
        private final AtomicReference<Thread> firstRun = new AtomicReference<>();
        private final CountDownLatch inStep = new CountDownLatch(1);
        private final CountDownLatch leave = new CountDownLatch(1);
        private final CountDownLatch competing = new CountDownLatch(BLOCKERS);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger secondPark = new AtomicInteger();
        private final AtomicInteger post = new AtomicInteger();

        Saga(CoreFlowEngine engine, int round) {
            this.engine = engine;
            this.plan = engine.plans().compile(engine.plans().newDefinition("saga-" + round)
                    .step("await-1", _ -> {
                        firstRun.set(Thread.currentThread());
                        inStep.countDown();
                        await(leave);
                        return FlowOutcome.PARK;
                    }, null)
                    .step("await-2", _ -> {
                        secondPark.incrementAndGet();
                        return FlowOutcome.PARK;
                    }, null)
                    .step("post", _ -> {
                        post.incrementAndGet();
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build());
            this.blocker = engine.plans().compile(engine.plans().newDefinition("blocker-" + round)
                    .step("await", _ -> FlowOutcome.PARK, null)
                    .step("hold", _ -> {
                        await(release);
                        return FlowOutcome.CONTINUE;
                    }, null)
                    .build());
        }

        void wake() {
            assertThat(tryWake(engine, id)).as("the saga can be woken").isTrue();
        }

        /** Runs the race; {@code true} if a blocker took the slot before the saga's recorded wake did. */
        boolean losesItsSlot() throws InterruptedException {
            List<UUID> blockers = new ArrayList<>();
            for (int index = 0; index < BLOCKERS; index++) {
                UUID parked = UUID.randomUUID();
                awaitIdle(engine);
                engine.scheduler().schedule(blocker, context(parked));
                blockers.add(parked);
            }
            awaitIdle(engine);
            engine.scheduler().schedule(plan, context(id));
            await(inStep);
            wake();

            List<Thread> competitors = blockers.stream()
                    .map(parked -> Thread.ofPlatform().start(() -> wakeUntilAccepted(parked)))
                    .toList();
            await(competing);
            leave.countDown();
            assertThat(firstRun.get().join(Duration.ofSeconds(5))).isTrue();
            // Parked first, then the count: the other way round a run that parks in between looks lost.
            boolean lost = engine.scheduler()
                    .lookupParked(id.getMostSignificantBits(), id.getLeastSignificantBits()).isPresent()
                    && secondPark.get() == 0;
            release.countDown();
            for (Thread competitor : competitors) {
                assertThat(competitor.join(Duration.ofSeconds(10))).isTrue();
            }
            awaitIdle(engine);
            return lost;
        }

        private void wakeUntilAccepted(UUID parked) {
            boolean refused = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline && !tryWake(engine, parked)) {
                if (!refused) {
                    competing.countDown();
                    refused = true;
                }
            }
        }
    }
}
