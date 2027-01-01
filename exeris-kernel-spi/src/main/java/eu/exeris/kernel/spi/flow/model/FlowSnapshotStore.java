/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.flow.model;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

// ScopedValue is referenced in Javadoc only (@see KernelProviders#FLOW_SNAPSHOT_STORE)

/**
 * SPI: the durable side of a saga — where a parked flow instance is written so that a restart, or
 * another engine sharing the same store, can pick it up again.
 *
 * <p>Persistence is optional. The store is used only when one is bound and
 * {@link eu.exeris.kernel.spi.flow.FlowEngineConfig#persistenceEnabled()} is {@code true}; without
 * it a flow lives and dies inside one engine's memory, and cross-restart choreography wake is
 * unsupported by contract.
 *
 * <h2>The Wall (SPI Compliance)</h2>
 * <p>This interface is <strong>implementation-blind</strong>. No reference to any
 * specific persistence driver, connection pool, or database product appears here.
 *
 * <h2>Discovery &amp; Wiring</h2>
 * <p>The bootstrapper binds a {@code FlowSnapshotStore} implementation to the
 * {@link eu.exeris.kernel.spi.context.KernelProviders#FLOW_SNAPSHOT_STORE}
 * {@link ScopedValue} slot <em>before</em> calling {@link eu.exeris.kernel.spi.flow.FlowEngine#start()}.
 * During {@code start()}, the engine reads that slot (if and only if
 * {@link eu.exeris.kernel.spi.flow.FlowEngineConfig#persistenceEnabled()} is {@code true})
 * and wires the store into the PARK and terminal-transition path. If {@code persistenceEnabled} is
 * {@code true} but the slot is unbound, {@code FlowEngine.start()} MUST throw
 * {@link eu.exeris.kernel.spi.exceptions.flow.FlowEngineException} ({@code EX-FLOW-7002}).
 *
 * <p>This pattern is identical to how every other optional SPI component
 * ({@link eu.exeris.kernel.spi.persistence.PersistenceEngine},
 * {@link eu.exeris.kernel.spi.telemetry.TelemetrySink}, etc.) is injected —
 * no constructor parameters, no magic DI, no {@code ServiceLoader} for the store itself.
 *
 * <h2>Call Contract</h2>
 * <p>Once wired, the engine calls {@link #save(FlowSnapshot)} synchronously on the calling thread
 * (the flow's worker for step outcomes): at the PARK transition, at the start of compensation, at a
 * terminal transition and at a version migration. It never calls it on a catalogue eviction.
 *
 * <h2>Durable execution (ADR-116)</h2>
 * <p>A store whose {@link #supportsDurableExecution()} returns {@code true} also keeps, per row, a
 * lease (owner and expiry) and a recorded wake, and implements {@link #create}, {@link #claim},
 * {@link #checkpoint}, {@link #resume}, {@link #release}, {@link #renew}, {@link #signalWake} and
 * {@link #listResumable}. Each of those, and {@link #load}, {@link #save} and {@link #delete}, is
 * atomic against every other on the same row. The engine does not call the lease operations yet: it
 * writes through {@link #save} only.
 *
 * <p>In their documentation a lease is <b>held</b> (an owner and an expiry in the future),
 * <b>expired</b> (an owner and an expiry that has passed) or <b>free</b> (no owner); <b>unowned</b>
 * means free or expired. <b>Store now</b> is the store's clock and judges leases; a {@code now}
 * argument is the caller's wall time and judges {@link FlowSnapshot#dueAt()}. Freeing a lease clears
 * the owner and sets the expiry to store now, never to nothing, so a row that was once leased stays
 * distinguishable from one that never was. A {@code CREATED} row is treated as a {@code RUNNING} one.
 *
 * <p>A decorator around a capable store inherits {@code supportsDurableExecution() == false} until it
 * delegates every method of this contract.
 *
 * <p><b>Allocation:</b> allocates — {@link #load} and {@link #listParked()} materialise
 * {@link FlowSnapshot} carriers and the defensive array copies each one makes. A write may be
 * zero-copy in a binding that streams from the off-heap slab. Every method here is on the cold
 * persistence path (PARK, terminal transition, restart recovery), never on step dispatch.
 * <p><b>Thread confinement:</b> any thread — {@link #save} may be called from any virtual thread,
 * and implementations are required to be thread-safe.
 * <p><b>Ownership:</b> whatever bound the store owns it. This interface has no {@code close()}, so a
 * store holding a pool or a file handle is released by its binder, never by the engine, which only
 * reads the {@code FLOW_SNAPSHOT_STORE} slot. Snapshots handed back are plain immutable values with
 * nothing to release.
 *
 * @implNote A Community implementation acquires its connection through
 *           {@link eu.exeris.kernel.spi.persistence.PersistenceEngine}, obtained from
 *           {@link eu.exeris.kernel.spi.context.KernelProviders#PERSISTENCE_ENGINE}. An Enterprise
 *           implementation writes a snapshot zero-copy, straight from the off-heap context slab
 *           slice via {@code MemorySegment}, with no intermediate heap {@code byte[]}.
 * @since 0.5
 * @see eu.exeris.kernel.spi.context.KernelProviders#FLOW_SNAPSHOT_STORE
 */
