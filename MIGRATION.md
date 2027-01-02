---
title: "Migration guide — Exeris Kernel (open-core)"
type: migration-guide
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-30
---

# Migration guide — Exeris Kernel (open-core)

The upgrade steps between kernel versions: what a consumer edits, sets or recompiles. What changed
and why is in [`CHANGELOG.md`](CHANGELOG.md) and the per-release notes under `docs/release/`.

This guide covers only changes that ask something of a consumer. A behaviour change that needs no
edit, a new feature, and the reasoning behind a change are in the release notes, so reading an
upgrade in full takes both documents: the steps here, the context there.

> **Versioning policy.** The kernel is `0.x` until 1.0.0 GA. Which SPI surfaces are `stable`,
> `preview` or `experimental`, and what each label commits to, is declared in
> [`docs/stability-matrix.md`](docs/stability-matrix.md). Core, Community and the Maven coordinates
> are not declared surfaces, so a minor release can change them; each such change is listed under
> the changelog's `### Breaking` and has a step here.

---

## 0.13.x → 1.0 — the JSON codecs no longer convert a value of the wrong type

This is the step for an application that uses the Community JSON codecs: request bodies, the responses a
`KernelWebClient` reads, and event payloads. Each value below was converted silently and is now refused:

| Was | Into | Became |
|:--|:--|:--|
| `12.7` | `int` | `12` |
| `12.7`, `true` | `String` | `"12.7"`, `"true"` |
| `1`, `"true"` | `boolean` | `true` |
| `"12"`, `"1.5"` | `int`, `BigDecimal` | `12`, `1.5` |
| `1`, `"1"` | an enum | the second constant |
| `""` | `Integer`, `LocalDate`, `UUID`, any non-`String` | `null` or empty |
| `20000`, `[2024,1,2]`, `"20000"` | a `java.time` type, `Date`, `Calendar` | a date or instant |
| `200`, `255` | `byte` | `-56`, `-1` |
| `1e400`, `16777217` | `float` | `Infinity`, `16777216` |
| `"2024-01-02T03:04:05"` | `LocalDate` | the date alone |
| `{"a":1,"a":2}` | anything | the last one |

1. **Fix the sender** where it is yours. A number is a JSON number, a string a JSON string, a date an
   ISO-8601 string.
2. **A remote service that sends numbers as strings** needs a customizer for the response scope, which
   leaves the other four strict. Register it in
   `META-INF/services/eu.exeris.kernel.community.json.JsonMapperCustomizer`:

   ```java
   public final class LenientResponses implements JsonMapperCustomizer {
       @Override
       public boolean appliesTo(JsonMapperScope scope) {
           return scope == JsonMapperScope.HTTP_RESPONSE_DECODE;
       }

       @Override
       public void customize(JsonMapperScope scope, JsonMapper.Builder builder) {
           builder.enable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                   .withCoercionConfig(LogicalType.Integer,
                           config -> config.setCoercion(CoercionInputShape.String, CoercionAction.TryConvert))
                   .withCoercionConfig(LogicalType.Float,
                           config -> config.setCoercion(CoercionInputShape.String, CoercionAction.TryConvert));
       }
   }
   ```

3. **An event whose field has changed type**, stored or in flight, needs the same for
   `JsonMapperScope.EVENTS`, or an upcast in the handler. Check this before upgrading a Kafka consumer
   with manual commit: a handler that lets the refusal out stops the consumer loop without committing, and
   the record stops it again at the next start. With auto commit, and on the in-memory `publish`, the
   event is not delivered again. `CommunityEventPayloadDecodeFailedEvent` records each refusal.
4. **To restore every conversion** for a scope:

   ```java
   @Override
   public void customize(JsonMapperScope scope, JsonMapper.Builder builder) {
       builder.disable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
               .enable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
               .disable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
               .enable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
       for (LogicalType type : LogicalType.values()) {
           builder.withCoercionConfig(type, config -> {
               for (CoercionInputShape shape : CoercionInputShape.values()) {
                   config.setCoercion(shape, null);
               }
           });
       }
   }
   ```

5. **A number written as a string by your own annotation** (`@JsonFormat(shape = STRING)`, common for
   64-bit ids) is refused when a kernel codec reads it back. Relax the scope as in step 2, or give the
   property a `@JsonDeserialize` of its own.
6. **Code that inspects the cause of a decoding failure** (request, response or event) finds a
   `BindingFailure` that names the failure, its line, column and path, instead of the Jackson exception.

---

## 0.13.x → 1.0 — the saga state table gains durability columns (ADR-116)

This is the step for a deployment with `flow.persistenceEnabled=true`, and for code that takes
`FlowSnapshot` apart. **The engine does not use the lease operations yet**: the columns are added and
the store can write them, while the engine saves and restores instances as before.

1. **Stop every 0.13 engine that shares the database, then migrate, then start 1.0.** A 0.13 engine
   does not know about leases.
2. **Apply `V1.0.0__add_saga_durability.sql`.** Start once with `persistence.runMigrations=true`,
   under a role that may `ALTER` `exeris_saga_state` and create indexes on it, or apply
   `db/migration/V1.0.0__add_saga_durability.sql` from the `exeris-kernel-community` jar yourself.
   Without it the boot fails, naming the missing columns. Existing rows are not rewritten by hand:
   they read as having no scope, trace context, timer, attempts or lease.
3. **Migrate tenant-routed tables too.** `JdbcFlowSnapshotStore` opens its connections under the
   context bound on the calling thread, so with `SEPARATED_SCHEMA` or `DEDICATED` isolation
   `exeris_saga_state` can also live in a tenant's schema or database. Apply the same script there:
   `persistence.runMigrations` and the boot check reach only the table that a connection opened
   without a tenant context resolves.
4. **Add the five components to record patterns** over `FlowSnapshot`: `scope`, `dueAt`,
   `suspendedAt`, `stepAttempts`, `traceContext`. Construction needs no change. A store of your own
   needs none either; it inherits `supportsDurableExecution() == false`. If it wraps another store it
   inherits `false` until it delegates the new methods.
5. **A test that saves to the heap `CommunityFlowSnapshotStore` twice** passes the stored
   `schemaVersion` the second time, or gets `EX-FLOW-7002`.

---

## 0.13.x → 1.0 — graph edge tables get an index on `target_id`

In SQL/PGQ mode, Community `registerEdges` creates an index on `target_id` for each registered edge table
that has none. No code changes. Two things happen on the first start after the upgrade.

**The build blocks writes.** While PostgreSQL builds the index, `INSERT`, `UPDATE` and `DELETE` on that table
wait, and so does `registerEdges`. For a large table, build the index before upgrading, once per schema
(`SEPARATED_SCHEMA`) or database (`DEDICATED`) that holds the table, outside a transaction block:

```sql
CREATE INDEX CONCURRENTLY follows_edges_target_id_idx ON follows_edges (target_id);
```

Registration counts any valid btree or hash index, not partial, whose first column is `target_id`, whatever
its name, and then issues no index DDL. A concurrent build that fails leaves an invalid index, which does not
count: drop it with `DROP INDEX CONCURRENTLY` and build it again.

**A role needs membership in the table's owning role and `CREATE` on its schema to build it.** Without
either, registration logs a warning naming the table and the statement, and continues. Run the statement as the table owner.

## 0.13.x → 1.0 — `ANY_VERSION` appends are not refused for contention

A caller that retried `EX-EVENT-6001` to get past a busy stream can drop that retry; its `append` now
waits instead, with no attempt limit.

An append that violates a constraint other than the key, such as a `CHECK` added to `exeris_event_log`,
now fails with `EX-EVENT-6001` under an explicit `expectedVersion` too. It was reported as the version
conflict `EX-EVENT-6008`. Code that handles that conflict by reading the head and appending again no
longer sees this case. The kernel's own table has no such constraint.

