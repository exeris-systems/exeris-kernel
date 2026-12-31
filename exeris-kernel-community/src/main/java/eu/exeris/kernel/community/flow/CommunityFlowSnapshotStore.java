/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.flow;

import eu.exeris.kernel.spi.exceptions.flow.FlowEngineException;
import eu.exeris.kernel.spi.flow.model.FlowResumableInstance;
import eu.exeris.kernel.spi.flow.model.FlowSnapshot;
import eu.exeris.kernel.spi.flow.model.FlowSnapshotStore;
import eu.exeris.kernel.spi.flow.model.FlowState;
import eu.exeris.kernel.spi.flow.model.FlowWakeResult;
import eu.exeris.kernel.spi.flow.model.FlowWriteResult;
import eu.exeris.kernel.spi.time.TimeKernelProviders;
import eu.exeris.kernel.spi.time.TimeSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-memory {@link FlowSnapshotStore} keyed by flow instance UUID, used by the Community runtime
 * binding when no persistence engine is present.
 *
 * <p>It implements the durable execution operations (ADR-116), with its {@link TimeSource} as the
 * store clock that judges leases, and it holds the version fence on {@link #save} as a database
 * binding does. Each operation is a single atomic step on the instance's map entry.
 *
 * <p>Rows exist only for the lifetime of this JVM process; {@code listParked()} is not overridden,
 * so it returns the empty list per {@link FlowSnapshotStore}'s default contract for stores that do
 * not survive a restart.
 */
// TooManyMethods, CyclomaticComplexity, CouplingBetweenObjects: one method per operation of the
// FlowSnapshotStore contract, all over one map, with the contract's argument and result types.
@SuppressWarnings({"PMD.TooManyMethods", "PMD.CyclomaticComplexity", "PMD.CouplingBetweenObjects"})
public final class CommunityFlowSnapshotStore implements FlowSnapshotStore {

    private static final String ENGINE_NAME = "Community/HeapSnapshotStore";

    private static final String SNAPSHOT_ARG = "snapshot";

    private static final String OWNER_ARG = "ownerId";

    private static final Comparator<UUID> KEY_ORDER =
            Comparator.comparingLong(UUID::getMostSignificantBits)
                    .thenComparingLong(UUID::getLeastSignificantBits);

    private final ConcurrentMap<UUID, Row> rows = new ConcurrentHashMap<>();
    private final TimeSource timeSource;

    /**
     * Built by {@code CommunityFlowSubsystem} as the heap-resident snapshot store used when no
     * {@link eu.exeris.kernel.spi.persistence.PersistenceEngine} is bound at boot, and directly by
     * tests that need a fresh, isolated in-memory store. Leases are judged on the time source bound
     * to the constructing thread, or the platform clock when none is.
     */
    public CommunityFlowSnapshotStore() {
        this(TimeKernelProviders.timeSource());
    }

    /**
     * Builds a store that judges leases on {@code timeSource}.
     *
     * @param timeSource the store clock
     * @throws NullPointerException if {@code timeSource} is {@code null}
     * @since 1.0
     */
    public CommunityFlowSnapshotStore(TimeSource timeSource) {
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource");
    }

    /**
     * Stores {@code snapshot} under its instance UUID at {@code schemaVersion + 1}, keeping the
     * row's lease and recorded wake.
     *
     * @param snapshot the snapshot to persist
     * @throws FlowEngineException ({@code EX-FLOW-7002}, phase {@code OPTIMISTIC_LOCK_CONFLICT})
     *         if a row exists at another version
     */
    @Override
    public void save(FlowSnapshot snapshot) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        rows.compute(keyOf(snapshot), (_, row) -> {
            if (row == null) {
                return new Row(advanced(snapshot), null, null, false);
            }
            if (row.snapshot().schemaVersion() != snapshot.schemaVersion()) {
                throw FlowEngineException.optimisticLockConflict(ENGINE_NAME, snapshot.schemaVersion());
            }
            return row.with(advanced(snapshot));
        });
    }

    /**
     * Returns the snapshot currently stored for the given flow instance, if any.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return the stored snapshot, or empty if none is stored for this instance
     */
    @Override
    public Optional<FlowSnapshot> load(long instanceIdMost, long instanceIdLeast) {
        return Optional.ofNullable(rows.get(new UUID(instanceIdMost, instanceIdLeast))).map(Row::snapshot);
    }

    /**
     * Removes the snapshot stored for the given flow instance, if any.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     */
    @Override
    public void delete(long instanceIdMost, long instanceIdLeast) {
        rows.remove(new UUID(instanceIdMost, instanceIdLeast));
    }

    /**
     * Returns {@code true} if a snapshot is currently stored for the given flow instance.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return whether a snapshot is stored for this instance
     */
    @Override
    public boolean exists(long instanceIdMost, long instanceIdLeast) {
        return rows.containsKey(new UUID(instanceIdMost, instanceIdLeast));
    }

    @Override
    public boolean supportsDurableExecution() {
        return true;
    }

    @Override
    public boolean create(FlowSnapshot snapshot, UUID ownerId, Duration leaseDuration) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        Objects.requireNonNull(ownerId, OWNER_ARG);
        requirePositive(leaseDuration);
        Row created = new Row(advanced(snapshot), ownerId, timeSource.wallTime().plus(leaseDuration), false);
        return rows.putIfAbsent(keyOf(snapshot), created) == null;
    }

    @Override
    public Optional<FlowSnapshot> claim(long instanceIdMost, long instanceIdLeast,
                                        UUID ownerId, Duration leaseDuration, Instant now) {
        Objects.requireNonNull(ownerId, OWNER_ARG);
        Objects.requireNonNull(now, "now");
        requirePositive(leaseDuration);
        AtomicReference<FlowSnapshot> claimed = new AtomicReference<>();
        rows.computeIfPresent(new UUID(instanceIdMost, instanceIdLeast), (_, row) -> {
            Instant storeNow = timeSource.wallTime();
            if (!row.unowned(storeNow) || row.stranded() || !row.claimable(now)) {
                return row;
            }
            FlowSnapshot next = advanced(row.snapshot());
            claimed.set(next);
            return new Row(next, ownerId, storeNow.plus(leaseDuration), row.wakePending());
        });
        return Optional.ofNullable(claimed.get());
    }

    @Override
    public FlowWriteResult checkpoint(FlowSnapshot snapshot, UUID ownerId) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        Objects.requireNonNull(ownerId, OWNER_ARG);
        AtomicReference<FlowWriteResult> result = new AtomicReference<>(FlowWriteResult.CONFLICT);
        rows.computeIfPresent(keyOf(snapshot), (_, row) -> {
            if (row.holdsWrite(snapshot, ownerId)) {
                result.set(FlowWriteResult.ACCEPTED);
                return row;
            }
            if (!row.fencedBy(ownerId, snapshot.schemaVersion())) {
                return row;
            }
            if (snapshot.state() == FlowState.PARKED && row.wakePending()) {
                result.set(FlowWriteResult.WAKE_PENDING);
                return row;
            }
            result.set(FlowWriteResult.ACCEPTED);
            return written(row, snapshot, ownerId, row.wakePending());
        });
        return result.get();
    }

    @Override
    public FlowWriteResult resume(FlowSnapshot snapshot, UUID ownerId) {
        Objects.requireNonNull(snapshot, SNAPSHOT_ARG);
        Objects.requireNonNull(ownerId, OWNER_ARG);
        requireResumeState(snapshot);
        AtomicReference<FlowWriteResult> result = new AtomicReference<>(FlowWriteResult.CONFLICT);
        rows.computeIfPresent(keyOf(snapshot), (_, row) -> {
            if (row.holdsWrite(snapshot, ownerId)) {
                result.set(FlowWriteResult.ACCEPTED);
                return row;
            }
            if (!row.fencedBy(ownerId, snapshot.schemaVersion()) || !row.resumable()) {
                return row;
            }
            result.set(FlowWriteResult.ACCEPTED);
            return written(row, snapshot, ownerId, false);
        });
        return result.get();
    }

    @Override
    public boolean release(long instanceIdMost, long instanceIdLeast, UUID ownerId,
                           long schemaVersion, Optional<Instant> suspendedAt) {
        Objects.requireNonNull(ownerId, OWNER_ARG);
        Objects.requireNonNull(suspendedAt, "suspendedAt");
        AtomicReference<Boolean> released = new AtomicReference<>(Boolean.FALSE);
        rows.computeIfPresent(new UUID(instanceIdMost, instanceIdLeast), (_, row) -> {
            if (!row.fencedBy(ownerId, schemaVersion)) {
                return row;
            }
            released.set(Boolean.TRUE);
            FlowSnapshot current = row.snapshot();
            boolean records = current.suspendedAt().isEmpty() && executing(current.state());
            return new Row(
                    copy(current, schemaVersion + 1, records ? suspendedAt : current.suspendedAt()),
                    null, timeSource.wallTime(), row.wakePending());
        });
        return released.get();
    }

    @Override
    public Set<UUID> renew(UUID ownerId, Duration leaseDuration, Collection<UUID> instanceIds) {
        Objects.requireNonNull(ownerId, OWNER_ARG);
        Objects.requireNonNull(instanceIds, "instanceIds");
        requirePositive(leaseDuration);
        Set<UUID> renewed = new HashSet<>();
        for (UUID instanceId : instanceIds) {
            rows.computeIfPresent(instanceId, (key, row) -> {
                if (!ownerId.equals(row.leaseOwner())) {
                    return row;
                }
                renewed.add(key);
                return new Row(row.snapshot(), ownerId,
                        timeSource.wallTime().plus(leaseDuration), row.wakePending());
            });
        }
        return Set.copyOf(renewed);
    }

    @Override
    public FlowWakeResult signalWake(long instanceIdMost, long instanceIdLeast) {
        AtomicReference<FlowWakeResult> result = new AtomicReference<>(FlowWakeResult.REFUSED);
        rows.computeIfPresent(new UUID(instanceIdMost, instanceIdLeast), (_, row) -> {
            FlowState state = row.snapshot().state();
            if (state.isTerminal()) {
                result.set(FlowWakeResult.FINISHED);
                return row;
            }
            if (state == FlowState.COMPENSATING) {
                return row;
            }
            result.set(FlowWakeResult.RECORDED);
            return new Row(row.snapshot(), row.leaseOwner(), row.leaseUntil(), true);
        });
        return result.get();
    }

    @Override
    public List<FlowResumableInstance> listResumable(Collection<String> definitionNames, Instant now,
                                                     Optional<UUID> after, int limit) {
        Objects.requireNonNull(definitionNames, "definitionNames");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(after, "after");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive, was " + limit);
        }
        Set<String> names = Set.copyOf(definitionNames);
        Instant storeNow = timeSource.wallTime();
        return rows.entrySet().stream()
                .filter(entry -> after.isEmpty() || KEY_ORDER.compare(entry.getKey(), after.get()) > 0)
                .filter(entry -> {
                    Row row = entry.getValue();
                    return names.contains(row.snapshot().definitionName())
                            && row.unowned(storeNow) && row.due(now);
                })
                .sorted((left, right) -> KEY_ORDER.compare(left.getKey(), right.getKey()))
                .limit(limit)
                .map(entry -> new FlowResumableInstance(
                        entry.getValue().snapshot(), entry.getValue().stranded()))
                .toList();
    }

    private Row written(Row row, FlowSnapshot snapshot, UUID ownerId, boolean wakePending) {
        boolean frees = freesLease(snapshot.state());
        return new Row(advanced(snapshot),
                frees ? null : ownerId,
                frees ? timeSource.wallTime() : row.leaseUntil(),
                wakePending);
    }

    private static boolean freesLease(FlowState state) {
        return state == FlowState.PARKED || state.isTerminal();
    }

    private static boolean executing(FlowState state) {
        return state == FlowState.RUNNING || state == FlowState.CREATED || state == FlowState.COMPENSATING;
    }

    private static void requirePositive(Duration leaseDuration) {
        Objects.requireNonNull(leaseDuration, "leaseDuration");
        if (!leaseDuration.isPositive()) {
            throw new IllegalArgumentException("leaseDuration must be positive, was " + leaseDuration);
        }
    }

    private static void requireResumeState(FlowSnapshot snapshot) {
        if (snapshot.state() != FlowState.RUNNING && snapshot.state() != FlowState.COMPLETED) {
            throw new IllegalArgumentException(
                    "resume takes a RUNNING or COMPLETED snapshot, got " + snapshot.state());
        }
    }

    private static UUID keyOf(FlowSnapshot snapshot) {
        return new UUID(snapshot.instanceIdMost(), snapshot.instanceIdLeast());
    }

    private static FlowSnapshot advanced(FlowSnapshot from) {
        return copy(from, from.schemaVersion() + 1, from.suspendedAt());
    }

    private static FlowSnapshot copy(FlowSnapshot from, long schemaVersion, Optional<Instant> suspendedAt) {
        return new FlowSnapshot(
                from.instanceIdMost(), from.instanceIdLeast(),
                from.definitionName(), from.definitionVersion(),
                from.currentStep(), from.currentStepName(),
                from.state(), from.lastUpdate(), from.timeout(),
                from.compensationStack(), from.compensationStepNames(), from.stackPointer(),
                from.opaqueState(), schemaVersion,
                from.scope(), from.dueAt(), suspendedAt, from.stepAttempts(), from.traceContext());
    }

    /** One row: the snapshot with the lease and recorded wake a snapshot does not carry. */
    private record Row(FlowSnapshot snapshot, UUID leaseOwner, Instant leaseUntil, boolean wakePending) {

        private Row with(FlowSnapshot next) {
            return new Row(next, leaseOwner, leaseUntil, wakePending);
        }

        private boolean unowned(Instant storeNow) {
            return leaseOwner == null || !leaseUntil.isAfter(storeNow);
        }

        private boolean stranded() {
            return snapshot.state() == FlowState.COMPENSATING && leaseUntil == null;
        }

        private boolean fencedBy(UUID ownerId, long schemaVersion) {
            return ownerId.equals(leaseOwner) && snapshot.schemaVersion() == schemaVersion;
        }

        // The same write, committed earlier: no other writer leaves this combination.
        private boolean holdsWrite(FlowSnapshot written, UUID ownerId) {
            return snapshot.schemaVersion() == written.schemaVersion() + 1
                    && snapshot.state() == written.state()
                    && Objects.equals(leaseOwner, freesLease(written.state()) ? null : ownerId);
        }

        private boolean resumable() {
            return snapshot.state() == FlowState.PARKED
                    || wakePending && (snapshot.state() == FlowState.RUNNING
                            || snapshot.state() == FlowState.CREATED);
        }

        private boolean timeReached(Instant now) {
            return snapshot.dueAt().filter(dueAt -> !dueAt.isAfter(now)).isPresent();
        }

        private boolean claimable(Instant now) {
            return executing(snapshot.state())
                    || snapshot.state() == FlowState.PARKED && (wakePending || timeReached(now));
        }

        // Narrower than claimable: a listing also waits out the retry time of an executing row.
        private boolean due(Instant now) {
            if (executing(snapshot.state())) {
                return snapshot.dueAt().isEmpty() || timeReached(now);
            }
            return claimable(now);
        }
    }
}