// TooManyMethods: one method per operation of the ADR-116 store contract.
@SuppressWarnings("PMD.TooManyMethods")
public interface FlowSnapshotStore {

    /**
     * Writes the snapshot durably, so the instance it describes survives the process that produced
     * it. A row already held for the same instance is replaced.
     *
     * <p>Writes every snapshot column and never the lease or a recorded wake.
     *
     * @param snapshot the snapshot to persist; must not be {@code null}
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         write fails or is refused. A durable store refuses a stale
     *         {@link FlowSnapshot#schemaVersion()} with {@code phase="OPTIMISTIC_LOCK_CONFLICT"} and
     *         {@code reasonCode="STALE_VERSION"}
     * @implSpec May be called from any virtual thread; implementations MUST be thread-safe. A
     *           durable, distributed store MUST advance the on-disk {@code schemaVersion} by one on
     *           every accepted write and MUST reject a write whose incoming version does not match
     *           the row it addresses. It MUST accept a snapshot in any {@link FlowState}, including
     *           {@code COMPLETED} and {@code FAILED_ROLLEDBACK}, and {@link #load} MUST return it as
     *           written; the engine relies on a terminal row as proof that an instance finished.
     */
    void save(FlowSnapshot snapshot);

    /**
     * Reads back the snapshot for one flow instance, if this store holds one.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return the stored snapshot, or {@link Optional#empty()} when this store holds none for that
     *         instance — which is an ordinary answer, not an error: the instance may belong to
     *         another engine's catalogue, or have finished and had its terminal row deleted by the
     *         binder's retention
     */
    Optional<FlowSnapshot> load(long instanceIdMost, long instanceIdLeast);

    /**
     * Removes the row for one flow instance; the binder's retention tool.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @apiNote The engine does not call this. On completion it replaces the row with a
     *          {@code COMPLETED} snapshot whatever the terminal-catalog bound, and relies on terminal
     *          rows as proof an instance finished; deleting one lets that id run again, so a
     *          retention window must outlast the longest redelivery horizon.
     */
    void delete(long instanceIdMost, long instanceIdLeast);

    /**
     * Reports whether this store holds a row for the given flow instance, without materialising it.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return {@code true} when a snapshot for that instance is stored
     */
    boolean exists(long instanceIdMost, long instanceIdLeast);

    /**
     * Enumerates every instance this store holds in {@link FlowState#PARKED} — the sagas a restarted
     * or a peer engine may still be asked to wake (see ADR-013).
     *
     * @return every parked snapshot; an empty list when the store holds none, and equally when it
     *         does not survive a restart and therefore tracks none
     * @implSpec The default returns an empty list, which is the correct answer for an in-memory store
     *           that does not outlive its process. A durable, distributed store MUST override this
     *           and enumerate every parked row, or the engine cannot resume choreography across a
     *           restart. Implementations MUST be thread-safe, and the returned list MUST be a
     *           point-in-time view: a mutation the store accepts after this call returns MUST NOT be
     *           visible in it.
     * @apiNote Cold path — one call at engine startup, and one per miss on the in-memory
     *          parked-instance index. An implementation MAY materialise the whole list; pagination is
     *          not part of the contract.
     * @since 0.7
     */
    default List<FlowSnapshot> listParked() {
        return List.of();
    }

    /**
     * Whether this store implements the durable execution operations of ADR-116 and round-trips every
     * {@link FlowSnapshot} component, {@code scope}, {@code dueAt}, {@code suspendedAt},
     * {@code stepAttempts} and {@code traceContext} included.
     *
     * <p><b>Precondition:</b> none. <b>Writes:</b> nothing.
     *
     * @return {@code false} by default
     * @implSpec A store returning {@code true} MUST override every one of {@link #create},
     *           {@link #claim}, {@link #checkpoint}, {@link #resume}, {@link #release},
     *           {@link #renew}, {@link #signalWake} and {@link #listResumable}.
     * @since 1.0
     */
    default boolean supportsDurableExecution() {
        return false;
    }