An `EventStreamAppender` binding of your own is held to this by `AbstractEventStreamAppenderTck`:
remove any attempt limit on `ANY_VERSION`.

---

## 0.13.x → 1.0 — `Subsystem.stop()` may be called without `start()`

This is the step for a `Subsystem` of your own.

1. Make `stop()` work after `initialize()` alone. The kernel now calls it when the boot fails or is stopped
   before the subsystem was started, when its `start()` threw, and when `DEGRADE` drops it. Until now it
   called `stop()` only while `isRunning()` reported `true`.
2. Release in `initialize()` whatever it has acquired before it throws. `stop()` is not called for it.
3. `KernelHealthMonitor.SubsystemState` has a new constant, `DROPPED`. Add it to an exhaustive `switch`.

---

## 0.13.x → 1.0 — `persistence.rlsEnabled` is `true` by default

This is the step for a deployment that does not set the key.

1. **Check the database role.** `SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname = current_user;`
   If either is true, the boot fails with `EX-PERS-5009`. The remedies are in the step for ADR-012 §4c.4
   below. A dedicated datasource is checked at its first request.
2. **On H2, or another database without session settings, set `persistence.rlsEnabled=false`.** The boot
   otherwise fails with `EX-PERS-5001`, and the cause names the key. The testkit fixtures set it, unless the
   system property `exeris.persistence.rlsEnabled` is set.
3. **Check a `search_path` that the connection sets itself.** The kernel runs `RESET search_path` on a
   connection opened for a `SHARED` or `DEDICATED` context. A value from the role, the database or the
   connection options is kept; one set by a statement on the connection is lost.
4. **Check a pooler between the kernel and PostgreSQL.** The keys belong to the session. A pooler in
   transaction mode can hand the next transaction another session.
5. **Policies read the keys as before.** A table without a policy behaves as it did.

---

## 0.13.x → 1.0 — `SEPARATED_SCHEMA` requires `persistence.rlsEnabled=true`

This is the step for a deployment whose tokens, or whose code, produce a `SEPARATED_SCHEMA`
`StorageContext`. With the key `false`, opening a connection under that strategy now fails
with `EX-PERS-5006`.

1. **Find out where your application's rows are, before changing anything.** It depends on whether
   `RlsConnectionInterceptor` was registered:
   - **With the key `false` and nothing registered,** no `search_path` was set, so unqualified table names
     resolved in the connection's default schema (normally `public`), not in the tenant's.
   - **With the interceptor registered by hand,** `search_path` was set to `<schema>, public`, so rows are
     in the tenant's schema where the table existed there, and in `public` where it did not.

   Every application table must exist in each tenant's schema: under `<schema>, public` a table missing
   there still resolves to `public`, without an error. Move tenant rows of application tables that are in
   `public` into the tenant's schema. Kernel tables (`exeris_saga_state`, `exeris_outbox`,
   `exeris_outbox_dlq`, `exeris_event_log`) are not part of the move: the kernel's migrations create them
   in the connection's default schema, and under a tenant context they are found through `public`, so that
   default schema has to be `public`.
2. **Set `persistence.rlsEnabled=true`.** It also publishes the session keys and applies the check on the
   database role: a `SUPERUSER` or `BYPASSRLS` role stops the boot with `EX-PERS-5009` (the step for
   ADR-012 §4c.4 below). A `SHARED` context with an isolation key is then served only with a
   `ConnectionInterceptor` registered, which the `persistence` subsystem does under this key.
3. **An engine built directly, outside the subsystem,** registers `RlsConnectionInterceptor` itself, with
   `PersistenceEngine.registerInterceptor`. Registering it by hand with the key `false` does not satisfy
   the precondition.
4. **Authors of a persistence engine outside this repository:** refuse a `SEPARATED_SCHEMA` context with
   `EX-PERS-5006` while `PersistenceConfig.rlsEnabled()` is `false`, before a connection is handed out,
   whatever interceptors are registered, and answer `UNKNOWN` from `connectionAffinity` for it. Bind
   `AbstractSeparatedSchemaPreconditionTck`.

---

## 0.13.x → 1.0 — a nested `TransactionalExecutor` call joins the enclosing transaction

This is the step for an application that calls an executor, directly or through repositories, from
inside `executeManaged`, `execute` or an isolated `inReadSession`.

1. **A nested call no longer commits on its own.** Outside a request, a nested `executeManaged` used
   to commit on a second connection even when the outer call failed afterwards. Audit or failure
   records that must survive the outer rollback move out of the callback: write them after the outer
   call has thrown, or use a connection of your own from `PersistenceEngine.openConnection()` outside
   a request scope. Inside a request, `openConnection()` returns the request's connection, which is
   already in the transaction.
2. **Catching a failure from a nested call no longer saves the outer transaction.** The outermost call
   throws `PersistenceProviderException` (SQLSTATE `25P02`). Where a failure is expected, test for
   the condition in SQL (`ON CONFLICT`, `EXISTS`) instead of catching it, or move the call outside
   the transaction. A `40001` or `40P01` is different: the outermost call retries it, also when your
   callback wraps it in a `RuntimeException` of its own, and after the last attempt it throws the
   `PersistenceProviderException` with your exception suppressed, not your exception. An exception of
   your own from a `query()` callback, such as "not found", does not doom the transaction: caught, it
   does not stop the commit.
3. **Remove nested calls the transaction cannot honour.** A stronger isolation level, `execute()`, a
   different `StorageContext` (`25001`) and a read-write `executeManaged` in a read-only transaction
   (`25006`) are refused. This includes a `query()` under another `StorageContext`, and any
   `executeManaged` inside an `execute()` callback that has begun its transaction.
4. **Do not call an executor write on a connection that already has a transaction** you, or a host
   framework, began. It is refused (`25001`) and the transaction is left open for its owner.
5. **Do not catch a failed statement and return from the callback.** This applies without nesting too.
   PostgreSQL aborts the transaction at the failed statement and turns the `COMMIT` into a rollback;
   that used to be reported as success, and now `commit()` throws (`25P02`). Test for the condition in
   SQL instead (`ON CONFLICT`, `EXISTS`).

---

## 0.13.x → 1.0 — a `$N` placeholder binds by its number

This is the step for SQL passed to `PersistenceConnection.prepare` whose placeholders are not written
`$1, $2, …` once each in ascending order, or stand beside a `?` marker.

1. **Bind each number once.** `WHERE owner = $1 OR editor = $1` used to need `bindUuid(0, id)` and
   `bindUuid(1, id)`. Index 0 now fills both, and the second call fails because the statement has no
   `$2`. Remove it, and renumber the binds that followed it.
2. **Bind by number, not by position.** For `SET name = $2 WHERE id = $1`, index 0 is now `id`. Code
   that bound in the order the placeholders stood must swap its indexes. Where the two types are
   compatible nothing fails, so search for these statements rather than waiting for an error.
3. **Close gaps.** `$1, $3` is refused with `EX-PERS-5003`.
4. **Do not mix `?` with `$N`.** Such a statement is refused with `EX-PERS-5003`. Number every
   parameter. SQL that uses only `?` still binds by position.

---

## 0.13.x → 1.0 — a row-returning write outside a transaction is committed

A data-modifying statement run through `executeQuery` outside a transaction is now persisted (see
`CHANGELOG.md`). Steps 1 and 2 are for an application, steps 3 and 4 for an out-of-repo TCK binding.

1. **Run a write that returns many rows inside `executeManaged`.** A standalone one is read into
   memory in full before the commit, with no bound, so a large `DELETE ... RETURNING *` can fail
   with `OutOfMemoryError` and leave nothing deleted. Inside a transaction the cursor is kept.
