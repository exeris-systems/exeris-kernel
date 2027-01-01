---
title: "ADR-116: A durable flow survives a restart under its own scope, with one owner"
type: adr
visibility: public
owning-repo: exeris-kernel
status: active
slug: adr/ADR-116
---

# ADR-116: A durable flow survives a restart under its own scope, with one owner

| Attribute       | Value                                                                                      |
|:----------------|:--------------------------------------------------------------------------------------------|
| **Status**      | **ACCEPTED** (2026-12-27, upd. 2027-01-01)                                                 |
| **Deciders**    | Arkadiusz Przychocki                                                                       |
| **Date**        | 2026-12-23                                                                                 |
| **Amended**     | 2027-01-01 — A1: an explicit `schedule` or `Start` finishes a never-leased `COMPENSATING` row (§1, §2, obligation 5.6, §7, rows written by 0.13); accepted with the pull request that carries it |
| **Scope**       | `kernel/flow`                                                                              |
| **Owning Repo** | `exeris-kernel`                                                                            |
| **Driven By**   | Issues #865, #866, #867, #868, #873, #874, #671; #872 (scope on event handlers); #830 (step deadline) |
| **Compliance**  | [docs/subsystems/flow.md](../subsystems/flow.md), [docs/stability-matrix.md](../stability-matrix.md) |

## Context and Problem Statement

`…spi.flow` is declared stable, and a flow that has to outlive its process does not yet hold up:

- A step runs on a virtual thread with no `STORAGE_CONTEXT` binding, and `RuntimeFlowInstance.toSnapshot`
  writes no scope, so neither a live nor a restored instance runs under its tenant (#873).
- `FlowScheduler.park` takes no time, and the instance deadline counts parked time (#874).
- `maxRetries` is stored on the definition and never read by `CoreFlowRuntime.executeStep` (#865).
- `CoreFlowRuntime.close` interrupts every step at once, and the resulting exception takes the failure
  path, so a stop compensates healthy instances (#866).
- Nothing decides which engine owns a row (#671), and `FlowSnapshotStore.listParked` has no caller in
  main sources (#867).
- `flow.persistenceEnabled` boots without its table and then fails every `schedule` (#868).

The code has further gaps that the items above cannot be closed without:

- A row is written only on PARK, on entering compensation, on a terminal transition and on a migration.
  A flow that never parked has no row while it runs, and a woken flow keeps its `PARKED` row while its
  later steps execute.
- An external `park` of a running instance writes `PARKED` while the step is still executing, so a wake
  after a process death resumes past a step that never finished.
- A `Start` or `schedule` that meets a `COMPENSATING` row reaches `initializeRunState`, which sets
  `RUNNING` and executes forward.
- `IdempotencyGuard.tryClaimStep` returning `false` makes `prepareStep` skip the step, so a resume under
  a durable guard that recorded the claim before the stop skips work that never finished.
- A refused `COMPLETED` write is absorbed, and a refused park write leaves the instance parked in memory
  over a row that says otherwise.
- `launch` checks `maxConcurrentFlows` only after the instance is built.

The question this ADR answers: **what must a flow instance persist, and who may execute it, so that it
resumes after a restart under the same scope, without being compensated for the restart and without two
engines advancing it?**

## The Decision

**A durable flow instance persists its isolation scope, trace context, time state and attempt count, is
checkpointed at every step boundary, and is executed only by the engine that holds a lease on its row,
with the row's `schema_version` as the fence. Step execution is at-least-once.**

"Durable" below means `flow.persistenceEnabled=true` with a store whose `supportsDurableExecution()` is
`true`. Section 7 says what applies otherwise.

Taken as input: additive SPI changes are allowed before RC1; `maxRetries` is honoured, with a
`MIGRATION.md` entry, because non-idempotent steps will now repeat; the step deadline (#830) is not built
in RC1 and must fit the time mechanism decided here; tracing ships in 1.0.

### 1. The instance state machine

Lease values: **held** (an owner, `lease_until` in the future), **expired** (an owner, `lease_until`
passed), **free** (`lease_owner` null). **Unowned** means free or expired. The operations named in the
last column are defined in section 2.

| State of the row | Lease | Meaning | Who may act | Leaves by |
|:--|:--|:--|:--|:--|
| no row | none | not admitted | `schedule`, choreography `Start` | `create` |
| `RUNNING` | held | `currentStep` is the step to execute; `dueAt` is a retry not-before | the owner; anyone may `signalWake` | `checkpoint` (to `RUNNING`, `PARKED`, `COMPENSATING` or a terminal state), `resume` after a refused park, `release` |
| `RUNNING` | free or expired | interrupted: process death, lost lease or shutdown | sweep (once `dueAt` has passed), `schedule`, `Start`, wake | `claim` |
| `PARKED` | free | `currentStep` is the step parked on; `dueAt` is the wake time | wake; sweep when `wake_pending` is set or `dueAt` has passed. `schedule` and `Start` are absorbed | `claim` |
| `PARKED` | held or expired | claimed to be woken, wake not yet consumed | the owner; once expired, the sweep and a wake | `resume` (to `RUNNING` at `currentStep + 1`, or `COMPLETED` when the step parked on is the last), `release` |
| `COMPENSATING` | held | unwinding | the owner | `checkpoint` after each compensation, with `stackPointer` decremented; `release` |
| `COMPENSATING` | free or expired | interrupted unwind; never executes forward | sweep, `schedule`, `Start` | `claim` |
| `COMPENSATING` | never leased (`lease_until` null, written by 0.13) | stranded | an operator only; every engine entry point refuses it | the operator sets `lease_until` |
| `COMPLETED`, `FAILED_ROLLEDBACK` | free | finished | nobody: `schedule` and `Start` are absorbed, a wake is ignored | `delete`, by the store's binder |

`CREATED` is treated as `RUNNING`. A `PARKED` row written by 0.13 has no lease and counts as free.

### 2. Store operations

`me` is the engine's owner id and `v` the `schemaVersion` of the snapshot or claim the caller holds. Each
operation is atomic against every other on the same row. "Store now" is the store's clock and judges
leases; `now` is the caller's `TimeSource.wallTime` and judges `dueAt`. Freeing a lease sets
`lease_owner` null and `lease_until` to store now, never null. A store failure or timeout raises
`EX-FLOW-7002` and leaves the outcome unknown. All but `load`, `save` and `delete` are new `FlowSnapshotStore`
methods; the Java types of their arguments and results are settled by the shape change.

| Operation | Precondition on the row | Writes | Returns |
|:--|:--|:--|:--|
| `supportsDurableExecution()` | none | nothing | `false` by default |
| `create(snapshot, me, duration)` | no row for the instance | every snapshot column, `schema_version = v + 1`, `lease_owner = me`, `lease_until = store now + duration`, `wake_pending = false` | created, or exists |
| `claim(id, me, duration, now)` | unowned; not a never-leased `COMPENSATING` row; `RUNNING`, `CREATED`, `COMPENSATING`, or `PARKED` with `wake_pending` or `dueAt <= now` | `lease_owner`, `lease_until`, `schema_version + 1`; nothing else | the snapshot after the claim; empty if the precondition fails |
| `checkpoint(snapshot, me)` | `lease_owner = me`, `schema_version = v`; for a `PARKED` snapshot also `wake_pending` false | every snapshot column, `v + 1`; `PARKED` and terminal states free the lease, others keep it unchanged; `wake_pending` is preserved | accepted, wake pending, or conflict |
| `resume(snapshot, me)`, snapshot `RUNNING` or `COMPLETED` | `lease_owner = me`, `schema_version = v`; row `PARKED`, or `RUNNING` with `wake_pending` | as `checkpoint`, and `wake_pending = false` | accepted or conflict |
| `release(id, me, v, suspendedAt)` | `lease_owner = me`, `schema_version = v` | frees the lease, `v + 1`; sets `suspended_at` only if a value is given, the column is empty and the row is `RUNNING` or `COMPENSATING`; no other column | whether it released |
| `renew(me, duration, ids)` | per id: `lease_owner = me` | `lease_until = store now + duration`; not `schema_version` | the ids renewed |
| `signalWake(id)` | row in `RUNNING`, `CREATED` or `PARKED`, any lease | `wake_pending = true`; not `schema_version` | recorded; finished (terminal row); or refused (no row, or `COMPENSATING`) |
| `listResumable(names, now, after, limit)` | none | nothing | in key order after `after`, at most `limit` unowned rows of the named definitions: `RUNNING`, `CREATED` or `COMPENSATING` with `dueAt` empty or `<= now`; `PARKED` with `wake_pending` or `dueAt <= now`. A never-leased `COMPENSATING` row is flagged stranded |
| `load(id)` | none | nothing | the snapshot, or empty |
| `save(snapshot)` | `schema_version = v`, or no row | snapshot columns, `v + 1`; never `lease_owner`, `lease_until` or `wake_pending` | unchanged; used by the engine only as in section 7 |
| `delete(id)` | none | removes the row | unchanged; never called by the engine |

**A repeated write is accepted.** `checkpoint` and `resume` first compare: a row already at `v + 1` with
the snapshot's state and the `lease_owner` this write would leave is the same write committed earlier.
They return accepted and write nothing. No other writer can produce that combination.

### 3. Ownership and writes

1. **Only the owner executes**, from the snapshot its create or claim returned, never from an older
   in-memory copy. The owner id is a fresh UUID per `start`.
2. **Fence.** `renew` and `signalWake` leave `schema_version` alone, so neither conflicts with the owner's
   writes.
3. **Lease.** Duration `flow.leaseDurationNanos` (default 30 s), renewed every third of it, batched, off
   the flow threads. The engine renews exactly the instances it holds: from an accepted `create` or `claim`
   until a write that frees the lease is accepted or the instance is dropped. A failed `create` or `claim`
   adds none, so a row it may have committed expires. A held instance that `renew` does not return is lost.
   An instance whose lease-freeing write (`PARKED` or terminal) has no answer yet is left out of the renewal
   and of that rule until the repeated write answers.
   Before it starts any step or compensation, and in the renewal loop, the owner checks on its own
   monotonic clock that its last accepted `create`, `claim` or `renew` was sent less than one lease
   duration ago. If not, it starts nothing and interrupts what is running.
4. **The store's clock decides expiry.** The JDBC store writes and compares `lease_until` with
   `CURRENT_TIMESTAMP`, a stated exception to ADR-082 because all nodes share that instant. The heap store
   uses `TimeSource`.
5. **Checkpoints** are written at admission, after every completed step, on park, on wake, on each failed
   attempt, on entering compensation, after every compensation and on a terminal transition. No step or
   compensation starts until the preceding write was accepted. Only `create` inserts.
6. **A write that fails without a conflict** starts no further step and compensates nothing. The owner
   keeps the instance and repeats the same write with the retry backoff while renewal succeeds; otherwise
   it drops the instance. A failed `create` fails the `schedule` call; if it committed anyway, the instance
   runs after the lease expires, and a resubmission under the same id is absorbed.
7. **Effects of a terminal state follow the accepted write**: the terminal catalog entry,
   `IdempotencyGuard.releaseInstance`, progress publication and the counters.
8. **A conflict or lost lease drops the instance**: no compensation, no further step, no write, no
   progress publication, no renewal; one JFR event.
9. **A slot comes before a row.** The engine reserves one of `maxConcurrentFlows` before `create` or
   `claim` and returns it if the call fails or yields no row. With none free, `schedule` is refused and
   leaves no row, a wake stays recorded, and the sweep claims nothing more. A request answered by
   absorption needs no slot.

**The stale owner's external effects.** The fence protects the row, not the outside world. A paused owner
can finish the one step it had in flight while the new owner executes it or has moved past it. Its result
is discarded and it starts nothing further, but the effect has happened, and if the new owner meanwhile
compensated, that late effect stays. The step author's duties below are the remedy.

### 4. Park, wake, takeover, recovery

1. **A park is written after the step's outcome is known.** `FlowScheduler.park` on a running instance only
   records the request and its `dueAt` in memory; the row stays `RUNNING` at that step. A step that then
   returns `CONTINUE` has its compensation pushed and the instance parks there; `FAIL` or `COMPLETE`
   discards the request. A request lost with the process is not replayed.
2. **A wake is durable before it is acted on.** A wake calls `signalWake`, then `claim`. If the row is
   held, the claim is empty and the owner's park checkpoint returns "wake pending": the owner then calls
   `resume` instead of parking. An empty claim is not an error and writes nothing, so a stale reason to
   wake cannot reach a later park or fire a timer early. A wake for an unknown or `COMPENSATING` instance
   is refused as `NOT_PARKED`.
3. **Only a park consumes a wake**, and `resume` is the one write that clears `wake_pending`. The end of a
   run or of a retry backoff does not. A wake is not tied to one park: an early or duplicated delivery can
   satisfy the next one. Wakes coalesce: several that arrive before one `resume` are consumed together.
4. **Guard claims.** After every successful claim the engine calls `IdempotencyGuard.releaseInstance`, so
   a claim left by a previous owner, or by a 0.13 engine, cannot skip a step the row says is still to run.
   The row decides where execution resumes. This extends the guard's contract, which today releases only
   at a terminal state: a durable guard no longer deduplicates a step replayed after an interruption. Its
   Javadoc and `AbstractIdempotencyGuardTck` change with it.
5. **The interrupted step is compensated.** If an instance claimed from `RUNNING` fails or times out before
   `currentStep` has completed again, that step's compensation is pushed with the `COMPENSATING` write and
   runs first. The step may have taken effect without the row recording it.
6. **Reading never writes, and migration needs a claim.** A `FlowDefinitionMigration` (ADR-064) runs only
   after a successful claim, immediately before execution. For a claimed `PARKED` row there is no separate
   write: `resume` carries the migrated version, step and stack. A claimed `RUNNING` or `COMPENSATING` row
   is checkpointed with them before anything runs.
7. **Unbindable rows.** An engine does not claim a row it can see it cannot bind (version neither hosted
   nor reachable by a registered migration, identity mismatch), and releases, with no `suspendedAt`, one
   that proves unbindable or whose transform throws after the claim. A direct call fails as today; the
   sweep reports the row once and boot does not fail.
8. **Recovery sweep (#867, built only on top of sections 2 and 3).** It pages `listResumable` by 500 for
   compiled definition names, reports stranded rows and claims the rest. The first pass runs
   `flow.recovery.initialDelayNanos` (default 10 s) after `start`, because definitions are compiled after
   `start`; later passes run every lease duration. **Parked rows with nothing due are not loaded at boot
   or by the sweep**; a wake loads them. This amends ADR-013 §6. A timer that only another engine could
   know about therefore fires up to one sweep interval late.
9. **Tenants need no list**: all rows are in one system-scope table (obligation 5.4) and each instance
   rebinds its own scope. `exeris_saga_state` carries no row-level-security policy; an operator who adds
   one must let the system scope read and write all rows.

**Known limit.** The compensation of a step that returns `PARK` is not pushed, as today: the instance
resumes at the next step, and a later failure does not compensate the parking step.

### 5. Scope and trace context

1. `schedule` and a choreography `Start` capture the caller's `StorageContext` when they create an
   instance. Later calls do not change it.
2. A context carries a scope when its `isolationKey` is non-empty, its strategy is not `SHARED`, or it has
   a `sharedScopeKey`. The captured components are `isolationKey`, `strategy`, `schemaName`,
   `dataSourceKey` and `sharedScopeKey`. `attributes` and `PrincipalContext` are not captured: live and
   restored instances both observe empty attributes.
3. Every step, compensation, migration transform and terminal progress publication runs with the captured
   scope bound, once per run, on any engine. An instance with no scope runs with the slot unbound, not
   bound to `ImmutableStorageContext.GLOBAL`.
4. The engine calls every `FlowSnapshotStore` method under `ImmutableStorageContext.GLOBAL`. A store call
   never acquires or joins a request-scoped persistence session: the Community store takes its own
   connection, configured by the interceptors for the system scope.
5. When the row carries a scope, `schedule` or `Start` from a caller whose non-empty `isolationKey`
   differs from the stored one is refused (`EX-FLOW-7002`, `phase=SCHEDULE`, `reason=SCOPE_MISMATCH`).
6. **Choreography.** `FlowChoreographyBridge` runs `map` and `Start` under the publisher's scope, delivered
   by #872 with an amendment to ADR-101. A `Start` for an event with a non-zero `isolationOrdinal` and no
   bound context starts nothing. A refusal that redelivery cannot change (that one, `SCOPE_MISMATCH`, a
   scope on a store without durable execution, a `COMPENSATING` row the engine may not run, an unbindable
   row) is dropped with a JFR event and a `WARNING`, never thrown from the handler. A capacity refusal or
   a store failure propagates, so the event is redelivered. A wake needs no handler scope.
7. **Trace context** follows RFC-2026-12-23 (telemetry contract and tracing) and ADR-117 (W3C trace
   context). ADR-117 owns the `TraceContext` type, its limits, and its capture, binding and propagation in
   a flow. This ADR carries it in the snapshot and the columns below. A snapshot without one resumes
   without one.

### 6. Time, retry and shutdown

1. **Park with a time.** `FlowContext.wakeAt(Instant)`, called by a step before it returns `PARK`, and
   `FlowScheduler.park(FlowContext, Instant)` set `dueAt`. Both refuse by default. `FlowOutcome` gains no
   constant, and a `wakeAt` from a step that does not park is discarded. A timer wake is a wake; an earlier
   explicit wake wins. No timer fires before `dueAt` as read from `TimeSource.wallTime`.
2. **Timeout excludes suspended time, not crash downtime.** `suspendedAt` is set by a park, and by a
   shutdown release when empty. An owner that finds it set moves the deadline forward by
   `now - suspendedAt` before it starts a step; the write that persists the moved deadline, and no other,
   clears it. Successive restarts therefore lose no suspended time. Retry backoff is not suspended time.
   After a crash, the downtime of a running instance counts against the flow timeout.
3. **One deadline queue** per runtime, decided on the `TimeSource` captured in `start` (ADR-082) and
   re-checking wall time at a bounded tick. It carries wake and retry entries; #830 adds a step-deadline
   entry, whose overrun interrupts the step and is a step failure. #830 needs no further snapshot field.
4. **Retry.** A step that throws an `Exception` is executed up to `maxRetries` further times before
   compensation. `FlowOutcome.FAIL` compensates at once, `Error` propagates, and compensations are not
   retried. Delay before retry *n* is `min(cap, initial * 2^(n-1))`
   (`flow.retryBackoffInitialNanos`, default 100 ms; `flow.retryBackoffMaxNanos`, default 30 s). Each
   failure checkpoints `stepAttempts` and `dueAt`, and a completed step clears both. An execution lost to
   shutdown or a crash is not counted, and **there is no takeover counter**. A claimer honours the stored
   `dueAt`. During backoff the instance holds no thread, keeps its lease and its slot. `IdempotencyGuard`
   is claimed once per step, not per attempt. Every failed attempt emits `FlowStepFailedEvent` with the
   attempt number and whether a retry follows, and logs a `WARNING`.
5. **Shutdown.** `close` enters **draining**: admission, claims, timers and the sweep stop, while renewal
   and owned writes continue. Running steps get `flow.shutdownDrainNanos` (default 10 s, one aggregate
   budget); a step that finishes is checkpointed and the next does not start. Then the rest are interrupted
   and joined within one aggregate 5 s. A `CONTINUE`, `COMPLETE` or `PARK` returned after the interrupt is
   recorded; a throw or `FAIL` after it is neither counted nor compensated. **An unwind stops the same way.**
   While draining, a compensation that finishes is checkpointed and the next does not start. One that throws
   after the interrupt is not recorded: the stack pointer stays, nothing terminal is written, and the
   instance is released as `COMPENSATING`, so the next owner runs that compensation again. Every instance still held with
   no live thread is then released, with `suspendedAt = now`, and only then does the write fence close. A
   thread that outlives the join keeps its lease, which expires.

### 7. Stores without durable execution, and a missing table

With `persistenceEnabled` and a store that returns `false` from `supportsDurableExecution()`, the engine
keeps today's `save` points: no lease, sweep or per-step checkpoint, and no durability promise beyond
today's. Sections 5 and 6 apply to live instances. The engine reports the mode once, **refuses to
schedule an instance that carries a scope**, since a store that drops it would restore the instance
unscoped, and refuses `schedule` and `Start` on a `COMPENSATING` row: such a row never executes forward in
either mode. A decorator around a capable store inherits `false` until it delegates the new methods. With
persistence off, sections 5 and 6 apply in memory, including "only a park consumes a wake".

With `persistenceEnabled` and a `PersistenceEngine` present, `CommunityFlowSubsystem` probes
`exeris_saga_state` for every column the store reads, under the system scope, before the subsystem reports
running. A missing table or column fails the boot with a message naming it and `persistence.runMigrations`.

## One shape change, one migration

### SPI

`FlowSnapshot` gains five components. The current fourteen-argument constructor is retained and passes the
empty values; the two older bridges are unchanged.

| Component | Type | Empty value |
|:--|:--|:--|
| `scope` | `Optional<ImmutableStorageContext>` | `Optional.empty()` |
| `dueAt` | `Optional<Instant>` | `Optional.empty()` |
| `suspendedAt` | `Optional<Instant>` | `Optional.empty()` |
| `stepAttempts` | `int` | `0` |
| `traceContext` | `Optional<TraceContext>` (ADR-117) | `Optional.empty()` |

`equals` and `hashCode` include them. `toString` prints the scope's presence and strategy, never its keys,
and never `tracestate`. `applyHop` carries all five through; `FlowMigrationState` is unchanged.

`FlowSnapshotStore` gains the operations of section 2 as default methods; `supportsDurableExecution()`
returns `false`. A store returning `true` implements all of them and round-trips the five components. New
`flow.*` keys are `FlowEngineConfig` components, with the existing constructors retained (ADR-071).

### Migration

One resource, `V1.0.0__add_saga_durability.sql`, registered in
`CommunityPersistenceEngine.MIGRATION_RESOURCES` and applied through the ADR-073 ledger:

| Column | Type |
|:--|:--|
| `isolation_strategy` | `TEXT NULL` (`NULL` = no scope) |
| `isolation_key`, `isolation_schema`, `isolation_datasource_key`, `shared_scope_key` | `TEXT NULL` |
| `trace_parent`, `trace_state`, `causation_id` | `TEXT NULL` |
| `due_at`, `suspended_at`, `lease_until` | `TIMESTAMP WITH TIME ZONE NULL` |
| `step_attempts` | `INT NOT NULL DEFAULT 0` |
| `lease_owner` | `TEXT NULL` |
| `wake_pending` | `BOOLEAN NOT NULL DEFAULT FALSE` |

plus indexes on `(state, lease_until)` and `(state, due_at)`, portable to H2 as `V0.7.0` is.

### Rows written by 0.13

| Row | After upgrade |
|:--|:--|
| `PARKED` | Wakes as before, with no scope, trace, timer or attempts, so no caller is refused for scope. `last_update` stands in for `suspended_at`. 0.13 kept this row while later steps ran, so those may run again. |
| `COMPENSATING` | Not resumed: its stack may include compensations already run, and it has no scope. Reported by the sweep. `MIGRATION.md` gives the operator statement. |
| `COMPLETED`, `FAILED_ROLLEDBACK` | Unchanged, including rows a 0.13 shutdown compensated. |

A 0.13 engine ignores leases: stop all 0.13 engines, migrate, then start 1.0. A row 0.13 wrote under a
tenant-routed connection (`SEPARATED_SCHEMA` or `DEDICATED`) is in that tenant's schema or database, and
1.0 does not read it there. `MIGRATION.md` states both.

## Delivery guarantee and what a step author must do

**Each step and each compensation is executed at least once, not exactly once.** A step can repeat after a
thrown exception with retries left, an interrupted shutdown, a process death or a lease takeover. A
compensation can repeat after all but the first of these.

A step author must:

- make every external effect idempotent, keyed by instance id and step index (the same key for every
  execution of that step), with a separate key for its compensation;
- report success, not `FAIL`, when a re-executed step finds its effect already made;
- write a compensation that is safe when the forward effect never happened, happened twice, or arrives
  after the compensation;
- after a park, check that the awaited fact holds, and throw if it does not: a resume does not prove it;
- honour interruption by ending promptly, and not turn an interrupt into a business result;
- check the awaited fact before returning `PARK` as well as after the resume, since wakes coalesce;
- keep progress that must survive outside the step's local variables.

## Alternatives

**Plain optimistic version, no lease.** It needs no heartbeat, owner columns or expiry clock, and a
takeover has no waiting period. But a slow step and a dead process look the same, so recovery either never
resumes a `RUNNING` row or resumes live ones; and two engines can both execute a step, with the loser
finding out at the write, after its effects. The lease buys exclusive execution and safe takeover for: two
columns, a claim write on every wake and takeover, periodic renewal writes, a takeover delay of up to one
lease duration, the stop rule of obligation 3.3 and the exception to ADR-082.

**A park sequence number**, so that a wake targets one park: rejected, because `wake` takes only the
instance key and every waker and choreography mapper would have to carry the number.

**Loading every parked row at boot**: rejected. A wake loads the row anyway, and the in-memory cap would
leave the rows beyond it dependent on a second mechanism.

## Consequences

### Positive outcomes

- A restored instance runs under the scope and trace it was scheduled with.
- A graceful stop neither compensates nor loses an instance.
- Two engines on one store cannot both advance an instance's row.

### Trade-offs

- **One store write per step, plus admission**, and lease renewals; a wake costs a signal, a claim and a
  write. The path with persistence off takes none of them. The cost is measured in `exeris-benchmarks`; no
  figure is claimed.
- A crashed engine's instances wait up to one lease duration, plus a sweep interval, before takeover, and
  that time counts against their timeout.
- `schedule` fails when the store is unavailable, where it succeeds today.
- Behaviour changes needing `MIGRATION.md`: retries repeat steps; parked time no longer counts toward the
  timeout; `close` drains; the engine resumes rows on its own; a store without durable execution,
  including an application's own store or a decorator, refuses a scoped `schedule` that works today; a
  different tenant reusing the id of a scoped instance is refused; a wake of a running instance, or one
  that finds no free slot, is recorded instead of refused; no mixed-version operation.
- Record deconstruction patterns over `FlowSnapshot` break.
- The compensation stack is no longer append-only for an instance's life.
- The system-scope table holds isolation keys of every tenant, including `DEDICATED` ones.
- `FlowEngineStats` counts the parked instances this engine holds, not all rows in the store.

### What is NOT in scope

- The step deadline itself (#830), outcome routing (#582), parallel steps (#584).
- Span emission, sampling and export (RFC-2026-12-23, ADR-117). That work covers these flow events: claim
  and takeover, lost lease and conflict drop, failed checkpoint, retry scheduled, sweep pass (rows read,
  claimed, skipped, latency; ADR-013 §8), unbindable row and refused `Start`.
- Binding the publisher's scope on general event handlers: #872, ADR-101.
- Who may `wake` or look up an instance: the kernel does not authorise callers.

### Non-Goals

- Exactly-once execution.
- A lock service or coordinator outside the snapshot store (ADR-013 options B and D stay rejected).

### Risks and Assumptions

- **Assumes:** the database clock does not jump by a large part of a lease duration.
- **Assumes:** a step ends within the drain budget or honours interruption.
- **Reversed by:** a measurement showing per-step checkpoints unaffordable for a real durable workload.
- **Risk:** a step that kills the process repeats on every takeover. An operator sees repeated claim events.
- **Open for Enterprise:** how the off-heap context slab holds the new components.

## Implementation order

Separate pull requests, each cut from the integration branch after the previous one merged. None is
stacked. Each carries its own TCK cases, shown red first, and its own `flow.md` and `MIGRATION.md` text.

1. **#868** missing-table probe.
2. Shape and migration: the five components, the columns, JDBC codec, store capability, probe extension,
   round-trip TCK. No behaviour change. **Precondition:** ADR-117's `TraceContext` and its slot are merged.
3. **#872** event dispatch binds the publisher's scope. **Precondition:** the ADR-101 amendment defines
   how an event's isolation ordinal resolves to a `StorageContext`; `IsolationKeyRegistry` has no such
   lookup. It precedes #873, whose refusal of an unscoped `Start` would otherwise stop tenant choreography.
4. **#873** scope capture and rebinding, system-scope store access.
5. **#671** the state machine and the store operations: slot reservation, lease, fence, durable wake,
   failed-write rules, `COMPENSATING` resume, interrupted-step compensation, guard release.
6. **#866** drain, interrupt, release.
7. **#865** the deadline queue and retry.
8. **#874** wake-at and suspended time.
9. **#867** recovery sweep.

## Cross-references

- ADR-013: this amends §5 (a lease joins the version) and §6 (recovery sweeps for runnable rows and does
  not load parked rows with nothing due).
- ADR-062, ADR-064: resume guards unchanged; migration on restore now runs only under a claim.
- ADR-073: the ledger the migration goes through.
- ADR-082: the time seam; obligation 3.4 is its stated exception.
- ADR-101: needs the amendment named in obligation 5.6.
- ADR-117 and RFC-2026-12-23: the trace context (obligation 5.7).
- [docs/subsystems/flow.md](../subsystems/flow.md): describes current behaviour and changes only as each
  step lands.

## Engineering Protocol

The codebase is not compliant; this ADR is prescriptive. `AbstractSagaRecoveryTck`,
`AbstractFlowSchedulerTck`, `AbstractFlowChoreographyTck` and `AbstractDistributedFlowSnapshotStoreTck`
carry the obligations. Every row of the section 2 table has a case for its precondition, its writes and
its result. Lease, expiry and two-engine cases run against PostgreSQL as well as the heap store.
`FlowZeroAllocTck` stays green with persistence off. At least these cases exist:

| Case | Expected | Obligation |
|:--|:--|:--|
| Owner killed after create, before the first step | the instance is recovered | §1, 4.8 |
| `create` or `claim` commits and reports failure; instance dropped after a conflict | the lease is not renewed and expires | 3.3, 3.6 |
| `schedule` with no free slot | refused; no row | 3.9 |
| Owner killed between a claim-to-wake and `resume`, and after it | the wake is not lost | §2, 4.2 |
| Wake on a second engine racing the park checkpoint, in both orders | the instance resumes once; one delivery never satisfies two parks | 4.2, 4.3 |
| Two sweeps list one due row and it re-parks between their claims | the second claim is empty | §2 |
| Wake recorded during a step, then a step checkpoint, then park | the park is consumed | §2, 4.3 |
| Wake during a retry backoff | the failed step runs again; the wake waits for a park | 4.3 |
| External `park` during a step, then process death | the step runs again | 4.1 |
| Parked row needing migration, woken explicitly and by timer | resumes on the new version | 4.6 |
| Store fails on a step, park and terminal write | no further step, no compensation, no terminal effects until accepted | 3.6, 3.7 |
| Write commits and reports failure, then is repeated | accepted; terminal effects run once | §2 |
| Owner paused past its lease | starts no further step; its write is refused | 3.2, 3.3 |
| Death after a step's effect, takeover past the deadline | that step's compensation runs | 4.5 |
| Claim while a durable guard still holds a claim, `RUNNING` and 0.13 `PARKED` rows | the step runs | 4.4 |
| Two shutdowns with no checkpoint between them; claimed `PARKED` row released | no suspended time is lost | 6.2 |
| Restart of a scoped, traced instance | the step observes the same scope and trace context | 5.3, 5.7 |
| Sweep over parked v1 rows on a node hosting v2, nothing due | no row is written | 4.6, 4.8 |
| More parked rows than `maxConcurrentFlows`, one due beyond the cap | it fires | 4.8 |
| 0.13 `COMPENSATING` row met by sweep, `schedule`, `Start`, wake | refused each time | §1 |
| Store call as the first persistence access of a request thread | the request session is not pinned | 5.4 |
| Another tenant schedules the id of a scoped row, and of an unscoped one | refused; absorbed or run | 5.5 |
| Bridge `Start` refused permanently, and for capacity | dropped; propagated | 5.6 |
| Store without durable execution | today's writes; scoped `schedule` and `COMPENSATING` row refused | §7 |
| `close` with a finishing, an interrupted and a stuck step | released, released, lease expires | 6.5 |
| `close` interrupts a compensation, then restart | that compensation runs again; nothing below it was skipped | 6.5 |
| Terminal write commits and reports failure, and a renewal runs before the repeat | terminal effects run once | 3.3, 3.7 |
| Two wakes before one `resume`, then a second park | the second park waits; the step that checks its fact first does not park | 4.3 |

## Amendments

### A1 (2027-01-01, 1.0) — an explicit request finishes a never-leased rollback

**Context.** A null `lease_until` does not prove that 0.13 wrote the row: every write through `save`
leaves it null, including all writes under section 7.

1. **Section 1.** The never-leased `COMPENSATING` row reads: meaning "interrupted unwind of unknown origin;
   never executes forward"; who may act "`schedule`, `Start`; the sweep only reports it"; leaves by
   "`claim`".
2. **Section 2.** `claim` no longer excludes a never-leased `COMPENSATING` row. `listResumable` still flags
   it stranded, which means: the sweep does not claim it.
3. **Obligation 5.6.** "A `COMPENSATING` row the engine may not run" is removed from the permanent
   refusals.
4. **Section 7.** The refusal of `schedule` and `Start` on a `COMPENSATING` row is replaced by: both finish
   the unwind from the top of the recorded stack and end the instance `FAILED_ROLLEDBACK`; no step runs.
   Without a lease, two engines can do this at the same time.
5. **Rows written by 0.13.** `COMPENSATING`: not resumed by the sweep, which reports it. `schedule` or
   `Start` runs every compensation on its stack, including any 0.13 already ran. The stack may omit steps
   0.13 ran after the rollback was interrupted. An operator who wants neither checks the row before any
   producer can send a `Start` for it.
6. **Engineering Protocol.** "0.13 `COMPENSATING` row": the sweep reports it, a wake is refused, `schedule`
   and `Start` finish the unwind, no step runs. "Store without durable execution": only the scoped
   `schedule` is refused. `AbstractSagaRollbackTck` and `AbstractDurableFlowSnapshotStoreTck` join the
   suites that carry the obligations.