    /**
     * Inserts the row of a new instance, leased to its creator.
     *
     * <p><b>Precondition:</b> no row for the instance. <b>Writes:</b> every snapshot column,
     * {@code schemaVersion + 1}, the lease owner {@code ownerId}, an expiry of store now plus
     * {@code leaseDuration}, and no recorded wake.
     *
     * @param snapshot      the instance to admit
     * @param ownerId       the engine that takes the lease
     * @param leaseDuration how long the lease holds without a {@link #renew}; positive
     * @return {@code true} if the row was created, {@code false} if one already exists, in which case
     *         nothing is written
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; whether the row was written is then unknown
     * @since 1.0
     */
    default boolean create(FlowSnapshot snapshot, UUID ownerId, Duration leaseDuration) {
        throw new UnsupportedOperationException(unsupported("create"));
    }

    /**
     * Takes the lease of an unowned row that may run.
     *
     * <p><b>Precondition:</b> the row is unowned; and it is {@code RUNNING}, {@code CREATED} or
     * {@code COMPENSATING}, or it is {@code PARKED} with a recorded wake or a {@code dueAt} at or
     * before {@code now}. A {@code COMPENSATING} row that was never leased is no exception:
     * {@link #listResumable} flags it so that a sweep leaves it alone, and an explicit request may
     * still claim it. <b>Writes:</b> the lease owner, the expiry and {@code schemaVersion + 1};
     * nothing else.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @param ownerId         the engine that takes the lease
     * @param leaseDuration   how long the lease holds without a {@link #renew}; positive
     * @param now             the caller's wall time, which judges {@code dueAt}
     * @return the snapshot as it stands after the claim, or empty if the precondition fails
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; whether the lease was taken is then unknown
     * @since 1.0
     */
    default Optional<FlowSnapshot> claim(long instanceIdMost, long instanceIdLeast,
                                         UUID ownerId, Duration leaseDuration, Instant now) {
        throw new UnsupportedOperationException(unsupported("claim"));
    }

    /**
     * Writes the owner's next state of the instance.
     *
     * <p><b>Precondition:</b> the row's lease owner is {@code ownerId} and its version is
     * {@code snapshot.schemaVersion()}; for a {@code PARKED} snapshot, also no recorded wake.
     * <b>Writes:</b> every snapshot column and {@code schemaVersion + 1}; a {@code PARKED} or terminal
     * snapshot frees the lease, any other state leaves it unchanged; a recorded wake is preserved.
     *
     * <p>A repeated write is accepted: a row already at {@code schemaVersion + 1} with the snapshot's
     * state and the lease owner this write would leave is this write, committed earlier. It returns
     * {@link FlowWriteResult#ACCEPTED} and writes nothing.
     *
     * @param snapshot the state to persist, carrying the version the caller holds
     * @param ownerId  the engine writing
     * @return accepted, wake pending (the row is the caller's but holds a wake and the snapshot is
     *         {@code PARKED}) or conflict; only accepted means the row holds the snapshot
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; repeating the call then tells whether it had committed
     * @since 1.0
     */
    default FlowWriteResult checkpoint(FlowSnapshot snapshot, UUID ownerId) {
        throw new UnsupportedOperationException(unsupported("checkpoint"));
    }

    /**
     * Consumes a park: writes the state the instance runs on with, and clears the recorded wake.
     *
     * <p><b>Precondition:</b> the row's lease owner is {@code ownerId}, its version is
     * {@code snapshot.schemaVersion()}, and it is {@code PARKED}, or {@code RUNNING} with a recorded
     * wake. <b>Writes:</b> as {@link #checkpoint}, and no recorded wake. This is the one operation that
     * clears a wake.
     *
     * <p>A repeated write is accepted as {@link #checkpoint} accepts one.
     *
     * @param snapshot the state to persist, {@code RUNNING} or {@code COMPLETED}
     * @param ownerId  the engine writing
     * @return {@link FlowWriteResult#ACCEPTED} or {@link FlowWriteResult#CONFLICT}
     * @throws IllegalArgumentException      if the snapshot is neither {@code RUNNING} nor
     *                                       {@code COMPLETED}, on a store that implements this method
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; repeating the call then tells whether it had committed
     * @since 1.0
     */
    default FlowWriteResult resume(FlowSnapshot snapshot, UUID ownerId) {
        throw new UnsupportedOperationException(unsupported("resume"));
    }