2. **Do not run a standalone `executeQuery` write while a standalone cursor or `FOR UPDATE` lock is
   open on the same connection.** The commit releases the locks, and the cursor fails at its next
   fetch from the server. Wrap such a loop in `executeManaged`.
3. **`AbstractPersistenceEngineTck`: check the statement hooks against your database.** Override
   `rowReturningInsertSql` and `rowReturningDeleteSql` if it spells them differently, and return an
   empty value only if `executeQuery` cannot run such a statement. Override `commitFailingWrite` if
   it has deferred constraints; its four cases are skipped otherwise.
4. **`AbstractTransactionalExecutorTck`: a stub engine must commit a standalone `executeUpdate`.**
   A new case writes inside `query()`, throws, and counts the row.

---

## 0.13.x → 1.0 — TLS sessions count against the memory budget

This is the step for a deployment that serves or dials TLS and sizes `memory.offHeapBudgetBytes`
closely. Each TLS connection's session memory, at least 4 KiB, is now part of the kernel allocator's
live bytes, so allocator statistics read higher and memory pressure starts sooner. Add it to the
budget for your peak connection count.

---

## 0.13.x → 1.0 — `TelemetrySettings` gains two components (ADR-117)

This is the step for code that takes `ConfigProvider.TelemetrySettings` apart, and for a
`ConfigProvider` implementation that wants to honour the two new keys.

1. **Add the two components to record patterns.** A pattern over `TelemetrySettings` names seven
   components: `jfrEnabled`, `metricsEnabled`, `tracingEnabled`, `nodeId`, `region`,
   `traceSamplingRatio`, `inboundTracePolicy`.
2. **Construction needs no change.** `new TelemetrySettings(jfr, metrics, tracing, nodeId, region)`
   samples every locally decided trace (`1.0`) under `InboundTracePolicy.CONTINUE`. A provider of its
   own that reads `telemetry.traceSamplingRatio` and `telemetry.inboundTracePolicy` passes both to the
   seven-argument constructor, which refuses a ratio outside `[0.0, 1.0]` and a `null` policy.
3. **Check an existing deployment for the two key names.** With `CommunityConfigProvider`, a set
   `telemetry.traceSamplingRatio` that is not a number in `[0.0, 1.0]`, or a set
   `telemetry.inboundTracePolicy` other than `CONTINUE`, `TRUSTED` or `RESTART`, fails the boot with
   `EX-CFG-1002`.

---

## 0.13.x → 1.0 — a saga interrupted by a close or mid-rollback is recovered, not undone or run forward

This is the step for an application that runs flows with compensations.

1. **Resume interrupted sagas after a restart.** Closing the engine used to roll back a saga whose step
   threw under the interrupt. Its row now stays as last persisted, so a `PARKED` saga waits after the
   restart. Only a wake resumes it: `schedule` and a `Start` are absorbed for a parked instance. It then
   runs **forward** from the step after that park, so steps that had finished since the park run again.
   Nothing undoes it unless a later step fails.
   **With an `IdempotencyGuard` of your own that outlives the engine**, call its `releaseInstance` before
   you resume a saga after a crash, after a `close()` that returned while a step was still running, or after
   `eu.exeris.kernel.flow.ClaimReleaseFailed`. A claim left behind makes the engine skip that step.
2. **A saga without a row is no longer compensated at close**, with persistence off or before its first
   park. Nothing recovers it: schedule it again after the restart, and it runs from its first step.
3. **Finish interrupted rollbacks at startup.** A `COMPENSATING` row is finished by scheduling its
   instance under the definition version it names; it used to run forward. `docs/subsystems/flow.md`,
   *Compensation Failure Handling*, shows how to find such rows with `FlowSnapshotStore.listResumable`.
   **Rows left `COMPENSATING` by 0.13:** scheduling the row, or a redelivered `Start` for it, runs every
   compensation on its stack, including any that 0.13 already ran. The stack may also omit steps that
   0.13 ran after the rollback was interrupted, and those are not compensated. Check these rows by hand
   before a producer can send a `Start` for them.
   Keep the definition version that a `COMPENSATING` row names deployed: such a row is not migrated.
4. **Make compensations idempotent.** An interrupted rollback runs again from the top of its stack. Without
   a `COMPENSATING` row the closing engine repeats the compensation it interrupted and finishes the rest,
   which can go on after `close()` has returned.
5. **Send a refused wake again.** A `wake` refused at `maxConcurrentFlows` leaves the saga parked. A wake
   that was accepted while a run held the instance and then found no slot is dropped with
   `eu.exeris.kernel.flow.DeferredWakeFailed`, which names the instance; the next wake resumes the saga
   by one park, not two.
6. **Bind `AbstractSagaRollbackTck`** if you maintain a flow engine or a snapshot store of your own. Its
   two methods are abstract; `AbstractSagaRecoveryTck` asks for nothing new.

---

## 0.13.x → 1.0 — HTTP header fields are written as ISO-8859-1

This is the step for a handler or a client caller that puts anything but printable ASCII into a header
value.

1. **Text outside ISO-8859-1 has to be encoded by you.** A value holding a char above `U+00FF`, such as
   `Ł` or an emoji, was sent as UTF-8 on HTTP/2; `respond` now throws `IllegalArgumentException` on
   both protocols, and so does `HttpClientEngine.send` for a request field. Use the encoding the field defines (RFC 8187 `filename*=`, percent-encoding), or,
   where the peer expects raw UTF-8 octets, pass
   `new String(text.getBytes(UTF_8), ISO_8859_1)`.
2. **`U+0080`–`U+00FF` changes on the wire.** On HTTP/2 it was two UTF-8 octets and is now one. A value
   echoed from a request needs nothing: it already holds one char per octet.
3. **Control characters other than `HTAB` are refused**, on HTTP/2 as well as HTTP/1.1.
4. **A client reads obs-text octets as `U+0080`–`U+00FF`**, not `U+FFFD`. A peer that sends UTF-8 is
   re-read with `new String(value.getBytes(ISO_8859_1), UTF_8)`.

---

## 0.13.x → 1.0 — the standalone transport takes its `StreamHandler` from a slot

This is the step for a deployment that sets `transport.mode` or `network.transportMode`. Such a boot failed
before unless the host had bound a `MEMORY_ALLOCATOR` around it, and then dropped every stream.

1. **Bind the handler around `boot()`** for `SERVER` and `DUAL`; without it the boot is refused. `CLIENT`
   needs none.

   ```java
   ScopedValue.where(TransportKernelProviders.TRANSPORT_STREAM_HANDLER, handler)
           .run(() -> KernelBootstrap.builder().build().boot(app::main));
   ```

2. **Do not call `setStreamHandler` from `kernelMain`**: the engine has started and refuses it.
3. **Remove a hand-bound allocator** around `boot()`; the kernel's own is used.
4. **A `CLIENT` engine now sees the kernel's crypto provider**, so its connections speak verified TLS. Name a
   private authority with `crypto.tls.client.trustFile`. `-Dexeris.transport.tls=false` declines TLS for this
   engine and for every other listener and client in the JVM, the HTTP server included.
5. **Give the two listeners different ports** where HTTP runs too: `transport.port` defaults to
   `network.port`, and setting `network.port` also starts the HTTP server. Equal `transport.port` and
   `http.port` refuse the boot.

---

## 0.13.x → 1.0 — the `DEDICATED` cases have a TCK suite of their own

This is the step for a driver that binds `AbstractPersistenceEngineTck`.

1. **Remove the overrides** of `createEngineWithDedicatedConfig`,
   `createEngineWithDedicatedRlsEnabledConfig` and `dedicatedKey`; they no longer exist.
2. **A driver that supports `DEDICATED` binds `AbstractDedicatedRoutingTck`.** Its Javadoc lists what
   the binding supplies: a shared and two dedicated databases, each seeded with a marker row, two engine
   factories and a `TransactionalExecutor` factory.

