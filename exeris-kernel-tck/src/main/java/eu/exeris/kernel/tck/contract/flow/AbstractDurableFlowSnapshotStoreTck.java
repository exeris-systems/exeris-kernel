/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.flow;

import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.model.FlowResumableInstance;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.flow.model.FlowWakeResult;
import eu.exeris.kernel.spi.flow.model.FlowWriteResult;
import eu.exeris.kernel.spi.security.ImmutableStorageContext;
import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L2 Contract: the durable execution operations of {@link FlowSnapshotStore} (ADR-116) — for every
 * store whose {@link FlowSnapshotStore#supportsDurableExecution()} returns {@code true}.
 *
 * <p>Covers each operation's precondition, writes and result, the refused preconditions, the repeated
 * write, two claimers on one row, and the round trip of the scope, trace and time components.
 *
 * <p>The contract never waits for a lease to run out. A binding moves the store clock with
 * {@link #advanceStoreTime}, so a lease expires when a test says so.
 *
 * @since 1.0
 */
@DisplayName("L2 TCK: durable FlowSnapshotStore — lease, fence, wake and listing")
public abstract class AbstractDurableFlowSnapshotStoreTck {

    private static final String DEFINITION = "durable-saga";
    private static final Duration LEASE = Duration.ofHours(1);
    private static final Instant NOW = Instant.parse("2026-05-02T10:30:00Z");
    private static final Instant EARLIER = Instant.parse("2026-05-02T10:00:00Z");
    private static final Instant LATER = Instant.parse("2026-05-02T11:00:00Z");
    private static final int PAGE = 100;

    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private FlowSnapshotStore store;

    /**
     * Creates the contract; subclasses supply the binding.
     */
    protected AbstractDurableFlowSnapshotStoreTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Returns a fresh, empty store that supports durable execution.
     *
     * @return a store holding no rows
     */
    protected abstract FlowSnapshotStore createStore();

    /**
     * Makes {@code elapsed} pass on the store's clock, so that leases expire as if it had.
     *
     * @param target  the store under test
     * @param elapsed the time to pass
     */
    protected abstract void advanceStoreTime(FlowSnapshotStore target, Duration elapsed);

    /**
     * Writes a row as a kernel that predates ADR-116 left it: no scope, trace context, time state,
     * attempts, lease or recorded wake. A binding over a database writes only the older columns.
     *
     * @param target   the store under test
     * @param snapshot the row to write, built without the ADR-116 components
     * @implSpec The default saves the snapshot, which takes no lease.
     */
    protected void seedRowWithoutDurability(FlowSnapshotStore target, FlowSnapshot snapshot) {
        target.save(snapshot);
    }

    @BeforeEach
    void setUpStore() {
        store = createStore();
    }

    @AfterEach
    void forgetStore() {
        store = null;
    }

    // ---------------------------------------------------------------- fixtures

    private static FlowSnapshot snapshot(UUID id, FlowState state, long version) {
        return snapshot(id, state, version, Optional.empty());
    }

    private static FlowSnapshot snapshot(UUID id, FlowState state, long version, Optional<Instant> dueAt) {
        return new FlowSnapshot(
                id.getMostSignificantBits(), id.getLeastSignificantBits(), DEFINITION, 1, 1,
                Optional.of("step-1"), state, EARLIER, LATER,
                new int[] {0}, new String[] {"step-0"}, 1, new byte[] {7}, version,
                Optional.empty(), dueAt, Optional.empty(), 0, Optional.empty());
    }

    private static FlowSnapshot durable(UUID id, FlowState state, long version,
                                        ImmutableStorageContext scope) {
        return new FlowSnapshot(
                id.getMostSignificantBits(), id.getLeastSignificantBits(), DEFINITION, 1, 1,
                Optional.of("step-1"), state, EARLIER, LATER,
                new int[] {0}, new String[] {"step-0"}, 1, new byte[] {7}, version,
                Optional.of(scope), Optional.of(EARLIER), Optional.of(EARLIER), 3,
                Optional.of(new TraceContext(0x0123456789abcdefL, -2L, -3L, 0x83,
                        "vendor=a, other=b", 0L, 42L)));
    }

    private static FlowSnapshot at(FlowSnapshot from, long version) {
        return next(from, from.state(), version);
    }

    private static FlowSnapshot next(FlowSnapshot from, FlowState state, long version) {
        return new FlowSnapshot(
                from.instanceIdMost(), from.instanceIdLeast(), from.definitionName(),
                from.definitionVersion(), from.currentStep(), from.currentStepName(), state,
                from.lastUpdate(), from.timeout(), from.compensationStack(), from.compensationStepNames(),
                from.stackPointer(), from.opaqueState(), version,
                from.scope(), from.dueAt(), from.suspendedAt(), from.stepAttempts(), from.traceContext());
    }

    private Optional<FlowSnapshot> load(UUID id) {
        return store.load(id.getMostSignificantBits(), id.getLeastSignificantBits());
    }

    private Optional<FlowSnapshot> claim(UUID id, UUID claimer) {
        return store.claim(id.getMostSignificantBits(), id.getLeastSignificantBits(), claimer, LEASE, NOW);
    }

    private FlowWakeResult wake(UUID id) {
        return store.signalWake(id.getMostSignificantBits(), id.getLeastSignificantBits());
    }

    private boolean release(UUID id, UUID releaser, long version, Optional<Instant> suspendedAt) {
        return store.release(id.getMostSignificantBits(), id.getLeastSignificantBits(),
                releaser, version, suspendedAt);
    }

    /** Creates a row leased to {@link #owner} and returns it as stored. */
    private FlowSnapshot created(UUID id, FlowState state) {
        assertThat(store.create(snapshot(id, state, FlowSnapshot.SCHEMA_VERSION_INITIAL), owner, LEASE))
                .isTrue();
        return load(id).orElseThrow();
    }

    /** A parked row: created, then checkpointed as parked, which frees the lease. */
    private FlowSnapshot parked(UUID id, Optional<Instant> dueAt) {
        FlowSnapshot running = created(id, FlowState.RUNNING);
        FlowSnapshot park = snapshot(id, FlowState.PARKED, running.schemaVersion(), dueAt);
        assertThat(store.checkpoint(park, owner)).isEqualTo(FlowWriteResult.ACCEPTED);
        return load(id).orElseThrow();
    }

    private List<UUID> listed(Instant now) {
        return ids(store.listResumable(List.of(DEFINITION), now, Optional.empty(), PAGE));
    }

    private static List<UUID> ids(List<FlowResumableInstance> page) {
        return page.stream()
                .map(row -> new UUID(row.snapshot().instanceIdMost(), row.snapshot().instanceIdLeast()))
                .toList();
    }

    // ---------------------------------------------------------------- contract

    @Test
    @DisplayName("the store reports durable execution")
    void reportsDurableExecution() {
        assertThat(store.supportsDurableExecution()).isTrue();
    }

    @Nested
    @DisplayName("create")
    class Create {

        @Test
        @DisplayName("writes the row at the next version, leased to the creator")
        void createsALeasedRow() {
            UUID id = UUID.randomUUID();

            FlowSnapshot row = created(id, FlowState.RUNNING);

            assertThat(row).isEqualTo(snapshot(id, FlowState.RUNNING,
                    FlowSnapshot.SCHEMA_VERSION_INITIAL + 1));
            assertThat(claim(id, other)).as("the lease is held").isEmpty();
            assertThat(store.renew(owner, LEASE, List.of(id))).containsExactly(id);
        }

        @Test
        @DisplayName("answers exists and writes nothing when a row is there")
        void refusesASecondRow() {
            UUID id = UUID.randomUUID();
            FlowSnapshot first = created(id, FlowState.RUNNING);

            boolean second = store.create(snapshot(id, FlowState.COMPENSATING, 9L), other, LEASE);

            assertThat(second).isFalse();
            assertThat(load(id)).contains(first);
            assertThat(store.renew(other, LEASE, List.of(id))).isEmpty();
        }
    }

    @Nested
    @DisplayName("claim")
    class Claim {

        @Test
        @DisplayName("takes an expired lease and writes only the lease and the version")
        void takesAnExpiredLease() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            advanceStoreTime(store, LEASE.plusSeconds(1));

            FlowSnapshot claimed = claim(id, other).orElseThrow();

            assertThat(claimed).isEqualTo(at(row, row.schemaVersion() + 1));
            assertThat(load(id)).contains(claimed);
            assertThat(store.renew(owner, LEASE, List.of(id))).isEmpty();
            assertThat(store.renew(other, LEASE, List.of(id))).containsExactly(id);
        }

        @Test
        @DisplayName("is refused while the lease is held, and for an unknown instance")
        void refusesAHeldLease() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);

            assertThat(claim(id, other)).isEmpty();
            assertThat(claim(id, owner)).as("held is held, whoever asks").isEmpty();
            assertThat(claim(UUID.randomUUID(), other)).isEmpty();
            assertThat(load(id)).contains(row);
        }

        @Test
        @DisplayName("takes a released RUNNING, CREATED or COMPENSATING row, whatever its dueAt")
        void takesAReleasedExecutingRow() {
            for (FlowState state : List.of(FlowState.RUNNING, FlowState.CREATED, FlowState.COMPENSATING)) {
                UUID id = UUID.randomUUID();
                assertThat(store.create(snapshot(id, state, 1L, Optional.of(LATER)), owner, LEASE)).isTrue();
                assertThat(release(id, owner, 2L, Optional.empty())).isTrue();

                assertThat(claim(id, other)).as("%s", state).isPresent();
            }
        }

        @Test
        @DisplayName("is refused for a parked row with no wake and nothing due")
        void refusesAParkedRowWithNothingDue() {
            UUID noTime = UUID.randomUUID();
            UUID later = UUID.randomUUID();
            parked(noTime, Optional.empty());
            FlowSnapshot waiting = parked(later, Optional.of(LATER));

            assertThat(claim(noTime, other)).isEmpty();
            assertThat(claim(later, other)).isEmpty();
            assertThat(load(later)).contains(waiting);
        }

        @Test
        @DisplayName("takes a parked row that is due, or has a recorded wake")
        void takesADueOrWokenParkedRow() {
            UUID due = UUID.randomUUID();
            UUID woken = UUID.randomUUID();
            parked(due, Optional.of(NOW));
            parked(woken, Optional.of(LATER));
            assertThat(wake(woken)).isEqualTo(FlowWakeResult.RECORDED);

            assertThat(claim(due, other)).isPresent();
            assertThat(claim(woken, other)).isPresent();
        }

        @Test
        @DisplayName("is refused for a terminal row")
        void refusesATerminalRow() {
            for (FlowState state : List.of(FlowState.COMPLETED, FlowState.FAILED_ROLLEDBACK)) {
                UUID id = UUID.randomUUID();
                store.save(snapshot(id, state, 1L));

                assertThat(claim(id, other)).as("%s", state).isEmpty();
            }
        }

        @Test
        @DisplayName("is refused for a COMPENSATING row that was never leased")
        void refusesAStrandedRow() {
            UUID id = UUID.randomUUID();
            seedRowWithoutDurability(store, snapshot(id, FlowState.COMPENSATING, 1L));

            assertThat(claim(id, other)).isEmpty();
            assertThat(store.listResumable(List.of(DEFINITION), NOW, Optional.empty(), PAGE))
                    .singleElement()
                    .satisfies(row -> assertThat(row.stranded()).isTrue());
        }

        @Test
        @Timeout(value = 60, unit = TimeUnit.SECONDS)
        @DisplayName("gives one row to exactly one of two concurrent claimers")
        void exactlyOneClaimerWins() throws InterruptedException {
            for (int round = 0; round < 25; round++) {
                UUID id = UUID.randomUUID();
                seedRowWithoutDurability(store, snapshot(id, FlowState.RUNNING, 1L));
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger wins = new AtomicInteger();
                AtomicInteger finished = new AtomicInteger();
                List<Thread> claimers = new ArrayList<>();
                for (UUID claimer : List.of(owner, other)) {
                    claimers.add(Thread.ofVirtual().start(() -> {
                        try {
                            start.await();
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (claim(id, claimer).isPresent()) {
                            wins.incrementAndGet();
                        }
                        finished.incrementAndGet();
                    }));
                }
                start.countDown();
                for (Thread claimer : claimers) {
                    claimer.join();
                }

                assertThat(finished.get()).as("round %d: both claims returned", round).isEqualTo(2);
                assertThat(wins.get()).as("round %d", round).isEqualTo(1);
                assertThat(load(id).orElseThrow().schemaVersion()).isEqualTo(3L);
            }
        }
    }

    @Nested
    @DisplayName("checkpoint")
    class Checkpoint {

        @Test
        @DisplayName("writes every snapshot column at the next version and keeps the lease of a RUNNING row")
        void writesAndKeepsTheLease() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            FlowSnapshot write = durable(id, FlowState.RUNNING, row.schemaVersion(),
                    ImmutableStorageContext.shared("tenant-a"));

            assertThat(store.checkpoint(write, owner)).isEqualTo(FlowWriteResult.ACCEPTED);

            assertThat(load(id)).contains(at(write, row.schemaVersion() + 1));
            assertThat(claim(id, other)).isEmpty();
            assertThat(store.renew(owner, LEASE, List.of(id))).containsExactly(id);
        }

        @Test
        @DisplayName("frees the lease on a PARKED or terminal state")
        void freesTheLease() {
            for (FlowState state : List.of(FlowState.PARKED, FlowState.COMPLETED, FlowState.FAILED_ROLLEDBACK)) {
                UUID id = UUID.randomUUID();
                FlowSnapshot row = created(id, FlowState.RUNNING);

                assertThat(store.checkpoint(next(row, state, row.schemaVersion()), owner))
                        .isEqualTo(FlowWriteResult.ACCEPTED);

                assertThat(store.renew(owner, LEASE, List.of(id))).as("%s", state).isEmpty();
            }
        }

        @Test
        @DisplayName("is refused for another owner, a stale version and an unknown instance")
        void refusesAStaleWriter() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);

            assertThat(store.checkpoint(next(row, FlowState.COMPLETED, row.schemaVersion()), other))
                    .isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(store.checkpoint(next(row, FlowState.COMPLETED, row.schemaVersion() + 5), owner))
                    .isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(store.checkpoint(snapshot(UUID.randomUUID(), FlowState.RUNNING, 1L), owner))
                    .isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(load(id)).contains(row);
        }

        @Test
        @DisplayName("is refused once another engine has claimed the row")
        void refusesTheOwnerThatLostItsLease() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            advanceStoreTime(store, LEASE.plusSeconds(1));
            FlowSnapshot claimed = claim(id, other).orElseThrow();

            assertThat(store.checkpoint(next(row, FlowState.PARKED, row.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(load(id)).contains(claimed);
        }

        @Test
        @DisplayName("answers wake pending for a park, writes nothing, and preserves the wake otherwise")
        void aRecordedWakeStopsAPark() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            assertThat(wake(id)).isEqualTo(FlowWakeResult.RECORDED);

            assertThat(store.checkpoint(next(row, FlowState.PARKED, row.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.WAKE_PENDING);
            assertThat(load(id)).contains(row);

            assertThat(store.checkpoint(row, owner)).isEqualTo(FlowWriteResult.ACCEPTED);
            FlowSnapshot stepped = load(id).orElseThrow();
            assertThat(store.checkpoint(next(stepped, FlowState.PARKED, stepped.schemaVersion()), owner))
                    .as("a step checkpoint does not consume the wake")
                    .isEqualTo(FlowWriteResult.WAKE_PENDING);
        }

        @Test
        @DisplayName("accepts a repeated write and writes nothing")
        void acceptsARepeatedWrite() {
            for (FlowState state : List.of(FlowState.RUNNING, FlowState.PARKED, FlowState.COMPLETED)) {
                UUID id = UUID.randomUUID();
                FlowSnapshot row = created(id, FlowState.RUNNING);
                FlowSnapshot write = next(row, state, row.schemaVersion());
                assertThat(store.checkpoint(write, owner)).isEqualTo(FlowWriteResult.ACCEPTED);
                FlowSnapshot written = load(id).orElseThrow();

                assertThat(store.checkpoint(write, owner)).as("%s", state).isEqualTo(FlowWriteResult.ACCEPTED);

                assertThat(load(id)).contains(written);
                assertThat(store.checkpoint(next(row, FlowState.FAILED_ROLLEDBACK, row.schemaVersion()), owner))
                        .as("a different write at the same version")
                        .isEqualTo(FlowWriteResult.CONFLICT);
            }
        }

        @Test
        @DisplayName("accepts a repeated park after a wake was recorded on the parked row")
        void acceptsARepeatedParkAfterAWake() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            FlowSnapshot park = next(row, FlowState.PARKED, row.schemaVersion());
            assertThat(store.checkpoint(park, owner)).isEqualTo(FlowWriteResult.ACCEPTED);
            assertThat(wake(id)).isEqualTo(FlowWakeResult.RECORDED);

            assertThat(store.checkpoint(park, owner)).isEqualTo(FlowWriteResult.ACCEPTED);
        }
    }

    @Nested
    @DisplayName("resume")
    class Resume {

        private FlowSnapshot claimedPark(UUID id) {
            parked(id, Optional.of(NOW));
            return claim(id, owner).orElseThrow();
        }

        @Test
        @DisplayName("moves a claimed PARKED row on and consumes the wake")
        void resumesAParkedRow() {
            UUID id = UUID.randomUUID();
            parked(id, Optional.empty());
            assertThat(wake(id)).isEqualTo(FlowWakeResult.RECORDED);
            assertThat(wake(id)).isEqualTo(FlowWakeResult.RECORDED);
            FlowSnapshot claimed = claim(id, owner).orElseThrow();
            FlowSnapshot run = next(claimed, FlowState.RUNNING, claimed.schemaVersion());

            assertThat(store.resume(run, owner)).isEqualTo(FlowWriteResult.ACCEPTED);

            FlowSnapshot resumed = load(id).orElseThrow();
            assertThat(resumed).isEqualTo(at(run, claimed.schemaVersion() + 1));
            assertThat(store.renew(owner, LEASE, List.of(id))).containsExactly(id);
            assertThat(store.checkpoint(next(resumed, FlowState.PARKED, resumed.schemaVersion()), owner))
                    .as("two wakes before one resume are consumed together")
                    .isEqualTo(FlowWriteResult.ACCEPTED);
        }

        @Test
        @DisplayName("consumes a wake that met a RUNNING row")
        void resumesARunningRowWithAWake() {
            for (FlowState state : List.of(FlowState.RUNNING, FlowState.CREATED)) {
                UUID id = UUID.randomUUID();
                FlowSnapshot row = created(id, state);
                wake(id);

                assertThat(store.resume(next(row, FlowState.RUNNING, row.schemaVersion()), owner))
                        .as("%s", state)
                        .isEqualTo(FlowWriteResult.ACCEPTED);
                FlowSnapshot resumed = load(id).orElseThrow();
                assertThat(store.checkpoint(next(resumed, FlowState.PARKED, resumed.schemaVersion()), owner))
                        .isEqualTo(FlowWriteResult.ACCEPTED);
            }
        }

        @Test
        @DisplayName("frees the lease when the resumed flow is completed")
        void completesAParkedRow() {
            UUID id = UUID.randomUUID();
            FlowSnapshot claimed = claimedPark(id);

            assertThat(store.resume(next(claimed, FlowState.COMPLETED, claimed.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.ACCEPTED);

            assertThat(load(id).orElseThrow().state()).isEqualTo(FlowState.COMPLETED);
            assertThat(store.renew(owner, LEASE, List.of(id))).isEmpty();
        }

        @Test
        @DisplayName("is refused for a RUNNING row with no wake, another owner or a stale version")
        void refusesWhenThePreconditionFails() {
            UUID running = UUID.randomUUID();
            FlowSnapshot row = created(running, FlowState.RUNNING);
            assertThat(store.resume(row, owner)).isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(load(running)).contains(row);

            UUID id = UUID.randomUUID();
            FlowSnapshot claimed = claimedPark(id);
            FlowSnapshot run = next(claimed, FlowState.RUNNING, claimed.schemaVersion());
            assertThat(store.resume(run, other)).isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(store.resume(at(run, claimed.schemaVersion() + 3), owner))
                    .isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(store.resume(snapshot(UUID.randomUUID(), FlowState.RUNNING, 1L), owner))
                    .isEqualTo(FlowWriteResult.CONFLICT);
            assertThat(load(id)).contains(claimed);
        }

        @Test
        @DisplayName("is refused for a COMPENSATING row with a recorded wake, which stays recorded")
        void refusesACompensatingRowWithAWake() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            assertThat(wake(id)).isEqualTo(FlowWakeResult.RECORDED);
            assertThat(store.checkpoint(next(row, FlowState.COMPENSATING, row.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.ACCEPTED);
            FlowSnapshot compensating = load(id).orElseThrow();

            assertThat(store.resume(next(compensating, FlowState.RUNNING, compensating.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.CONFLICT);

            assertThat(load(id)).contains(compensating);
            // A park is the one write that shows a recorded wake, and it writes nothing when it does.
            assertThat(store.checkpoint(
                    next(compensating, FlowState.PARKED, compensating.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.WAKE_PENDING);
        }

        @Test
        @DisplayName("takes only a RUNNING or COMPLETED snapshot")
        void refusesOtherStates() {
            UUID id = UUID.randomUUID();
            FlowSnapshot claimed = claimedPark(id);

            assertThatThrownBy(() -> store.resume(claimed, owner))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("accepts a repeated write and writes nothing")
        void acceptsARepeatedResume() {
            for (FlowState state : List.of(FlowState.RUNNING, FlowState.COMPLETED)) {
                UUID id = UUID.randomUUID();
                FlowSnapshot claimed = claimedPark(id);
                FlowSnapshot write = next(claimed, state, claimed.schemaVersion());
                assertThat(store.resume(write, owner)).isEqualTo(FlowWriteResult.ACCEPTED);
                FlowSnapshot written = load(id).orElseThrow();

                assertThat(store.resume(write, owner)).as("%s", state).isEqualTo(FlowWriteResult.ACCEPTED);
                assertThat(load(id)).contains(written);
            }
        }
    }

    @Nested
    @DisplayName("release")
    class Release {

        @Test
        @DisplayName("frees the lease, records suspendedAt on an executing row and advances the version")
        void releasesAndSuspends() {
            for (FlowState state : List.of(FlowState.RUNNING, FlowState.CREATED, FlowState.COMPENSATING)) {
                UUID id = UUID.randomUUID();
                FlowSnapshot row = created(id, state);

                assertThat(release(id, owner, row.schemaVersion(), Optional.of(NOW))).isTrue();

                FlowSnapshot released = load(id).orElseThrow();
                assertThat(released.suspendedAt()).as("%s", state).contains(NOW);
                assertThat(released.schemaVersion()).isEqualTo(row.schemaVersion() + 1);
                assertThat(released.state()).isEqualTo(state);
                assertThat(claim(id, other)).as("free, and not stranded").isPresent();
            }
        }

        @Test
        @DisplayName("keeps an earlier suspendedAt, and records none on a parked row or without a value")
        void doesNotOverwriteSuspendedAt() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            release(id, owner, row.schemaVersion(), Optional.of(EARLIER));
            FlowSnapshot claimed = claim(id, owner).orElseThrow();
            release(id, owner, claimed.schemaVersion(), Optional.of(LATER));
            assertThat(load(id).orElseThrow().suspendedAt()).contains(EARLIER);

            UUID parkedId = UUID.randomUUID();
            parked(parkedId, Optional.of(NOW));
            FlowSnapshot park = claim(parkedId, owner).orElseThrow();
            assertThat(release(parkedId, owner, park.schemaVersion(), Optional.of(NOW))).isTrue();
            assertThat(load(parkedId).orElseThrow().suspendedAt()).isEmpty();

            UUID plain = UUID.randomUUID();
            FlowSnapshot third = created(plain, FlowState.RUNNING);
            assertThat(release(plain, owner, third.schemaVersion(), Optional.empty())).isTrue();
            assertThat(load(plain)).contains(at(third, third.schemaVersion() + 1));
        }

        @Test
        @DisplayName("is refused for another owner, a stale version and a second time")
        void refusesWhenThePreconditionFails() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);

            assertThat(release(id, other, row.schemaVersion(), Optional.of(NOW))).isFalse();
            assertThat(release(id, owner, row.schemaVersion() + 1, Optional.of(NOW))).isFalse();
            assertThat(release(UUID.randomUUID(), owner, 1L, Optional.empty())).isFalse();
            assertThat(load(id)).contains(row);

            assertThat(release(id, owner, row.schemaVersion(), Optional.empty())).isTrue();
            assertThat(release(id, owner, row.schemaVersion(), Optional.empty())).isFalse();
        }
    }

    @Nested
    @DisplayName("renew")
    class Renew {

        @Test
        @DisplayName("extends the leases the caller owns, without advancing the version")
        void extendsOwnedLeases() {
            UUID mine = UUID.randomUUID();
            UUID theirs = UUID.randomUUID();
            FlowSnapshot row = created(mine, FlowState.RUNNING);
            assertThat(store.create(snapshot(theirs, FlowState.RUNNING, 1L), other, LEASE)).isTrue();
            advanceStoreTime(store, LEASE.minusMinutes(1));

            Set<UUID> renewed = store.renew(owner, LEASE, List.of(mine, theirs, UUID.randomUUID()));

            assertThat(renewed).containsExactly(mine);
            assertThat(load(mine)).contains(row);
            advanceStoreTime(store, Duration.ofMinutes(2));
            assertThat(claim(mine, other)).as("renewed, so still held").isEmpty();
            assertThat(claim(theirs, owner)).as("not renewed, so expired").isPresent();
        }

        @Test
        @DisplayName("renews an expired lease nobody has taken, and nothing for no ids")
        void renewsAnExpiredOwnedLease() {
            UUID id = UUID.randomUUID();
            created(id, FlowState.RUNNING);
            advanceStoreTime(store, LEASE.plusSeconds(1));

            assertThat(store.renew(owner, LEASE, List.of(id))).containsExactly(id);
            assertThat(store.renew(owner, LEASE, List.of())).isEmpty();
            assertThat(claim(id, other)).isEmpty();
        }
    }

    @Nested
    @DisplayName("signalWake")
    class SignalWake {

        @Test
        @DisplayName("records on a RUNNING, CREATED or PARKED row whoever holds it, keeping the version")
        void recordsOnALiveRow() {
            for (FlowState state : List.of(FlowState.RUNNING, FlowState.CREATED, FlowState.PARKED)) {
                UUID id = UUID.randomUUID();
                FlowSnapshot row = created(id, state);

                assertThat(wake(id)).as("%s", state).isEqualTo(FlowWakeResult.RECORDED);
                assertThat(load(id)).contains(row);
            }
        }

        @Test
        @DisplayName("answers finished for a terminal row, refused for no row or a COMPENSATING one")
        void refusesOtherRows() {
            UUID completed = UUID.randomUUID();
            UUID failed = UUID.randomUUID();
            UUID compensating = UUID.randomUUID();
            store.save(snapshot(completed, FlowState.COMPLETED, 1L));
            store.save(snapshot(failed, FlowState.FAILED_ROLLEDBACK, 1L));
            FlowSnapshot unwinding = created(compensating, FlowState.COMPENSATING);

            assertThat(wake(completed)).isEqualTo(FlowWakeResult.FINISHED);
            assertThat(wake(failed)).isEqualTo(FlowWakeResult.FINISHED);
            assertThat(wake(compensating)).isEqualTo(FlowWakeResult.REFUSED);
            assertThat(wake(UUID.randomUUID())).isEqualTo(FlowWakeResult.REFUSED);
            assertThat(load(compensating)).contains(unwinding);
        }
    }

    @Nested
    @DisplayName("listResumable")
    class ListResumable {

        @Test
        @DisplayName("lists unowned rows that are due, of the named definitions only")
        void listsDueUnownedRows() {
            UUID running = UUID.randomUUID();
            UUID backingOff = UUID.randomUUID();
            UUID due = UUID.randomUUID();
            UUID woken = UUID.randomUUID();
            UUID waiting = UUID.randomUUID();
            UUID held = UUID.randomUUID();
            UUID done = UUID.randomUUID();
            seedRowWithoutDurability(store, snapshot(running, FlowState.RUNNING, 1L));
            store.save(snapshot(backingOff, FlowState.RUNNING, 1L, Optional.of(LATER)));
            parked(due, Optional.of(NOW));
            parked(woken, Optional.empty());
            wake(woken);
            parked(waiting, Optional.of(LATER));
            created(held, FlowState.RUNNING);
            store.save(snapshot(done, FlowState.COMPLETED, 1L));

            assertThat(listed(NOW)).containsExactlyInAnyOrder(running, due, woken);
            assertThat(listed(LATER)).containsExactlyInAnyOrder(running, backingOff, due, woken, waiting);
            assertThat(store.listResumable(List.of("another"), LATER, Optional.empty(), PAGE)).isEmpty();
            assertThat(store.listResumable(List.of(), LATER, Optional.empty(), PAGE)).isEmpty();
            advanceStoreTime(store, LEASE.plusSeconds(1));
            assertThat(listed(NOW)).contains(held);
        }

        @Test
        @DisplayName("pages in signed key order, after the given key, at most limit rows")
        void pagesInKeyOrder() {
            List<UUID> inOrder = List.of(
                    new UUID(-1L, 5L), new UUID(0L, -1L), new UUID(0L, 1L), new UUID(1L, Long.MIN_VALUE),
                    new UUID(1L, 0L));
            for (int i = inOrder.size() - 1; i >= 0; i--) {
                seedRowWithoutDurability(store, snapshot(inOrder.get(i), FlowState.RUNNING, 1L));
            }

            List<UUID> seen = new ArrayList<>();
            Optional<UUID> after = Optional.empty();
            List<UUID> page = ids(store.listResumable(List.of(DEFINITION), NOW, after, 2));
            while (!page.isEmpty()) {
                assertThat(page).hasSizeLessThanOrEqualTo(2);
                seen.addAll(page);
                after = Optional.of(page.getLast());
                page = ids(store.listResumable(List.of(DEFINITION), NOW, after, 2));
            }

            assertThat(seen).containsExactlyElementsOf(inOrder);
        }

        @Test
        @DisplayName("flags only a never-leased COMPENSATING row as stranded")
        void flagsStrandedRows() {
            UUID stranded = UUID.randomUUID();
            UUID interrupted = UUID.randomUUID();
            seedRowWithoutDurability(store, snapshot(stranded, FlowState.COMPENSATING, 1L));
            FlowSnapshot row = created(interrupted, FlowState.COMPENSATING);
            release(interrupted, owner, row.schemaVersion(), Optional.empty());

            assertThat(store.listResumable(List.of(DEFINITION), NOW, Optional.empty(), PAGE))
                    .extracting(listedRow -> listedRow.snapshot().instanceIdMost(), FlowResumableInstance::stranded)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple(stranded.getMostSignificantBits(), true),
                            org.assertj.core.groups.Tuple.tuple(interrupted.getMostSignificantBits(), false));
        }
    }

    @Nested
    @DisplayName("save and delete")
    class SaveAndDelete {

        @Test
        @DisplayName("save writes the columns and never the lease or the recorded wake")
        void saveLeavesLeaseAndWake() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);
            wake(id);

            store.save(row);

            FlowSnapshot saved = load(id).orElseThrow();
            assertThat(saved).isEqualTo(at(row, row.schemaVersion() + 1));
            assertThat(claim(id, other)).isEmpty();
            assertThat(store.checkpoint(next(saved, FlowState.PARKED, saved.schemaVersion()), owner))
                    .isEqualTo(FlowWriteResult.WAKE_PENDING);
        }

        @Test
        @DisplayName("save is refused at a stale version")
        void saveIsFenced() {
            UUID id = UUID.randomUUID();
            FlowSnapshot row = created(id, FlowState.RUNNING);

            assertThatThrownBy(() -> store.save(snapshot(id, FlowState.PARKED, 1L)))
                    .isInstanceOf(FlowEngineException.class);
            assertThat(load(id)).contains(row);
        }

        @Test
        @DisplayName("delete removes a leased row")
        void deleteRemovesTheRow() {
            UUID id = UUID.randomUUID();
            created(id, FlowState.RUNNING);

            store.delete(id.getMostSignificantBits(), id.getLeastSignificantBits());

            assertThat(load(id)).isEmpty();
            assertThat(store.renew(owner, LEASE, List.of(id))).isEmpty();
        }
    }

    @Nested
    @DisplayName("round trip of the ADR-116 components")
    class RoundTrip {

        private final List<ImmutableStorageContext> scopes = List.of(
                ImmutableStorageContext.shared("tenant-a", Map.of("dropped", "yes")),
                ImmutableStorageContext.shared("tenant-b").withSharedScope("partition-1"),
                ImmutableStorageContext.separatedSchema("tenant-c", "schema_c"),
                ImmutableStorageContext.dedicated("tenant-d", "datasource-d"));

        @Test
        @DisplayName("scope, trace, times and attempts survive create, load, claim, listing and save")
        void componentsSurvive() {
            for (ImmutableStorageContext scope : scopes) {
                UUID id = UUID.randomUUID();
                FlowSnapshot original = durable(id, FlowState.RUNNING, 1L, scope);
                assertThat(store.create(original, owner, LEASE)).isTrue();

                assertThat(load(id)).contains(at(original, 2L));
                assertThat(release(id, owner, 2L, Optional.empty())).isTrue();
                assertThat(store.listResumable(List.of(DEFINITION), NOW, Optional.empty(), PAGE))
                        .extracting(FlowResumableInstance::snapshot)
                        .contains(at(original, 3L));
                assertThat(claim(id, other)).contains(at(original, 4L));

                store.save(at(original, 4L));
                assertThat(load(id)).contains(at(original, 5L));
                store.delete(id.getMostSignificantBits(), id.getLeastSignificantBits());
            }
        }

        @Test
        @DisplayName("a row written without them loads with the empty values")
        void rowsWithoutDurabilityLoadEmpty() {
            UUID id = UUID.randomUUID();
            seedRowWithoutDurability(store, snapshot(id, FlowState.PARKED, 1L));

            FlowSnapshot row = load(id).orElseThrow();

            assertThat(row.scope()).isEmpty();
            assertThat(row.dueAt()).isEmpty();
            assertThat(row.suspendedAt()).isEmpty();
            assertThat(row.stepAttempts()).isZero();
            assertThat(row.traceContext()).isEmpty();
            assertThat(claim(id, other)).as("parked, nothing due").isEmpty();
            assertThat(wake(id)).isEqualTo(FlowWakeResult.RECORDED);
            assertThat(claim(id, other)).as("a row with no lease counts as free").isPresent();
        }
    }
}