    /**
     * Gives up a lease without writing a state.
     *
     * <p><b>Precondition:</b> the row's lease owner is {@code ownerId} and its version is
     * {@code schemaVersion}. <b>Writes:</b> frees the lease and writes {@code schemaVersion + 1}; sets
     * {@code suspendedAt} only if a value is given, the row has none and it is {@code RUNNING},
     * {@code CREATED} or {@code COMPENSATING}; no other column.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @param ownerId         the engine releasing
     * @param schemaVersion   the version the caller holds
     * @param suspendedAt     the suspension time to record, or empty to record none
     * @return whether the lease was released
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; whether the lease was released is then unknown
     * @since 1.0
     */
    default boolean release(long instanceIdMost, long instanceIdLeast, UUID ownerId,
                            long schemaVersion, Optional<Instant> suspendedAt) {
        throw new UnsupportedOperationException(unsupported("release"));
    }

    /**
     * Extends the leases an engine still owns, in one batch.
     *
     * <p><b>Precondition:</b> per id, the row's lease owner is {@code ownerId}, expired or not.
     * <b>Writes:</b> an expiry of store now plus {@code leaseDuration}; not the version, so a renewal
     * never conflicts with the owner's writes. Each row is atomic on its own; the batch is not.
     *
     * @param ownerId       the engine renewing
     * @param leaseDuration how long each lease holds from now; positive
     * @param instanceIds   the instance UUIDs the engine holds
     * @return the ids renewed; an id that is not in it is no longer the caller's
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; which leases were extended is then unknown
     * @since 1.0
     */
    default Set<UUID> renew(UUID ownerId, Duration leaseDuration, Collection<UUID> instanceIds) {
        throw new UnsupportedOperationException(unsupported("renew"));
    }

    /**
     * Records a wake on the row, whoever holds its lease.
     *
     * <p><b>Precondition:</b> the row is {@code RUNNING}, {@code CREATED} or {@code PARKED}.
     * <b>Writes:</b> the recorded wake; not the version, so a wake never conflicts with the owner's
     * writes. Wakes recorded before one {@link #resume} coalesce.
     *
     * @param instanceIdMost  most-significant bits of the flow instance UUID
     * @param instanceIdLeast least-significant bits of the flow instance UUID
     * @return recorded, finished (terminal row) or refused (no row, or {@code COMPENSATING})
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out; whether the wake was recorded is then unknown
     * @since 1.0
     */
    default FlowWakeResult signalWake(long instanceIdMost, long instanceIdLeast) {
        throw new UnsupportedOperationException(unsupported("signalWake"));
    }

    /**
     * Lists, a page at a time, the unowned instances of the named definitions that are due.
     *
     * <p><b>Precondition:</b> none. <b>Writes:</b> nothing. A row is listed when it is unowned and is
     * {@code RUNNING}, {@code CREATED} or {@code COMPENSATING} with no {@code dueAt} or one at or
     * before {@code now}, or is {@code PARKED} with a recorded wake or a {@code dueAt} at or before
     * {@code now}. A {@code COMPENSATING} row that was never leased is flagged stranded.
     *
     * <p>Key order is that of the instance UUID's most-significant and then least-significant bits,
     * each compared as a signed {@code long}.
     *
     * @param definitionNames the definitions to list; an empty collection lists nothing
     * @param now             the caller's wall time, which judges {@code dueAt}
     * @param after           the key of the last row of the previous page, or empty for the first
     * @param limit           the most rows to return; positive
     * @return the next rows in key order after {@code after}, at most {@code limit}
     * @throws UnsupportedOperationException if this store does not support durable execution
     * @throws eu.exeris.kernel.spi.exceptions.flow.FlowEngineException ({@code EX-FLOW-7002}) if the
     *         store fails or times out
     * @since 1.0
     */
    default List<FlowResumableInstance> listResumable(Collection<String> definitionNames, Instant now,
                                                      Optional<UUID> after, int limit) {
        throw new UnsupportedOperationException(unsupported("listResumable"));
    }

    private String unsupported(String operation) {
        return getClass().getName() + " does not support durable execution: " + operation
                + " is not implemented (see FlowSnapshotStore.supportsDurableExecution)";
    }
}