---

## 0.13.1 → 0.13.2 — Kafka engine: `close()` is terminal and `stop()` waits for the consumer loop

This is the step for an application that uses `exeris-kernel-community-kafka` and stops or closes the
engine itself. An application that lets the kernel's shutdown close the engine has nothing to edit.

1. **Do not start an engine again after `close()`.** `KafkaEventEngine.start()` after `close()` throws
   `IllegalStateException`. On 0.13.1 it started a consumer loop, but `close()` had closed the producer,
   so every publish failed. Create a new engine instead. `EventLoop.stop()` followed by `start()` on an
   engine that was not closed is unchanged, except that a `start()` made while the loop is still
   stopping is refused with `EX-EVENT-6001`.
2. **Allow for a longer `stop()` and `close()`.** Both wait for the consumer loop to finish the handlers
   in flight, flush the producer, commit in manual-commit mode and close the consumer, for up to twice
   `closeTimeout` plus one poll timeout plus one second (61.25 s with the defaults), and interrupt the
   loop only after that. On 0.13.1 `stop()` interrupted the loop at once and waited at most 5 s. A
   caller that holds a deadline around `stop()` or `close()`, for example a container's termination
   grace period, either raises the deadline or lowers `events.kafka.close-timeout-ms` (default
   `30000`).

---

## 0.12.x → 0.13 — the reference policy raises when the tenant key is absent (ADR-012 §4c.3)

The kernel still publishes `exeris.tenant_id` as `''` for a context that declares no tenant and still
does not refuse such a context. The reference policy now decides that a statement against a scoped table
fails, where it used to return an empty result and let `WITH CHECK` admit a row owned by the empty tenant.

**Who is affected.** A deployment that copied the reference policy from `RlsConnectionInterceptor` or
`docs/subsystems/persistence.md`, and an out-of-repo binding of `AbstractSharedScopeAccessMatrixTck` or
`PersistenceIsolationLeakTck`. The kernel ships no DDL, so nothing changes until you change the policy.

1. **Install the function** once per database (the kernel does not):

   ```sql
   CREATE FUNCTION public.exeris_required_setting(key text) RETURNS text
     LANGUAGE plpgsql STABLE AS $$
   DECLARE v text := current_setting(key, true);
   BEGIN
     IF v IS NULL OR v = '' THEN
       RAISE EXCEPTION 'session key % is not published', key USING ERRCODE = 'insufficient_privilege';
     END IF;
     RETURN v;
   END $$;
   ```

2. **Alter the owner policy** on every scoped table with a `TEXT` tenant column. Where the table also
   carries a shared-scope tag, keep the tag clause from the previous section:

   ```sql
   ALTER POLICY tenant_isolation ON table_name
     USING (tenant_id = (SELECT public.exeris_required_setting('exeris.tenant_id')))
     WITH CHECK (tenant_id = (SELECT public.exeris_required_setting('exeris.tenant_id'))
                 AND COALESCE(shared_scope, '') IN ('', current_setting('exeris.shared_scope', true)));
   ```

3. **On a `uuid` tenant column, drop the `NULLIF`.** A policy written as
   `tenant_id = NULLIF(current_setting('exeris.tenant_id', true), '')::uuid` returns an empty result for
   an absent tenant; the unguarded `tenant_id = current_setting('exeris.tenant_id', true)::uuid` raises
   on `''` and is the conforming form. The shared-scope arm keeps its `NULLIF`.
4. **Expect the new failure.** A statement against a scoped table from a context that declares no
   tenant (`ImmutableStorageContext.GLOBAL`, a `permitAll()` route, a handler outside any request) fails
   with `EX-PERS-5003` (SQLSTATE `42501`; `22P02` for the `uuid` cast) instead of returning an empty
   result. A system path that touches only kernel-owned tables, which carry no policy, is unaffected.
   A path that needs a scoped table without a tenant must bind a tenant context, or the deployment adds
   an explicit arm for it, which is a deployment decision the reference does not make.
5. **Bind the TCK.** `AbstractSharedScopeAccessMatrixTck` gains four cells and the template method
   `tenantlessOwner()`, which names the owner-column value an unpublished key would match (`""` for a
   text column); its default throws, so a binding that does not override it fails the write cell
   instead of skipping it. `PersistenceIsolationLeakTck` gains the same read and write refusals through
   its existing template methods and needs no new override.

---

## 0.12.x → 0.13 — the shared-scope reference policy pins the tag on write (ADR-012 §4c.2)

The reference `tenant_isolation` policy used to pin only `tenant_id` on write, so an owner could insert or
update its own row carrying any `shared_scope` value, including a scope its request does not hold. Its
`WITH CHECK` now pins the tag too.

**Who is affected.** A deployment that copied the reference policy from `RlsConnectionInterceptor` or
`docs/subsystems/persistence.md`, and an out-of-repo binding of `AbstractSharedScopeAccessMatrixTck`.
The kernel ships no DDL, so nothing changes until you change the policy.

1. **Replace the `WITH CHECK` of the owner policy** on every table that carries a shared-scope column:

   ```sql
   ALTER POLICY tenant_isolation ON table_name
     WITH CHECK (tenant_id = current_setting('exeris.tenant_id', true)
                 AND COALESCE(shared_scope, '') IN ('', current_setting('exeris.shared_scope', true)));
   ```

   On a `uuid` tag column, use this `WITH CHECK` instead. The `TEXT` clause above does not apply: it
   casts `''` to `uuid` and `CREATE POLICY` / `ALTER POLICY` fails with SQLSTATE `22P02`
   (`invalid input syntax for type uuid: ""`).

   ```sql
   ALTER POLICY tenant_isolation ON table_name
     WITH CHECK (tenant_id = current_setting('exeris.tenant_id', true)::uuid
                 AND (shared_scope IS NULL
                      OR shared_scope = NULLIF(current_setting('exeris.shared_scope', true), '')::uuid));
   ```

2. **Expect the new failure.** An insert or update that tags a row with a scope the request does not
   publish, or that leaves a scope tag in place from a request lacking that scope, fails with
   `EX-PERS-5003` (SQLSTATE `42501`), on a `uuid` tag column as on `TEXT`. To stop sharing such a row, re-tag
   it to `''` (or `NULL` where the column allows it; `NULL` only on `uuid`), which the policy admits.
3. **Bind the matrix TCK.** An implementation of `AbstractSharedScopeAccessMatrixTck` overrides the new
   `retagScope(StorageContext, String, String)`, which sets a row's tag (`null` for none) and returns the
   affected row count or throws `PersistenceProviderException`. The default throws
   `UnsupportedOperationException`, so a binding that does not fails the tag cells instead of skipping them.

---

## 0.12.x → 0.13 — RLS deployments must not connect as a role that bypasses RLS (ADR-012 §4c.4)

A deployment with `persistence.rlsEnabled=true` on PostgreSQL stops booting with `EX-PERS-5009` when its
database role is a superuser or has `BYPASSRLS`: such a role skips every policy, `FORCE`d ones included.
Local quick-starts that connect as `postgres` are affected.

1. **Preferred: connect as an ordinary role.** `ALTER ROLE app_user NOSUPERUSER NOBYPASSRLS;`, or create a
   dedicated login role for the application and keep the owner role for migrations.
2. **Or consent explicitly.** Set `persistence.rlsAllowBypassRole=true`. The engine boots, logs an ERROR line
   and emits the JFR event `eu.exeris.kernel.persistence.RlsBypassRole` on every boot.
3. **A dedicated datasource is checked at its first request**, not at boot, with the same code; the consent
   key of the main engine applies to it.
4. **A role probe that cannot run** (`pg_roles` unreadable) is refused with `EX-PERS-5001`, whatever the key says.
5. **An Enterprise persistence binding that installs a row-level-security interceptor adopts the contract.**
   `AbstractRlsBypassRoleCheckTck` is the suite.

---

## 0.12.x → 0.13 — `write` blocks at the outbound bound, `queueWrite` never waits, `TransportConfig` gains a component (ADR-007, ADR-071)

A Community stream now honours the backpressure `TransportStream#write` documents. It holds at most
`transport.maxQueuedWriteBytes` (default 262144) bytes its peer has not taken, and a `write` that finds
the bound reached parks its caller until half of it has drained or the stream ends. It never parks a
reactor thread.

1. **Do not hold a lock across `write`.** A thread that parks in `write` while holding a monitor or a
   lock orders every other sender behind a slow peer. Send through `queueWrite` instead, which never
   waits for the peer, and bound the loans you have handed over and not yet seen released: the
   transport releases a loan once its bytes have left the stream's queue, or when the stream ends, and
   not before.
2. **Expect `IllegalStateException` from a second blocking writer.** One thread at a time may park as a
   stream's writer; a second that would park is refused. A write that throws after parking may already
   have queued a prefix of its source.
3. **Set the bound for your load.** `transport.maxQueuedWriteBytes` fills `TransportConfig#maxQueuedWriteBytes()`
   at the transport subsystem and at the HTTP and WebSocket listeners. `-1` restores the unbounded queue;
   `0` and other negatives stop the boot. With `transport.idleTimeoutMillis = 0` a writer to a peer that
   never reads waits until the stream is closed or reset.
4. **A `TransportConfig` built in code gets the default bound.** The nine-argument constructor that
   `maxActiveStreams` introduced and the eight-argument one before it stay, and both apply 256 KiB, so
   an embedded host is protected without a change and a host that wants the old behaviour passes `-1`
   through the ten-argument canonical constructor. The record gained a component, so a record
   deconstruction pattern over `TransportConfig` or reflection over `getRecordComponents()` sees ten
   components; no gate reports that.
5. **An implementor of `TransportStream` must make `queueWrite` non-waiting.** It returns once the loan
   is in the stream's outbound order, apart from a wait for the connection to finish being established
   (reported as `EX-NET-4003`), and releases the loan once its bytes have left the queue or the stream
   ends. A transport that sends synchronously inside `queueWrite` fails
   `AbstractTransportStreamTck.QueueWriteDoesNotWait`. A transport that bounds its outbound overrides
   `supportsWriteBackpressure()` to opt into `WriteBackpressure`.

---

## 0.12.x → 0.13 — a send to a peer that ended the stream throws the closed-stream signal

A `write` or `queueWrite` on a Community TCP or TLS stream whose peer reset or closed it, or ended the TLS
session with `close_notify`, throws `TransportStreamClosedException` (`EX-NET-4008`) instead of
`TransportException` (`EX-NET-4002`). It extends `IllegalStateException`, so a catch of that type keeps
working; a catch of `TransportException` around a send does not see the peer's end any more.

1. **Catch `TransportStreamClosedException` around sends.** Treat it as the end of the connection, as you
   treat the same type from `read` and from a send on a closed stream. A send failure that is not the peer's
   end is still `TransportException`.
2. **Read the transport failure from the cause.** The `EX-NET-4002` failure is available through
   `getCause()`, and its own cause is the I/O failure when there is one.
3. **An Enterprise transport that binds `AbstractTransportStreamTck` adopts the contract.** A send after the
   peer's `reset(long)` has to fail first with `EX-NET-4008`; the suite has a case for it.

---

## 0.12.x → 0.13 — entitlement-requiring artifacts: a class, a manifest in every environment, a developer licence (ADR-088, ADR-089)

Five changes land together, and an artifact that registers an `EntitlementRequirement` is affected by all of them.

1. **Implement `entitlementClass()`.** `EntitlementRequirement` has a new abstract method with no default. A
   commercial artifact returns the commercial class; an enterprise-private artifact returns the other:

   ```java
   @Override
   public EntitlementClass entitlementClass() {
       return EntitlementClass.COMMERCIAL;   // or ENTERPRISE_PRIVATE
   }
   ```

   The class applies to every identifier `requiredCapabilities()` returns. An artifact whose identifiers differ in
   class registers one provider per class; one identifier under two classes fails the boot with `EX-LIC-0008`.
2. **Give every environment a manifest.** A kernel with an `EntitlementRequirement` on its classpath and no
   license manifest now stops with `EX-LIC-0005` in every environment, `development` and `staging` included. It
   used to boot under the Community contract with a warning outside the production classes. A deployment that
   has no manifest for a non-production environment obtains one: `production`, `staging` and the other
   environments are covered by a licence signed by the production or the enterprise key, and local development
   and CI by a developer licence. A kernel that carries no entitlement-requiring artifact is not affected.
3. **The developer licence.** A developer licence is a manifest signed by the developer key. It is valid for
   `development` only, for at most 30 days (`issuer.issuedAt` to `validUntil` plus the grace period), and runs
   the kernel at no more than 50 requests per second and 10 connections: a request over the limit is answered
   `429` with `Retry-After: 1`, a connection over it is closed at accept, and every HTTP response carries
   `Exeris-License: development`. It cannot be used to run `staging` or `production`; the gate refuses a declared
   environment outside the signing key's scope with `EX-LIC-0009`. Renew it before it expires: a developer
   manifest past its window stops the boot with `EX-LIC-0003`. Bind it with `license.manifest.path`
   (`-Dexeris.license.manifest.path` or `EXERIS_LICENSE_MANIFEST_PATH`) or place `license-manifest.json` in the
   working directory.
4. **Rename `requiresEntitlement()`.** `ExecutionEnvironment.requiresEntitlement()` is now `isProductionClass()`;
   change the call and nothing else, it answers the same set of environments. It no longer decides whether a
   manifest is needed.
5. **A manifest signed by `exeris-root-2026-k1` no longer verifies.** The key is retired and resolves to
   `EX-LIC-0002`; manifests are signed by the production, developer or enterprise key of the 2026 epoch.

`IssuerKeyResolver.of(...)` gives every key the unrestricted enterprise scope. A test manifest that sets
`enforcementRules.workloadEnvelope` to `HARD` and is verified through it now fails with `EX-LIC-0001`, because a
key with no workload ceiling may not sign that rule; use `IssuerKeyResolver.ofScoped(...)` with a developer-scoped
key for such a manifest.

A test of your own that boots `KernelBootstrap` with an entitlement-requiring artifact on the classpath binds
a developer licence, or stops running the real gate, or it fails with `EX-LIC-0005`. Code that calls
`IssuerKeyResolver.resolve` as a lambda returns a `TrustedIssuerKey` now; `IssuerKeyResolver.of` is unchanged.

---

## 0.12.x → 0.13 — contract gate: one license manifest on the classpath (ADR-088)

The contract gate reads `license-manifest.json` from the classpath when `license.manifest.path` is unbound
and the working directory holds none. It used to take the first one in classpath order; more than one
distinct manifest now fails the boot with `EX-LIC-0001`, the message listing every URL.

1. **Find the second manifest.** The message names each URL; a dependency jar that bundles its own
   `license-manifest.json` is the usual source.
2. **Choose one.** Remove the stray file from the packaging, or bind `license.manifest.path`
   (`-Dexeris.license.manifest.path` or `EXERIS_LICENSE_MANIFEST_PATH`) to the manifest to use. A bound path is
   read alone, so the classpath is not consulted and the check does not apply.

---

## 0.12.x → 0.13 — a finished saga keeps its snapshot row (ADR-013 A1)

With a snapshot store bound, the flow engine writes a `COMPLETED` snapshot over a finished saga's row
whatever `terminalCatalogMaxSize` is, and never deletes it; 0.12 deleted the row on completion when the
catalog was unbounded, the default. A `Start` redelivered after a restart is now absorbed while that row
exists, where it used to run the saga again.

**What to change.** Nothing breaks, but the table grows. `exeris_saga_state` gains one row per finished
saga, kept until you delete it, so a deployment on `JdbcFlowSnapshotStore` needs a purge job:

```sql
DELETE FROM exeris_saga_state
 WHERE state IN ('COMPLETED', 'FAILED_ROLLEDBACK') AND last_update < ?
```

`idx_exeris_saga_state_parked (state, last_update)` serves it, and `last_update` is the completion wall
time.

**Retention rule.** Keep terminal rows at least as long as broker retention plus the worst consumer lag
of anything that can send a `Start`. Deleting a row lets that instance id run again, so a purge shorter
than that window reopens the redelivery the row closes.

**Heap store.** The default `CommunityFlowSnapshotStore` holds one snapshot per finished saga for the life
of the process, so a long-running process on it grows within that process. Bind a durable store, or
restart the process, to bound it.

A custom `FlowSnapshotStore` has to accept and return a snapshot in any `FlowState`, and nothing in the
engine calls its `delete` any more. Out-of-tree `AbstractSagaRecoveryTck` bindings are described in the
stability matrix note on `spi.flow`.

---

## 0.12.x → 0.13 — embedding hosts: disable the kernel's shutdown hook (ADR-007 §5)

`KernelBootstrap.boot()` now registers one JVM shutdown hook that runs `KernelBootstrap.shutdown()`, so a
standalone process stops its subsystems in order on `SIGTERM`. A host that embeds the kernel and already
stops it from its own lifecycle must opt out, or one `SIGTERM` starts two stop sequences.

1. **Disable the hook if your host owns the lifecycle.** In the release that adopts 0.13:

   ```java
   KernelBootstrap.builder()
           .registerShutdownHook(false)
           // ...
           .build();
   ```
2. **Stop the kernel with the typed call.** Call `KernelBootstrap.shutdown()` from your lifecycle in place of
   a reflective lookup or `close()`. It is idempotent and returns after the stop completed.
3. **Interrupt a stuck boot thread before `shutdown()`.** Called while `boot()` is still initializing or
   starting subsystems, `shutdown()` records the request and waits for the boot to unwind; it does not
   interrupt the boot thread. A host that aborts a startup that hangs interrupts (and optionally joins) its
   boot thread first, then calls `shutdown()`.
4. **`Subsystem.stop()` implementers.** `stop()` may run on a thread with none of the kernel's `ScopedValue`
   bindings (the hook's thread or your lifecycle thread), so it acts on references captured in
   `initialize()` or `start()` and does not read `KernelProviders`. It must not call `System.exit`,
   `Runtime.exit` or `Runtime.halt`.
5. **One boot at a time.** A second `boot()` on a `KernelBootstrap` instance that is still booting throws
   `IllegalStateException`. Booting again after `boot()` returned is unchanged.

---

## 0.12.x → 0.13 — events: a tenant publish needs a registered key (ADR-101)

Publishing under a tenant's `StorageContext` now stamps the event with that tenant's isolation ordinal,
and an ordinal exists only for a key the engine has been told about. This is the step for an application
that publishes under a tenant context.

1. **Register every tenant key before the first publish under its context.** The engine's registry is
   reached through `EventEngine.isolationRegistry()`, and the ordinal is one you choose and keep for the
   life of the deployment:

   ```java
   EventEngine engine = KernelProviders.EVENT_ENGINE.get();
   engine.isolationRegistry().register(IsolationKeySpec.of("tenant-a", 101));
   ```

   Use the same key-to-ordinal mapping on every node, and do not reuse an ordinal for a different key.
   Registration is idempotent for an identical spec, and a conflict raises `EX-EVENT-6012`.
2. **Expect `EX-EVENT-6009` for an unregistered key.** A publish under a bound key that is not registered
   is refused with `EX-EVENT-6009`, reason `"unregistered-isolation-key"`. Before 0.13 it was accepted.
   This is the behaviour, with no escape hatch: an accepted publish under a key the engine does not know
   would be delivered to unscoped subscribers only, which is the fail-open reading this change removes.
   Code that publishes from a request or job bound to a tenant (for example, an authenticated request
   handled by `SecurityInterceptor`, or a job restored with `CapturedContext`) sees the refusal on its
   first such publish, so register the keys before the first request is served.
3. **Scoped subscribers.** A subscriber serving one tenant calls `EventBus.subscribeScoped`, made under
   that tenant's bound context. `EventBus.subscribe` is unchanged and still receives every event. The
   scoped call refuses with `EX-EVENT-6011` when no key is bound, the bound key is empty, or the key is not
   registered.
4. **Schema.** Migration `V0.13.0__add_event_isolation_ordinal.sql` adds `isolation_ordinal INT NOT NULL
   DEFAULT 0` to `exeris_outbox` and `exeris_event_log` through the schema ledger. Existing rows read as
   unscoped. No consumer edit is needed.

---

## 0.12.x → 0.13 — HTTP/2 header values reach handlers one char per octet (ADR-071)

The HTTP/2 decoder hands each header name and value to the handler one char per octet received
(ISO-8859-1), as the HTTP/1.1 parser always has. Before, HTTP/2 decoded them as UTF-8 and replaced an
invalid sequence with U+FFFD, so the same request reached a handler as different Strings over HTTP/1.1
and HTTP/2. Names are lowercase ASCII tokens, so only values outside ASCII are affected.

1. **Find handlers that read non-ASCII header values.** A value sent as UTF-8 `é` (`C3 A9`) arrives as
   `Ã©`. If the handler expects UTF-8 text, decode the octets:

   ```java
   String text = new String(value.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
   ```

2. **Nothing changes for ASCII values**, which are what HTTP field values carry in practice; and a value
   carrying obs-text octets now reaches the handler unchanged instead of as U+FFFD.

## 0.12.x → 0.13 — the Community OIDC validator reads each JWKS key's `use` and `alg` (ADR-040 A1)

The Community validator installs a JWKS key only when it can verify tokens with it: `use` absent or
`sig`, an RSA key whose `alg` is absent or `RS256`, or an Ed25519 `OKP` key whose `alg` is absent,
`EdDSA` or `Ed25519`. A `kid` that two such keys publish is installed for neither. Before, `use` and
`alg` were ignored, so a key published for encryption, or under another algorithm, verified RS256
tokens.

1. **Check the issuer's JWKS.** Fetch the document and confirm that the key that signs your tokens
   has `use` absent or `sig`, an `alg` absent or matching its type, and a `kid` no other signing key
   shares. A token signed by a key that fails this is refused with `EX-SEC-2002`.
2. **Ed25519 keys are now honoured.** A JWKS that already publishes an Ed25519 key has tokens signed
   by it accepted. The key comes from the issuer you configured.

## 0.12.x → 0.13 — graph: multi-hop paths, explicit shortest path and refused traversals (ADR-102)

`…spi.graph` is `preview`, and 0.13 changes its shape for implementers and its behaviour for callers.
This section covers both.

1. **An out-of-tree `GraphSession` implements three methods.** `traversePath(GraphPathSpec)` returns the
   node ids a multi-hop path reaches (`List<UUID>`). `streamPathJson(GraphPathSpec)` returns the same
   result as a JSON `LoanedBuffer`. `findShortestPath(GraphEdgeDescriptor, UUID, UUID)` is abstract. The
   two-argument `findShortestPath(UUID, UUID)` is a default that throws `GraphQueryException`
   (`EX-GRPH-5002`, query type `SHORTEST_PATH`), so an implementation can no longer inherit a
   descriptor-less shortest path.
2. **An out-of-tree `GraphDialect` implements `buildPathQuery(List<GraphHop>)`.** `buildMatchQuery` and
   `buildMultiHopQuery` are expressed through it on both Community dialects. Their result column is `id`,
   where it was `target_id`, and the SQL binds the start node through `CAST($1 AS uuid)` in a leading CTE.
   A caller that reads the column of a transpiled query by name moves to `id`.
3. **Callers of shortest path pass a descriptor.** Replace `findShortestPath(source, target)` with
   `findShortestPath(edge, source, target)`. The two-argument form is refused, and deprecated for removal.
4. **Traversals honour the descriptor's direction.** `traverseBreadthFirst` and `streamBfsJson` with an
   `INCOMING`, `BOTH` or bidirectional descriptor return a different set than in 0.12. A caller that
   relied on the 0.12 result uses an explicit `OUTGOING` descriptor.
5. **Expect two new refusals on Community.**
   - A traversal whose path bound (`Σ maxRepeat`, or `maxDepth` for breadth-first) exceeds 64 is refused
     before any I/O with `EX-GRPH-5002`, query type `PATH_LIMIT`.
   - A traversal under a tenant context the backend cannot scope is refused before any I/O:
     - SQL/PGQ serves `SEPARATED_SCHEMA` and `DEDICATED`, and refuses `SHARED`, or any tenant context
       when no `PersistenceEngine` is bound;
     - Cypher refuses every tenant context;
     - system-scope callers are unaffected.
6. **TCK bindings.** A binding of `AbstractGraphSessionLiveContractTck` implements
   `scopableStrategies()` and `tenantContexts(IsolationStrategy)`, and an implementation that cannot scope
   a traversal refuses it.

## 0.11.x → 0.12.x

Where each `### Breaking` entry of [`CHANGELOG.md`](CHANGELOG.md#0120--2026-09-30) is handled:

| Changelog `### Breaking` entry | Step |
|:--|:--|
| core: `HttpRouter.StreamMatch` is the SPI record `StreamMatch`; `resolveStream` returns it | 7 |
| community: `CommunityOidcIdentityProvider.overJwksEndpoint` takes the JWKS URI; the provider is `AutoCloseable` | 8 |
| tck: the `tests` classifier / `test-jar` coordinate is gone, from `exeris-kernel-bom` too | 4 |
| http: the HTTP client no longer dials `http.bindHost:http.port` | 3 |
| http, community: the Community TLS client verifies its server | 8 |
| persistence: `RowCursor.getString` throws `EX-PERS-5008` outside the measured type set | 12 |
| events: `EX-EVENT-6002` matches only queue overflow | 10 |
| tck: `AbstractSharedScopeAccessMatrixTck` declares three more store operations | 4 |
| core: `HttpRouter.Builder.streamRoute` refuses a repeated stream route | 15 |

Step 13 is the licence change, which needs no code edit. Step 14 is for a deployment that copied the
kernel's reference shared-scope RLS policy; it is a database change, not a code edit.

1. **Re-read your transport and HTTP configuration.** Nothing changed shape, but limits the runtime
   ignored, compiled in or borrowed are now enforced as configured — see "[knobs that did nothing](docs/release/v0.12.0-release-notes.md#compatibility-knobs-that-did-nothing-now-do-something)"
   in the release notes — and the HTTP connection cap
   defaults to 4 096, so check `ulimit -n` against it. For a deployment that makes no outbound HTTP
   calls, this is the section most likely to change what it does; for one that does, step 3 is at
   least as likely to.
2. **Nothing to recompile at the SPI.** No SPI signature moved; code that uses only the SPI needs no
   recompilation. Step 7 is a Core change that does, and step 4 lists a testkit interface that
   gained a method. Two runtime defaults did move — the HTTP client's destination, step 3, and TLS
   server verification, step 8.
3. **If the deployment makes outbound HTTP calls, name the peer.** `http.bindHost` and `http.port`
   are listen addresses only, and the HTTP client no longer reads them. At v0.11.0 a `CLIENT`
   client dialled `http.bindHost:http.port`, so a deployment reached its peer through those keys
   when it pointed them at a remote peer, or when it left them unset and their defaults — `0.0.0.0`
   for the host, and `network.port`, else `8080`, for the port — reached a listener on the same host.
   A booted `DUAL` kernel did not start at v0.11.0, so a `DUAL` deployment has no earlier peer to
   carry over; it names one the same way. Each of those now needs one of:
   - `http.client.defaultAuthority=host:port` — the port is required, an IPv6 address is bracketed
     (`[::1]:8443`), and a value carrying a scheme or a path is refused at startup; or
   - an address on each request: `KernelWebClient.withAuthority(String)` or
     `HttpRequest.withAuthority(String)`.

   A peer reached over TLS is verified against the host named here, so its certificate must carry
   that host in a subject alternative name — a DNS entry for a name, an IP entry for an address
   (step 8).

   Code that builds `HttpConfig` itself through the ten-argument constructor gets no default peer,
   and `HttpConfig` has no `with…` method for one: move to a constructor that takes
   `defaultAuthority` — the fourteen-argument one, or the canonical constructor. **If this step is
   missed**, the kernel still boots cleanly and with no warning; the first request that names no
   peer throws `IllegalStateException` naming `http.client.defaultAuthority`.
4. **If you consume `exeris-kernel-tck`**, drop the classifier — the contract is the main artifact.
   Peer addressing (ADR-074) also adds cases a binding that passed the 0.11 suite can fail:
   - `AbstractHttpClientEngineTck`: a started engine's `defaultAuthority()` reports the configured
     `HttpConfig#defaultAuthority()`, and `null` when none is configured; an engine that wraps
     another must report it too. The engine refuses with `IllegalStateException` a request naming
     no authority when it has no default, and a request whose authority carries no port.
   - `AbstractHttpProviderLoopbackTck`: a request naming an authority reaches that peer rather than
     the configured default. A request carrying no `Host` of its own reaches the server with exactly
     one, equal to its effective authority: the authority it names, or the configured default when
     it names none. The `Host` cases address the server through the new hook `loopbackHostName()`
     (default `localhost`), which must resolve to `loopbackHost()`. The `clientConfig` fixture names
     the peer only as its `defaultAuthority`, with no `bindHost` and the `-1` port, so a client that
     dials `bindHost` and `port` fails every unaddressed case; an override of `clientConfig` must
     name the peer the same way.
   - `AbstractTransportConnectionTck`: `remoteAddress()` is an IP address literal on both ends,
     including a client end dialled by host name — the contract the
     `TransportConnection#remoteAddress()` Javadoc now states, with no signature change. Where the
     transport dials by name, `createConnectionPair` should open the client end that way; against an
     address literal the case cannot tell a name from an address. The Community transport now meets
     it on the dialled end — see "A Community client connection reports the address it reached"
     under [*Compatibility: observable behaviour changes*](docs/release/v0.12.0-release-notes.md#compatibility-observable-behaviour-changes)
     in the release notes.

   Later contract corrections add cases a binding that passed the 0.11 suite can fail, with no hook
   or signature changed unless stated:
   - `AbstractHttpClientEngineTck`: `send(null)` throws `NullPointerException` on an engine not yet
     started, and an engine that closes or retains the request body fails (ADR-034 Amendment A1).
   - `AbstractEventBusTck`: on a bus whose `isBrokered()` is `true` its five in-process cases are
     skipped through an assumption; every bus runs a new case in which the payload's `close()`
     calls equal one plus its `retain()` calls once `publishAndAwait` returns.
   - `AbstractWebSocketExchangeTck.Close#receiveEndsOnClose` waits for the handler's `receive()` to
     return `null`, so a binding whose `receive()` stays blocked after the peer's close frame fails.
   - `TransportCarrierPinningTck` fails in setup a binding whose `createWritableStream()` returns a
     stream an earlier slot already holds.
   - `JfrPinningMonitor.Result`: `pinnedEvents()`, `pinnedCount()` and `hasPinning()` answer only
     for counted pins; class-loading and class-initialisation pins move to `classInitEvents()`. The
     earlier meaning is the two together. The records keep their constructors, so a binding still
     compiles and links; what changed is what the answer means.
   - `AbstractCryptoEngineTck`: the three Community-only checks are skipped, not passed, for a
     binding whose `isCommunityTier()` is `false`.
   - `AbstractSharedScopeAccessMatrixTck` declares three more abstract store operations, so a
     binding does not compile until it adds them: `updateValue(ctx, value, newValue)`,
     `reassignOwner(ctx, value, newOwner)` and `delete(ctx, value)`, each returning the affected row
     count or throwing a `PersistenceProviderException` when the store refuses. Its new cells fail a
     binding whose policy lets a tenant update, re-own or delete a partition-mate's row, and one
     whose owner cannot update and delete its own. A binding whose owner or scope column is not text
     overrides `ownerA()`, `ownerB()` and `sharedScope()`.

   **If you implement a testkit fixture interface**, `EmbeddedHttpEngineFixture` gained
   `runInKernelScope(Runnable)`, which a class outside the kernel adds.
5. **If you are on the module path**, module names are now declared rather than derived.
6. **WebSocket is opt-in.** Upgrading opens no socket; set `websocket.enabled` to change that, and
   set `websocket.allowedOrigins` before a browser can connect.
7. **If your code names `HttpRouter.StreamMatch` or calls `HttpRouter#resolveStream`, recompile it.**
   The record is now `eu.exeris.kernel.spi.http.StreamMatch` (SPI, preview), with the same
   components and the same `exact(HttpStreamHandler)` factory, and it refuses a `null` handler or
   parameter map at construction; import it from there in place of `HttpRouter.StreamMatch`. What
   changes is code naming the Core router's nested record or calling its method; the SPI side of the
   move is an addition, so step 2 holds. A handler you bind to
   `HTTP_SERVER_HANDLER` that wraps an `HttpRouter` and should serve its stream routes implements
   `StreamRouteResolver` by delegating to the router; one that does not is served respond-once, as
   before.
8. **TLS clients verify their server.**
   - A client that talks to a private-CA or self-signed server needs `crypto.tls.client.trustFile`
     naming the issuing CA — with its intermediates when the server's certificate is chained, since
     the Community server sends its leaf only — or, for a self-signed server, that certificate. A
     CA-issued server certificate alone in the file does not anchor its chain. The file replaces
     OpenSSL's default trust; `SSL_CERT_FILE` and `SSL_CERT_DIR` change only the default.
   - A client that talks to a plaintext peer declines TLS with `-Dexeris.transport.tls=false`. It is
     process-wide: every listener and client in the JVM declines together.
   - A deployment whose bound crypto provider is not the Community one cannot build a Community
     client transport that dials TLS. A `CLIENT` transport — the one a Community HTTP client engine
     builds, the S3 blob client's for an `https://` endpoint — fails at construction with
     `EX-NET-4004`, and a `DUAL` transport whose listener holds certificate material refuses each
     `connect` with `EX-NET-4001`, caused by `TlsHandshakeException` detail
     `bound crypto provider cannot verify an outbound peer`. A client that must dial TLS is built
     where the Community crypto provider is bound; a client of a plaintext peer declines TLS as
     above.
   - An S3 store with an `https://` endpoint needs the Community crypto provider bound where the
     store is built — in a booted kernel, the `crypto` subsystem in the same boot, since storage does
     not depend on it — and a trust that anchors the store's certificate chain: the store's issuing CA
     in `crypto.tls.client.trustFile`, or a public CA in OpenSSL's default trust. Its certificate
     must name the endpoint host in a subject alternative name — a DNS entry for a name, an IP entry
     for an address. Under `-Dexeris.transport.tls=false` an `https` store is refused with
     `EX-NET-4004`, never downgraded; booted, that refusal fails storage's `start()`, and so the
     boot. An `http://` endpoint needs no crypto provider and no trust, and is plaintext wherever
     the store is built.
   - An OIDC provider built by `overJwksEndpoint` is given the JWKS URI instead of a client and a
     path, and is closed with the application. For an `https` URI it needs the Community crypto
     provider bound where it is built and a trust that anchors the identity provider's chain; under
     `-Dexeris.transport.tls=false` it is refused with `EX-NET-4004`. An identity provider reachable
     only over plaintext is given an `http://` URI.
   - Code that calls the Community crypto provider's
     `createTlsEngine(CryptoProviderConfig.tcpClient())` and handshakes the engine now gets
     `TlsHandshakeException` from `beginHandshake`. Build a handshaking client engine with
     `CommunityKernelCryptoProvider#createClientTlsEngine`, which takes the trust and the expected
     peer.
   - A client of public HTTPS servers needs a non-empty default trust store, or a `trustFile` holding
     the public roots it should trust. An OpenSSL build or image whose default store is empty
     verifies no server; a chain sent without its root fails with `X509_V_*` code 20. The posture
     event reports the default file and directory in use, and the transport logs a WARNING when
     neither exists.
9. **A JFR rule keyed on `EX-NET-2002` for handshake failures now matches none.**
   `eu.exeris.kernel.tls.HandshakeFailure` carries `EX-NET-2001`; key the rule on that code, or on
   `verifyResult` to single out certificate verification.
10. **A filter keyed on `EX-EVENT-6002` now matches only queue overflow.** A publish the bus did not
    accept is `EX-EVENT-6009`, handlers that threw under `publishAndAwait` are `EX-EVENT-6010`, a
    rejected subscription is `EX-EVENT-6011`, and an `EventBusException` built through a message
    constructor carries `EX-EVENT-6001`. Code that relied on `publishAndAwait` to await handlers on
    the Kafka bus relied on something it never did: that bus awaits the broker, and
    `EventBus.isBrokered()` says so.
11. **If your code calls `HttpClientEngine#send` directly**, release the request body after `send`
    returns or throws; the engine does not. `KernelWebClient` does this for its own calls. An
    engine you implement reads the body during `send` and neither closes nor retains it.

12. **If your code reads PostgreSQL columns with `RowCursor.getString`**, check the column types
    against [`docs/rowcursor-type-set.md`](docs/rowcursor-type-set.md). Over a type in that measured
    set it returns the server's own rendering; over a type outside it, it throws `EX-PERS-5008`
    naming the declared type, where it returned a value before (ADR-080). Read such a column with
    a typed accessor that represents it without loss (ADR-080 §3), or select it as a type in the set.
13. **If you evaluated the licence, re-read it.** Every published POM declares Apache-2.0, and
    `LICENSE` is the unmodified Apache License 2.0; the Commons Clause condition is gone. No code
    edit follows from it. See "[Licence](docs/release/v0.12.0-release-notes.md#licence-the-kernel-is-now-apache-license-20-unmodified)"
    in the release notes.
14. **If your database carries the shared-scope RLS policy from `RlsConnectionInterceptor`'s
    Javadoc, replace it.** That single policy's widened `USING` also governs `UPDATE` and `DELETE`, so
    a tenant can delete a partition-mate's shared row and re-own one. Drop it and create the two
    policies the Javadoc now gives: the tenant-private policy for every command, and an additive
    `FOR SELECT` policy that widens reads on `exeris.shared_scope`. Reads are unchanged; writes to a
    partition-mate's row now affect no row.
15. **If your code registers the same stream route twice, keep one.** `HttpRouter.Builder.streamRoute`
    refuses a stream route whose method and path are already registered, with
    `IllegalArgumentException` at the call. Keep the registration that was being served: for an exact
    path the later one, which replaced the earlier; for a repeated template the earlier one, which
    matched first.
