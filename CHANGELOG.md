---
title: "Changelog — Exeris Kernel (open-core)"
type: changelog
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-09
---
# Changelog — Exeris Kernel (open-core)

All notable changes to the open-core kernel are recorded here. The roadmap source of truth is `docs/ROADMAP.md`. Detailed per-release notes live under `docs/release/` (e.g. `docs/release/v0.7.0-release-notes.md`).

This file is intentionally terse: it lists what landed, with a pointer to the release-notes document for the *why* and the merge gates. Per-PR detail is in the git log; do not duplicate it here.

Format follows the spirit of [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project versions follow [SemVer](https://semver.org/spec/v2.0.0.html), with the pre-1.0 caveat that minor versions may carry observable contract additions while remaining backwards-compatible at the SPI level. Which SPI surfaces are `stable` / `preview` / `experimental`, and what each label commits to for semver, is declared in [`docs/stability-matrix.md`](docs/stability-matrix.md) — the authoritative source for the semver policy.

## [Unreleased]

### Breaking

- **A `$N` placeholder binds by its number (behaviour, stable `spi.persistence`, Community JDBC).** `$2 … $1` used to take the values in the order the placeholders stood, so the two were swapped without an error; a repeated `$1` needed one `bind` per appearance. Now index `n` fills every appearance of `$(n+1)`, and a gap in the numbering, or a `?` marker beside `$N`, is refused with `EX-PERS-5003`. See `MIGRATION.md`, 0.13.x to 1.0.
- **`SEPARATED_SCHEMA` requires `persistence.rlsEnabled=true` (behaviour, stable `spi.persistence` and Community persistence).** `search_path` is set only by `RlsConnectionInterceptor`, which the `persistence` subsystem registers only under that key, so with the key `false` and no interceptor registered a `SEPARATED_SCHEMA` context was served from the default schema without an error. An engine with the interceptor registered by hand did set `search_path` and is refused now too. The path is `<schema>, public`, so every application table has to exist in the tenant schema: a missing one still resolves to `public` without an error. Opening a connection under this strategy now throws `EX-PERS-5006` when the key is `false`, whatever interceptors were registered by hand, and when it is `true` with no `ConnectionInterceptor` registered. `connectionAffinity` answers `UNKNOWN` wherever the open is refused this way, now including `SHARED` with an isolation key, the key `true` and no interceptor. What `openConnection` does for `SHARED` and `DEDICATED` is unchanged. A refused open no longer counts as the first connection, so `registerInterceptor` is still accepted after it. The refusal with the key `false` is now stated on `PersistenceEngine.openConnection(StorageContext)` as an obligation of every engine. See `MIGRATION.md`, 0.13.x to 1.0.
- **`persistence.rlsEnabled` is `true` by default (behaviour, Community persistence).** A boot on a database that cannot hold the session keys, such as H2, is refused with `EX-PERS-5001`, and one with a `SUPERUSER` or `BYPASSRLS` role with `EX-PERS-5009`. Set the key to `false` for a database without row-level security. The testkit fixtures do. See `MIGRATION.md`, 0.13.x to 1.0.
- **`ConfigProvider.TelemetrySettings` has seven components (SPI, stable `spi.config`, ADR-117).** A record pattern over the five-component shape stops compiling. The five-argument constructor stays. See `MIGRATION.md`, 0.13.x to 1.0.
- **A nested `TransactionalExecutor` call joins the enclosing transaction (behaviour, stable `spi.persistence`).** A call made inside a managed transaction, on its thread and over the same engine, runs on that connection, in and out of a request. Outside a request a nested `executeManaged` used to commit on a second connection; on a request route it was refused with `25001` and rolled the outer transaction back, so a caller that caught the refusal had its later statements autocommit. Now: an exception leaving a joined call makes the transaction rollback-only, so the outermost call rolls back and throws (`25P02`) even if it was caught, except that an exception of a joined `query()` callback's own, with no `PersistenceProviderException` among its causes, does not; retry happens only at the outermost level, and a joined `40001` or `40P01` is retried even when the callback wraps it in its own `RuntimeException`, which is attached as suppressed once the attempts are exhausted; `query()` and read sessions inside a transaction see its uncommitted rows; a stronger isolation, `execute()` or a different `StorageContext` is refused (`25001`), as is a read-write call in a read-only transaction (`25006`). An executor no longer rolls back a transaction it did not begin: it refuses (`25001`) and leaves it. No signature changes; see ADR-077 Amendment A1 and `MIGRATION.md`.
- **HTTP header fields are ISO-8859-1, one octet per char, on HTTP/1.1 and HTTP/2 (behaviour, stable `spi.http`).** A response value holding `U+0080`–`U+00FF` used to be written as UTF-8 on HTTP/2 and refused on HTTP/1.1; both now write one octet per char, and so does the client request on HTTP/1.1. A char above `U+00FF`, or a control character other than `HTAB` (CR, LF and NUL among them), used to be sent on HTTP/2 and is now refused on both; `HTAB`, refused on HTTP/1.1 until now, is written. `HttpExchange.respond` throws `IllegalArgumentException` before anything is sent and leaves the exchange unanswered; `HttpClientEngine.send` throws it unwrapped, with no octet of the request sent. Header names must be printable ASCII on both. See `MIGRATION.md`.
- **The client reads response header fields and the reason phrase as ISO-8859-1 (behaviour, Community HTTP/1.1).** An obs-text octet used to become `U+FFFD`.
- **`commit()` no longer reports success for a transaction PostgreSQL has aborted (Community persistence).** When a statement failed and the callback caught the failure and returned, PostgreSQL answered `COMMIT` with a rollback and the kernel reported a commit, so every write of the transaction was lost without an error. `PersistenceConnection.commit()`, and with it `executeManaged` and an isolated `inReadSession`, now throws `EX-PERS-5003` with SQLSTATE `25P02`. The state is read from the driver, without a round trip. See `MIGRATION.md`.
- **`FlowSnapshot` has nineteen components (SPI, stable `spi.flow`, ADR-116).** `scope`, `dueAt`, `suspendedAt`, `stepAttempts` and `traceContext` are added. A record pattern over the fourteen-component shape stops compiling; the fourteen-argument constructor and the two older ones stay. See `MIGRATION.md`.
- **Flow persistence needs the `V1.0.0` saga-state columns (behaviour, Community flow).** With `flow.persistenceEnabled=true` and a persistence engine, the `flow` subsystem fails the boot when `exeris_saga_state` lacks a column the store reads, naming it and `persistence.runMigrations`. See `MIGRATION.md`.
- **The heap `CommunityFlowSnapshotStore` is version-fenced (behaviour, Community flow).** `save` refuses a stale `schemaVersion` with `EX-FLOW-7002` as the JDBC store does, and stores the next version.
- **The `DEDICATED` cases left `AbstractPersistenceEngineTck` (TCK).** `DedicatedRoutingContract` and the hooks `createEngineWithDedicatedConfig`, `createEngineWithDedicatedRlsEnabledConfig` and `dedicatedKey` are removed; a binding that overrides one no longer compiles. See `MIGRATION.md`, 0.13.x to 1.0.
- **The Community JSON codecs no longer convert a value of the wrong type (Community, all five `JsonMapperScope`s, ADR-052 amendment A1).** No conversion changes or guesses a value: a fraction or an out-of-range integer into an integer type (`200` into `byte` included), a number that overflows `double` or `float` or that they cannot hold exactly, a number or boolean into a string, a boolean into a number and back, a quoted number or boolean, a number into an enum, an empty string into anything but a string, a number or numeric timestamp into a `java.time` or older date type, a date-time into a type that would drop a part of it, and a duplicate name in one object are refused, in request bodies, response bodies and event payloads alike. A `JsonMapperCustomizer` can restore them per scope. The cause a decoder reports is no longer the Jackson exception, and quotes nothing of the document. See `MIGRATION.md`, 0.13.x to 1.0.

- **`close()` no longer rolls back a saga whose step it interrupts (behaviour, stable `spi.flow`).** A step that threw or returned `FAIL` under the interrupt was treated as failed: its compensations ran and `FAILED_ROLLEDBACK` replaced the resumable row. The row now stays as last persisted and the step is not counted as failed. The step claims are released when the interrupted run ends. An `IdempotencyGuard` that outlives the engine can still hold one after a crash, or when the step outlives the 5 s join, and the restart then skips that step (see `docs/subsystems/flow.md`). This also ends compensation at close for a saga without a row. See `MIGRATION.md`. Part of #866; the drain is not built.

- **A boot that fails stops every subsystem it initialized (behaviour, stable `spi.bootstrap`).** `stop()` was called only for a subsystem that reported `isRunning()`, so a connection pool or engine built by `initialize()` stayed open when the boot failed before `start()`, or when `DEGRADE` dropped the subsystem. `stop()` is now also called for a subsystem that was initialized and never started, as ADR-118 requires. A dependent that `DEGRADE` drops is reported as `DROPPED` and no longer keeps readiness at `STARTING`. `AbstractFailurePolicyTck`, `AbstractSubsystemErrorRoutingTck` and `AbstractSubsystemLifecycleTck` assert it. See `MIGRATION.md`, 0.13.x to 1.0.

### Added

- **Durable execution operations on `FlowSnapshotStore` (SPI, Community; ADR-116).** `supportsDurableExecution()` (default `false`), `create`, `claim`, `checkpoint`, `resume`, `release`, `renew`, `signalWake` and `listResumable`, with `FlowWriteResult`, `FlowWakeResult` and `FlowResumableInstance`. The defaults throw `UnsupportedOperationException`. Both Community stores implement them, with migration `V1.0.0__add_saga_durability.sql`. **The engine does not call them yet**, and sets none of the new snapshot components. See `docs/subsystems/flow.md`.
- **Trace sampling ratio and inbound trace policy (SPI, Community config, ADR-117).** `TelemetrySettings` gains `traceSamplingRatio` (default `1.0`) and `inboundTracePolicy` (`InboundTracePolicy`: `CONTINUE`, the default, `TRUSTED` or `RESTART`), read from `telemetry.traceSamplingRatio` and `telemetry.inboundTracePolicy`. A value either key cannot take fails the boot with `EX-CFG-1002`. The settings are validated and carried; the kernel does not act on them yet.
- **`PersistenceEngine.connectionAffinity(StorageContext)` and `ConnectionAffinity` (stable `spi.persistence`, additive).** Says whether an open on the calling thread would return the connection pinned to the current scope (`PINNED`), a connection of the caller's own (`INDEPENDENT`), or cannot be told (`UNKNOWN`, the default), without opening one. Community implements it; a released request session answers `UNKNOWN`.
- **A booted kernel serves the standalone transport through `TransportKernelProviders.TRANSPORT_STREAM_HANDLER` (SPI, stable `spi.transport`, additive).** Bind the application's `StreamHandler` there around `boot()`. With `transport.mode` `SERVER` or `DUAL` and nothing bound the boot is refused (`EX-NET-4004`), and the drop-every-stream default is gone. The handler runs with `KernelProviders.MEMORY_ALLOCATOR` bound. Equal `transport.port` and `http.port` are refused. See `MIGRATION.md`, 0.13.x to 1.0.
- **A client engine states its outbound TLS requirement through the SPI (SPI, Community HTTP).** `HttpProvider.createClientEngine(HttpConfig, HttpClientTls)` takes `UNSTATED`, `PLAINTEXT` or `VERIFIED`. `VERIFIED` never falls back to plaintext and, where it cannot be met, creates no engine (`EX-HTTP-4007`). The method is a default that refuses a stated value, so an existing `HttpProvider` compiles unchanged; `createClientEngine(HttpConfig)` behaves as before.
- **A W3C trace context carrier and its Core wire format (SPI, Core; ADR-117).** `spi.telemetry.TraceContext` holds a trace id, span id, flags, `tracestate` and causation id; `KernelProviders.TRACE_CONTEXT` is its slot; `EventPayload.traceContext()` is a default that answers empty, and the payload wrappers of the in-memory bus and the Community event loop forward it, so a custom wrapper of a payload has to as well. Core gains `TraceContextParser`, `TraceContextFormatter`, `TraceIds` and `TraceSampler`. Nothing binds the slot, reads or writes a trace header, or commits a span yet.
- **`registerEdges` indexes `target_id` on every SQL/PGQ edge table (Community graph).** The primary key `(source_id, target_id)` did not serve the `target_id` lookups of `INCOMING` and `BOTH` traversal and of `deleteNode`. An existing table gets the index at the next registration, and the build blocks writes on it while it runs; an index led by `target_id` under any name counts, so it can be built beforehand with `CREATE INDEX CONCURRENTLY`. A role outside the table's owning role, or without `CREATE` on its schema, gets a warning with the statement to run, not a failure. See `MIGRATION.md` and `docs/subsystems/graph.md`.

### Fixed

- **`transport.mode` boots (Community transport).** The subsystem built the engine before the memory allocator was bound, so every mode but `DISABLED` failed the boot with `EX-NET-4004`. The engine is now built at `start()`.
- **A listener that cannot bind releases its channel, and the standalone transport says where it tried to listen (Community transport).** The channel of a failed bind stayed open, and the boot failure named no address, port or key.
- **A row-returning write outside a transaction is persisted (Community persistence; contract stated in stable `spi.persistence`).** `INSERT ... RETURNING` and other data-modifying statements run through `executeQuery`, prepared or not, outside an explicit transaction returned their rows and were then rolled back when the connection was returned, without an error. A statement whose text is recognisably a write (`INSERT INTO`, `UPDATE`, `DELETE FROM`, `MERGE INTO`, a leading `CALL`) is now committed before `executeQuery` returns, after the whole result has been read into memory, at one extra round trip; a failed commit makes the method throw. The result of such a write is held in heap without a bound; run a large one in `executeManaged`. The commit also ends earlier cursors and releases row locks on the connection. Reads are not committed and keep their cursor. A write the text does not show, such as a `SELECT` calling a function that writes, is still rolled back: run it in a transaction. `AbstractPersistenceEngineTck` gains a standalone write contract with the hooks `rowReturningInsertSql`, `rowReturningDeleteSql` and `commitFailingWrite`, and `AbstractTransactionalExecutorTck` a case for a write kept when a `query()` callback throws; see `MIGRATION.md`. No SPI signature changes. See `docs/subsystems/persistence.md`.
- **A failed socket `send` or `recv` is classified by its own error (Core, Community transport).** The error was read by a second downcall, so activity of the JVM between the two could overwrite it: back pressure then aborted the stream, and a peer reset was reported as an unrelated failure. `send` and `recv` now capture it with the call. **Core API:** `SyscallHandles.send()` and `recv()` take a `SyscallCallState` segment as their first argument, and `SyscallErrno.currentSocketErrno` is removed. The TLS write path, where OpenSSL makes the socket call, still reads errno in a second downcall.
- **`KernelWebClient` no longer retries a request the engine refuses with `IllegalArgumentException` (Core).** The retry policy was asked about it as a transport failure, so a policy such as `CommunityHttpRetryPolicy` sent an idempotent request again after a backoff. It now reaches the caller at once, with the request body released.
- **An `ANY_VERSION` append to a contended stream is no longer refused (Community JDBC event log).** The appender gave up after 8 lost races with `EX-EVENT-6001`; 32 concurrent writers to one stream lost some of them. It now retries while the stream head advances. It still fails on a duplicate key that leaves the head in place, on any other integrity violation at once (under an explicit `expectedVersion` too, which used to report the conflict `EX-EVENT-6008`), on a database or pool timeout, and when the thread is interrupted.
- **A response carrying `Connection: close` ends the connection (Community HTTP/1.1).** The header was written on the wire while the connection stayed open and served the next request with `Connection: keep-alive`. The connection is now closed after the write, and a pipelined request behind it is not dispatched. `AbstractHttpProviderLoopbackTck` gains the case, so an out-of-repo binding of it runs one more test.
- **A dedicated pool is built once, and not left open by a closing engine (Community persistence).** Concurrent first requests for a datasource key each built a pool and all but one were closed; now one build runs per key and the others wait for its pool or its failure, without holding up other keys, tenant pools, the shared pool or `close()`. A build that ended after `close()` published a pool nothing closed; it is now closed and the request gets `IllegalStateException`. The pools carried the shared pool's name and are now `exeris-community-dedicated-<key>`. The wait is bounded: see the next entry.
- **TLS session memory is drawn from the kernel allocator (Community transport).** An accepted connection built an allocator of its own, because the acceptor thread has no bindings, so TLS sessions were outside the memory budget, its watermarks and its statistics. Accepted and client engines now use the carrier's allocator and return the memory on close.
- **A dedicated datasource whose server accepts and says nothing no longer holds requests without limit (behaviour, Community persistence).** A PostgreSQL dedicated datasource with no `loginTimeout` of its own now gets `loginTimeout=10`. A request waiting for another request's build fails with `EX-PERS-5002` 2 seconds after that limit, or when interrupted, and `close()` releases it. A datasource that needs longer than 10 seconds to accept a login has to set `loginTimeout`. See `docs/subsystems/persistence.md`.
- **`getString` renders a `smallserial`, `serial`, `bigserial` or `IDENTITY` column (Community persistence).** pgjdbc reports such a column of a table as `serial` or `bigserial`, not as the integer it is, so reading a generated id as text was refused with `EX-PERS-5008` since 0.12.0. `AbstractRowCursorTypeSetTck` now reads generated columns of a table; before, it read only expressions.
- **A failed role probe of a dedicated pool names the datasource key, not its URL (Community persistence).** `EX-PERS-5001` carried the URL with only the `user:password@` part removed, so the host and query parameters such as `password` stayed in `rawArgs`. The second argument is now `dedicated datasource <key>`.
- **An exception from a request handler or a stream handler is logged and recorded (Community HTTP/1.1 and HTTP/2).** A request handler's was answered `500`, or dropped if it had already responded, and appeared nowhere; an SSE stream handler's was logged without its route, or on HTTP/1.1 dropped if it looked like a closed stream. Each is now logged once with its stack trace and the route, and committed as `eu.exeris.kernel.http.HandlerFailure`. A client disconnect from a stream is not reported. The `500` stays without a body; the query string and header values are not recorded.
- **A graceful stop no longer waits for a connection with no request in flight (Community HTTP and WebSocket).** A connection that had sent nothing, or only part of a request head, was counted as busy, so `stop()` and `close()` waited for the idle timeout (30 s by default). The stop no longer waits for it, over cleartext and TLS, HTTP/2 included. A connection the server has written nothing to closes at once. One it has written to, such as a kept-alive connection or an HTTP/2 one sent `GOAWAY`, closes through the lingering close: as soon as the peer closes too, otherwise after up to 1 s, or up to 10 s where the send buffer cannot be read, and later still for a peer that keeps sending (next entries). A request is in flight from when its head has arrived: one whose body is still coming is waited for. That includes a later request on a kept-alive connection, which a stop used to drop. A request that arrives while the stop begins may be closed without a response; with any stream open the stop first waits 10 ms for one already on its way. An HTTP/2 connection holding part of a frame, or a header block without its `CONTINUATION`, is sent `GOAWAY` like any idle one. `AbstractHttpProviderLoopbackTck` gains four cases and `AbstractWebSocketExchangeTck` one, which is skipped unless a binding reports `supportsServerStop()`.
- **A boot with flow persistence and no `exeris_saga_state` table fails (behaviour, Community flow).** With `flow.persistenceEnabled=true` and a persistence engine, the `flow` subsystem's `initialize()` now queries the table and fails, naming it and `persistence.runMigrations`; before, the kernel booted and every `schedule` failed. The boot also fails when the query cannot run for another reason, such as a role without `SELECT` on the table, and says the table could not be verified. No DDL right is needed. See `docs/subsystems/flow.md`.
- **A host can register a connection interceptor on a booted kernel with flow persistence on (Community persistence, flow).** The boot check of `exeris_saga_state` counted as the first connection, so `PersistenceEngine.registerInterceptor` in the boot body threw `IllegalStateException` with `flow.persistenceEnabled=true`, which 0.13.2 accepted. The check now uses a connection of the kernel's own, which does not end registration. A connection the application opens still does.
- **Graceful shutdown no longer waits on idle HTTP connections (Community HTTP).** An HTTP/1.1 keep-alive connection that had taken more than 100 ms over a request was counted as busy again once it was parked, so `close()` waited for the idle timeout. An HTTP/2 connection with no open stream was never counted as idle, so `close()` waited out the 60 s drain deadline; it is now sent `GOAWAY(NO_ERROR)` and released: at once if the peer closes on it, and, if the peer ignores it, keeps the connection open and sends nothing, after up to 1 s, or up to 10 s where the send buffer cannot be read (next entry, which also covers a peer that keeps sending). An open stream or a request in flight still holds the drain.
- **A connection accepted as a stop begins is closed (Community transport).** The acceptor could take a connection from the backlog after the stop had cleared its running flag, and left it open with no owner: the client waited for an answer that never came and the descriptor leaked.
- **A graceful stop sends queued response bytes before it closes (Community transport).** `stop()` now waits, within the same 60 s deadline, until no stream holds queued writes, so a response still queued for a slow reader is not cut off. A stream that still holds queued writes at the deadline is reset, which releases its socket and buffers; `CommunityTransportDrainEvent` reports the count as `queuedRemaining`. Each connection that has sent data is then closed by lingering, so a peer that is still sending, such as an HTTP/2 client returning flow-control credit, does not draw a reset that drops undelivered bytes: TLS sends `close_notify`, the output is half-closed, and input is read and discarded until the peer ends its side, or a bound passes, or the deadline does. The bounds depend on whether the kernel's count of unacknowledged bytes can be read, which takes Linux and both `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` and `--add-opens java.base/java.io=ALL-UNNAMED`; a JVM started without them cannot. **Count readable:** while bytes are unacknowledged the socket is not released before the deadline, so a reader that pauses loses nothing within it, and a peer that never reads what the socket holds makes `close()` take the whole 60 s. Once the buffer is empty, 1 s with nothing moving releases it (10 s if the peer keeps sending), so a peer that has everything delivered and keeps its connection open adds that much. A peer can still be reset, and lose what it has not read, if it has everything delivered, leaves part unread and sends again only after more than 1 s of quiet, if it is still sending at 10 s, or if the deadline passes. **Count unreadable:** the socket is released once nothing has moved in either direction for 10 s. A peer that sends nothing for more than 10 s and then sends while part of the response is unread can be truncated, however steadily it reads, such as an HTTP/2 client with a large window that returns credit rarely; a connection that has just answered and whose peer stays open costs `close()` up to 10 s, and a peer that keeps sending is held to the deadline. A read that the closing thread overtakes no longer counts as the peer's end, which closed the socket at once over a response still on its way.
- **A refused snapshot write no longer changes a rollback (Core flow).** After a `FAIL` outcome a failed `FAILED_ROLLEDBACK` write ran every compensation a second time, and after a throwing step or a timeout a failed `COMPENSATING` write skipped them all. Each owed compensation now runs once per run; both writes are attempted twice and reported through `FlowSnapshotPersistFailedEvent`.
- **A saga persisted as `COMPENSATING` finishes its rollback when it is scheduled again (behaviour, Core flow).** `schedule` and a choreography `Start` used to run its steps forward from the failed one, and it could end `COMPLETED`. Compensations are at-least-once across a restart, now stated in `docs/subsystems/flow.md`. `FlowSnapshotStore.claim` takes such a row whether or not it was ever leased (ADR-116 A1). See `MIGRATION.md`.
- **A step that throws an `Error` keeps no step claim, and a guard that fails to release no longer ends the run (Core flow).** The next submission used to skip the step and could end the saga `COMPLETED`. A release that fails twice is reported by the new JFR event `eu.exeris.kernel.flow.ClaimReleaseFailed`.
- **A rollback without a durable `COMPENSATING` row loses nothing to `close()` (Core flow).** The compensation the close interrupted is run once more and the rest follow. This can go on after `close()` has returned.
- **A wake refused at `maxConcurrentFlows` keeps the saga (Core flow).** A direct `wake` that was refused dropped the instance from memory, which lost a saga without a durable row; it now stays parked. After a refused deferred wake, one later wake passed two parks; it now passes one, and `FlowDeferredWakeFailedEvent` names the instance whose wake was dropped.
- **The drain wait parks instead of spinning (Core `PaqsScheduler`).** After a short spin the stopping thread parks for up to 10 ms at a time, where it yielded in a loop and kept a core busy for the whole wait.

### Added — verification

- **`AbstractJsonRequestBodyStrictBindingTck`, `AbstractJsonResponseBodyStrictBindingTck` and `AbstractJsonEventPayloadStrictBindingTck`** (on `AbstractJsonStrictBindingTck`) hold a JSON binding to the refusals and to reading back what its own encoder, and a 0.13.x codec, wrote. They are new abstract classes: a binding outside this repository runs them once it extends them, and its mapper has to refuse the same values to pass.
- **`CommunityEventPayloadDecodeFailedEvent`** (JFR) records a payload the codec could not bind.
- **`AbstractSeparatedSchemaPreconditionTck`** holds an engine with `rlsEnabled=false` to refusing `SEPARATED_SCHEMA` with `EX-PERS-5006` while it still serves `SHARED` and system contexts. Community binds it; an out-of-repo engine has to.
- **`AbstractNestedTransactionTck`** holds an executor to the nested-call rule over an engine that pins a connection and one that does not. Community binds both.
- **`AbstractPersistenceStatementTck`** holds a persistence engine to addressing parameters by number: ascending, swapped and repeated placeholders, every binder against a repeated number, and a refused gap. A binding outside this repository runs these cases against its own engine. Community binds it on H2 and PostgreSQL.
- **`AbstractDurableFlowSnapshotStoreTck`** holds a durable snapshot store to the ADR-116 operations. Community binds it for the heap store and for the JDBC store on H2 and PostgreSQL.
- **`AbstractEventStreamAppenderTck` runs contended appends**: 32 concurrent `ANY_VERSION` appends to one stream all commit at contiguous sequences, and 32 appends at one `expectedVersion` have a single winner. A binding outside this repository runs both cases. Community binds the suite on H2 as well as on PostgreSQL.
- **`AbstractDedicatedRoutingTck`** holds an engine to `DEDICATED` routing over a shared and two dedicated databases it tells apart: every factory is abstract and no case is skipped. It covers which database each key reaches, write separation, `EX-PERS-5006` for an unconfigured or absent key, interceptor invocation, the `TransactionalExecutor` path, `connectionAffinity` and `close()`. Community binds it on H2 (default build) and PostgreSQL. `PersistenceEngine` Javadoc now states the routing, refusal and post-`close()` rules the suite asserts.
- **`AbstractBootedTransportTck`** (on `AbstractBootedKernelTck`) holds a booted kernel to the standalone transport: the bound handler, the refusals, a connecting client, and an HTTP server beside it. New abstract classes: a binding outside this repository runs them once it extends them and boots through `testkit.runtime.BootedKernel`, or a bootstrap of its own on the calling thread.
- **`AbstractHttpHeaderCharsetTck`** pins the header field charset on the wire over HTTP/1.1 and HTTP/2; `HttpHeader`, `HttpRequest`, `HttpResponse` and `HttpExchange` state it. Community binds it.
- **`AbstractBootedTlsSessionMemoryTck`** holds a booted TLS listener to drawing session memory from the kernel allocator and returning it on close. A binding outside this repository implements `boot`, `listenerConfig` and `clientContext`, and overrides `transportBytesPerTlsConnection` if its transport buffers TLS and cleartext connections differently.
- **`AbstractBootedKernelTck` and `AbstractBootedSchedulingTck`**, and `testkit.runtime.BootedKernel`, which boots them. A booted suite judges a kernel `KernelBootstrap` assembled and binds no provider by hand; the scheduling one asserts that both slots are bound, that a job runs under its submitter's tenant and that a stop waits for a run in flight. Community binds it. The testkit gains an optional dependency on `exeris-kernel-tck`.
- **`AbstractSagaRollbackTck`** holds a flow engine to the rollback, restart, `close()` and capacity rules above. A binding outside this repository runs the cases once it extends the class; until then nothing there checks them. `FaultInjectingFlowSnapshotStore` refuses chosen writes. Community binds both stores.

## [0.13.2] — 2026-11-18

### Breaking

- **The Kafka engine's `close()` is terminal and `EventLoop.stop()` waits for the consumer loop (behaviour, Community Kafka).** `start()` after `close()` throws `IllegalStateException`; on 0.13.1 it started a loop that consumed while every publish failed on the closed producer. `EventLoop.stop()` and `close()` no longer interrupt the loop at once: they wait for it up to twice `closeTimeout` plus one poll timeout plus one second (61.25 s with the defaults) and only then interrupt, where `stop()` waited at most 5 s. This is what the SPI already states (`EventEngine.close()`: no component obtained from the engine may be used after it returns; `EventLoop.stop()`: blocks until everything already queued has been processed), so no SPI type changes and the SPI compatibility gate reports nothing. A caller that relied on `stop()` returning within 5 s, or on starting an engine again after `close()`, has to change; see `MIGRATION.md`. The full shutdown order is under `### Changed`.

### Added

- **The Kafka clients take configuration of their own (Community Kafka).** `KafkaEventConfig` gains `producerOverrides`, `consumerOverrides`, `clientId`, `loopThread` (`VIRTUAL` or `PLATFORM`) and `closeTimeout` (30 s by default), with `with…` copy methods; the six-argument constructor stays. `KafkaEventProvider` reads them from `events.kafka.producer-properties-file`, `events.kafka.consumer-properties-file` (`.properties` files), `events.kafka.client-id`, `events.kafka.consumer-loop-thread` and `events.kafka.close-timeout-ms`. Overrides win over the binding's own properties; the keys the binding owns (`bootstrap.servers`, `transactional.id`, the serializers and deserializers, the consumer's `group.id`) are refused, through the provider with `EX-EVENT-6004`. The event-log scan consumer takes no overrides. A class selected through an override is the consumer's own native-image metadata (ADR-103 amendment 2026-11-17). See `docs/subsystems/config.md`.
- **A manual-commit mode on the Kafka consumer loop (Community Kafka).** With `enable.auto.commit=false` in the consumer overrides, each record is delivered with `publishAndAwait` on the loop thread, `commitAsync()` follows every handled non-empty batch, and any failure, an asynchronous send failure included, ends the loop without committing the batch. That is at-least-once on consumption, not on the output a handler produces. `KafkaEventEngine.loopFailure()` and `onLoopFailure(Consumer<Throwable>)` report the failure that ended the loop. Auto-commit stays the default and stays at-most-once. See `docs/subsystems/events.md`.
- **A raw record channel on the Kafka engine (Community Kafka).** `KafkaEventEngine.records()` returns a `KafkaRecordChannel` (`subscribe` with a `KafkaRecordHandler`, `rebalanceListener`, `afterPoll`, `send`, `sendFailedTotal`, `partitionsFor`) for topics whose records carry no Exeris header. It bypasses the `EventBus`, the Exeris wire header and ADR-101 isolation scoping; the topics of registered event types and the event-log topic are refused in both directions. Raw handlers run on the loop thread in offset order per partition; one that throws ends the loop, and in auto-commit mode its batch is committed all the same. The rebalance hooks observe partition-owned state and commit nothing on revoke. The `afterPoll` hook runs on the loop thread after every poll, empty ones included, after the batch's raw handlers and before its commit.
- **`KafkaEventEngine.commitFailedTotal()` (Community Kafka).** Counts the per-batch asynchronous commits the broker did not accept in manual-commit mode. A failed asynchronous commit does not end the consumer loop.
- **`event.durableLogEnabled` (Community events).** `false` removes the `events` subsystem's dependency on `persistence` and leaves the JDBC durable event-log slots unbound, so a boot that selects `events` alone no longer boots persistence; default `true`. A value other than `true` or `false` fails the `events` subsystem's `initialize()`. `EmbeddedKernelFixture` now selects `persistence` itself, and the Kafka native-image smoke sample sets the key to `false`. See `docs/subsystems/bootstrap.md`.

### Added — verification

- **The Kafka engine suite covers the loop's lifecycle and runs in both commit modes.** `AbstractKafkaEventEngineTck` gains `loop().stop()` leaving the loop not running, idempotently, with `stats()` agreeing; `CommunityKafkaManualCommitEventEngineTckIT` binds the unchanged suite to an engine in manual-commit mode; `CommunityKafkaRawRecordIT` covers the raw channel, manual commit and the rebalance hooks against `confluentinc/cp-kafka:7.6.1`. All three are integration-tagged. **For anyone binding the TCK:** an out-of-repo binding of `AbstractKafkaEventEngineTck` runs the new case.

### Changed

- **The Kafka engine's shutdown is ordered and bounded, in the default mode too (Community Kafka).** `close()` no longer interrupts the consumer loop: the loop finishes the handlers in flight, flushes the producer, commits in manual mode and closes the consumer, and the producer is closed last, the commit and both closes bounded by `closeTimeout`. `EventLoop.stop()` and `close()` wait for the loop up to twice `closeTimeout` plus one poll timeout plus one second (61.25 s with the defaults) and then interrupt it, where `stop()` interrupted at once and waited at most 5 s and the producer was closed with no bound. `close()` is terminal, so `start()` after it throws `IllegalStateException`, and it also closes the producer of an engine that was never started.
- **`EventEngineStats.failedTotal()` on the Kafka engine counts framed events whose handler failed in manual-commit mode.** It was always `0`, and stays `0` in auto-commit mode. Raw records count in neither `processedTotal()` nor `failedTotal()`.
- **`exeris-kernel-bom` manages newer versions.** `kafka-clients` 4.4.0 (was 4.3.1), Jackson 3.3.0 (3.2.3), Agrona 2.7.1 (2.6.1), `lz4-java` 1.14.1 (1.12.0), Logback 1.6.7 (1.6.4), Bouncy Castle 1.87 (1.86) and the PostgreSQL driver 42.7.14 (42.7.13). A build that imports the BOM gets them. `kafka-clients` 4.4.0 moved `AppInfoParser` to `org.apache.kafka.common.utils.internals`, and the Kafka module's native-image reachability metadata names the new package. Flyway (11.20.3) and Jedis (7.5.3) stay: their newer versions are new majors.
- **Build tooling.** PMD 7.29.0, Checkstyle 14.4.0, `license-maven-plugin` 5.1.2, Surefire and Failsafe 3.6.1, JaCoCo 0.8.16, `exec-maven-plugin` 3.7.0, `native-maven-plugin` 1.1.19, and the pinned GitHub Actions. PMD 7.29's new `LocalVariableDeclarationShouldBeAtStartOfBlock` rule is excluded from the ruleset.

### Fixed — verification

- **`ContractBootstrapStepTest` no longer depends on the platform clock.** The cases whose fixture manifests carry fixed validity dates run the contract gate at a fixed instant through the kernel time source (#840).

## [0.13.1] — 2026-10-30

### Breaking

- None. No SPI type changes, and `MIGRATION.md` has no 0.13.1 section.

### Added

- **The Community `SecurityProvider` takes its verification keys from configuration (Community security, ADR-040).** `security.jwks.uri`, `security.jwt.issuer` and `security.jwt.audience` together arm it over a rotating JWKS key set, built at the security subsystem's `start()` and released at `stop()`; with none of them set it holds no key and denies every token, as before, and any other combination fails the boot with `EX-BOOT-0002` naming the missing key. `CommunitySecurityProvider.overJwksEndpoint(URI, KeyRotationPolicy, Clock, String, String)` builds the same provider for an embedding host, and `CommunitySecurityProvider` is `AutoCloseable`. See `docs/subsystems/security.md`.

## [0.13.0] — 2026-10-28

### Breaking

- **A finished saga keeps its snapshot row whenever a snapshot store is bound, and the engine no longer deletes rows (behaviour, stable `spi.flow`, ADR-013 A1).** With the default `terminalCatalogMaxSize = 0`, completion used to delete the instance's row; it now leaves a `COMPLETED` row in every terminal-catalog mode, so `exeris_saga_state` (or any `FlowSnapshotStore`) grows by one row per finished instance until the binder purges it. No signature changes. A binder needs a retention job; see MIGRATION.
- **HTTP/2 header names and values reach handlers one char per octet (ISO-8859-1), as on HTTP/1.1 (Core `HpackDecoder`, ADR-071).** They were decoded as UTF-8 with an invalid sequence replaced by U+FFFD, so a valid UTF-8 value such as `é` (`C3 A9`) arrived as `é` and now arrives as `Ã©`, which is what the HTTP/1.1 parser has always delivered. A handler that expects UTF-8 in a non-ASCII value decodes `value.getBytes(StandardCharsets.ISO_8859_1)` as UTF-8; see MIGRATION.
- **The Community OIDC validator installs only JWKS keys labelled for signing with the algorithm their type verifies (behaviour, Community security, ADR-040 A1).** A JWKS entry with `use` other than `sig`, an RSA key declaring an `alg` other than RS256 (for example `RSA-OAEP`), and a `kid` that two installable keys publish no longer verify tokens; before, `use` and `alg` were ignored and the last entry with a `kid` won. A deployment whose signing key carries such a label gets `EX-SEC-2002` until the issuer corrects it; see Security and MIGRATION.
- **`TransportStream#write` blocks at the stream's outbound bound, `queueWrite` must never wait for the peer, and `TransportConfig` gains a component (SPI, stable `spi.transport`, ADR-007).** A Community `write` parks its caller while the stream holds `maxQueuedWriteBytes` (default 256 KiB) the peer has not taken, and never parks a reactor thread; a caller that holds a lock across `write` orders every other sender behind a slow peer, so a sender that must not block uses `queueWrite` and bounds the loans it has outstanding by their release. An implementor's `queueWrite` returns without waiting for the peer, apart from a connection that is still being established, and releases a loan once its bytes have left the stream's queue or the stream ends, not before; a transport whose `queueWrite` sends synchronously no longer conforms, and `AbstractTransportStreamTck.QueueWriteDoesNotWait` fails it. `TransportConfig` gains the component `maxQueuedWriteBytes` after `maxActiveStreams`; the 0.12 nine-argument and eight-argument constructors stay and apply the default, so source and binary compatibility hold, but a record pattern over `TransportConfig` or reflection over its components sees a different shape. See `MIGRATION.md`.

- **A declared `EntitlementRequirement` with no manifest stops the boot in every environment, development included (ADR-088, ADR-089).** `EX-LIC-0005` is raised whatever the `environment` key says; a commercial artifact now needs a manifest wherever it runs, and a developer runs it under a developer licence. The verified manifest's environment and capability checks run in every environment too. See `MIGRATION.md`.
- **`EntitlementRequirement` gains an abstract `entitlementClass()` (SPI, preview, ADR-089).** An implementer returns `EntitlementClass.COMMERCIAL` or `EntitlementClass.ENTERPRISE_PRIVATE`; there is no default, so no artifact is silently given the weaker class. One identifier declared under two classes, and a `null` class, stop the boot with `EX-LIC-0008`.
- **`ExecutionEnvironment.requiresEntitlement()` is renamed `isProductionClass()` (SPI, preview, ADR-089).** The accessor says whether the environment serves live traffic; it no longer decides whether a manifest is needed.
- **`exeris-root-2026-k1` is no longer a trust root (ADR-088).** The store pins `exeris-prod-2026-k1`, `exeris-dev-2026-k1` and `exeris-ent-2026-k1`, each with a scope; a manifest naming any other `issuer.keyId` fails with `EX-LIC-0002`.
- **A manifest is valid only inside the scope of the key that signed it (ADR-088).** An environment outside the key's scope, a validity beyond its maximum, an envelope above its ceiling and a requirement of a class it may not entitle each stop the boot, with `EX-LIC-0009` to `EX-LIC-0013` (the last for a developer key that softens a `capability` or `environment` rule); see Added.
- **Core: `IssuerKeyResolver.resolve` returns a `TrustedIssuerKey` instead of a `PublicKey` (ADR-088).** A resolver written as a lambda returns the key together with its scope; `IssuerKeyResolver.of` keeps its signature and gives each key the unrestricted enterprise scope.
- **More than one `license-manifest.json` on the classpath now stops the boot (ADR-088 §5 step 1).** The contract gate read the first one in classpath order; it now fails with `EX-LIC-0001` and lists every URL. A deployment whose dependency jars carry a second manifest binds `license.manifest.path` to the one to use; see `MIGRATION.md`.
- **Graph traversal refused under an unscopable storage context (ADR-102 Obligation 9).** Traversals under an unscopable tenant context are refused before any database I/O; see Changed.
- **Graph SPI (preview): `GraphSession` gains abstract `traversePath`/`streamPathJson`, `GraphDialect` gains abstract `buildPathQuery`, and `findShortestPath(GraphEdgeDescriptor, UUID, UUID)` is abstract (ADR-102).** An out-of-tree implementer must implement the three methods and the three-argument overload; it can no longer inherit the two-argument behaviour.
- **`AbstractSagaRecoveryTck` gains `createBoundedEngine(int)`, and `FlowSnapshotStore` must keep terminal snapshots (TCK and SPI javadoc, stable `spi.flow`, ADR-013).** A binding of `AbstractSagaRecoveryTck` overrides `createBoundedEngine(int)` to return an engine with a bounded terminal catalog; the default throws, so a binding that does not fails its bounded-catalog cases instead of skipping them. A `FlowSnapshotStore` accepts a snapshot in any state, `COMPLETED` and `FAILED_ROLLEDBACK` included, and `load` returns it as written; `AbstractDistributedFlowSnapshotStoreTck` checks both. No signature changes.

- **A send on a Community TCP or TLS stream that fails because the peer ended the stream throws `TransportStreamClosedException` (`EX-NET-4008`), an `IllegalStateException`, instead of `TransportException` (`EX-NET-4002`); the `EX-NET-4002` failure is its cause.** A caller that catches `TransportException` around a send no longer sees a peer that reset or closed; see `MIGRATION.md`. The peer's end is recognised by the carrier having observed it, by the send's errno on the core-socket seam and after a fatal TLS wrap status, by a TLS session the peer ended, and, on the NIO fallback, which has no errno, by a send that fails on the channel for any reason but a local close. `AbstractTransportStreamTck` gains the case that pins it after a peer `reset`, so an Enterprise transport that binds the suite adopts it.
- **`AbstractSharedScopeAccessMatrixTck` gains `retagScope` and the shared-scope tag cells (TCK, stable `spi.persistence`, ADR-012 §4c.2).** A binding overrides `retagScope(StorageContext, String, String)` and installs a `WITH CHECK` that pins the tag; the default throws, so a binding that does not fails the tag cells instead of skipping them. `foreignScope()` is a new overridable key. An application that copied the reference policy and adopts the pinned one gets `EX-PERS-5003` for an update that keeps a scope tag from a request lacking that scope; see `MIGRATION.md`.

- **`AbstractSharedScopeAccessMatrixTck` and `PersistenceIsolationLeakTck` assert that a tenant-less context is refused (TCK, stable `spi.persistence`, ADR-012 §4c.3).** A read and a write from `ImmutableStorageContext.GLOBAL` must fail with `PersistenceProviderException` (`EX-PERS-5003`), each next to the same operation under a tenant, which must succeed. `AbstractSharedScopeAccessMatrixTck` gains the template method `tenantlessOwner()`, whose default throws, so a binding that does not override it fails the write cell instead of skipping it; `PersistenceIsolationLeakTck` gains no new method. The reference policy's tenant arm raises on an absent key (`exeris_required_setting` on `TEXT` columns, the unguarded cast on `uuid`); a deployment that copied the old text sees `EX-PERS-5003` for a tenant-less statement against a scoped table instead of an empty result; see `MIGRATION.md`.

- **A deployment with row-level security stops booting when its database role is a superuser or has `BYPASSRLS` (ADR-012 §4c.4).** Registering `RlsConnectionInterceptor` on a PostgreSQL engine now probes the role and throws `EX-PERS-5009`; `persistence.rlsAllowBypassRole=true` boots it instead. See `MIGRATION.md` and Added.

### Security

- **The reference RLS policy no longer lets a tenant-less request read an empty result or write a row owned by the empty tenant (ADR-012 §4c.3).** A context that declares no tenant publishes `exeris.tenant_id` as `''`; under the plain `tenant_id = current_setting(...)` text a read returned nothing without an error and `WITH CHECK` admitted a row whose owner is `''`, which every later tenant-less request read back. The tenant arm now raises (SQLSTATE `42501`); the function text is in `docs/subsystems/persistence.md`, and the kernel does not install it.
- **The reference shared-scope policy no longer lets a row's own column grant visibility (ADR-012 §4c.2).** Its `WITH CHECK` pinned only the owner, so an owner could write a row tagged with any scope, publishing it to that scope's members without a token that carried the scope. The check now admits only `''`, `NULL` or the scope the request published; the policy text is in `RlsConnectionInterceptor`'s javadoc and `docs/subsystems/persistence.md`.
- **The Community crypto provider enforces `CryptoProviderConfig#minimumTlsVersion`.** Every context,
  listener and verifying client alike, was created without a protocol floor, so a TLS 1.2-only peer
  completed a handshake against the default `TLSv1.3` configuration. `CommunityKernelCryptoProvider`
  now sets the floor on each `SSL_CTX` (`TLSv1.2` or `TLSv1.3`), and a value naming neither makes
  `createTlsEngine` and `createClientTlsEngine` throw `CryptoBootstrapException` (`EX-NET-2002`)
  instead of falling back to the library's. The default floor `TLSv1.3` now holds: a Community
  listener refuses a client that speaks only TLS 1.2, and a Community client refuses such a server,
  unless `crypto.tls.minVersion` is set to `TLSv1.2`. That key is now read when a transport is built;
  a value other than `TLSv1.2` or `TLSv1.3` fails the transport's construction (`EX-NET-4004`, cause
  `EX-NET-2002`). `AbstractCryptoEngineTck` asserts the floor against a JDK TLS peer.
  **For anyone binding the TCK:** the three floor cases need the template method `bindToSocket`,
  which throws by default, so a binding fails them until it implements it; a binding whose provider
  does not build the TLS context from `CryptoProviderConfig` returns `false` from
  `honoursMinimumTlsVersion()` and the cases are skipped. The Enterprise crypto engine binds
  `AbstractCryptoEngineTck` and needs one of the two when it moves to 0.13.
- **A bound `HttpRoutePolicy` is asked about the route the router dispatches to.** The Community
  dispatcher removes the query component, and asks a `HEAD` request as `GET` when `HttpRouter`
  serves it from the `GET` route because no `HEAD` route matches; it passed the raw request-target
  and method before, so under a policy answering `permitAll()` for unmatched routes, `GET /p?x=1`
  and `HEAD /p` reached the `GET /p` handler without its requirement (GHSA-6gmf-jp4g-gvmh, CWE-863;
  affects 0.11.0–0.12.0 with a policy bound). A `HEAD` rule now governs only a request dispatched
  to a `HEAD` route; where the `GET` handler runs, the `GET` rule does. `HttpRouter.routeMethod`
  names the method of the route a request is dispatched to.

- **A JWKS key labelled for another use or algorithm no longer verifies tokens (ADR-040 A1).** The Community OIDC validator installs a JWKS entry only when its `use` is absent or `sig`, its `alg` is absent or the one its key type verifies (RS256 for an RSA key, EdDSA for an Ed25519 key), and no other installed entry publishes its `kid`. An RSA key declaring `RSA-OAEP` or `RS512`, a key with `use: enc`, and both entries of a `kid` that two installable keys publish are skipped; before, `use` and `alg` were ignored and the last of two entries with one `kid` won, so a key published for encryption, or a second key sharing a signing key's `kid`, could verify tokens. A deployment whose JWKS carries such an entry for the key that signs its tokens now sees `EX-SEC-2002` until the issuer corrects the entry.

### Changed


- **`…spi.http` (the whole package), `…spi.security` with `…security.identity`, `…spi.events`, `…spi.crypto`, `…spi.scheduling` and `…spi.storage.blob` are `stable` (ADR-100).** The SPI compatibility gate now fails a binary- or source-incompatible change to them, as it does for transport, persistence, flow and memory; they are semver-binding from 1.0. `…spi.contract`, `…spi.graph`, `…spi.time` and `…spi.websocket` stay `preview`. No signature changes; see `docs/stability-matrix.md`.

- **The Community HTTP/2 writer hands every frame to the transport through `queueWrite`, so a slow peer no longer holds its lock.** Stream heads, end-of-stream frames, `RST_STREAM`, coalesced responses and the control frames (PING and SETTINGS acknowledgements, GOAWAY) were written with the blocking `write`; the bytes on the wire and their order are unchanged.
- **The four stream JFR events carry the protocol's stream id, and the park event the window.**
  `StreamOpened`, `StreamClosed`, `StreamAbortiveTeardown` and `StreamBackpressurePark` gain
  `protocolStreamId`, the HTTP/2 stream id and `0` on HTTP/1.1, so two streams of one connection are told
  apart by `(streamId, protocolStreamId)`. `StreamBackpressurePark` also gains `windowBytes`, the smaller of
  the stream's and the connection's window at the park and `-1` on HTTP/1.1. The existing `emit` overloads
  remain.
- **Changed (Core): `ContractBootstrapStep.run` returns a `ContractDecision` instead of an `ExecutionContract` (ADR-089).** The decision pairs the contract with the `WorkloadAdmission` the drivers consult; a caller outside the kernel reads `.contract()` for the old value. The admission is `WorkloadAdmission.UNGATED` unless a developer key signed the manifest and a requirement is declared.
- **Changed (Core): the issuance-facing contract surface is public (ADR-088).** `IssuerKeyScope` (`PROD`, `DEV`, `ENT`),
  `TrustedIssuerKey`, `IssuerKeyResolver.ofScoped`, `IssuerKeyResolver.embedded`, `LicenseManifestVerifier.verifyScoped` with its `VerifiedManifest`,
  `TrustedIssuerKeyStore.resolve` and `TrustedIssuerKeyStore.trustedKeyIds()` are `public` with `@since 0.13`, so a
  tool that signs licences checks a manifest against the same scope rules the kernel applies before it signs. They
  stay preview until 1.0.
- **Changed (Core): the contract gate reads the manifest's validity through the kernel time source (ADR-082).**
  `TimeKernelProviders.timeSource()` supplies the instant, the platform clock until a time provider is bound.
- **`ContractResolvedEvent` gains `keyId` and `developerLicence`.** The signing key and whether the kernel runs under
  a developer licence; both are empty or `false` when no manifest was verified.
- **A Community transport connection releases its admission to the gate that admitted it.** After a stop and a start
  under another gate, the release no longer lands on the new gate.
- **`PaqsScheduler` no longer reports a peer-closed stream as a handler failure.** A handler that ends with
  `EX-NET-4008` is recorded as `StreamLifecycle` outcome `PEER_CLOSED`, logged at `DEBUG` with the stream id
  and engine, and emits no `PaqsHandlerFailure` event. Only the thrown exception's own type counts: a failure
  that wraps the signal, or follows a disconnect, keeps the `WARNING` and the event. A raw `StreamHandler` that
  ends on the Community stream's peer-closed signal leaves the `ERROR` count; Community HTTP swallows the signal
  itself, a send that fails because the peer ended the stream reports `EX-NET-4008` too and ends as
  `PEER_CLOSED`, and an Enterprise stream takes the quiet path once it adopts the type. Community also reports `EX-NET-4008` for a stream its
  carrier reclaims idle or tears down after a dispatch fault, so those end as `PEER_CLOSED` too.
- **A handler failure that `PaqsScheduler` isolates is logged with the stream id, the engine name and the
  exception class name.** The record named none of them, so it could not be matched to the
  `PaqsHandlerFailureEvent` of the same failure. An `Error` is logged at `ERROR` before it is rethrown.
  Neither record carries the exception message or a stack trace: a handler's message may hold request data.
- **`boot()` registers a JVM shutdown hook by default — embedding hosts must opt out.** The hook runs
  `KernelBootstrap.shutdown()`. A host that stops the kernel from its own lifecycle passes
  `registerShutdownHook(false)` in the same release that adopts 0.13, or a `SIGTERM` starts two stop sequences.
  The Spring host runtime is one such host. See `MIGRATION.md`.
- **`Subsystem.stop()` may run on a thread with no kernel `ScopedValue` bindings.** A `stop()` that reads
  `KernelProviders` fails when the hook or a host's lifecycle thread runs it. A `stop()` must not call
  `System.exit`, `Runtime.exit` or `Runtime.halt`, and `initialize()` and `start()` must not call `System.exit`.
- **`SubsystemOrchestrator.shutdown()` runs once under concurrent callers, and every caller returns after it
  completed.** A caller that loses the race waits for the winner; a call from a `stop()` on the stopping thread
  returns at once.
- **A second concurrent `boot()` on one `KernelBootstrap` instance throws `IllegalStateException`.** Booting
  again after a boot returned is unchanged.
- **Graph traversal refused under an unscopable storage context (ADR-102 Obligation 9).** Community SQL/PGQ serves `SEPARATED_SCHEMA` and `DEDICATED` and refuses `SHARED` tenant contexts; Community Cypher refuses every tenant context; SQL/PGQ also refuses a tenant context when no `PersistenceEngine` is bound in the calling scope; system-scope callers are unaffected; `GraphQueryException` `ISOLATION_SCOPE`.
- **Every graph traversal honours the descriptor's direction (ADR-102).** `traverseBreadthFirst` and `streamBfsJson` with an `INCOMING`, `BOTH` or `bidirectional` descriptor now return a different set than before; a caller relying on the old result moves to an explicit `OUTGOING` descriptor.
- **`findShortestPath(UUID, UUID)` throws `GraphQueryException` instead of returning not-found (ADR-102).** Two-argument shortest path is refused with `EX-GRPH-5002` (`SHORTEST_PATH`) for distinct and equal ids; callers must specify a `GraphEdgeDescriptor` through the three-argument overload.
- **Community refuses a traversal whose path length bound exceeds 64 (ADR-102).** A traversal where `Σ maxRepeat` (or `maxDepth` for breadth-first) exceeds 64 is refused before any I/O with `GraphQueryException` (`EX-GRPH-5002`, query type `PATH_LIMIT`).
- **`GraphDialect.buildMatchQuery` returns column `id` on both Community dialects, and `buildMultiHopQuery` refuses a bound above 64 (ADR-102).** Both now delegate to `buildPathQuery`: the result column was `target_id` and is `id`, and the SQL takes the start node through `CAST($1 AS uuid)` in a leading CTE. A caller reading the column of a transpiled `MatchDslTranspiler#transpileBfs` query by name reads `id`; `buildMultiHopQuery` with `maxHops` above 64 throws `IllegalArgumentException`.
- **A failing Community traversal surfaces as `GraphQueryException` (`PATH`) on both backends.** Exceptions during traversal execution are uniformly wrapped in `GraphQueryException` with query type `PATH`.
- **Two `HttpProvider`s at equal priority resolve by implementation class name.** The Community HTTP
  subsystem now selects through `BootstrapProviderSelector`, as the graph, persistence, security and
  crypto providers do, instead of taking the equal-priority provider `ServiceLoader` listed first. The
  Community persistence and security subsystems share the same routine, so their ranking is unchanged.
- **A subsystem's `initialize()` is bounded by a 300-second deadline (EX-BOOT-0003).** The orchestrator
  interrupts the booting thread when one `initialize()` runs past the deadline, and the boot fails with
  `SubsystemInitDeadlineException` (`EX-BOOT-0003`, rawArgs `[subsystemName, deadlineMs]`). The deadline
  holds even when `initialize()` then returns normally. The failure policy applies as for any other
  initialization failure, so an optional subsystem is dropped under `DEGRADE`. This is a behaviour change
  for adopters: an `initialize()` that legitimately takes longer than 300 seconds, such as a large
  migration, now fails the boot. Raise the limit with `KernelBootstrap.Builder#initializeDeadline(Duration)`
  (or `SubsystemOrchestrator.Builder#initializeDeadline(Duration)`), or pass `Duration.ZERO` to restore an
  unbounded wait. Only `initialize()` is bounded; `start()` and `stop()` are not. An `initialize()` that
  ignores interruption still holds the boot until it returns. The JFR event
  `eu.exeris.kernel.bootstrap.SubsystemInitDeadlineExceeded` records the expiry while `initialize()` is
  still blocked.
- **A publish under a bound but unregistered isolation key is refused (ADR-101).** A publish now resolves
  its isolation ordinal from the publisher's bound `STORAGE_CONTEXT`, so a publish under a tenant key that
  the engine's `isolationRegistry()` does not hold is refused with `EX-EVENT-6009` (reason
  `"unregistered-isolation-key"`), and was accepted before. There is no escape hatch: a refusal is
  fail-closed by design. Register each tenant key before publishing under its context. The outbox relay and
  the Kafka consumer loop are not affected, because they do not re-stamp. See `MIGRATION.md`.

- **On a brokered bus, a normal return from `EventBus.publish` means the client accepted the record, not that
  the broker acknowledged it (ADR-101 Ruling 2).** Two client-side failures change:
  - A record the Kafka client rejects before accepting it (a record too large, or a metadata timeout after
    `max.block.ms`) was lost: nothing read the failed send, and `publish` returned normally. `publish` now
    throws `EX-EVENT-6009` (reason `delivery-failed`) for these, so a caller that ignored the return will
    see the failure.
  - A send the producer completes exceptionally after `publish` has returned is never thrown. It is recorded
    as `KafkaPublishFailedEvent` with `publishMode` `"publishAsync"` and counted in
    `EventEngineStats.publishFailedTotal()`.

  A caller that needs the broker's acknowledgement uses `publishAndAwait`, unchanged. `EventBus.publish`
  states the promise in its Javadoc.

- **The `ScopedValue` slots of the `preview` surfaces move to holders in their own packages (ADR-100
  §3).** `EXECUTION_CONTRACT` and `executionContract()`, added on the 0.13 line and never released,
  leave `KernelProviders` for `spi.contract.ContractKernelProviders`. `GRAPH_PROVIDER`,
  `GRAPH_ENGINE` and `graphEngine()` move to `spi.graph.GraphKernelProviders`, and `TIME_SOURCE` and
  `timeSource()` to `spi.time.TimeKernelProviders`, with the behaviour of each unchanged
  (`timeSource()` returns `TimeSource.SYSTEM` when unbound). A `stable` signature no longer names a
  `preview` type once the bridges below are gone. `StableSignatureArchitectureTest` enforces it.
- **Graph: the published Community churn-to-data contract is `< 23x`, the bound `GraphChurnRatioTck` enforces (was `< 20x`, "met in the faster regime").** The Community Bolt path settles into one of two allocation regimes per JVM, 17.5–17.9x and 20.8x on `development/0.13.0`, so a single `< 20x` figure held in one regime and failed in the other; `graph.md` §2 now publishes the bound that covers both, with the observed range as its description. `GraphChurnRatioTck.documentedContract()` returns 23.0 for Community. The SQL/PGQ path has no churn binding, and `graph.md` no longer claims a JDBC figure. `EX-GRPH-5005` / `ExcessiveAllocationException` stay declared and are documented as reserved (nothing throws them). Documentation, TCK and Javadoc only; no signature changes.

- **The identity a declared `@Schedule` job runs as is ruled (ADR-057 Amendment A1, docs and TCK only).**
  The kernel issues no service principal at 1.0: a declared job is submitted with only
  `SecurityProvider.systemStorageContext()` bound and runs with no `PrincipalContext`. A declaration on a
  `TENANT` or `UNIVERSE` entity, or on an action that names roles or has an empty role set (which
  requires an authenticated caller), is refused at build time by the tooling, so at 1.0 no declaration
  passes and `@Schedule` stays reserved until a service principal exists. N replicas fire a declared
  job N times. The either-context refusal rule is unchanged and the `storageContextOrSystem()` fallback of a principal-only submission is
  documented in `docs/subsystems/scheduling.md`. `AbstractJobSchedulerTck` gains a case asserting that a
  storage-only submission runs with no principal bound. No signature changes.

- **`exeris-kernel-bom` manages Testcontainers 2.0.5, whose modules are named `testcontainers-*`.** A build that imports the BOM and depends on the 1.x names (`junit-jupiter`, `postgresql`, `kafka`, `neo4j`) no longer gets their version from it. The first imported BOM wins, so importing `exeris-kernel-bom` before an own 1.x BOM resolves core `testcontainers` 2.0.5 beside 1.x modules; rename to the 2.0 artifacts and the `org.testcontainers.<module>` classes.

### Deprecated

- **`findShortestPath(UUID, UUID)` is deprecated for removal before the graph SPI is promoted.** Use `findShortestPath(GraphEdgeDescriptor, UUID, UUID)` instead.
- **`GraphTraversal.includeStartNode()` and `includePayload()` are deprecated and have no effect.** No binding reads them.
- **`KernelProviders.GRAPH_PROVIDER`, `GRAPH_ENGINE`, `graphEngine()`, `TIME_SOURCE` and
  `timeSource()` are deprecated for removal in the first 1.0 release candidate.** Each field is the
  very same `ScopedValue` instance the holder declares, so a binding made through either name is
  visible through both and each accessor delegates; migrate by naming the holder instead.

### Added

- **`AbstractHttpResponseBodyEncoderTck` and `AbstractHttpResponseBodyEncoderRegistryTck` pin the server-side response body encoder contract (TCK, ADR-034).** The suites judge `supports`, the live non-empty body allocated through the context allocator, a `null` payload, release of every buffer on a failed encode, no retention of the returned buffer, the declared `content-type`, and the registry's `null`-not-fallback answer; bound at Community tier by `CommunityJsonResponseBodyEncoderTckTest` and `CommunityResponseBodyEncoderRegistryTckTest`. No SPI change.
- **`EX-PERS-5009`, `PersistenceProviderException.rlsBypassRole`, `persistence.rlsAllowBypassRole` and the `eu.exeris.kernel.persistence.RlsBypassRole` JFR event (ADR-012 §4c.4).** The code and its factory are SPI (stable `spi.persistence` exceptions, additive); the event lives in Core so any binding can emit it. `AbstractRlsBypassRoleCheckTck` is the suite a binding that installs a row-level-security interceptor binds. A dedicated pool whose role bypasses is refused at its first request. `PersistenceEngine#registerInterceptor` documents the refusal.
- **`transport.maxQueuedWriteBytes` bounds a stream's outbound queue (ADR-071, ADR-007).** The key fills `TransportConfig#maxQueuedWriteBytes()` at the transport subsystem and at the HTTP and WebSocket listeners. `-1` removes the bound; `0` and other negatives are refused at startup. `AbstractTransportStreamTck` gains `QueueWriteDoesNotWait`, which binds every transport, and `WriteBackpressure`, behind the hook `supportsWriteBackpressure()` (default `false`). A `write` that parks emits `TransportWriteParkEvent` (`eu.exeris.kernel.core.transport.WriteBackpressurePark`) once, before its first park.
- **Stream routes are resolved and served over HTTP/2.** A request for a stream route that arrives over TLS
  with ALPN `h2`, a prior-knowledge preface or an `h2c` upgrade now reaches its stream handler instead of the
  respond-once handler. The head is a `HEADERS` frame, each event one or more `DATA` frames, a graceful close
  an empty `DATA` frame with `END_STREAM`, and an authorization that expires mid-stream resets the stream with `RST_STREAM(CANCEL)`; `emit` parks on the
  smaller of the stream's and the connection's flow-control window and on a per-stream bound of
  `exeris.http.stream.creditWindowBytes` bytes queued to the transport. Each stream runs on a thread of its
  own, authorized by the dispatch HTTP/1.1 uses, and holds a `SETTINGS_MAX_CONCURRENT_STREAMS` slot until its
  handler returns; a peer `GOAWAY` or the end of the connection ends every stream. Core gains `StreamEgress`,
  the protocol side of a held-open stream, which `HttpStreamEngine` runs over.
- **The developer-licence workload-admission mechanism (ADR-089): `spi.contract.WorkloadAdmission`, its
  `ContractKernelProviders.WORKLOAD_ADMISSION` slot, the Core limiter and Community enforcement. It is inert:
  the contract gate binds `WorkloadAdmission.UNGATED` for every contract, so no kernel behaves differently
  until a developer key signs the manifest of a kernel that declares a requirement.** Under an enforced gate a driver admits each inbound
  connection at accept and closes a refused one before it writes a byte; asks the gate before each HTTP/1.1
  message and each HTTP/2 stream, an HTTP/2 stream route included, is routed or forked, and answers a refused one `429` with `Retry-After: 1` (HTTP/2:
  `HEADERS` with `END_STREAM`, not `RST_STREAM`); and stamps `Exeris-License: development` on every final
  response and every `101`, dropping any application header of that name. `DeveloperWorkloadAdmission` is
  the limiter: the generic cell rate algorithm with a one-second burst, and a bounded connection counter,
  both lock-free and allocation-free. A driver reads the slot once in `start()`; a read on a connection
  thread finds it unbound. `ContractBootstrapStep.run` now returns a `ContractDecision`, and
  `KernelBootstrap` binds the contract and the gate together. **For anyone binding the TCK:**
  `AbstractWorkloadAdmissionTck` (HTTP) and `AbstractTransportWorkloadAdmissionTck` are new abstract suites a
  server-side HTTP or transport driver binds; the Enterprise engines bind them when they move to 0.13.
- **A closed `TransportStream` says who closed it.** `read`, `write` and `queueWrite` on a closed stream throw
  `TransportStreamClosedException`, an `IllegalStateException` carrying `EX-NET-4008` when the stream's remote
  end was observed first (or the transport tore it down) and `EX-NET-4009` when it was closed through this
  endpoint. Code that catches `IllegalStateException` keeps working. The Community TCP stream throws it at every
  closed-stream site. **For anyone binding the TCK:** `AbstractTransportStreamTck` now asserts the type, and
  `EX-NET-4009` after a local `close()` or `reset()`, so a binding that throws a bare `IllegalStateException`
  fails those cases. The Enterprise QUIC stream binds the suite and needs the type when it moves to 0.13.
- **`KernelBootstrap.shutdown()` and `Builder#registerShutdownHook(boolean)`; a standalone `boot()` stops the
  kernel in order on `SIGTERM` (ADR-007 §5).** `shutdown()` is idempotent and returns after the ordered stop;
  called while `boot()` is still initializing or starting, it records the request, `kernelMain` is not run and
  `boot()` returns normally. `boot()` registers one JVM shutdown hook (thread `exeris-kernel-shutdown`) that runs
  `shutdown()` and removes it before returning, unless the builder disables it.

- **Multi-hop path traversal primitive.** `GraphPathSpec`/`GraphHop`, `traversePath`, `streamPathJson`, `buildPathQuery`; one request, terminal frontier, walk semantics, per-hop direction; Community runs it as one statement / one query.
- **A choreography `Start` for an instance the engine already holds is pinned as a no-op, and the absorbed
  delivery is observable.** A running, parked or completed instance is not run again and the supplied plan is
  ignored; `AbstractFlowChoreographyTck` pins each state for every binding. Each absorbed `Start` emits the new
  JFR event `eu.exeris.kernel.flow.ChoreographyStartIgnored` (`engineName`, `instanceIdMost`,
  `instanceIdLeast`, `existingState` naming the `FlowState`: `RUNNING`, `PARKED`, `COMPLETED` or
  `FAILED_ROLLEDBACK`, or `TERMINAL` when the finished instance's state is no longer cached). One limit is documented on `ChoreographyDecision.Start`: a non-terminal durable row is resumed rather than treated
  as a duplicate, which raises no event. The no-op across a restart holds while the snapshot store keeps the terminal row.
- **Core binds `OPENSSL_cleanse` and exposes it as `CoreOpenSslRuntime#cleanse(MemorySegment)`.** The
  facade zeroes a native segment through the C routine, skipping null and zero-length segments and
  refusing a heap segment. The
  zeroization audit found no Java-owned segment that holds key material (OpenSSL owns and clears the
  TLS secrets), so no call site invokes it yet; the `SensitiveBuffer` SPI remains deferred with FIPS
  scope. `CoreOpenSslCleanseTest` runs against the pinned OpenSSL matrix.

- **`EventEngineStats.publishFailedTotal()` counts asynchronous publish failures on a brokered bus (ADR-101
  Ruling 2).** The new component is kept apart from `failedTotal`, which still counts handler errors only. The
  seven-argument constructor remains as a bridge that reports zero, so existing callers compile unchanged.
  The change is recorded in `docs/stability-matrix.md`.

- **`HttpExchange` reports the client's transport address.** `remoteAddress()` and `remotePort()` return
  the immediate transport peer of the connection that carries the exchange, which is the proxy when one
  sits in front; the kernel reads no forwarded header. `null` and `-1` mean no network transport backs
  the exchange. `HttpStreamExchange` carries the same pair. Community binds both on HTTP/1.1, TLS and
  HTTP/2 exchanges, pinned by `AbstractHttpServerPeerAddressTck`. The Enterprise tier does not override
  them yet, so its exchanges report `null` and `-1`.

- **Tenant isolation for events (ADR-101, Ruling 1).** `EventDescriptor` carries an `isolationOrdinal`
  (`0` = unscoped). `EventBus.subscribeScoped(eventType, handler)` delivers only the events published under
  the subscriber's bound isolation key. `EventEngine.isolationRegistry()` returns an `IsolationKeyRegistry`
  (`IsolationKeySpec`), and `EX-EVENT-6012` reports a key conflict. The Kafka binding carries the ordinal in
  the record header `exeris-isolation-ordinal` on every producer path and reads it on the consumer loop. The
  Community JDBC outbox and event log gain `isolation_ordinal` (migration `V0.13.0__add_event_isolation_ordinal.sql`).
  `EventDescriptor`'s seven-argument constructor and `of` remain, and produce unscoped descriptors. The
  `AbstractEventBusTck`, `AbstractEventRegistryTck`, `AbstractKafkaEventEngineTck` and `EventBusZeroAllocTck`
  suites carry the cases. See `docs/subsystems/events.md` "Isolation (ADR-101)".
- **GraalVM native-image is supported as an opt-in build.** The Core, Community and Kafka jars ship
  reachability metadata (the SPI's file is empty) under `META-INF/native-image/eu.exeris/<artifactId>/`, and Community ships the image
  build arguments it needs (`--enable-monitoring=jfr`, two `--add-opens`, `-H:+SharedArenaSupport`), so an
  application builds an image with no configuration of its own for the kernel. GraalVM 25 or newer, OpenSSL 3
  on the host. HotSpot/C2 stays the default and the only runtime with asserted performance targets. Each
  module's metadata is checked against its declaration sites by a unit test. ADR-103.

- **`RequiresRoleProcessor` emits native-image reachability metadata for the `RoleCheckRegistry` it
  generates.** Next to the class it writes `reachability-metadata.json`, by default under
  `META-INF/native-image/eu.exeris.kernel.security.generated/role-check-registry/`, overridable with the
  processor option `exeris.requiresrole.nativeImageMetadataDir` (which must start with
  `META-INF/native-image/`). It registers the type and the five accessors `GeneratedRoleRegistryLoader`
  binds; without it a native image loads the fail-closed empty registry and every `@RequiresRole` denies
  (ADR-103).
- **Scoped issuer keys and the developer licence (ADR-088, ADR-089).** Each pinned key carries a scope. `prod`:
  all six environments, no maximum validity, no workload ceiling, commercial artifacts. `dev`: `development` only,
  30 days from `issuer.issuedAt` to `validUntil` plus the grace period, at most 50 requests per second and 10
  connections with no growth allowance, an absent envelope refused, `issuedAt` required, no `PERPETUAL_INTERNAL`,
  commercial artifacts. `ent`: as `prod`, and enterprise-private artifacts too. A scope breach is `HARD`, and no
  enforcement rule softens it: `EX-LIC-0009` (environment, the declared one included), `EX-LIC-0010` (validity),
  `EX-LIC-0011` (envelope), `EX-LIC-0012` (a requirement of a class the key may not entitle) and `EX-LIC-0013` (a
  key with a ceiling signed a `capability` or `environment` rule below `HARD`). A key with no ceiling cannot sign
  `workloadEnvelope: HARD` (`EX-LIC-0001`). The kernel verifies a manifest under a developer key and holds its
  envelope at `HARD` through `DeveloperWorkloadAdmission`, only when a requirement is declared; a Community-only
  classpath is never gated. New: `EntitlementClass`, `IssuerKeyScope`, `TrustedIssuerKey`. `AbstractLicenseManifestCryptoTck`
  adds Tests 5 to 8 and the gate cases. **For anyone binding the TCK:** its `verifyManifest` hook takes a `TckKeyScope`
  and a new abstract `decide` hook runs the gate's decision; `AbstractEntitlementRequirementTck` asserts the class.
- **The boot verifies a signed license manifest and enforces its entitlements (ADR-088, ADR-089,
  #608).** Phase 0 of `KernelBootstrap.boot()` reads `license-manifest.json` (or
  `license.manifest.path`), checks it against ADR-088's v1 schema, canonicalizes it per RFC 8785 and
  verifies its Ed25519 signature against the embedded `TrustedIssuerKeyStore`, before the
  orchestrator runs. Without a manifest the kernel boots under the Community fallback, and refuses
  the boot (`EX-LIC-0005`), in every environment, when an `EntitlementRequirement` is on the
  classpath. The result is the `ExecutionContract` in
  `spi.contract` (preview); `SOFT` and `AUDIT` violations are reported once each, and every gate
  decision is recorded as `ContractResolvedEvent`. Covered by `AbstractExecutionContractTck`,
  `AbstractLicenseManifestCryptoTck` and `AbstractEntitlementRequirementTck`. Not yet: metering,
  offline revocation and the cost
  measurement against ADR-089's 5 ms (#605).
- **`KernelProviders.TRANSACTIONAL_EXECUTOR` publishes the kernel's `TransactionalExecutor`.** The
  Community persistence subsystem binds a `TransactionOrchestrator` over the shared engine next to
  `PERSISTENCE_ENGINE`, for the same scope, so a caller reads `KernelProviders.transactionalExecutor()`
  instead of constructing one. Its retry policy comes from `persistence.transaction.retry.maxAttempts`
  (default `1`, no retry) and `persistence.transaction.retry.baseDelayMs` (default `50`), resolved by
  `TransactionRetryPolicy.fromConfig`; a `maxAttempts` below `1` fails the boot. Enterprise binds
  the slot in its own persistence subsystem separately.

- **The Community OIDC validator accepts EdDSA (Ed25519) tokens, with the algorithm pinned per key (ADR-040 A1).** A JWKS entry of type `OKP` on curve `Ed25519` is installed beside the RSA entries and verifies tokens whose header names `EdDSA` (or `Ed25519`); an RSA entry still verifies only RS256. The key decides the algorithm: a header that names another algorithm than its key's is denied with `EX-SEC-2002` before any signature is checked, whichever key the `kid` selects. Ed25519 is verified by the JDK's default provider, so no dependency is added. A JWKS that already publishes an Ed25519 key, which the validator ignored, now has it honoured, and an issuer that signs access tokens with Ed25519 needs no change to its tokens. `ES*`, `PS*` and `Ed448` stay unsupported, and the set is not configurable.

### Added — verification

- **The shared-scope matrix is bound on `uuid` keys.** `CommunityPersistenceSharedScopeUuidIT` runs
  `AbstractSharedScopeAccessMatrixTck` against live PostgreSQL with `uuid` owner and scope columns, bound
  through `bindUuid`. The `uuid` form of the reference policy is published beside the `TEXT` one: the
  tag check has no `COALESCE` (`NULL` is the only private tag) and the tenant arm is the unguarded cast.
  The `TEXT` tag check cannot be installed on such a column; `CREATE POLICY` refuses it with `22P02`.
- **The three HTTP/2 header limits are a TCK contract.** `AbstractHttp2HeaderLimitTck` judges
  `http.maxHeaderBlockSize`, `http.maxHeaderListSize` and `http.maxStringLiteralSize` on the wire: a
  request at each limit is served, one octet over is refused without reaching the handler, and the
  server advertises `http.maxHeaderListSize` as `SETTINGS_MAX_HEADER_LIST_SIZE`. A refusal of an
  oversized field section or literal is a `431` on the stream, an `RST_STREAM` with an error code or a
  `GOAWAY` with an error code, and a refusal that keeps the connection keeps the HPACK dynamic table in
  step: a request that references entries the refused block added is served with them. A block that
  does not decode is `GOAWAY(COMPRESSION_ERROR)`. Community binds it with
  `CommunityHttp2HeaderLimitTckTest`.
- **The native symbols a binding needs are a TCK contract.** `AbstractAbiSymbolResolutionTck` takes a
  manifest derived from the descriptor tables the loaders bind from, never hand-listed, and fails when a
  `REQUIRED` symbol does not resolve in the host library (every miss named in one failure), when an
  alternatives group has no resolvable member, and, on a run pinned to one OpenSSL major, when an
  `OPTIONAL` symbol is missing. `OpenSslDowncall`, `SyscallDowncall` and `CommunityForeignCall` now state
  each row's library, platform and resolution; `CoreOpenSslLoader` binds every OpenSSL row from those attributes, and `SyscallErrno` takes its errno candidates from the `errno` group (the version probes and the syscall loader keep their own dispatch, with the attributes pinned by tests).
  Core binds the suite for OpenSSL and for the socket syscalls, Community for `SSL_set_fd`.
- **The TLS matrix refuses a class that executed fewer tests than its floor.** The report check that
  only refused a skip or an empty class is `.github/scripts/tls-matrix-floor.sh`, reading
  `.github/tls-matrix-floors.txt`: a minimum executed count per class (tests minus skipped), zero-skip
  where a skip is a gap, and a total. The OpenSSL-gated Community classes that no matrix step selected
  are now selected and floored, and the Core TCK bindings that skip by design have a floor instead of an
  exemption.

- **The key's algorithm, not the header's, is a TCK contract.** `AbstractSecurityProviderTck.PerKeyAlgorithmPinContract` accepts an EdDSA token under its Ed25519 key's `kid` and denies an EdDSA token under an RSA key's `kid`, an RS256 token under an Ed25519 key's `kid`, an Ed25519-signed token whose header names RS256, and an RSA-signed token under an algorithm its key is not pinned to (RS512). The five hooks default to existing fixtures, so a binding that verifies no EdDSA token stays green; Community binds all five.

### Fixed

- **Community memory-pressure admission engages when a budget is configured.** Each server-mode carrier samples the allocator at start and every second; before, nothing refreshed the level, so it stayed NORMAL. `memory.offHeapBudgetBytes` gives the Community allocator a budget its stats report; unset keeps the previous behaviour. The Community provider accepts a positive `totalOffHeapBytes` as a pressure budget, not a cap, instead of refusing it. The arbiter's 30 s startup grace follows the bound `TimeSource`.

- **HPACK sizes table entries and the field section by the octets on the wire.** The decoder measured an entry, and the field section, by re-encoding the decoded String as UTF-8. An obs-text octet that is not valid UTF-8 became U+FFFD and counted three octets where the client counted one. The server then evicted entries the client still held, and a later request referencing one failed as a COMPRESSION_ERROR, or a field section within http.maxHeaderListSize was refused. Sizes now come from the octets read. New AbstractHttp2HeaderLimitTck group ObsTextOctets.

- **`spi-api-diff --history` labels each transition with the stability conf at its old ref, not the working tree's (tooling).** Regenerating the release history after a surface is promoted no longer reports that surface's earlier `preview` breaks as `stable` breaks; a single `--old/--new` run keeps judging by the current conf. `--self-test` pins the choice for each mode against a throwaway repository, and CI runs it.

- **A Community stream's `write` no longer grows its outbound queue without limit against a peer that stops reading (#556).** The backpressure `TransportStream#write` documented was never honoured: the remainder the socket refused was copied into the queue however slow the peer. The queue now holds at most the bound, and the writer parks until the peer has taken half of it or the stream ends.
- **An SSE event larger than `http.stream.creditWindowBytes` no longer parks `emit` forever on HTTP/1.1; it is admitted once nothing is outstanding.** `AbstractHttpStreamExchangeTck` gains the case.
- **A WebSocket `send` against a peer that stopped reading no longer stalls that connection's pongs and close echo.** The egress wrote every frame with `write` under its lock, so a data write parked at the outbound bound held the lock the frame loop needs to answer a ping or a close until the idle sweep closed the stream. Every frame now goes through `queueWrite` in its own pooled buffer; data frames wait for credit (the bytes the transport has not yet released, against `transport.maxQueuedWriteBytes`) without the lock, and control frames never wait.
- **A completed flow is not run again, and does not come back as parked, after a terminal catalog evicts it or the engine restarts.**
  With a snapshot store bound, completion replaces the instance's row with a `COMPLETED` snapshot whatever
  `terminalCatalogMaxSize` says. A resubmit or a choreography `Start` after an eviction or a restart is
  absorbed as terminal, even with a plan for another definition, `lookupParked` returns empty, and a wake is
  refused with `NOT_PARKED`. Before this fix the default unbounded catalog deleted the row on completion, so a
  `Start` redelivered after a restart ran the saga again, and in bounded mode a flow that never parked ran
  again from its first step and one that had parked came back as `PARKED`. The engine no longer calls
  `FlowSnapshotStore.delete`; storage grows by one row per finished instance until the binder deletes it, and
  deleting one lets that id run again. `FlowSnapshotStore` states that a store accepts and returns terminal
  snapshots, which `AbstractDistributedFlowSnapshotStoreTck` now checks, and `AbstractSagaRecoveryTck` gains the
  `createBoundedEngine(int)` obligation, whose default throws so that no binding skips it. `AbstractSagaRecoveryTck`
  gains `CompletedInstanceAcrossRestart`, and `RestartUnderLoad` expects the `COMPLETED` row.

- **A write after a TLS peer's `close_notify` no longer fails as `TlsHandshakeException` (`EX-NET-2001`) and is no longer logged as `Community HTTP stream handling failed`; a write stalled across `close_notify` ends the stream through the closed signal instead of an abortive dispatch-fault teardown (#686, #714).** The Community engine does not wrap after the peer's `close_notify`, so the stalled bytes are dropped with their loans released and the writer's next call reports `EX-NET-4008`. A session the peer ended right after the handshake is no longer mistaken for a handshake still in progress. TLS 1.3 half-close is not supported. The first failed socket call of a JVM reads its own errno: the first errno read of a JVM returned `ENOENT`, because initialising the reader overwrote the errno of the call, so the first `EAGAIN` on a send or a receive was not retryable and aborted, with `EX-NET-4002`, a connection that was only under backpressure. The readers are now initialised when `SyscallHandles` is constructed. Errno is still read in a second downcall, so activity of the JVM between the two can overwrite it.
- **A thread blocked in `read` on a Community TCP stream is woken by every transition that ends the stream.**
  The wake was tied to winning the first `close()` or `reset(long)`, a close whose teardown was deferred
  behind queued writes removed the reader's registration, and the read loop ignored a requested close, so a
  reader could park again with nothing left to wake it. Every terminal transition now wakes the reader, a
  writer and a registration waiter; a repeated `close()` or `reset(long)`, a send failure that aborts the
  stream and the final teardown included, and a reader still completing the TLS handshake stops on a
  requested close. A send failure finishes the teardown once its thread has released the outbound slot, and the slot gate no longer lets a nested cleanup release a slot its caller holds.
  Bytes a peer sent before it ended the stream stay readable after a send-failure abort that follows
  its end; a local `close()` or `reset(long)` still discards them.
  `AbstractTransportStreamTck` gains the cases that pin the reader's wake on the stream's own `close()` and on the
  peer's `reset(long)`.
- **The Central bundle is clean on Maven 3.10, and the release dry run builds it.** `central-publishing-maven-plugin` moves to 0.12.0, which deletes the `maven-metadata-local.xml`, `_remote.repositories` and `.locks` files Maven 3.10 writes into the staging repository and 0.11.0 left in the bundle, where Central refuses it. `release.yml`'s dry run now runs `deploy -DskipUpload=true`, and `tools/central-bundle-gate/central-bundle-gate.sh` (with `--self-test`) fails a bundle holding any entry outside `<group>/<artifact>/<version>/`, any file in a version directory not named `<artifact>-<version>…` (which catches `maven-metadata-*`, `_remote.repositories` and `.locks`), or a version directory without its `.pom`.
- **A TLS write that meets a full send buffer on a Community TCP stream stalls instead of resetting the
  connection.** The engine reported `SSL_ERROR_WANT_WRITE` as `NEED_WRAP`, and the drain treated every status
  but `OK` as fatal, so a response larger than the kernel send buffer to a slow reader ended in an abort. The
  head write now stays queued with write interest armed and is retried with the same buffer address and
  length, which OpenSSL requires without partial-write mode; a write that waits for the peer (`NEED_UNWRAP`)
  stalls without write interest and is flushed after the next ingress batch, whichever thread holds the
  outbound slot when the batch arrives. A fatal wrap status aborts the stream under the outbound slot and
  wakes its waiters: the failure is thrown to the writer when its own thread runs the drain, and otherwise
  the stream ends and the writer's next call reports the closed signal. It used to re-enter `close()` under
  the slot and lose the queued write silently.
- **An HTTP/2 request body larger than 64 KiB completes.** The Community session returns stream and
  connection credit as it consumes DATA, never beyond `http.maxRequestBodyBytes`, enforces its receive
  windows (`FLOW_CONTROL_ERROR`), and refuses with `REFUSED_STREAM` a stream whose body would take the
  bodies buffered on one connection past `http.maxRequestBodyBytes`.
- **HTTP/2 respond-once responses honour the peer's connection and stream flow-control windows.** The
  session applies `WINDOW_UPDATE` and `SETTINGS_INITIAL_WINDOW_SIZE`; a body the windows cannot carry
  yet finishes on a task that waits for credit while the frame loop keeps reading, and every write to
  the connection goes through one writer. A response larger than 65 535 bytes to a client that keeps
  the default window is no longer sent past it.
- **An `h2c` upgrade consumes the client connection preface and answers the upgrade request on stream 1; a
  compliant client (`curl --http2`, `nghttp -u`) no longer receives `GOAWAY(PROTOCOL_ERROR)`.**
- **Inbound HTTP/2 frames are validated against the server's own `SETTINGS_MAX_FRAME_SIZE`; a peer's value no
  longer raises or lowers the inbound limit, an oversized frame is `GOAWAY(FRAME_SIZE_ERROR)`, and an
  out-of-range value is `GOAWAY(PROTOCOL_ERROR)`.**
- **`findShortestPath(UUID, UUID)` no longer reports not-found for a pair it never searched; it refuses (see Changed).**
- **The SQL/PGQ graph backend's `deleteNode` removes the node's connected edges (#468).** One statement
  deletes, from every registered edge table whose descriptor names the label on the source or target
  side, the rows touching the node, then the node row; matches the Cypher backend's `DETACH DELETE`;
  an edge table not registered through `registerEdges` is not cascaded. A registered edge table that
  names the label but whose table name is not a valid SQL identifier fails the call with
  `GraphQueryException` before any statement runs; one that does not exist in the current scope fails
  the statement with the persistence engine's translated error. Nothing is deleted in either case.
- **A `SIGTERM` to a standalone kernel no longer exits without draining or stopping.** The JVM shutdown hook
  runs the ordered stop: readiness turns `503`, the transport drains its in-flight requests, and subsystems stop in
  reverse start order with memory last.
- **The Community server sends its whole certificate chain, not its leaf alone (#532).** The server loaded its
  certificate file with `SSL_CTX_use_certificate_file`, which keeps only the first certificate, so a client that
  trusts the root alone could not verify a chained server. It now loads the file with
  `SSL_CTX_use_certificate_chain_file`, which sends every certificate after the leaf. The new handle is
  `CoreSslHandles.CtxHandles#invokeCtxUseCertChainFile`.
- **ALPN selection honours `http.maxVersion` (#533).** The HTTPS listener selected `h2` whenever a client offered
  it and ignored its own configuration. The listener's ALPN list now comes from `HttpConfig#maxVersion`: a listener
  capped at HTTP/1.1 offers and selects `http/1.1` only, and an offer of `h2` alone to it is answered with no ALPN
  protocol. The h2c and prior-knowledge paths and ALPN share one predicate, `HttpVersion#supportsMultiplexing`.
- **A WSS listener never selects `h2`.** The WebSocket engine built its TCP listener with the default
  ALPN list, so a client offering `h2` was answered `h2` on a connection that can only serve the
  HTTP/1.1 upgrade. Its list is now `http/1.1` alone, and the Community ALPN selector selects only a
  protocol the listener's list names, so a list naming `h2` without `http/1.1` no longer falls back to
  `http/1.1`.
- **A failed release no longer hides a failed client-engine binding (#558).**
  `CommunityKernelCryptoProvider#createClientTlsEngine` threw the release failure when the peer binding had failed
  and the release also failed, so the caller lost the binding failure. The release failure is now attached to the
  binding failure as a suppressed exception, and the binding failure is the one thrown.
- **An `Error` thrown by a subsystem goes through the failure policy instead of escaping
  `KernelBootstrap` raw (#619).** `SubsystemOrchestrator` caught only `RuntimeException` around
  `initialize()` and `start()`, so a `NoClassDefFoundError`, `ExceptionInInitializerError`,
  `ServiceConfigurationError` or any other `Error` skipped the failure policy, the `FAILED` health state and
  the `SubsystemInitialized(success=false)` event, and reached the caller of `boot()` unwrapped; under
  `DEGRADE` an optional subsystem failing that way aborted the whole boot. Such an `Error` is now wrapped
  in `SubsystemException` (`EX-BOOT-0002`) like any other unchecked failure, so an optional subsystem
  under `DEGRADE` is dropped and every other case fails as `KernelBootstrap.BootstrapException` with the
  `Error` as root cause. An `Error` from provider discovery fails the boot as `BootstrapException`; one
  from `stop()` is logged and skipped like an exception. A `VirtualMachineError` still propagates
  unchanged. The `Subsystem` Javadoc states the rule. New TCK `AbstractSubsystemErrorRoutingTck`, bound
  in Core by `CoreSubsystemErrorRoutingTckTest`.
- **An oversized HTTP/2 field section is refused with `431`, and a malformed HPACK block closes the
  connection with `GOAWAY(COMPRESSION_ERROR)`.** A field section over `http.maxHeaderListSize`, or a
  literal over `http.maxStringLiteralSize`, stopped the HPACK decoder part-way: fields after the
  overflow that use incremental indexing never entered the server's dynamic table, so a later request
  on the connection that referenced them decoded to other fields than the client sent, and the stream
  was answered `400`. The decoder now reads such a block to its end, applying every insertion and
  table-size update and discarding the fields, and the Community server answers the stream
  `431 Request Header Fields Too Large` (RFC 9113 §8.2.3, RFC 6585 §5). A block that fails to decode
  any other way is `GOAWAY(COMPRESSION_ERROR)` (RFC 9113 §4.3); it was a `400` on a connection left
  open. `http.maxHeaderBlockSize` stays `GOAWAY(PROTOCOL_ERROR)`.

### Fixed — verification

- **The live graph contract TCK runs against PostgreSQL and Neo4j.** Connected-pair shortest path
  and delete cascade are asserted against both backends (`AbstractGraphSessionLiveContractTck`,
  `CommunityGraphSessionPostgresContractTckIT`, `CommunityGraphSessionNeo4jContractTckIT`);
  `ExecutionGraphZeroAllocTck` measures a three-argument search over a seeded connected pair, and the
  Community zero-alloc binding is an integration test.
  **For anyone binding the TCK:** the zero-alloc TCK now needs a live backend, and `bootstrapSubsystem`
  throws `IllegalStateException` unless the engine persists the seeded edges and the three-argument
  search finds the 2-hop path.
- **`central-verify` verifies release candidates and skips tags that are not releases.** A GitHub
  release for `vMAJOR.MINOR.PATCH-RCn` is verified against Central like a final release (ADR-065
  amendment A1); a release for any other tag ends the run with a notice instead of failing it. The
  tag classification lives in the script (`--classify-tag`), which the workflow calls. The default
  "latest tag" stays the highest final release. With `--self-test`, the negative controls run against
  a fixed reference release and `--wait-minutes` bounds only the wait for the target version, starting
  after them. An empty served checksum file is a failure line for that file instead of a traceback,
  with a negative control of its own.
- **Surefire and Failsafe are on 3.6.0, and every execution selects the test classes it selected on
  3.2.5.** Both are pinned once, in the root POM; the class sets were compared per execution and per
  CI tag selection. The tests use Testcontainers 2.0.5, which does not depend on `junit:junit`, so no
  module has JUnit 4 on its test classpath and none declares the Vintage engine; with `junit:junit`
  present and no declared engine, Surefire 3.6 applies `groups`/`excludedGroups` as JUnit 4 categories,
  so every tagged selection runs nothing and the default execution runs every excluded tag (#577).
- **The `*Research` allocation harnesses are excluded by a tag, not only by their names.** The five
  in Core and Community carry `@Tag("research")` and run only through the `research` profile
  (`mvn -pl exeris-kernel-core,exeris-kernel-community -Presearch test-compile surefire:test`);
  Sonar's S2699 and S3577 are suppressed for them alone (#564).
- **The provider-precedence contract runs the kernel's selection.** `highestPriorityWins()` in the
  graph, persistence, HTTP and security provider TCKs compared a maximum computed in the test with the
  provider the test had created, which holds for any implementation. It now stages a rival one priority
  step above and one below the provider under test, in both discovery orders, and requires the binding's
  selection to return the highest by identity. The telemetry TCK drops the equivalent test: the kernel
  selects no `TelemetryProvider`. **For anyone binding the TCK:** the four provider TCKs need the
  template method `selectAmong(List)`, which delegates to your kernel's selection routine
  (`BootstrapProviderSelector.selectHighestPriority` in Core and Community); its default throws, so an
  unbound provider TCK fails instead of passing. The Enterprise `PersistenceProvider` and `HttpProvider`
  TCK bindings must implement it when they move to 0.13, and `EnterpriseHttpSubsystem`, which selects
  inline, must first route its selection through `BootstrapProviderSelector.loadHighestPriority`:
  until then a binding that delegates to `selectHighestPriority` proves a routine that kernel does not
  run. The Enterprise telemetry binding loses `highestPriorityWins` with no replacement.
- **`AbstractFailurePolicyTck` observes the boot itself.** The three `boolean` hooks, each of which a
  hardcoded `true` satisfied, are replaced by `bootCapturing(subsystems, degrade, kernelMain)`; the TCK
  supplies counting subsystems and judges the boot by what they saw, and adds the cases that a mandatory
  and a FOUNDATION failure still abort under `DEGRADE`. **For anyone binding the TCK:** implement
  `bootCapturing` as in `AbstractSubsystemErrorRoutingTck`.
- **`AbstractGracefulShutdownTck` is bound in Core and can no longer pass without observing a stop.**
  `CoreGracefulShutdownTckTest` boots six stub subsystems through the real bootstrap and checks the
  order and the drain of the shipped stop path. The TCK fails when the handle carries fewer than two
  tracked engines, when an engine is bound to another order list, or when engines are not closed within
  10 s of the trigger. **For anyone binding the TCK:** supply at least two `TrackedEngine`s bound to the
  handle's order list.

## [0.12.0] — 2026-09-30

### Breaking

None on a declared surface. [`docs/stability-matrix.md`](docs/stability-matrix.md) declares the SPI
surfaces, and the SPI Compatibility Gate (`tools/spi-api-diff`) reports `semver=0.1.0` against
`v0.11.0` with 0 `stable`, 0 `stable`-source and 0 `preview` breaks. Core, Community and the Maven
coordinates are not declared surfaces.

These changes need an edit on the consumer's side; the steps are in
[`MIGRATION.md`](MIGRATION.md#011x--012x), which maps each entry below to its step.

Outside the declared surfaces:

- **core:** `HttpRouter.StreamMatch` is now the SPI record `eu.exeris.kernel.spi.http.StreamMatch`
  and `HttpRouter#resolveStream` returns it, so code naming either is recompiled (ADR-043
  Amendment A1; both recorded in `tools/spi-api-diff/accepted-api-changes.json`) — see
  "`HttpRouter.StreamMatch` is now the SPI record" under *Changed*.
- **community:** `CommunityOidcIdentityProvider.overJwksEndpoint(URI, Map, KeyRotationPolicy, Clock,
  String, String)` takes the JWKS URI instead of a client and a path, and the provider is
  `AutoCloseable` (ADR-012 §4, ADR-040 §3) — see "The OIDC provider fetches its JWKS key set only
  over a connection that authenticated the server" under *Security*.
- **tck:** `exeris-kernel-tck` publishes a plain jar, and the
  `<classifier>tests</classifier><type>test-jar</type>` coordinate is gone, from
  `exeris-kernel-bom` too — see "`exeris-kernel-tck` publishes its contract instead of hiding it
  under a classifier" under *Changed*.
- **core:** `HttpRouter.Builder.streamRoute` refuses a stream route already registered for the same
  method and the same path with `IllegalArgumentException`, where it kept the last registration of
  an exact path — see "A repeated stream route is refused, and a router says whether it serves
  streams" under *Changed*.
- **tck:** `AbstractSharedScopeAccessMatrixTck` declares three more store operations a binding
  implements, `updateValue`, `reassignOwner` and `delete`, and its owner and scope keys become
  overridable (`ownerA()`, `ownerB()`, `sharedScope()`) — see "The reference shared-scope RLS
  policy no longer lets a partition-mate delete or re-own a row" under *Security*.

On a declared surface, a behaviour with no signature moved, each recorded in the stability matrix:

- **http:** the HTTP client no longer dials `http.bindHost:http.port`; a deployment names its peer
  with `http.client.defaultAuthority` or an authority on each request (ADR-074) — see "The HTTP
  client no longer reads `http.bindHost` and `http.port` as its destination" under *Changed*.
- **http, community:** the Community TLS client verifies its server, chain and host or IP address,
  against `crypto.tls.client.trustFile` when set, which replaces OpenSSL's default trust, else
  against that default; no setting keeps TLS and skips verification (ADR-074 Amendment A1) — see "The Community TLS client verifies the
  server it dials" under *Security*.
- **persistence:** on PostgreSQL, `RowCursor.getString` over a column outside the measured type set
  throws `EX-PERS-5008` where it returned a value (ADR-080) — see "`RowCursor.getString` states the
  type domain it covers and refuses outside it" under *Changed*.
- **events:** a filter keyed on `EX-EVENT-6002` matches only queue overflow — see "An event-bus
  failure carries the code of what failed, not queue overflow" under *Fixed*.

### Security

- **The reference shared-scope RLS policy no longer lets a partition-mate delete or re-own a row**
  (ADR-012 §4b.4, #580). The conforming policy in `RlsConnectionInterceptor`'s Javadoc was one
  policy with no `FOR` clause, its `USING` widened on the shared scope and its `WITH CHECK` pinned
  to the tenant. In PostgreSQL that `USING` also selects the rows `UPDATE` and `DELETE` reach, so a
  tenant could delete a partition-mate's shared row, and re-own one with `UPDATE … SET tenant_id =
  <self>`, which the pinned `WITH CHECK` accepts. The reference is now two policies: the
  tenant-private policy for every command, and an additive `FOR SELECT` policy that widens reads
  only. `AbstractSharedScopeAccessMatrixTck` gains four cells: update, re-own and delete of a
  partition-mate's row are refused, and the owner still updates and deletes its own in-scope row.
  Its Community binding, `CommunityPersistenceSharedScopeIT`, installs the new shape. The kernel
  ships no policy, so a deployment that copied the earlier one replaces it (MIGRATION step 14).

- **The Community TLS client verifies the server it dials** (ADR-074 §4, Amendment A1). Outbound
  TLS used `SSL_VERIFY_NONE`: it encrypted, loaded no trust, sent no server name and checked no
  host, so any certificate was accepted. A `CLIENT` or `DUAL` carrier that dials TLS now verifies
  the server before any request byte is sent: the certificate chain against its trust, and the
  certificate's subject alternative names against the host of the authority it dialled — for the
  HTTP client, the request's authority, else `http.client.defaultAuthority`. A DNS host is matched
  against DNS entries with no partial wildcards, never against the subject common name, and is sent
  as the server name indication; an IP literal is matched against IP entries and sends none. A
  server that fails is refused with `TlsHandshakeException` (`EX-NET-2001`), detail
  `peer certificate verification failed` and the `X509_V_*` code; a host that is neither a name nor
  an address is refused before any socket opens. The trust is `crypto.tls.client.trustFile` (the
  kernel configuration, else `-Dexeris.crypto.tls.client.trustFile`), which replaces OpenSSL's
  default trust, or that default (`SSL_CERT_FILE`, `SSL_CERT_DIR`) when the key is unset. No setting
  keeps TLS and skips verification. Outbound TLS is armed only where a crypto provider is bound when
  the carrier is built and `exeris.transport.tls` is not `false` (for a `DUAL` carrier, only when its
  listener holds certificate material); an engine built anywhere else dials plaintext, the S3 blob
  client and the OIDC provider's JWKS fetch excepted, whose endpoint scheme decides; and each carrier
  records which in the new
  `eu.exeris.kernel.transport.TransportTlsClientPosture` event and an INFO line (a WARNING when the
  default trust has neither file nor directory). A bound crypto provider that cannot verify an
  outbound peer fails a `CLIENT` carrier at construction and a `DUAL` carrier's `connect`, unless the
  carrier's owner requires plaintext. `HttpClientEngine#send` states the obligation in its
  `@implSpec` (javadoc only, no signature moved); the Enterprise client is outside it.
  **Upgrade:** a client that talks to a private-CA or self-signed server needs
  `crypto.tls.client.trustFile` naming the issuing CA (with any intermediates, since the Community
  server does not send them) or, for a self-signed server, that certificate; a CA-issued server
  certificate alone in the file does not anchor its chain.

- **The OIDC provider fetches its JWKS key set only over a connection that authenticated the
  server** (ADR-012 §4, ADR-040 §3). `CommunityOidcIdentityProvider.overJwksEndpoint` took a
  `KernelWebClient` and installed whatever key set it returned, so an engine that dialled plaintext
  — no crypto provider bound where it was built, or `-Dexeris.transport.tls=false` — let an on-path
  attacker serve a key of its own and sign tokens that authenticated. It now takes the JWKS `URI`
  and builds its own client engine from the scheme: `https` is TLS that verifies the server against
  `crypto.tls.client.trustFile`, else OpenSSL's default trust, and against the URI's host, or no
  provider (`TransportException` `EX-NET-4004`, never a downgrade); `http` is plaintext the
  application asked for by writing it, recorded as `PLAINTEXT_REQUIRED`. The signature is
  `overJwksEndpoint(URI, Map, KeyRotationPolicy, Clock, String, String)`, the provider implements
  `AutoCloseable` and `close()` releases the engine, and the caller no longer wires a
  `CommunityTextResponseBodyDecoder`. The scheme rule is the S3 driver's, now shared as
  `CommunityEndpointScheme`. In 0.10.0 through 0.11.0 no JWKS fetch through a Community engine
  authenticated its server, since every TLS client context used `SSL_VERIFY_NONE`.
  **Upgrade:** pass the JWKS URI instead of a client and path, build the provider where the
  Community crypto provider is bound, and close it with the application.
- **The `StorageBootstrapSelected` JFR event records a location without its userinfo.** The event is
  committed before the selected driver reads its configuration, and it recorded `storage.blob.location`
  verbatim, so `https://key:secret@host` put the credentials in any recording of bootstrap even where
  the driver then refused the location. The userinfo of a `scheme://` location is now recorded as
  `<userinfo>`; a directory location, in which `@` is an ordinary character, is recorded as configured.

### Added

- **core: `KernelWebClient.put(String, Object, Class)`** (#579). The facade had `get`, `getList`,
  `post`, `patch` and `delete`, so a Java client built on it could not send `PUT`, and the router
  matches methods exactly: an update served on `PUT` answered a `PATCH` client with not-found.
  `put` has `post`'s and `patch`'s contract (non-null body, typed decode, `WebClientException` on a
  non-2xx response). `PUT` is idempotent, so a retry policy that retries idempotent requests, as the
  Community default does, may retry it with no `Idempotency-Key` header, which `POST` and `PATCH` need
  for the same treatment.

- **SPI: `eu.exeris.kernel.spi.http.StreamRouteResolver` and `eu.exeris.kernel.spi.http.StreamMatch`,
  the contract through which a driver resolves stream routes** (ADR-043 Amendment A1), classified
  `preview`. A driver consumes the interface on the handler bound to `HTTP_SERVER_HANDLER`;
  `HttpRouter` implements it, and a handler that wraps a router implements it by delegating to the
  router. Its Javadoc states what a resolution answers (respond-once routes never, a query string
  takes no part, `{name}` segments captured into `StreamMatch.params()`, exact before template),
  where resolution runs (before authorization, outside the kernel's bindings, reading no
  `ScopedValue`), how a wrapper extends its own bindings to the stream handler, and that anything
  bound around a stream is held for the stream's whole life. `AbstractStreamRouteResolverTck` holds the contract, bound to
  `HttpRouter` in Core and to a forwarder over a router slot in Community. Additive at the SPI.

- **A route authorization policy may decline to answer** (ADR-061 Amendment A2). `RouteRequirement`
  gains `abstain()` and a matching `Kind.ABSTAIN`; the dispatcher walks an ordered list of policies
  and takes the first non-abstaining answer. Without it a policy had only two replies — a requirement
  or none — and "none" meant *"this route is open"* rather than *"not mine"*, so the first policy
  registered silently owned the whole URL space. Two authors can now share it without coordinating
  through absence.

- **HTTP client connection pooling and keep-alive framing.** Outbound HTTP/1.1
  requests via `CommunityHttpClientEngine` reuse persistent TCP connections through
  `CommunityHttpClientConnectionPool`. Connections are organized per authority in a synchronized LIFO
  queue with atomic retirement protection, bounded by `HttpConfig.maxConnections()` and per-authority
  idle capacity; a release allocates one wrapper. Reused connections qualify on strict RFC 9110/RFC 9112
  framing (explicit `Content-Length`, or a bodyless response such as `HEAD`, `204` or `304`); a `1xx`
  informational response never qualifies. No implicit
  retries occur on connection failures (preserving ADR-045 / ADR-026 retry boundaries). Observability is
  provided via JFR event `eu.exeris.kernel.community.http.HttpClientPool`.

- **A Core TLS client engine can be told which server it expects** (ADR-074 §4).
  `OffHeapTlsEngine#expectPeer` takes a `TlsPeerIdentity`, which `TlsPeerIdentity.of` classifies
  from an authority host without a DNS lookup. A DNS name is checked against the certificate's DNS
  subject alternative names, with no partial wildcards and never against the subject common name,
  and is sent as the server name indication. An IP literal is checked against IP entries only and
  sends no server name. A handshake that completes with a verification result other than
  `X509_V_OK` is refused, so the engine never becomes `ACTIVE` unverified, whatever its context's
  verify mode. A failed handshake leaves its `SSL_get_error` code and `X509_V_*` result on
  `TlsHandshakeFailureCodes`. An engine given no identity behaves as before. The Core OpenSSL
  runtime binds 16 more symbols for this, all present from OpenSSL 3.0 through 4.0 outside any
  deprecation guard.

- **`AbstractHttpClientTlsPeerVerificationTck` judges the TLS clause of `HttpClientEngine#send`**
  (ADR-074 §4, Amendment A1). A client that carries a request over TLS is run against the JDK's own
  TLS server and a ClientHello probe: a leaf from an untrusted issuer, and a private authority under
  the default trust, are refused with `TlsHandshakeException` (`EX-NET-2001`) and the server reads no
  request; a DNS host matches DNS entries only, never the subject common name; an IP literal matches
  IP entries only, and a DNS entry spelling the address does not match it; the request's authority is
  verified over the engine's default, and the default when the request names none; a DNS host is
  sent as the server name and an IP literal sends none, read from a ClientHello the probe parsed to
  its last extension. The suite first checks that the binding's fixtures differ from an accepted leaf
  in exactly the respect each case names. `CommunityHttpClientTlsPeerVerificationTckTest` binds it.
  **For anyone binding the TCK:** it is a class apart from `AbstractHttpClientEngineTck`, so a
  provider whose client does not verify yet is not forced red; a binding supplies `fixtures` (PEM
  files, shapes in `TlsPeerFixtures`) and `startClient(trustAnchor, defaultAuthority)`, and may
  override `assertRefusalDetail` to check its own `rawArgs[0]`. The Enterprise client does not bind
  it.

- **The S3 driver takes an `https://` endpoint** (ADR-056 §10 amendment). The endpoint's scheme now
  decides the store's transport, wherever the store is built: `https://` is TLS that verifies the
  server against `crypto.tls.client.trustFile`, else OpenSSL's default trust, and against the
  endpoint host, sent as the server name; `http://` is plaintext even where a crypto provider is
  bound, where it took TLS from the provider bound where the store was built. An `https` store needs
  the Community crypto provider bound where it is built: with none, with a provider that cannot
  verify an outbound peer, or under `-Dexeris.transport.tls=false`, `createStore` throws
  `TransportException` `EX-NET-4004` and never downgrades. A Community HTTP client engine whose
  transport is refused this way closes the allocator it created for itself, when none was bound,
  before it throws, and a store whose engine fails to start closes that engine, and the trust it
  opened, before `createStore` throws. The default port follows the scheme (80,
  443). The driver states the scheme to its transport through Community-only overloads —
  `NativeTcpTransportProvider#createEngine(TransportConfig, CommunityOutboundTls)` and
  `CommunityHttpProvider#createClientEngine(HttpConfig, CommunityOutboundTls)` — so no SPI type
  changes; `TransportTlsClientPosture` gains `requirement` and the postures `PLAINTEXT_REQUIRED`,
  `REFUSED_DECLINED` and `REFUSED_NO_CRYPTO_PROVIDER`. `CommunityS3BlobStorageTlsTckIT` runs
  `AbstractBlobStorageTck` against MinIO over `https`.

### Changed

- **A repeated stream route is refused, and a router says whether it serves streams** (#589).
  `HttpRouter.Builder` documents that within one kind of route the first registration wins, but an
  exact stream route registered twice kept the second: `StreamRouteTable` stored exact paths in a map
  and the later `put` replaced the earlier handler. `streamRoute` now refuses a registration whose
  method and path, character for character, are already registered, exact or templated, so a
  duplicate surfaces at startup rather than as the wrong handler; two templates that differ only in
  placeholder names still keep the first. `HttpRouter.servesStreams()` answers whether any stream
  route is registered, so a composition root that did not register the routes can refuse to install
  a wrapper that is not a `StreamRouteResolver` in front of them.

- **`HttpRouter.StreamMatch` is now the SPI record `eu.exeris.kernel.spi.http.StreamMatch`.**
  Same components and the same `exact(HttpStreamHandler)` factory. It now refuses a `null` handler
  or parameter map at construction with `NullPointerException`, which the nested record checked for
  neither. It moved out of the final router
  class so that a handler which is not an `HttpRouter` can return one, and into the SPI because the
  interface returning it is SPI. Code compiled against 0.11 that names `HttpRouter.StreamMatch` or
  calls `HttpRouter#resolveStream` is recompiled against 0.12. The removal is a Core change; at the
  SPI the record is an addition.

- **Stream resolution skips a request whose method has no stream route.** `HttpRouter#resolveStream`
  runs for every request once a driver resolves stream routes through the bound handler, and most
  requests are not streams. A method with no stream route, exact or templated, now answers `null`
  before the path is examined, so a query-bearing `PUT` or `DELETE` no longer copies its path to
  drop the query (measured 64 B per request for a ten-character path, now 0 B). The stream-template
  table is walked as an array, which allocates no iterator at any compilation tier.

- **A path template rejects a request on its literal prefix before walking segments.** Everything
  before a template's first placeholder is literal, so a path that does not start with it cannot
  match. Both route tables use it. In a generated application's table a `POST` is rejected by one
  prefix comparison against every other entity's stream template instead of a segment walk, which
  makes the stream probe for a collection `POST` about 6.5 to 7 times cheaper by median, with
  allocation unchanged. The figures are indicative, not JMH: `HttpRoutingAllocationResearch` keeps the
  best of two interleaved passes of a best-of-5 `System.nanoTime` loop, run in three fresh JVMs per
  side at load average 1.9 to 12.4.
  The medians went from 199 ns to 29 ns at 10 entities (per JVM, 193–201 ns to 28–30 ns) and from
  678 ns to 104 ns at 30 (643–790 ns to 81–163 ns).

- **A Community client engine from `createTlsEngine` with a client configuration refuses its
  handshake.** It names no server to verify, so once bound its `beginHandshake` throws
  `TlsHandshakeException` (`EX-NET-2001`, detail `client engine has no expected peer identity`)
  instead of completing unauthenticated; it still binds, reports its phase and closes. The SPI states
  this on `KernelCryptoProvider#createTlsEngine` and `TlsEngine#beginHandshake`, javadoc only. A
  client that handshakes builds its engine with `CommunityKernelCryptoProvider#createClientTlsEngine`,
  which takes the trust (`openClientTrust`) and the expected peer (`TlsPeerIdentity`).

- **A `DUAL` carrier dials out as a client.** Its outbound connections were built from the listener's
  configuration, so they ran the server side of the handshake with the listener's certificate. They
  now take the carrier's client TLS decision like a `CLIENT` carrier's.

- **`eu.exeris.kernel.tls.HandshakeFailure` reports `EX-NET-2001` and the verification result.**
  The event carried `EX-NET-2002`, the provider-bootstrap code, although a failed handshake is what
  `TlsHandshakeException` (`EX-NET-2001`) reports. It gains `verifyResult`: the `X509_V_*` code of a
  client that expected a peer, `-1` otherwise, and its `failureReason` is OpenSSL's text for that
  code when verification failed.

- **`RowCursor.getString` states the type domain it covers and refuses outside it** (ADR-080). It is
  total over the measured type set — returning the server's `<type>_out` rendering for every Tier A
  and Tier B column type — and throws a typed exception for anything it does not implement. It
  specifically does **not** decode unknown bytes as UTF-8: returning mojibake for a structured binary
  datum is silent corruption, and a refusal is strictly better than a wrong string that reads like a
  right one.

  Two further obligations are transcription rather than ruling, and are now written down for every
  accessor because both implementations already agreed and only the Javadoc was silent: NULL
  behaviour, resolved before any type dispatch (a reference-typed accessor returns `null` and must
  not throw; a primitive accessor throws, having no null to return), and out-of-range behaviour,
  uniformly `IndexOutOfBoundsException` — which `getInt` alone had stated while ten neighbours
  behaved identically without saying so. Pinned by `AbstractRowCursorTypeSetTck`.

- **A `401` names its reason to the recording, not to the caller.** The deny reason now reaches a JFR
  event carrying the provider id and a reason code — never the raw token, key material, or claim
  values — while the response to the caller stays an undifferentiated `401`. Both halves are the
  point: an operator could not previously tell a stale JWKS from a bad signature from an unbound
  provider, because all three produced the same silent rejection, and telling the *caller* which one
  it was would hand an attacker a probe.

### Added

- **A `websocket` subsystem, so an application that boots the kernel reaches an endpoint without
  naming a driver.** ADR-084 §1 decided a provider yields an engine *without* a kernel boot, for a
  tool that must not pay for a runtime it does not use. That decision stands; what it did not decide
  is that the no-boot path is the only one. An application — hand-written or generated — could
  previously reach an endpoint only by naming a Community provider class, putting a driver on its
  compile classpath, which is the coupling the Wall exists to prevent. Both deployments are now
  supported: `WebSocketKernelProviders` publishes `WEBSOCKET_PROVIDER` and `WEBSOCKET_SERVER_ENGINE`,
  and the application supplies its handler and handshake policy into the boot through the same class.

  **Inert unless configured.** `websocket.enabled` defaults to `false`, so a deployment that merely
  upgrades gains no listener — a socket appearing because a dependency was bumped is a security
  regression delivered as a feature. `websocket.allowedOrigins` defaults to empty, which accepts no
  browser origin. Eight keys, each defaulting to the constant `WebSocketConfig` already publishes, so
  the documented default and the effective one cannot drift apart.

  The engine is built at `start()`, not at `initialize()`: bootstrap composes `providerBindings()`
  after every subsystem has initialised, so `MEMORY_ALLOCATOR` is not bound while one is
  initialising, and `dependsOn("memory")` orders the phases without making the binding visible
  earlier. Constructing early would either fail or open a second memory budget beside the kernel's —
  the same problem `DeferredHttpServerEngine` already answers. Recorded as ADR-084 Amendment A2.

- **Events and flow get real-runtime test fixtures** (T2-4), over one embedded kernel rather than one
  fixture per subsystem, and `KernelScopePump` moves to the testkit root package where a consumer can
  reach it.

- **The HTTP test fixture runs work inside the boot it holds open.**
  `EmbeddedHttpEngineFixture#runInKernelScope(Runnable)` carries a body to that thread and throws
  whatever the body threw on the caller's, as the persistence and runtime fixtures already do. A
  test reads the boot's own `ScopedValue` bindings there, since the threads a driver runs handlers
  on do not carry them. A class outside the kernel that implements the interface adds the method.

### Fixed

- **`EX-BOOT-0003` is reserved.** The registry published an initialization-deadline code with a
  `[subsystemName, deadlineMs]` layout, but the orchestrator imposes no deadline on `initialize()` or
  `start()` and nothing raises the code. It is now marked reserved with no layout, the way `EX-NET-4007`
  is, and the exceptions and telemetry code tables follow. A subsystem that never returns from
  `initialize()` holds the boot until it does.

- **An S3 endpoint with a path, query, fragment or userinfo is refused, not truncated.** The S3 driver
  read only the scheme, host and port of `storage.blob.location` and dropped the rest without a signal,
  so a gateway prefix such as `/s3` was missing from every request and presigned URL, and credentials in
  the location were ignored. Each part is now refused when the store is built, with an
  `IllegalArgumentException` naming it; a single trailing `/` is still the bare endpoint. No refusal of a
  location echoes its userinfo, in the message or in an attached `URISyntaxException`.
- **The bootstrap and events subsystem pages describe the code, and carry the date they were checked.**
  Both pages had no frontmatter and were verified in full against the code. `bootstrap.md` no longer
  describes a `SIGTERM` handler, an orchestrator-level drain, an `exit(0)` or an `EX-BOOT-0003` deadline,
  none of which exist: the kernel installs no signal handler or shutdown hook, `shutdown()` runs when
  `kernelMain` returns, and the one bounded drain is the transport's (`PaqsScheduler.close()`, 60 s). Its
  Boot DAG is the twelve Community subsystems with their real `dependsOn()` edges, websocket included;
  the default provider priority is `0`; `DEGRADE` drops only optional non-foundation subsystems. `events.md`
  gains `EX-EVENT-6009`/`6010`/`6011` and the brokered `publishAndAwait` contract, corrects the
  `EX-EVENT-6001` row, the bus and emitter class names, the Kafka client version, the DLQ trigger and the
  outbox DDL, and marks what no test here exercises. Both pages carry `last-verified: 2026-09-28`.

- **A booted kernel's HTTP client shows the request enricher its configured default peer**
  (ADR-074 decision 5). `DeferredHttpClientEngine`, the engine `CommunityHttpSubsystem` binds as
  `HTTP_CLIENT_ENGINE`, did not override `HttpClientEngine#defaultAuthority`, so it answered the
  interface's `null` even with `http.client.defaultAuthority` set. `KernelWebClient` therefore handed
  an unaddressed request to the `HttpClientRequestEnricher` with no authority, and the delegate
  substituted the default only inside `send`, after enrichment: the request reached the configured
  peer, but an enricher binding an outbound credential's audience to that peer (ADR-040) saw `null`.
  The engine now answers from the configuration it builds its delegate from, before `start()` as well
  as after it, and its `send` addresses an unaddressed request to that same default before handing it
  to the delegate, so the peer it reports is the peer reached whichever provider's engine it wraps.
  A client engine built directly from an `HttpProvider` was not affected.

- **A booted kernel's HTTP client engine refuses a `null` request with `NullPointerException`
  before it is started, as `HttpClientEngine#send` states and the client engine TCK asserts.**
  The SPI Javadoc lists the exception for a `null` request in every lifecycle state, checked before
  the lifecycle, so it takes precedence over the `IllegalStateException` of an engine that is not
  running; `AbstractHttpClientEngineTck$CreatedState#sendNullThrows` asserts it on an engine that
  has not been started. The `@throws` is Javadoc only, with no signature change.
  `DeferredHttpClientEngine` checked its lifecycle first, so `send(null)` threw
  `IllegalStateException` before `start()` and after `close()`. It now rejects `null` first, in
  every state. `DeferredHttpClientEngineTckTest` binds `AbstractHttpClientEngineTck` over the
  wrapper the Community HTTP subsystem publishes as `HTTP_CLIENT_ENGINE`, with
  `CommunityHttpProvider` behind it, so the engine contract is checked on the engine an application
  reaches and not only on the provider's own.

- **The loopback TCK checks the `Host` field the server receives** (ADR-074 decision 3).
  `AbstractHttpProviderLoopbackTck$PeerAddressing#hostFollowsTheRequestAuthority` and
  `#hostFollowsTheConfiguredDefaultAuthority` require exactly one `Host`, equal to the authority the
  request names or, for an unaddressed request, to the configured default. Both address the server
  by host name, so a `Host` built from the address the client's connection reports differs from it
  wherever the dialled connection reports an address, which the transport TCK checks (see "A dialled
  TCP connection reports the address it reached" below).
  No case read `Host` before, so a client sending any value passed. The `clientConfig` fixture no longer
  copies the default peer into `bindHost` and `port`; it carries none and the `-1` sentinel, so a
  client that dials its listener address no longer passes the unaddressed cases.
  `requestAuthorityOverridesTheConfiguredDefaultPeer` moves into the same `PeerAddressing` group.
  **For anyone binding the TCK:** the new hook `loopbackHostName()` (default `localhost`) must
  resolve to `loopbackHost()`; a binding whose client derives `Host` from the connection's address,
  from the default when the request names a peer, or from `bindHost`, or dials `bindHost` for an
  unaddressed request, now fails.

- **The HTTP client engine TCK checks `defaultAuthority()`** (ADR-074 decision 5).
  `AbstractHttpClientEngineTck$PeerAddressing#reportsTheConfiguredDefaultAuthority` requires a
  started engine to report the configured `HttpConfig#defaultAuthority()`, and
  `#reportsNoDefaultAuthorityWhenNoneIsConfigured` requires `null` when none is configured. No case
  read the method before, so an engine that sends an unaddressed request to its configured default
  while inheriting the interface's `null` passed, and `KernelWebClient` then hands the request
  enricher no authority. **For anyone binding the TCK:** an engine with a configured default peer
  must report it from `defaultAuthority()`, and so must an engine that wraps one.

- **A dialled TCP connection reports the address it reached, not the name it was dialled by.**
  `NativeTcpCarrier#connect` built the `NativeTcpConnection` from the host string it was given, so
  `TransportConnection#remoteAddress()` on a Community client connection dialled as `localhost`
  returned `localhost`, where the SPI documents the peer's address (`192.168.1.1`) and an accepted
  connection reports one. It now reports the address the channel connected to, and `remotePort()`
  the port it connected to. A caller that needs the name it dialled keeps it; the HTTP client already
  writes `Host` from the request's authority. `AbstractTransportConnectionTck$RemoteEndpoint` checks
  both ends: `#acceptedEndReportsAnAddress` and `#dialledEndReportsAnAddress` require an IP address
  literal. Until now only the accepted end was checked, and only for being non-blank. **For anyone
  binding the TCK:** a binding whose dialled connection reports a host name now fails, and
  `createConnectionPair` should open the client end by host name where the transport dials by name,
  as the Community bindings now do, since the dialled-end case cannot tell a name from an address
  otherwise.

- **Closing a connection the peer already closed closes its stream.** The Community carrier marks
  a `NativeTcpConnection` closed when it reads the peer's end of stream, without closing the
  stream, and `close()` returned early on that flag. The stream — its socket, selection key and
  queues — stayed open until the idle reaper or the engine's own close. `close()` now closes the
  stream on every call; the stream's close is idempotent and its terminal teardown runs once, so a
  repeated call releases nothing twice.

- **The carrier-pinning TCK holds a binding to one stream per slot.** `TransportCarrierPinningTck`
  writes every slot from its own virtual thread, and its `createWritableStream()` hook asks for one
  stream per slot; the three Community bindings returned the same stream for all 1 200 slots, so
  the case ran 1 200 concurrent producers against one stream. `bootstrapSubsystem()` now fails a
  binding that returns a stream an earlier slot already holds, and the Community bindings dial one
  loopback connection per slot. They also stop the server after the contract's drain instead of
  before it, so the drain asserts that queued writes reach a live peer rather than that a closed
  peer discarded them. **For anyone binding the TCK:** no hook or signature changed; a binding that
  returns one shared stream now fails in setup.

- **A write queued while another producer's flush empties the stream is written, not stranded.**
  `NativeTcpStream.queueWrite` raises the outbound depth before it offers the write, and only the
  producer that raises it from zero flushes. A producer suspended between the two was therefore not
  a flusher, and the flush then in progress could not see its write; that flusher signalled the
  reactor only when its own flush stalled, so the write stayed queued on a key armed for reads
  alone until the idle reaper reset the stream and discarded it. The flusher now re-reads
  the depth after releasing the consumer slot and hands a non-zero depth to the reactor, which keeps
  write interest armed until it reads the depth at zero. Reaching the window takes two producers on
  one stream, which the `TransportStream` contract rules out — a stream is owned by one virtual
  thread — so a conforming caller never reached it; the carrier-pinning TCK bindings did (see the
  carrier-pinning entry). The cost on the uncontended path is one volatile read.

- **A stream route resolves when the bound handler wraps the router** (ADR-043 Amendment A1). The
  Community dispatcher resolved stream routes only when the handler bound to `HTTP_SERVER_HANDLER`
  was the `HttpRouter` instance itself, and served every other handler respond-once. A generated
  application binds a forwarder over a router it builds inside the boot callback, so none of its
  stream routes resolved over a real boot: a `GET {base}/stream` reached the by-id route with the id
  `stream`, and a per-action stream `POST` answered `404`. The dispatcher now resolves through
  `StreamRouteResolver` on the bound handler, which `HttpRouter` implements and a wrapper implements
  by delegating. A handler that does not implement it, such as a lambda over a router, is still
  served respond-once. Resolution runs on the HTTP/1.1 path only: a stream route requested over
  HTTP/2 is still served respond-once (release notes, *Carry-over*, for the workaround). A generated
  application streams only once its forwarder implements the interface and its stream handlers
  receive the event bus through their constructors. Both are `exeris-tooling` changes, which need a
  tooling release built on kernel 0.12 or later.

- **The SPI no longer says a boot binding reaches every virtual thread.** `KernelProviders`, several
  of its slots, `HttpKernelProviders`, `ConfigProvider` and the `events` package documentation said
  that a slot bound at boot is inherited by every virtual thread started inside the kernel scope. A
  `ScopedValue` binding reaches the thread that established it and the subtasks forked inside its
  scope, and no thread started with `Thread.ofVirtual()` or `Thread.ofPlatform()`, which is how the
  Community driver runs request and stream handlers. The Javadoc now says so, and that a handler
  takes any provider its driver does not bind for the call through its constructor. It also says
  that the inheriting fork is `StructuredTaskScope`, a preview API on JDK 25 that nothing on this
  line forks through: the kernel's own `StructuredScope` subtasks carry only the bindings their
  opener passes (ADR-066). Javadoc only.

- **The S3 driver's signed `Host` and presigned URLs omit the scheme's default port.** The driver
  signed and sent `Host: host:port` for every endpoint, and a presigned URL began with `http://` and
  the same `host:port`. A browser or curl sends `Host` without the default port, so a presigned URL
  for an endpoint on its scheme's default port was signed over a `Host` its holder never sends. The
  signed `Host` is now the host alone on the default port, a presigned URL starts with the
  endpoint's scheme, and the engine still dials `host:port`. A header-signed request is signed and
  sent with the same value; for an `http://host` endpoint with no port that value is `host`, not
  `host:80`.

- **A kernel booted with `http.mode=DUAL` starts, and its client engine dials out as a client.**
  `CommunityHttpTransportFactory` derived each engine's transport mode from the subsystem's
  `HttpMode`, so in `DUAL` the client engine got a `DUAL` transport: a listener on the server's
  port, carrying the server's certificate and key, that nothing gave a stream handler. Its
  `start()` threw `StreamHandler must be set before start() in SERVER/DUAL mode` and the `http`
  subsystem failed the boot. The transport now takes the engine's role: the server engine's is
  `SERVER`, and the client engine's is `CLIENT` with port `0` and no certificate material, whatever
  `HttpMode` says; only `DISABLED` carries over.

- **A connect that races `close()` fails as "not running".** `NativeTcpCarrier#connect` picks a
  reactor by reading the reactor list's size and then an element, while `stop()` may be clearing
  that list; the read could fail with `IndexOutOfBoundsException`, or hand back an empty slot, outside
  `connect`'s contract. Both now throw `IllegalStateException` (`Engine is not running`), the
  exception `connect` documents for an engine that is not running. So does a verifying connect whose
  engine is built after `close()` has released the carrier's client trust, which threw
  `IllegalStateException` (`client trust is closed`); the socket it dialled is closed either way.

- **A connect that loses the race with `stop()` or `close()` leaves nothing open.**
  `NativeTcpCarrier#connect` registered its stream after `stop()` could already have taken the set
  of channels it closes. Such a connect either returned a connection that `stop()` and `close()`
  never closed — its socket, its TLS engine (which kept the client trust store alive after
  `close()`) and the stream's off-heap buffer — or failed with its stream left registered and
  unclosed. `stop()` now seals the carrier's channel registry in the same step that takes that set:
  a connect registered before the seal is closed with the rest, and one that reaches registration
  after it fails with `IllegalStateException` (`Engine is not running`) and closes its own stream,
  socket and engine. A connect that fails after registration no longer leaves the connection and
  stream counts one below zero.

- **An accepted TLS connection whose engine cannot bind to the socket releases the engine and the
  socket.** `NativeTcpCarrier` built the listener's TLS engine for an accepted socket and then bound
  it to the socket's descriptor; when the bind threw, no stream owned either, so the accept fault was
  recorded and both the engine's native `SSL_CTX` and the socket stayed open. The carrier now closes
  the engine on any failure after it is built, and closes the socket through whichever owner holds it
  at that point, the stream once one exists and the socket itself before that.

- **A failed TLS handshake reaches the caller with its cause.** A Community stream whose handshake
  failed closed itself, and the caller then saw `IllegalStateException` (`stream closed`) from a
  write, or end-of-stream or `IllegalStateException` from a read, depending on which thread had
  driven the failed step; the reactor drives most of them. The stream now records the failure's
  codes under its TLS lock before it closes, and every later `read`, `write` or `queueWrite` throws
  `TlsHandshakeException` (`EX-NET-2001`), built on the calling thread: detail
  `peer certificate verification failed` with the `X509_V_*` code when the server's certificate
  failed verification, otherwise `handshake failed` with the `SSL_get_error` code. No handshake step
  reaches the engine once a failure is recorded.

- **A failed TLS handshake no longer takes down healthy connections served by the same thread.**
  OpenSSL keeps its error queue per OS thread, and on the 3.x line `SSL_get_error` reports
  `SSL_ERROR_SSL` whenever that queue holds an entry, whichever connection left it. Nothing emptied
  it, so a client that spoke plaintext to a TLS listener — or any failed handshake, read, write or
  shutdown — left an entry on the reactor thread, and the next healthy connection on that reactor
  whose read would have blocked was closed as if it had failed. `OffHeapTlsEngine` now empties the
  calling thread's queue on every outcome of a handshake step, read, write, shutdown or descriptor
  bind that is not a `WANT_READ`/`WANT_WRITE` retry, after reading `SSL_get_error`; the Community
  crypto provider does the same when an `SSL_CTX` fails to load its certificate or key. A retry and
  a successful record make no extra native call. On OpenSSL 4.0 the stale entry stayed on the queue
  but did not turn a neighbour's retry into a failure.

- **What a TLS peer sends before it closes stays readable.** A socket at end-of-stream stays
  readable, so after a Community stream's engine reported the peer's close the reactor unwrapped it
  again on its next turn; the engine threw, the reactor handled the throw as a dispatch fault, and
  resetting the stream discarded the bytes still queued for the reader, who saw end-of-stream
  instead. An HTTP client whose server sent a whole response and closed could fail with
  `EX-NET-4002` (`remote peer closed connection without returning HTTP response`). A stream no
  longer unwraps after its engine reported the peer's close, and the reactor stops selecting a
  connection for read once its stream has seen the peer's close, TLS or plaintext, instead of on
  every turn until the stream closes. A peer's close no longer emits
  `eu.exeris.kernel.transport.CommunityReactorDispatchFault`.

- **A request session opened without a tenant scope is recorded, not silent** (ADR-061). A
  `permitAll()` route runs no security interceptor, so no `StorageContext` is bound for it, and a
  handler reaching persistence through `PersistenceEngine.openConnection()` receives a connection
  scoped to `ImmutableStorageContext.GLOBAL` with no exception and no record. The Community
  dispatcher now emits the JFR event `eu.exeris.kernel.security.UnscopedRequestSession` (`method`,
  `path`, `readOnly`) for every `permitAll()` request whose persistence session was opened for a
  context declaring no tenant, before the session is released. An authenticated route resolving a
  tenant-less context is not reported. A health check on a `permitAll()` route that reads the
  database emits the event on every probe; that is the case it exists to show, and it can be
  disabled in the JFR settings. Behaviour is unchanged: no route starts failing, and
  `STORAGE_CONTEXT` stays unbound on a `permitAll()` route, so `KernelProviders.storageContext()`
  still raises `EX-SEC-2004` there. The Javadoc of `KernelProviders.storageContextOrSystem()`,
  `PersistenceEngine.openConnection()` and `RouteRequirement.permitAll()` now states the consequence
  instead of contradicting it, and `docs/subsystems/security.md` states what a conforming RLS policy
  does with such a connection (it matches no tenant row and refuses writes). A `LONG_RUNNING` route
  has no request session and is not covered by the event.

- **A WebSocket handler's `receive()` returns `null` at the peer's close frame, not when the peer
  drops the socket.** `CommunityWebSocketExchange` echoed the close and marked the exchange closed,
  then read the socket once more before returning, so the handler stayed blocked in `receive()`
  until the peer dropped the TCP connection. RFC 6455 §7.1.1 has the server drop it first, so a
  client that follows it waited on a connection the server held open, and the handler's virtual
  thread and the connection were held until the client's own timeout ended both. `receive()` now
  returns `null` once the close frame is processed, and the engine closes the connection when the
  handler returns.

- **The WebSocket close case observes the handler's loop end, not a field that never moves.**
  `AbstractWebSocketExchangeTck.Close#receiveEndsOnClose` asserted that a send failure recorded by
  its echo handler was still `null` after the client closed — its initial value, written only by a
  send after the close, which the case never makes — so it passed against a binding whose
  `receive()` never returned. The echo handler now counts down a latch once `receive()` returns
  `null` and its loop ends, and the case awaits it for `WIRE_TIMEOUT_SECONDS` after the client's
  close, before the scenario tears the connection down. **For anyone binding the TCK:** no hook or
  signature changed; a binding whose `receive()` stays blocked after the peer's close frame now
  fails this case.

- **An event-bus failure carries the code of what failed, not queue overflow.** Every
  `EventBusException` built through a message constructor carried `EX-EVENT-6002`, the queue
  overflow code, without the `[eventType, queueDepth, queueCapacity]` layout that code documents, so
  a Kafka send failure, an interrupted enqueue and a failing handler all reached an operator as a
  full queue. Three codes are added, each with a factory on `EventBusException` that fills its
  layout: `EX-EVENT-6009` for a publish the bus did not accept (`publishFailed`,
  `[eventTypeOrdinal, reason]`, reason `delivery-failed`, `interrupted` or `unregistered-type`),
  `EX-EVENT-6010` for a `publishAndAwait` whose handlers threw after delivery (`handlersFailed`,
  `[eventTypeOrdinal, failedHandlerCount]`, each handler's exception suppressed), and
  `EX-EVENT-6011` for a rejected subscription (`subscriptionRejected`, `[eventType]`). The Core,
  Community and Kafka buses raise them, with static messages. The two message constructors stay
  and now set `EX-EVENT-6001`; `publishOverflow` alone carries `EX-EVENT-6002`. A push onto the
  Kafka engine's local queue, which that engine does not use, is refused with
  `EventEngineException` (`EX-EVENT-6001`) instead of `EventBusException`. **For anyone keying on
  the code:** a filter on `EX-EVENT-6002` now matches only queue overflow — see the stability
  matrix's behavioural note.

- **`EventBus.publishAndAwait` awaits handlers on a bus that dispatches them itself, and says
  what a brokered bus awaits instead.** The Kafka bus's `publishAndAwait` returns once the broker
  has acknowledged the record — to the durability `KafkaEventConfig.requireAllAcks()` configures —
  while its local handlers run later, on the consumer loop, so it never waited for a handler and
  could never raise `EX-EVENT-6010`, and no TCK bound it. The SPI now scopes the wait on handlers,
  `EX-EVENT-6010`, the in-thread `ScopedValue` inheritance and the zero-copy retain protocol to a
  bus that is not brokered, and states what a brokered bus owes: the broker's acknowledgement, and
  the caller's payload reference released exactly once before the call returns or throws. The
  additive default method `EventBus.isBrokered()` (returning `false`) says which kind a bus is; the
  Kafka bus returns `true`. `AbstractEventBusTck` reads it and skips its five in-process cases on a
  brokered bus through an assumption, never a silent pass, and gains one case every bus runs:
  after `publishAndAwait` with three closing handlers returns, the payload's `close()` calls equal
  one plus its `retain()` calls. `KafkaEventBusTckTest` binds the suite to the Kafka bus in the
  default build, over a mock producer and a mock consumer, with no broker. In-process callers are
  unaffected; see the stability matrix's behavioural note.

- **A diagnostics call is audited when it is made, including one that throws** (ADR-033
  Obligation 8). `CommunityKernelDiagnostics` committed each method's `EX-DIAG` JFR audit event
  after the method's work, so a call that threw — a provider failing `ServiceLoader` discovery in
  `listProviders`, a subsystem whose state query failed in `getBootstrapDag` or
  `describeSubsystem` — left no record, and a failed call looked the same in the recording as a
  call never made. Every method now emits its event as its first statement. The event and its
  fields are unchanged; a `describeSubsystem(null)` call, which still throws
  `NullPointerException`, is now audited too.

- **The error-code registry says what its throwers and emitters deliver.** The `KernelErrorCodes` Javadoc
  is the layout a Glass-Box decoder is written against, and for these entries it described
  something no code produces. `EX-MEM-1003` is peek-view ownership misuse, the meaning its emitter,
  `LoanedBuffer` and the TCK already used, not an allocation-hint conflict. `EX-MEM-1002`,
  `EX-MEM-1003` and `EX-CFG-1004` are reported as JFR events and never thrown under their code, so
  each names its event's typed fields instead of a `rawArgs` layout. `EX-BOOT-0001`'s cycle members
  reach the JFR event as one `", "`-joined `String`, not a `String[]`, and the exception itself
  carries no `rawArgs`. `EX-BOOT-0002` has the fixed three-slot layout `SubsystemException` always
  fills, not an opaque one. `EX-EVENT-6001` has no `rawArgs`; its diagnostic is `getMessage()`.
  `EX-NET-4007` is reserved: nothing raises it, so it publishes no layout. `EX-FLOW-7002` and
  `FlowEngineException` list the phases the factories construct, with `WAKE` and without `STOP`.
  No constant, signature or runtime behaviour changed. The code tables in the exceptions, flow,
  memory, telemetry and transport documents follow; the bootstrap and events documents are
  verified separately.

- **`MatchDslTranspiler` is documented as the unwired class it is.** Its class Javadoc and the
  `eu.exeris.kernel.core.graph` package documentation called it the brain of the MATCH abstraction,
  producing strings a `GraphSession` executes, and credited it with a `GRAPH_TABLE` syntax, a
  `ServiceLoader` dialect selection and an allocation bound that belong to whichever `GraphDialect`
  it is given. No session, engine or backend calls it — the graph backends build the queries they
  execute through `GraphDialect` themselves — and only tests do. The Javadoc and
  `docs/subsystems/graph.md` now say so. No code changed; whether the class is superseded or a seam
  to wire is a 0.13 decision.

- **Four TCK benchmark templates publish no performance figure.**
  `AbstractEventBusDispatchLatencyBenchmark`, `AbstractGraphEngineBenchmark`,
  `AbstractSecurityProviderBenchmark` and `AbstractTlsEngineBenchmark` stated throughput and p99
  targets in the Javadoc of the published TCK jar, where they read as part of the contract, and the
  kernel ships no binding of any of them to measure one. A figure outside a benchmark report cites
  that report (`claims-and-evidence.md` rule 1), and these have none, so the figures are removed
  rather than relabelled: each class now states that it sets and asserts no target and that the
  kernel ships no binding of it. The classes and their benchmark methods are unchanged. The
  event-bus template also describes the Community publish path as it runs — one virtual thread per
  handler — rather than as a `StructuredTaskScope`-backed queue.

- **The Community-only crypto checks are skipped for another tier, not passed.**
  `AbstractCryptoEngineTck`'s `communityPriorityIsZero()`, `communityDoesNotSupportQuic()` and
  `communityRejectsQuicConfig()` returned early when `isCommunityTier()` was `false`, so a binding
  declaring another tier reported all three as passed with no assertion run. They now use
  `assumeTrue`, as the class's `isIoReady()` cases already did, and JUnit reports them as aborted.
  **For anyone binding the TCK:** a binding returning `false` from `isCommunityTier()` — the Core
  `OffHeapTlsEngine` binding does — now shows three more skipped tests and three fewer passed; a
  Community binding is unaffected.

- **A client request body is released after its send.** `KernelWebClient` encoded each request body
  into a loaned off-heap buffer and nothing released it, so every request carrying a body kept one
  buffer, and a client posting under load ended in `MemoryExhaustedException` rather than a heap
  `OutOfMemoryError`. It now releases each attempt's body once that attempt's `send` returns or
  throws, before the retry policy is consulted, so no buffer is held across a retry delay. The caller
  of `HttpClientEngine#send` keeps ownership of the request body and releases it after `send` returns
  or throws; the engine reads it during `send` and neither closes nor retains it. Every in-tree engine
  already behaved that way; the SPI Javadoc now states it on `HttpClientEngine#send` and on the types
  that carry the body, and the TCK fails an engine that closes or retains it. Recorded as ADR-034
  Amendment A1.

- **The memory subsystem is stopped at shutdown, and its allocator is released.**
  `CommunityMemorySubsystem` implemented `Subsystem` directly and overrode nothing, so
  `isRunning()` answered the interface default `false` — which the SPI documents as telling the
  orchestrator there is nothing to shut down. `SubsystemOrchestrator.shutdown()` therefore skipped
  it, and the `memoryAllocator.close()` in its `stop()` — the only call of its kind in the kernel —
  had never run in any process. It now extends `AbstractCommunitySubsystem` and reports through
  `markRunning`, like every other Community subsystem. **Behaviour change:** `close()` ends the
  validity of any segment still loaned out; the memory subsystem is FOUNDATION, so it stops last in
  the reverse-topological order. Two guards keep the class of defect from returning: the subsystem
  lifecycle TCK asserts `isRunning()` after `start()` against what each binding declares — the
  companion check its own javadoc had recorded as missing — and an architecture test requires every
  concrete Community subsystem to declare `isRunning()` in its own hierarchy.

- **A transport engine no longer initialises its JFR event classes on a stream's virtual thread.**
  `StreamLifecycleEvent` is emitted from the PAQS scheduler's `finally` block, so whichever stream
  finished first ran its `<clinit>` — and a virtual thread inside a `<clinit>` cannot unmount, while
  every other virtual thread waiting on that initialisation blocks pinned as well. JEP 491 unpinned
  `synchronized` and `Object.wait`; it did not unpin class initialisation. The cost is a one-time
  carrier stall at the first stream completion, invisible where carriers are plentiful and measured
  at 15–16 ms on a loaded host and past 20 ms on a constrained one. The transport event classes are
  initialised on the thread that starts the engine instead — by the subsystem's own `start()`, and by
  `NativeTcpCarrier.start()` for an engine built without a kernel bootstrap, since client mode stands
  up no PAQS. That call runs after the engine's own preconditions and before `initPaqs()` constructs
  a scheduler, so a SERVER-mode engine started without a stream handler no longer pays fourteen class
  loads on its way to throwing, and the scheduler's own constructor does not repeat it. Which classes those are is declared in `CoreJfrEventCatalogue` and
  `CommunityJfrEventCatalogue` (see the next entry).

- **Every JFR event class in the kernel is now classified, and the hot-path ones are initialised
  when their subsystem starts.** A `jdk.jfr.Event` subclass registers itself from its own static
  initialiser, so the first emit of a cold class pins a carrier for as long as the class takes to
  load — and turning JFR off does not help, because every emit site is a static method that has
  already initialised the class by the time the `FlightRecorder.isInitialized()` guard inside it
  runs. Most of those helpers sit on an enclosing holder rather than on the event class, and JLS
  12.4.1 means initialising `Outer$Inner` does not initialise `Outer`, so the warm-up initialises a
  named class's declaring chain as well, outermost first.
  `CoreJfrEventCatalogue` and `CommunityJfrEventCatalogue` split all 125 event classes of the two
  main modules into warmed (78) and deliberately cold (47); the warm-up runs on the starting thread
  from each Community subsystem's own `start()`, behind the check that subsystem already had, and
  from `SubsystemOrchestrator.doStart` once the subsystem it started reports `isRunning()` — the same
  check `stopAll` already trusts. A subsystem with no provider warms nothing, on either half. The
  Kafka driver carries its own catalogue and guard for its three. Warming everything would cost upwards of 100 ms
  of start-up (measured: ~1 ms per class) for failure-path events a process may never emit, which is
  why cold is a decision rather than an omission; where a class is cold because the kernel never
  stands up the component that emits it, the catalogue says so. `JfrEventCatalogueCoverageTest` fails
  the build on an event class in neither bucket, on a catalogue name that no longer resolves, on a
  subsystem whose `start()` does not reach the warm-up, on a subsystem that warms a group this
  module does not declare — a call that can only be a no-op — and on a `doStart` that has lost
  either the Core warm-up call or the check it sits behind. The Kafka driver warms in two places
  rather than one: its engine's two events at `KafkaEventEngine.start()`, and the event log
  appender's at that appender's construction, which is the only seam every caller of `append` passes
  through — the engine neither builds nor holds one.

- **Every carrier-pinning fence stops counting a cold JVM, not just the client-ingress one.**
  `JfrPinningMonitor` — the instrument behind every subsystem's carrier-pinning binding — counted
  each `jdk.VirtualThreadPinned` event alike, so a class initialising on a virtual thread read as a
  blocked carrier on any of them. It now classifies through `CarrierPinClassification`: class
  loading and class initialisation land in `Result.classInitEvents()`, reported in the failure
  banner but not counted, and everything else still fails, a pin the JVM declines to explain
  included. A class initialiser is not a licence either — a frame that means the carrier is really
  blocked, such as a native-library load or an FFM downcall, keeps the pin counted however many
  `<clinit>` frames sit above it. `PinnedEvent` carries the JVM's `pinnedReason` and its verdict, so
  a report says why a carrier was pinned rather than only which thread was.

  **Narrowing, for anyone binding the TCK:** `Result.pinnedEvents()`, `pinnedCount()` and
  `hasPinning()` answered for every recorded pin over the threshold through 0.11 and answer only for
  the counted ones from 0.12. The earlier meaning is `pinnedEvents()` together with
  `classInitEvents()`. The records keep their previous constructors, so a binding compiled against
  the earlier artifact still compiles and links; what changed is what the answer means.

- **One formatter for a pinning report, and it names what the fence set aside.**
  `JfrPinningMonitor.describe(Result, String)` builds the banner, the set-aside block and the path to
  the recording; `assertNoPinning` throws with it and a binding that asserts on `pinnedEvents()`
  itself uses the same text. The client-ingress test carried a second formatter for want of one it
  could reach, and it is deleted.

- **The client-ingress carrier-pinning regression test counts blocked carriers, not a cold JVM.**
  It warms the measured path before the recording opens, sets class-loading and class-initialisation
  pins aside from the fence while still reporting them, and takes its recording through
  `JfrPinningMonitor` rather than reading JFR a second way — so the file survives the run and is named
  in the failure message. Previously it deleted the evidence and reported a thread name, which is not
  a diagnosis. It asserts through `JfrPinningMonitor.assertNoPinning`, which logs the set-aside block
  before it decides, so a green run says what the fence set aside and not only that it passed. The
  classifier is pinned in both directions by `CarrierPinClassificationTest`: a pin the JVM explains
  as `Native or VM frame on stack` still fails the fence, and so does a native-library load, which
  shares a package with the class loaders — including one whose blocking frame sits deeper than the
  window the frame heuristic reads, because the veto that outranks a `<clinit>` scans the whole
  stack.

- **The embedded path ADR-084 exists for threw on its first call.** `CommunityWebSocketServerEngine`
  resolved `KernelProviders.MEMORY_ALLOCATOR` at construction and refused when nothing had bound one
  — precisely the state a tool embedding an endpoint is in. The transport factory's own javadoc
  described that scenario while the method beneath it rejected it. It now falls back to a private
  allocator when none is ambient, owned and closed by the engine that created it, mirroring
  `CommunityHttpClientEngine`. An ambient allocator is still never closed by the engine, because it
  belongs to whoever bound it. **The property is now enforced rather than described:**
  `AbstractWebSocketProviderTck` binds no `ScopedValue` and boots nothing, so a provider that quietly
  requires a kernel scope fails the shared suite. Recorded as ADR-084 Amendment A1.

  This does **not** extend to HTTP: `CommunityHttpTransportFactory.resolveAllocator` still refuses an
  unbound allocator, so an HTTP *server* engine is not constructible outside a boot. Whether it
  should be belongs to its own decision.

- **Twenty-five `volatile` fields audited rather than blanket-ignored** (`java:S3077`). The rule
  fires on a `volatile` reference to a mutable type, where the write publishes the reference but not
  the object's contents. Every site was read: all twenty-five hold either an immutable value, an
  effectively-final snapshot, or a reference whose publication is the whole contract. Suppressions
  carry the audit's reasoning at the field, which is worth more than a project-level exclusion
  because it survives the next reader.

- **`awaitSignal`'s loop is documented as the bounded one it is** (`java:S2189`). The analyser reads
  a `while` with no loop-carried exit as infinite; the exit is the interrupt, and saying so at the
  suppression is cheaper for a future reader than a false positive resolved in a web UI where the
  code is not.

- **`KernelProviders.MEMORY_ALLOCATOR` is bound inside an HTTP handler.** The kernel binds it around
  the boot callback, and the thread a request or a stream runs on inherits no `ScopedValue` binding,
  so a handler resolving it threw `NoSuchElementException` — which a handler classifying failures by
  exception type reported as a `400`. `CommunityHttpRequestDispatcher` now rebinds it per request and
  per stream, beside the request-body decoder registry. An application that bound an allocator per
  request to work around this can remove that binding.

### Fixed — verification

- **The OpenSSL matrix runs the peer-verification suites on each pinned major and fails a listed
  suite that skipped or ran nothing.** Each `tls-openssl-matrix` entry now runs the Core error-queue
  and peer-verification ITs, the Community TLS suites and the HTTP peer-verification TCK binding, and
  the `default-trust` fork, then reads the Surefire and Failsafe reports: a listed class with no
  report, zero tests or any skip fails the entry, since each of those reports green. A new
  `CommunityOpenSslPinnedMajorTest` does for the Community test JVM what
  `CoreOpenSslPinnedVersionAssertionTest` does for Core's, so the Community suites cannot pass against
  the runner's own OpenSSL. The Core IT step invoked the `verify` lifecycle with
  `-Dsurefire.skip=true`, which is not a Surefire property: every entry re-ran the whole Core unit
  suite and replaced the pinned-version guard's report with a skipped run. It now invokes the Failsafe
  goals directly.

- **The last two TLS suites gated on a certificate directory no commit contains now generate their
  material and run.** `CommunityHttpBootstrapIntegrationTest#httpSubsystemServesHealthEndpointOverTls`
  and the three handshake cases of `CommunityTlsEngineLoopbackIntegrationTest` read
  `../native-libs/certs` behind an `assumeTrue` and skipped in every build. Both now write a
  per-run certificate through `TlsTestCertificate`. The recovered bootstrap case also names the
  client's `defaultAuthority`, which ADR-074 made mandatory for an unaddressed request; with it, the
  booted kernel serves `/health`, `/health/live` and `/health/ready` to a Community client over TLS.

- **The HTTP boot fixture had never carried a request body.** Every case sent a bodyless `GET`, so
  the decoder binding and the request-scoped allocator the fixture exists to prove were exercised by
  nothing. A parameterized case now sends `POST`, `PUT`, `PATCH` and `DELETE` with a body and asserts
  the observed size, the bound allocator and the bound decoders — one case per method, because a
  single one cannot show that method dispatch is not what carries the body.

- **No test booted storage by name, which is the form a generated application writes.**
  `CommunityStorageSubsystemTest` drives the subsystem with a hand-bound config, and the one real
  boot that included storage used `BootstrapSelector.all()` and asserted on memory alone: with
  `CommunityStorageSubsystem` removed from `CommunitySubsystemProvider`, every test in the Community
  bootstrap package still passed. `CommunityStorageBootstrapIntegrationTest` boots `KernelBootstrap`
  with `BootstrapSelector.forNames("storage")` and sets the keys as the `exeris.storage.blob.*`
  system properties `CommunityConfigProvider` reads. Unset, the dependency closure brings `memory`
  up with storage and neither `BLOB_STORE` nor `BLOB_STORAGE_PROVIDER` is bound. Set, the driver
  bound is the one the key names, in both directions: the case naming `blob-s3-community`,
  discovered second, fails against a selection that checks the id and then takes the first driver
  discovered, and the case naming `blob-fs-community`, discovered first, fails against one that
  takes the last; each asserts the discovery order it depends on. A store reference the application
  kept refuses work once `boot()` returns. An id matching no driver refuses the boot with
  `EX-BLOB-8008`. Removing the subsystem from the provider fails every case, dropping `memory` from
  `dependsOn` fails the unconfigured case and each case naming the S3 driver, swallowing the refusal
  fails the unknown-id case, and a `stop()` that does not close the store fails the kept-reference
  case.

### Changed

- **SonarQube analysis moves from the standalone CLI scanner to the Maven one, and stops guessing
  the classpath.** The CLI scanner has to be handed `sonar.java.libraries`, and it was handed a glob
  over the project tree — which cannot reach the local Maven repository. It matched the 9 reactor
  jars and **none of the 71** dependency jars on a module's real test classpath, so sonar-java
  resolved neither JUnit nor AssertJ nor the Postgres driver, and said so on every run
  (`Unresolved imports/types have been detected during analysis`, `Missing
  'sonar.java.test.libraries' property`). The Maven plugin derives both per module from the reactor;
  dumped before the change, `exeris-kernel-community` resolves to 26 main and 71 test entries.

  Both warnings are gone, but the second one took a second fix and a wrong turn worth recording.
  `Unresolved imports/types` survived the switch, and the first reading of that — the analyser's
  support for a recent JDK — was wrong. `sonar:sonar` invoked alone starts a session in which no
  module has been packaged, so Maven cannot resolve a reactor sibling to a jar and falls back to the
  local repository, where a CI step that runs `verify` rather than `install` has left nothing. Maven
  said so before the goal started, and the fingerprint was exact: the warning fired in every module
  with a reactor dependency and in neither of the two without one. The analysis therefore runs
  `verify` in the same command. A local dump had agreed with the wrong reading, for a reason that
  had nothing to do with the configuration: a previous `mvn clean install` leaves the sibling jars
  in `~/.m2`, where CI has none.

  `Use of preview features have been detected` disappeared with it, which was not predicted: that one
  had been attributed to the analyser's support for a recent JDK, on the strength of firing in
  `exeris-kernel-spi` where the other never did. Both are absent now and the run parses the same 1374
  Java files, so it is not a narrower analysis; the mechanism behind the preview half is not
  established, only that it is tied to the same change.

  Everything else it derives too, which is why `sonar-project.properties` is deleted rather than
  kept: the file listed `projectVersion`, `sourceEncoding`, the Java release, source and test roots
  and compiled output, all of which the reactor already knows — and it had gone stale on the first
  of them, still claiming `0.11.0` on a `0.12.0-SNAPSHOT` line. Only what cannot be derived moves
  into the root POM: project identity, exclusions, coverage report paths, the new-code reference
  branch and the `java:S2187` suppression. A file the scanner does not read is worse than no file,
  because it still reads as configuration.

  Two consequences worth stating. All **ten** reactor modules are now in scope, where `sonar.sources`
  was a hand-written list missing three whose JaCoCo reports were imported anyway (18 x `File not
  found in project sources`, that coverage discarded) — expect findings from `community-kafka`,
  `build-config` and `diagnostics-cli`, analysed here for the first time. And `tools/jfr-reporter`
  leaves analysis: 6 files, 570 lines, outside the reactor by design; adding it back to the root
  module's sources would analyse it without its own dependencies, which is the defect being removed.

  `exeris-kernel-tck` needs an explicit override, because the scanner reads source roots from Maven
  and Maven says `src/main`. Its POM sets `sonar.sources` empty and puts both roots under
  `sonar.tests` — verified by dumping the scanner's computed properties, not assumed. No third-party
  action is involved any more, which retires a SHA pin that existed because two high-severity
  advisories covered every 4.x/5.x release of `sonarqube-scan-action`; the LGPL licence exception it
  held passes to the plugin, which carries the same licence for the same reason.

- **`exeris-kernel-tck` publishes its contract instead of hiding it under a classifier.** The
  `Abstract*Tck` classes are that module's published API and now live in `src/main`. Until now the
  module had only `src/test`, so its published main jar held 7 files of META-INF while all 492 real
  classes shipped as `<classifier>tests</classifier>` — which is why Maven Central could not take it
  (no sources jar and no javadoc jar can be produced from empty compile roots) and why it was
  excluded from the first Central publication. That exclusion is gone.

  **Consumers change shape**: drop `<classifier>tests</classifier><type>test-jar</type>` and depend
  on the plain artefact at `test` scope. The module no longer produces a test jar at all — five
  self-tests remain in `src/test` and nobody consumes them. `exeris-kernel-core`, `-community` and
  `-community-kafka` are updated here; the out-of-repo enterprise distribution needs the same edit,
  in lockstep. `exeris-kernel-bom` drops the now-nonexistent `tests` entry, which also removes a
  dangling pointer: the BOM is published to Central and was managing a coordinate that would not be
  there.

  **What it cost, and where.** Not the file move — 135 files, 5 of which stay put, compiling on the
  first attempt after one scope correction. The cost was that test-shaped code entered a lint and
  coverage regime written for production runtime code: **2284 findings at once (1782 PMD, 502
  Checkstyle across 93 files)**, and a JaCoCo floor failing at 0.00 line coverage against a 0.20
  minimum — structural, because a TCK's classes are exercised by the providers that subclass them in
  *other* modules.

  Resolved with rules rather than skips: `pmd-ruleset-tck.xml` and `checkstyle-tck.xml` are the
  kernel rulesets **minus a named list**. The two get that property by different means, and only one
  of them gets it from the file format. PMD's ruleset references the kernel's and excludes from it,
  so it is a live view — a rule added upstream reaches the TCK unless somebody excludes it on
  purpose. Checkstyle has no config inheritance, so its TCK config is a copy, and a copy's failure
  is silent in the direction that matters: a module added to `checkstyle.xml` would simply never
  reach these classes. `tools/checkstyle-parity-check` supplies what the format does not, comparing
  the two configs module by module and property by property against a delta the TCK config declares
  about itself, and failing on an undeclared difference or a declaration that no longer describes
  one.

  Ten PMD rules are kept live. Eight had their findings fixed in the code — including two genuinely
  dead imports, a locale-dependent `toLowerCase()` in a contract assertion, twelve
  `x.equals("literal")` comparisons and twelve suppressions that had stopped suppressing anything.
  The other two, `CompareObjectsWithEquals` and `EmptyControlStatement`, are answered at eleven
  individual sites rather than switched off for the module: four identity comparisons where
  `equals()` would be the bug (a `LazyConstant` that re-initialised, an inserter closed twice,
  `Thread` identity, `addSuppressed(self)`), and seven bodies whose emptiness is the assertion.
  Excluding either rule would have taken every future `==` mistake in the other 126 classes with it. The **L0 ban
  regexes are all retained**; the six sites where a TCK message *names* a banned type carry a local
  suppression with its reason rather than the rule being weakened.

  One finding the move surfaced that nothing could have seen before: `JfrAllocationMonitor` imports
  `com.sun.management.ThreadMXBean`, which the kernel's `IllegalImport` ban would have refused — and
  did not, because while the class was a test source the ban could not see it. It is the only way to
  read exact per-thread allocated bytes, which is what that class cross-checks JFR's sampled figure
  against, so it stays, documented at the site.

### Added

- **The Community WebSocket binding** (`eu.exeris.kernel.community.websocket`,
  [ADR-084](docs/adr/ADR-084-websocket-provider-spi.md) §9) — provider, embeddable server engine, the
  HTTP upgrade with its origin pre-filter, and the per-connection exchange. It runs the Core RFC 6455
  codec over the community TCP carrier, **one virtual thread per connection with no queue in either
  direction**: `receive()` reads and parses inline, `send()` writes inline under a lock, so
  backpressure is the socket's and a full egress window parks the thread rather than growing a heap
  queue (ADR-043 obligation 4, extended to duplex).

  `AbstractWebSocketExchangeTck` is bound over a **real loopback socket**, driven by a client that
  frames by hand rather than through the kernel codec — two ends sharing a codec also share its
  mistakes.

  **The TCK gained a case because a mutation survived it.** Skipping the origin pre-filter whenever a
  handshake callback is set — precisely the "the callback may widen" reading ADR-084 §6 was corrected
  to forbid — passed all eleven existing tests: the refusal test writes no callback, and every test
  that writes one uses an allowed origin. The missing case now asserts that an unlisted origin is
  refused *and that the callback never runs*.

  Two further origin behaviours are pinned at the binding: an **empty allowlist fails closed** rather
  than admitting everything (the subsystem doc says so, and the first implementation had it
  inverted), and a request with **no `Origin` is admitted** as a non-browser client, because CSWSH
  needs a browser's ambient cookies and refusing header-less clients would break every non-browser
  consumer while stopping nobody.

  **`keepAliveIntervalMillis` is not honoured by this binding** — no server-initiated pings. Dead-peer
  detection still works, through the carrier's idle reaper; what is missing is holding a NAT path
  open. Client pings are answered. Recorded in `docs/subsystems/http.md` and the provider's javadoc
  rather than left for a consumer to discover.

  **Both directions run on `LoanedBuffer`, and review found out why that is not a style point.**
  `TransportStream` documents its segments as off-heap, and the community carrier passes them
  straight to a POSIX `send()` downcall built without `Linker.Option.critical` — which rejects a heap
  segment and has that rejection swallowed by a `catch (Throwable)` that falls back to NIO. A first
  revision used `MemorySegment.ofArray`, so nothing failed and every frame silently left the fast
  seam. Measured both ways: **one `IllegalArgumentException: Heap segment not allowed` per write
  before, zero after.**

  **CONTRIBUTING.md Rule 2 was wrong, and two green tests had been saying so.** It stated that a
  second `LoanedBuffer.close()` decrements `refCount` below zero into a use-after-free;
  `AbstractLoanedBuffer.close()` opens its CAS loop with `if (prev <= 0) { return; }`, the SPI javadoc
  requires idempotence, and `AbstractLoanedBufferTest` and `CommunityLoanedBufferTest` have both been
  pinning it all along. The rule now says what the real constraint is — **balance, not repetition**:
  every `retain()` needs its own `close()`, and the use-after-free comes from forking without
  retaining first.

  A **close-ordering race** surfaced in CI and not locally. The echoed close frame went out before
  the connection stopped being writable, so a peer could observe the close and still get a successful
  `send()`. Ordering corrected; proven by widening the window rather than by repetition — with the
  old order and a 300 ms delay the contract test fails 3 of 3, with the fix it passes 3 of 3.

- **An error-code registry gate** (`tools/error-code-registry-check/`, wired into CI). `KernelErrorCodes`
  is the declared single source of truth for `EX-` codes and `docs/subsystems/exceptions.md` is what an
  operator reads when one turns up in a log. **Nothing connected the two**, and the drift was not
  marginal: **20 of 84 codes had no documentation row**, including four entire domains (`EX-BLOB`,
  `EX-DIAG`, `EX-JOB`, and the `EX-UNK` sentinel). All 20 rows are backfilled here.

  Two main-source classes also stamped an `EX-` code as a **bare string literal** rather than the
  constant — a second source of truth that no rename would follow. One of them was worse than a
  duplicate: the telemetry sink's `"EX-UNK-0000"` fallback was **in no registry at all**, so every
  record that carried no code of its own was stamped with an identifier a scraper could not look up
  and this document did not explain. `EX-UNK-0000` is now a registered code with a row, and both
  literals are gone.

  Four checks, each because the failure it catches is silent: a code with no row is an identifier
  nothing explains; a row with no code is a promise nothing keeps (the v0.8 sweep found five of
  those); a constant whose name and value disagree ships the wrong code with a green build; a
  literal outside the registry survives a rename. **Whether every code has a *thrower* is
  deliberately not checked** — several are emitted by an orchestrator or a JFR event rather than an
  exception (`EX-DIAG-*` are audit records, `EX-JOB-9001`/`9003` are JFR-only because a dispatched
  job has no caller to throw to), so that check would report them all as dead and teach everyone to
  ignore it.

  Five mutations run against the gate itself, all five caught — including one where the doc's table
  format changes underneath it, which initially exited non-zero **with no message at all**, because
  `pipefail` killed the script before the guard written for that case could run.

- **The RFC 6455 frame codec** (Core, [ADR-084](docs/adr/ADR-084-websocket-provider-spi.md) §9):
  frame parser, writer and the message assembler over them. Driver-agnostic — it sees a
  `MemorySegment` and offsets, never a socket — and the payload stays where it is, described by
  offset and length, so a frame costs one header record and the copy happens once, when a completed
  message becomes a `String`.

  **Incomplete input returns `null` rather than raising.** A reader holding half a header has read
  too little, which is the normal state of a stream and not a fault; treating it as one would close
  connections for being slow. Only a genuine violation raises, and it carries the close code the
  violation maps to so the caller does not re-derive it.

  Three enforcement decisions are worth stating. **The size limit is checked as fragments arrive**,
  not on the completed message — otherwise a peer could exhaust memory with a message it never
  finishes. **UTF-8 is decoded strictly**: RFC 6455 §8.1 requires closing on invalid input, and
  `new String(bytes, UTF_8)` would substitute U+FFFD and hand the handler something the peer did not
  send. And **a close frame's reason is truncated on a character boundary**, because cutting
  mid-sequence would make the close frame itself invalid UTF-8 — a violation committed while
  reporting one.

  `WebSocketCloseCode` gained **1007** (`INVALID_PAYLOAD_DATA`): writing the codec showed the enum
  could not express a case the specification mandates.

  **`EX-HTTP-4015`** is minted for the violation, and the exception is an `ExerisKernelException`
  like every other wire-format violation in Core. Core placement decides who can catch it; it does
  not exempt it from the registry or from `ExceptionDisclosure`, which envelopes only kernel
  exceptions — a plain `RuntimeException` would have surfaced its detail verbatim in `PROD`. It is
  `FaultOrigin.CALLER`, because every case is something the peer put on the wire. `EX-HTTP-4014`,
  minted with the SPI, gained the `exceptions.md` row it was missing.

  Nineteen tests, written against the wire rather than the implementation — every frame is either
  hand-assembled byte by byte or produced by the writer, so a bug moving both sides together is
  still caught. Four mutations run against them, all four caught: a mask index that stops cycling
  (passes for payloads up to four bytes), the size limit checked only on the final fragment, the
  substituting decoder in place of the strict one, and a close reason cut on a byte boundary.

### Changed

- **A duplex wire: the WebSocket SPI and its contract tests**
  ([ADR-084](docs/adr/ADR-084-websocket-provider-spi.md)). `eu.exeris.kernel.spi.websocket` —
  provider, server engine, per-connection exchange and session, handshake decision, close codes and
  configuration — plus `AbstractWebSocketExchangeTck`. Ships **`preview`**; the Community binding and
  the Core frame codec follow.

  Its own package rather than an extension of `…spi.http`: only the handshake is HTTP, and the matrix
  already carries `…spi.http` as `mixed` with a per-surface breakdown that a new family would muddy.

  Four decisions carry the shape. The provider mirrors `HttpProvider` — `createServerEngine` +
  `setHandler` + `start()` — so a consumer gets an endpoint **without booting the kernel**, which is
  what an editor tool starting per session needs. The handler is text-only on its surface while the
  codec still handles control and continuation frames, because a peer fragmenting a large message is
  speaking the protocol correctly. `send` parks the virtual thread and never queues on the heap
  (ADR-043 obligation 4), and it serialises across threads because RFC 6455 forbids interleaving two
  messages' frames — so a slow peer blocks every sender on that connection, which is stated rather
  than discovered. And the two directions end differently on purpose: `receive()` returns `null` at
  close because that is the ordinary end of a loop, while `send` throws, because a handler that had
  something to say and could not has to see it.

  **The handshake refuses by default.** A WebSocket handshake is not subject to CORS, so a server
  ignoring `Origin` can be opened by any page the user has visited, carrying their cookies — and a
  browser cannot set request headers, leaving `Origin`, cookies, the subprotocol and the query as the
  only channels a consumer has. The origin allowlist is a hard pre-filter and the optional callback
  can only narrow it, so forgetting to write one produces a refusal somebody notices rather than a
  hole nobody does.

  **`AbstractWebSocketExchangeTck` is explicitly not the promotion gate.** A contract test proves a
  shape is honoured, not that it survives; promotion to `stable` is gated on benchmark evidence.
  Because it is abstract and no binding exists yet, the SPI also ships fourteen executable value
  tests — a surface with no runnable coverage is a surface nobody has exercised.

- **Every published jar names its own JPMS module.** A jar with no `Automatic-Module-Name` is still
  usable on the module path — the JDK derives a name from the **file name** — and that derived name
  becomes a de-facto contract from the first release a consumer compiles against, breaking every
  `requires` clause if it is later changed. Ahead of the first Maven Central release, that is a
  one-way door left open by a missing manifest line.

  All eight jar-producing modules now carry a name matching their root package — including
  `exeris-kernel-build-config`, which parents directly to the root POM and publishes a jar of its
  own, so it inherits nothing from the reactor's shared parent. The manifest wiring therefore lives
  next to the root's plugin version pin rather than in `exeris-kernel-parent`, where a second
  `pluginManagement` entry would have silently overridden that pin.
  `tools/module-name-check/module-name-check.sh` runs in CI against the built artifacts — nine of
  them, because `exeris-kernel-tck` publishes two and the one that matters is the classifier-`tests`
  jar: the module has no `src/main`, so its default jar is metadata only, while core, community,
  community-kafka and the BOM all depend on the `tests` jar to reach the `Abstract*Tck` classes.

  **This is the cheap half of module support, and the expensive half is not blocked**: a scan for
  packages split across modules — the constraint that makes a real `module-info.java` hard to add
  later — found **none**. So naming now costs a manifest line and buys the right to add module
  descriptors afterwards without renaming anything.

  **The gate is the guarantee, and that was measured rather than assumed.** An unset
  `exeris.module.name` does *not* fail the build: with the configuration inherited and no local
  plugin declaration, the property goes unresolved and the manifest entry is simply omitted, so the
  jar ships nameless and green. (The jar plugin does reject an *empty* name, but only where a module
  declares the plugin itself, which is what made the stronger claim look true.) So the check
  discovers every jar the reactor produced instead of consulting a list somebody must remember to
  extend. The shade plugin **preserves** the entry through the diagnostics CLI's shaded artifact,
  checked on the built jar rather than guessed at from transformer behaviour.

- **A kernel exception now says whose fault it is** ([ADR-083](docs/adr/ADR-083-exception-fault-origin.md)).
  An error code says *what* failed; nothing said *who has to change something* — the question a
  protocol adapter must answer before it can pick a status. The kernel stated it in exactly one
  place, ADR-036 §2, and stated it by naming two exception **types**: a body that will not bind is a
  `400`, a decoder that is not registered is a `5xx`. That is only usable by a caller who already
  knows both names. `RequestBodyDecodeException` extends `ExerisKernelException`, so it is in neither
  JDK hierarchy a handler reaches for — `catch (IllegalArgumentException) → 400` never matches it, and
  the defensive `catch (RuntimeException) → 500` turns every malformed request into a server error.

  `ExerisKernelException.faultOrigin()` returns `FaultOrigin.CALLER` or `FaultOrigin.SYSTEM`, and
  `FaultOrigin.classify(throwable)` applies the same rule to anything that is not a kernel exception
  — the case every handler has:

  ```java
  } catch (RuntimeException failure) {
      respond(FaultOrigin.classify(failure) == FaultOrigin.CALLER
              ? HttpStatus.BAD_REQUEST
              : HttpStatus.INTERNAL_SERVER_ERROR);
  }
  ```

  **`SYSTEM` is the default**, which is what the runtime already did — so classifying more subclasses
  later adds information rather than changing behaviour, and the asymmetry points the safe way: a
  caller's mistake reported as a server error is a worse message, while a broken deployment reported
  as the caller's mistake hides an outage behind a `4xx` nobody pages on. Four subclasses declare
  `CALLER` — malformed request body, failed authentication, insufficient privileges, event-stream
  append conflict. The other thirty keep the default deliberately: classifying an exception is a
  judgement about its contract, and thirty judgements in one pass is how a safe default becomes a
  wrong one.

  The origin is **not** a status code — HTTP picks between `400`, `401`, `403` and `409` from the
  exception itself, and the SPI stays protocol-blind. Both additions are binary- and
  source-compatible on the `stable` `…spi.exceptions` surface.
- **The typed HTTP client can read a collection, and a body decoder no longer needs an allocator it
  does not use.** Two gaps on the client-facing surface, both of which bite code that binds to it
  rather than the kernel itself.

  `KernelWebClient` had no way to express a typed collection read. Its only type handle is a
  `Class`, and `List.class` is raw — it tells the decoder nothing about the element type, so a JSON
  array decodes to the driver's default mapping per element and the caller's first field access
  fails with a `ClassCastException` naming a type it never wrote. An array class carries its
  component type, so the new `getList(path, elementType)` decodes into `T[]` — a handle the existing
  decoder registry already honours — and hands back an unmodifiable view over it, without a copy and
  without a `@SuppressWarnings` at the call site. Framing is unchanged from `get`: an empty body is
  an error, not an empty list.

  `HttpRequestDecodingContext` and `HttpResponseDecodingContext` required a non-null `MemoryAllocator`.
  **No decoder in the kernel reads it** — the allocator earns its place on the *encoding* contexts,
  where an encoder must produce an off-heap body, while a decoder is handed a `LoanedBuffer` that is
  already allocated. Requiring it coupled every decode site to a bound `MEMORY_ALLOCATOR`, and an
  unbound slot then surfaced *inside* a handler as a failure to build the context — which reads as a
  malformed body rather than as missing wiring. Both records now accept a three-argument form with no
  allocator; the four-argument constructor is unchanged, so nothing that supplies one has to move. A
  decoder that genuinely needs auxiliary off-heap memory should take an allocator at construction, the
  way it takes its object mapper — a per-request context is the wrong place for a per-decoder
  dependency. The decoder TCKs now drive `decode` with an allocator-less context on both sides, so the
  rule is executable rather than documented.
- **The router stops splitting the request path, and the HTTP/2 decoded request stops copying its
  header list** — closing the materialise-and-copy sweep that
  [RFC-2026-09-01](docs/rfc/RFC-2026-09-01-http-header-representation.md) sequenced. Path-template
  matching walked a `String[]` produced by `path.split("/", -1)`, and the split ran **twice per
  request** — once for the streaming table, once for the respond-once template list, a third time on
  a HEAD fallback. `PathTemplate` now walks the path's `'/'`-separated segments in place: a literal
  is a region comparison and only a placeholder's value is materialised. The streaming table is keyed
  by method first, so a lookup no longer allocates a key to probe a map, and captured parameters go
  through one map rather than a `LinkedHashMap` that was then copied. Measured, exact per-thread
  bytes, three fresh JVMs:

  | request | before | after |
  |---|---:|---:|
  | `GET /api/orders/{id}` hit | 1 040 B | **320 B** — 69% |
  | two-placeholder route hit | 1 464 B | **464 B** — 68% |
  | hit with a query string | 1 168 B | **448 B** — 62% |
  | exact-route hit | 276 B | **~44 B** — the residual is a `RouteMatch` escape analysis sometimes removes |
  | route miss (404) | 528 B | **0 B** |

  On the HTTP/2 side, `PendingRequestHeaders` hands the decoded request an unmodifiable view of its
  accumulated headers instead of `List.copyOf`: the accumulator is built, filled and consumed inside
  one method, so no other reference to the list exists. 464 → 392 B for a 3-field request, 800 →
  616 B for a 10-field one — the accumulator's own allocation, not the whole HTTP/2 decode, which
  HPACK dominates.

  **Matching semantics are unchanged, and that is tested against the implementation replaced**: the
  split-based matcher is kept in `PathTemplateTest` as an oracle and the two are compared across a
  template/path corpus, with the number of matching pairs pinned so a corpus edit cannot quietly
  leave the comparison asserting nothing.

  Two rows of the original sweep did not survive inspection and are corrected in the research note:
  the router row named a conditional `substring` when the unconditional cost beside it was the split,
  and the response-header merge allocates nothing removable — it sizes one list and only when both
  sides are non-empty. Its real defect was duplication: `InMemoryHttp2Exchange` carried a
  byte-identical private copy of `CommunityHttpResponseHeaders.merge` and neither was covered. The
  copy is gone and the survivor has tests.

- **The HTTP client stops decoding every response header twice, and stops materialising a line per
  field.** `resolveExpectedTotal` — which the read loop consults to learn when to stop reading —
  built a full `List<HttpHeader>` to read one field, `Content-Length`, and threw the list away;
  `decodeResponse` then built it again. Each field cost a whole-line `String`, two substrings and two
  `trim()` calls. Field boundaries are now found on the segment, only the value is materialised,
  known names resolve from `CanonicalHeaderNames`, the read loop reads `Content-Length` without a
  list, and the finished list is a view rather than a copy. Measured, exact per-thread bytes, three
  fresh JVMs:

  | response shape | before | after |
  |---|---:|---:|
  | API JSON 200 (7 fields) | 7 624 B | **1 952 B** — 74% |
  | page 200 + cookies (10 fields) | 10 216 B | **2 384 B** — 77% |
  | 204 No Content (3 fields) | 3 672 B | **1 184 B** — 68% |

  **Behaviour-preserving, and checked that way rather than asserted**: the new tests were run against
  the *old* decoder and all ten pass, so they describe behaviour both implementations share. That
  includes the subtle half — decoding stays US-ASCII, so a high-bit byte remains the replacement
  character and is not whitespace, which byte-level trimming reproduces by comparing unsigned.

  Header-block reading moved to `CommunityHttpHeaderBlock`, because a block is read for two reasons
  and only one of them wants a list.

- **Known HTTP field-names are resolved from a shared table instead of being materialised per
  request** ([RFC-2026-09-01](docs/rfc/RFC-2026-09-01-http-header-representation.md), ACCEPTED).
  `CanonicalHeaderNames` matches a field-name's wire bytes against known spellings and returns a
  constant, allocating nothing on a hit; a miss materialises the name exactly as before. Measured on
  the read path, exact per-thread bytes, three fresh JVMs:

  | request shape | before | after |
  |---|---:|---:|
  | browser GET (15 fields) | 5 792 B | **4 352 B** — 24.9% |
  | service POST (9 fields) | 3 976 B | **3 144 B** — 20.9% |
  | health probe (4 fields) | 1 712 B | **1 360 B** — 20.6% |

  **Correctness-neutral by construction.** Matching is byte-wise and case-**sensitive**, so a hit
  returns exactly the characters the wire carried and no field changes case; an unknown spelling —
  including an unknown casing — falls through to today's path. A stale or incomplete table is a
  performance question, never a correctness one. Every entry is registered in its conventional
  spelling *and* in lowercase, because HTTP/2 requires lowercase field names and current browsers
  already send some HTTP/1 fields that way.

  RFC-2026-09-01 also records what was **rejected**: handing header fields out as slices into the
  request buffer. `CommunityArenaShardPool` recycles segments without closing their arena, so a
  retained field would not throw — it would return another request's bytes, silently. That is the
  reason, not effort.

- **The HTTP/1 read path parses each request's headers once, not twice.**
  `CommunityHttp1RequestReader` ran `Http1Codec.parseHeaders` for connection state and h2c
  detection, then ran the parser again to build the `List<HttpHeader>` — every field name and value
  materialised twice — and then copied the finished list a third time. `Http1Codec.parseHeaders` now
  accepts an optional `HeaderVisitor`, so connection state and the header list come off one
  traversal. Measured on the read path, exact per-thread bytes: a 16-header request allocated
  **9 848 B and now allocates 5 472 B**, a 44% reduction, of which the collapsed parse is 41%
  (5 784 B) and the dropped list copy the rest. Header order, values, bounds and the `-1` incomplete
  signal are unchanged.

  It also removes a hazard rather than only a cost. Under two passes the enforced header limit
  depended on which pass reached it first unless both were handed identical bounds, which
  [ADR-071](docs/adr/ADR-071-operational-limit-configuration-path.md) fixed and a comment then asked
  future editors to preserve. One pass cannot express that mistake. See ADR-071's amendment of
  2026-09-01.

### Fixed

- **The documents an operator reads said WebSocket was absent, in five places, after it shipped.**
  `docs/support-matrix.md` said it three times (the HTTP baseline row, a Community-tier limit, and a
  *Deferred* row), `docs/operations/reference-deployment.md` listed it as a known limit, and
  `docs/subsystems/transport.md` carried it as *"Deferred — separately-justified follow-up"*. All
  five now describe what shipped **and** what did not: the engine is `ServiceLoader`-discoverable but
  **embeddable rather than bootstrapped**, `keepAliveIntervalMillis` is validated and read by
  nothing, and the handshake is **HTTP/1.1 Upgrade only** — no Extended CONNECT (RFC 8441). Three
  other gaps in the same document are closed with it: the native-image stance the 1.0 requirements
  ask this file for and it did not carry, the per-tenant quota absence its own roadmap entry
  instructs it to declare, and an OTLP row whose `~v0.12` target has passed unmet. `docs/ROADMAP.md`
  and `docs/release/1.0-scope.md` get the matching corrections — three roadmap entries stated
  something untrue (the route-policy abstention and the SPI binary-compatibility gate both read as
  open after shipping; `KERNEL_LOGIC` was described as wired to nothing), and the scope register
  carried two `not started` rows for work already in `src/main`.

- **A listener that ran out of file descriptors no longer stays down.** An `IOException` from
  `accept()` — how `EMFILE`/`ENFILE` surface — called `handleAsyncFailure` and returned, clearing
  `running` and closing the server channel, so a process that touched its `ulimit -n` once needed a
  restart to serve again. The acceptor now pauses (`25ms × streak`, capped at 1s) and tries again,
  emitting `CommunityAcceptRetry` with the streak and the pause; 64 consecutive failures are retried
  and the 65th takes the fatal path. What ends a streak is an accept that returned a socket, counted
  at the accept — so a pass that serves a connection and then fails probing for the next, which is
  what descriptor pressure actually looks like, does not accumulate toward the ceiling. Every `IOException` is retried rather than a
  classified subset: Java gives no typed signal, so classification means matching a message, and a
  message that fails to match reinstates the defect — while retrying a genuinely fatal condition
  only costs a bounded delay before the same outcome.

### Added

- **`TimeSource` — the kernel's seam for time it decides on** ([ADR-082](docs/adr/ADR-082-injectable-time-seam.md)).
  `eu.exeris.kernel.spi.time.TimeSource` carries `nanoTime()` and `wallTime()`, is bound through
  `KernelProviders.TIME_SOURCE`, and is read through `KernelProviders.timeSource()`, which falls back
  to the platform clock when unbound. The method names come from `CommunitySchedulerClock` rather
  than being invented, so the scheduler's clock becomes this seam plus its waiting primitives.

  Migrated: the saga TTL path — the expiry comparison in `CoreFlowRuntime` and the wall↔monotonic
  conversions in `RuntimeFlowInstance`. **Not** migrated: reads that measure rather than decide,
  where virtualising would make JFR durations lie. Of 148 time reads in main sources, five are
  comparisons.

  A saga timeout is now drivable: `CoreFlowTimeSourceTest` advances a manual clock and asserts the
  timeout in **0.79s against a 30-second deadline**, with no sleeping.


- **A saga's parked definition version now survives a restart, not only a wake** (ADR-073 merge gate,
  clause 3). `AbstractFlowDefinitionVersioningTck` covers version-bound resume exhaustively and never
  rebuilds an engine; `AbstractSagaRecoveryTck` rebuilds constantly and was version-blind — so the
  upgrade case, where the process that parked the saga is gone and the one that finds the row runs
  different code, was uncovered. `CrossVersionUpgrade` adds both directions: parked-under-v1 resumes
  on v1 across a rebuild that also hosts v2, and an upgrade that drops v1 refuses with
  `DEFINITION_VERSION_UNRESOLVED` while leaving the row recoverable.


- **An in-flight saga is now proven to survive a schema upgrade** (ADR-073 merge gate,
  1.0-blocking). Every migration test started from an empty database — the one case that cannot
  break an in-flight saga, because there is no row to break. `CommunitySchemaUpgradeTest` parks a
  saga under the `V0.7.0` shape, runs the shipped migration set over it, and reads it back:
  `definition_version` backfills to `VERSION_ABSENT` rather than to the first version, and
  `compensation_step_names` to `NULL` — the two migrations' opposite choices, each asserted. It also
  covers the pre-ledger upgrade path, where a database with no history rows replays every resource
  over schema that already exists, which is what makes the `IF NOT EXISTS` guards load-bearing.


- **The storage subsystem boots, and the operator says which driver** (ADR-056). Two Community blob
  drivers — `blob-fs-community` and `blob-s3-community` — register at the same priority and nothing
  loaded them, so a deployment got whichever it constructed by hand. `StorageBootstrap` in Core now
  selects **by configured id**, `CommunityStorageSubsystem` binds the result into
  `KernelProviders.BLOB_STORAGE_PROVIDER` / `BLOB_STORE`, and the choice is recorded on the
  `eu.exeris.kernel.storage.StorageBootstrapSelected` JFR event.

  This is the one bootstrap that does not rank by `priority()`: the two drivers are not
  interchangeable — one needs a writable directory, the other credentials and an endpoint — so
  ranking would decide where a tenant's objects land by ServiceLoader order.

  **`storage.blob.provider` is both the switch and the selector.** Unset means blob storage is off
  and nothing binds, which is what every deployment to date has been doing; set means the choice has
  been stated. An id matching no driver fails at boot with `EX-BLOB-8008`, carrying the key, the
  value and the ids that were available; a classpath with no driver at all is `EX-BLOB-8007`. Also
  reads `storage.blob.location` (required once storage is on; unset is `EX-BLOB-8009`) and
  `storage.blob.maxSignedUrlTtlSeconds`. For the S3 driver, `storage.blob.location` is the
  **endpoint** and `storage.blob.s3.bucket` / `.accessKey` / `.secretKey` (plus optional `.region`
  and `.maxObjectBytes`) are forwarded into the driver's properties. The subsystem declares
  `dependsOn("memory")`, because the S3 store stages transfers through the kernel allocator.

  **The driver is selected in `initialize()`; its store is created in `start()`.** Bootstrap builds
  the kernel scope from `providerBindings()` only after every subsystem has initialised, so
  `dependsOn("memory")` orders the boot without making the allocator visible during `initialize()`.
  The three `EX-BLOB` refusals above are raised in `initialize()`; the store is created in `start()`,
  inside the kernel scope, where the S3 driver finds the allocator it refuses to be created without.
  `BLOB_STORE` holds a `DeferredBlobStore` wrapping that store — the shape `DeferredHttpServerEngine`
  and `DeferredHttpClientEngine` give the HTTP engines — which refuses work before `start()` and after
  `close()`. A driver refusing
  its own configuration, such as S3 without `storage.blob.s3.bucket`, is refused in `start()` and
  still fails the boot before the application runs. `StorageBootstrapSelected` is recorded at
  selection, so a boot whose driver then refuses still records one. Storage does not depend on
  `crypto`, so an S3 store with an `https://` endpoint needs the `crypto` subsystem in the same boot:
  without it the store is refused in `start()` with `EX-NET-4004` (see "The S3 driver takes an
  `https://` endpoint").


- **`http.maxResponseBodyBytes` — the HTTP client stops borrowing the server's ingress limit**
  ([ADR-071](docs/adr/ADR-071-operational-limit-configuration-path.md) amendment). The client sized
  every response read from `maxRequestBodyBytes`, so one key bounded two unrelated things: what this
  server accepts from callers, and what this application reads back from someone else's server. A
  deployment tightening ingress shrank its outbound client; one loosening it grew the buffer every
  response allocates. Neither name said so.

  Both limits default to **10 MiB**, so an untuned deployment sees no change. The pre-0.12
  constructor shape keeps delegating its single ceiling into both —
  a caller who passed one number for an engine they built themselves is not silently lowered to a
  default they never named, which would turn an upgrade into a run-time truncation. The
  configuration keys resolve independently, because an operator setting an ingress limit said
  something narrower than that.

  `HttpConfig` gains the component appended, with the 14-argument shape retained: the SPI gate
  reports an addition on a `stable` surface, `stable-breaks=0`.

  **`-1` is refused on the response key** — the one limit with no unlimited setting. It used to
  resolve to a 64 KiB ceiling, below the default and the smallest value the range could produce, so
  an operator asking for no limit got the tightest one there is. Refused rather than made unbounded,
  because the ceiling bounds how much a remote peer can make this client allocate: a server may
  accept unbounded requests since it controls its callers, a client is exposed to someone else's
  behaviour. A value past `Integer.MAX_VALUE` is refused too, rather than silently clamped — a
  response is assembled into one buffer. Configs built through the pre-0.12 constructor with an
  unlimited request limit still construct: the server half stays unlimited, the client ceiling takes
  the 10 MiB default.

- **The HTTP client stops paying for the largest response it might ever read.** The response read
  moved into `CommunityHttpClientResponseReader`, which starts at 8 KiB and grows to what
  `Content-Length` declares, so `http.maxResponseBodyBytes` bounds growth instead of sizing every
  allocation. Measured on `MemoryStats.peakAllocatedBytes()` against a 10 MiB ceiling: a `HEAD`
  declaring a 10 MiB body went from **10 493 952 bytes to 8 192**, a 200-byte `GET` from
  **10 494 152 to 8 392**, a 100 KiB `GET` from **10 596 352 to 204 843**. The overrun refusal is
  unchanged — a response past the ceiling is still refused rather than truncated — so an engine
  sized deliberately, as the S3 blob driver is, behaves as before.

  A ceiling near the int range no longer wraps negative: the header allowance pushed it past
  `Integer.MAX_VALUE` and the allocator refused the result, so a deployment that set a large limit
  failed on its first response. Clamping is free now that the value is only a bound.

### Changed

- **The connection cap gets one default, and the question it was left open on could not have been
  answered as posed** ([ADR-081](docs/adr/ADR-081-accept-time-connection-cap.md)).
  `HttpConfig.DEFAULT_MAX_CONNECTIONS` moves from **1 000 to 4 096**, matching the standalone
  carrier's `transport.maxConnections`. It is one field enforced in one place; two defaults for it
  were an accident, and 4 096 is the side the evidence pointed to — the project's own benchmark runs
  had to raise the HTTP value to get through.

  The open question asked whether an accept-time cap is right "as opposed to admitting and shedding
  at request level, **where the response can carry a status**". That alternative does not exist here:
  `StreamLoadShedder` closes the stream, and no server path in the kernel produces a 503 at all. The
  two mechanisms are **layers** — connection slots before any bytes, concurrent stream work after the
  stream exists — so neither substitutes for the other, and a status-bearing refusal would be a third
  mechanism rather than a replacement.

  **Check `ulimit -n` against the new default.** The cap refuses cleanly only while it is the ceiling
  reached first; the common limit of 1024 sits below it. `reference-deployment.md` now carries the
  requirement, and the failure mode it guards against — an `IOException` from `accept()` stopping the
  listener permanently — is recorded as an open ROADMAP entry rather than fixed here, since it is a
  behaviour change needing its own tests.

  Which key governs which carrier is now documented: `http.maxConnections` for the HTTP listener,
  `transport.maxConnections` for the standalone carrier, which is `DISABLED` unless `transport.mode`
  is set. Setting the transport key on an HTTP deployment changes nothing and reports nothing.

### Added

- **`TransportStats.acceptFaults`** — the last open clause of v0.11's accept-fault merge gate. A
  setup fault reached an operator only inside the JFR payload, so the two accept-path failure modes
  were documented together but not *observable* together. It stays deliberately out of
  `totalRejected`, which means work the engine *declined*: a setup that broke declined nothing, and
  folding them removes the distinction between a capacity problem and a defect. Appended rather than
  grouped beside `totalRejected`, with the six-argument constructor retained, so no existing
  positional call changes meaning. `AbstractTransportEngineTck` asserts the separation from the side
  an operator reads — a ceiling refusal must leave the fault count at zero — and the Community driver
  test asserts the positive half after forcing a fault.

- **Two owed test cases from the v0.11 sweep, both mutation-checked rather than merely green.**

  `AbstractJobSchedulerTck` gains the repeating half of the fail-closed refusal: a job submitted
  with no context and a fixed interval must **retire**, not come due every interval forever. The
  behaviour was fixed in Community only, so a second `JobScheduler` provider could reproduce the
  original defect — a failure event per interval on work that can never dispatch — while passing the
  contract suite. Nothing the body can observe separates the two cases (the body never runs either
  way), so the contract is asserted on the handle's state, sampled across several advances because a
  wrongly re-queued job spends nearly all its time waiting rather than failed. Restoring the pre-fix
  settle path reddens exactly this case and no other.

- **`CommunitySeparatedSchemaPoolRecycleIT`** — the integration half of ADR-012's pool-recycle
  isolation. The existing unit test asserts the SQL the interceptor *emits* against a mock; this
  asserts what a live PostgreSQL does with it when one physical connection is handed between
  tenants. The pool is one connection deep on purpose: `persistence.perTenantPooling` defaults to
  `false`, so tenants share connections, and a deeper pool would let the two tenants land on
  separate ones and pass while the republish did nothing. Three cases, each covering a direction the
  others do not — tenant to tenant and back, `current_schema()` following the acquire, and a SHARED
  acquire resetting the path a SEPARATED_SCHEMA acquire left set.

  Not a row-visibility hole, stated precisely: RLS keys on `exeris.tenant_id`, republished on the
  same acquire, so a stale `search_path` misdirects **name resolution** rather than exposing another
  tenant's rows. Two mutations prove the split: removing the RESET arm reddens only the shared case;
  making SEPARATED_SCHEMA stop setting its own path reddens only the other two.

### Changed

- **The GA line no longer builds with `--enable-preview`, in any scope** (ADR-066 Amendment A1).
  The ten remaining fixtures that used `StructuredTaskScope` moved to `TckScope`, and the flag is
  gone from the POMs, the surefire JVMs, the JMH forks, `MAVEN_OPTS` in both workflows, and the SPI
  API-diff tool. No source in this repository uses a preview API.

  **No published artifact changed.** The TCK test-jar — the only one built from test sources —
  already measured 0 preview-stamped classes of 467; the 56 stamped ones sat in core and community
  test-classes, which nothing publishes. What changes is the build: `--enable-preview` is legal
  only when `--release` equals the running JDK, so the repository could be built by JDK 25 and
  nothing else. It now builds on JDK 25 LTS **or newer** — verified by building the full reactor on
  JDK 26, which fails on the unconverted tree with `invalid source release 25 with
  --enable-preview`.

  Three TLS fixtures share the new `BlockingPeerPair`: they drive two blocking OpenSSL peers, which
  must run on platform threads under a deadline, and they report failure in three different
  vocabularies. One security fixture asserted `ScopedValue` inheritance across a fork — a property
  of the preview API rather than of the kernel — and now asserts the explicit carrier rebinding the
  GA line actually offers.

### Fixed

- **Outbound TLS is a decision, not a consequence of crypto booting.** A `CLIENT`-mode transport armed TLS whenever a crypto provider happened to be bound, so a kernel that booted crypto to serve HTTPS could not make a plaintext outbound call at all. `exeris.transport.tls` is the opt-out that was missing, and it covers **server, client and dual**: a listener holding valid certificate and key can now decline TLS, for deployments terminating it at a sidecar. Half-configured material stays a boot failure regardless. A listener that declines while holding material emits `eu.exeris.kernel.transport.TransportTlsDeclined`, because that is the one outcome indistinguishable from any other plaintext socket. Defaults are unchanged. The S3 blob client is the one client whose TLS this does not decide: its endpoint's scheme does (see "The S3 driver takes an `https://` endpoint").

### Added

- **The PAQS admission ceiling becomes configurable, and the constant beside it is documented as
  deliberately not** (ADR-071 amendment). `transport.paqs.maxActiveStreams` carries the cap on
  concurrently admitted streams on `TransportConfig`; `AdmissionController` enforces the configured
  value instead of a private `5_000`. `-1` (`TransportConfig.UNBOUNDED_ACTIVE_STREAMS`) removes the
  count ceiling — the memory-pressure arbiter still decides every stream, so this is not an
  unguarded engine — and `0` is refused at startup, by the config record and again by the
  controller, because a ceiling of zero admits nothing.

  **Both sites that build a `TransportConfig` read it**: the transport subsystem and the HTTP
  listener's own carrier. A key honoured on one of them is indistinguishable, from the outside, from
  a key that does not work — the failure this ADR exists because of.

  `PaqsScheduler.SPIN_THRESHOLD` did **not** become a key. It is reachable only from `close()` and
  bounds how the shutdown drain spends CPU while waiting, under a drain deadline already documented
  as deliberately fixed; the ROADMAP entry that listed it as an operational limit is corrected
  rather than implemented.

  A caller that passes no ceiling is unaffected: the 8-argument `TransportConfig` constructor
  remains as a bridge applying the same 5 000 the scheduler already enforced, which is also what
  keeps the SPI gate at zero `stable` breaks for a `stable`-classified surface.

  Coverage: `AbstractPaqsSchedulerTck$ConfiguredAdmissionCeiling` (a lowered ceiling bounds
  concurrent service under load and the slots come back; the sentinel admits past the default),
  `TransportConfigActiveStreamsTest`, `AdmissionControllerTest$ConfiguredCeiling`, and one wiring
  test per construction site.

- **A route can declare that it blocks, and stop pinning a pooled connection while it does**
  (ADR-077). `RouteRequirement` gains an execution facet — `PROMPT` (the default) or `LONG_RUNNING`
  via `longRunning()`. On a `LONG_RUNNING` route `CommunityHttpRequestDispatcher` binds no
  `PersistenceSessionBox`, so each persistence call acquires and releases through the engine instead
  of holding one connection across a block whose own work draws from the same pool.

  **The facet names the route, not a connection.** `spi.http` must stay blind to what a driver holds,
  so the Community dispatcher draws the persistence consequence; another driver may draw a different
  one, or none. That is why the enum is `Execution` and not `ConnectionLifetime` — the alternative
  was costed in the ADR and rejected as a Wall breach.

  **Nothing moves for a route that says nothing.** Every existing factory returns `PROMPT`, the two
  scope-free shapes hand back shared constants so the wither stays allocation-free, and
  `persistence.md`'s "One HTTP request is one connection" is narrowed to `PROMPT` routes rather than
  retracted — `CommunityRequestScopeBypassIsolationIT`'s backend-PID assertion is untouched and still
  passes as written.

  Two costs are accepted by name rather than discovered later. A `LONG_RUNNING` handle is **owning**,
  so a missed `close()` is a real pool leak — the rule every non-request path already runs. And a
  declaration can go **stale**: `eu.exeris.kernel.http.RouteExecution` carries the handler duration on
  every such request so the mismatch is detectable, with no threshold baked in, because what counts
  as "too fast to be blocking" is a deployment's judgement. It is the first kernel JFR event to carry
  a request path, which its Javadoc says out loud instead of leaving in a field list.

  Coverage: `AbstractHttpRoutePolicyTck` gains the orthogonality contract (a requirement and its
  `LONG_RUNNING` twin must decide identically on every shape and every principal, plus a non-vacuity
  case so an admit-everything binding cannot pass it); `RouteRequirementTest` pins the carrier;
  `CommunityRouteExecutionBindingTest` pins the dispatcher's decision in the default build; and
  `CommunityRouteExecutionIsolationIT` pins its consequence in backend PIDs against a live pool.
  `RouteExecutionEventTest` runs the mitigation the ADR records as unproven, so a documented signal
  cannot ship without firing.

  All three dispatcher-side suites are mutation-checked, each with the asymmetry that proves the
  branch rather than the plumbing: binding the session unconditionally reddens the `LONG_RUNNING`
  cases while the `PROMPT` ones stay green, and deleting the JFR emit reddens the signal test through
  its *positive control* — the assertion that tells silence from a deaf recording.

- **HTTP/2 stops silently ignoring the header limits an operator configures.** ADR-071 left this as
  its stated out-of-scope tail: `http.maxRequestHeaderCount` / `…Size` are honoured on HTTP/1 and
  the h2 path referenced neither, so a limit could be believed set while it was not. Closing it
  needed no new mechanism — `Http2Settings` already carried `ID_MAX_HEADER_LIST_SIZE` (RFC 9113
  §6.5.2) and the server was sending an **empty** SETTINGS frame, telling a peer nothing at all.
  It now advertises a bound it enforces, and `Http2HeaderBlockAssembler`'s 65 536 becomes the
  documented default of a new `http.maxHeaderBlockSize` key rather than a constant. (Which bound
  is advertised is settled below: not this one.)
  **A separate key, not a product of the other two, and the reason is measured**: those describe a
  per-field size and a field count on HTTP/1, so multiplying them out yields ~800 KiB at the shipped
  defaults — a twelvefold *loosening* of a protective bound, which is the wrong direction for a
  limit whose job is to refuse a header bomb. Protective per ADR-071, so `0` and negatives are
  refused rather than read as unlimited.

  **Three keys, not one, because HTTP/2 bounds three different quantities.** `http.maxHeaderBlockSize`
  is the COMPRESSED block above. `http.maxHeaderListSize` is the CUMULATIVE DECODED field section —
  what RFC 9113 §6.5.2 actually defines SETTINGS_MAX_HEADER_LIST_SIZE against, and what the HPACK
  decoder enforces; it is therefore the value advertised. Advertising the block bound instead would
  hand a peer a number nothing checks, and asymmetrically: lowering the key would merely be
  conservative while raising it would be believed and ignored — and raising it is the only reason to
  touch it. `http.maxStringLiteralSize` is one decoded name or value, checked against the declared
  length before the bytes are read, which is what refuses an oversized allocation up front rather
  than after. Compression is what makes the first two independent; neither can be derived from the
  other. This closes ADR-071's HTTP/2 tail completely — both constants it named by name, plus the
  third bound it did not know it was leaving behind — and the ROADMAP's Operational Limits table
  loses both HTTP/2 rows.

- **`KernelWebClient.withAuthority(String)`** — the typed surface can now name its peer, which is
  what makes ADR-074's "one engine serves many peers" reachable rather than merely decided. Until
  this, every call built through the façade resolved to the engine's configured default, so the
  argument that decided the carrier shape held only at the `HttpClientEngine` level. A derived view
  rather than four addressed overloads: the peer is usually fixed for a run of calls, and the name
  mirrors `HttpRequest.withAuthority` so there is one vocabulary rather than two. It deliberately
  does **not** validate — the shape is checked at `HttpConfig` construction and at send, and a third
  copy of that rule inside a façade would be the fourth hand-synced version of it.
- **A request can name the peer it is sent to** (ADR-074). `HttpRequest` gains a nullable
  `authority`, `HttpConfig` gains `defaultAuthority`, and both keep their previous canonical
  constructor as a bridge — the SPI gate reports `stable-breaks=0` against `v0.11.0`, measured.
  A new `http.client.defaultAuthority` key supplies the peer for requests that name none.

### Changed

- **The HTTP client no longer reads `http.bindHost` and `http.port` as its destination** (ADR-074).
  Those keys are the listener's address. A `CLIENT` or `DUAL` deployment names its peer with
  `http.client.defaultAuthority` (`host:port`, port required) or addresses each request through
  `KernelWebClient.withAuthority` or `HttpRequest.withAuthority`. With neither, the kernel still
  boots and an unaddressed send is refused with `IllegalStateException`. The upgrade step is in the
  release notes, `docs/release/v0.12.0-release-notes.md`.

### Fixed

- **The graph churn-to-data TCK measured a coin flip, not a ratio.** `GraphChurnRatioTck` is the
  executable half of graph.md's `< 20x` Community / `< 1x` Enterprise contract. It failed
  intermittently locally and never in CI, and neither fact was evidence about the graph path. Its
  numerator summed `weight` from `jdk.ObjectAllocationSample` — the sampler's extrapolation, which
  arrives in a near-constant ~261 KB quantum — so the number was `quantum ×` *(times the sampler
  happened to land on a kernel object)*, a Poisson count. Its denominator ran 1 000 iterations while
  the workload ran 10 000, and that factor of ten is exactly what scaled one sampler hit to 2.04
  ratio units and left the 20.0 threshold sitting between the ninth hit and the tenth. **The test
  failed when the sampler drew ten**, at an observed mean of ~4.6 — a few percent per run, which is
  all "flakes here, never there" ever was.

  Two further defects meant it could not have measured the contract even correctly summed. The
  numerator was filtered to `eu.exeris.*` types while graph.md attributes the ~15x to the *driver*;
  on a 500-id traversal that filtered signal is **empty** — three consecutive measurements sampled
  zero such events, which the shipped arithmetic reports as a perfect `0.00x`. And a traversal
  returning one id spends ~11.7 KB of allocation on 16 bytes of payload, so the workload measured
  session and protocol setup rather than churn per data byte.

  The numerator is now the exact per-thread allocated-bytes delta, driver included; the denominator
  derives from the iterations actually run and the result-set size actually returned; the traversal
  carries a 500-id fan-out so the fixed per-round-trip cost amortises.

  **What the corrected instrument found on its first honest run is the substantive part.** The
  Community Bolt path has two allocation regimes — ~142 000 bytes/traversal (17.4–18.0x) and
  ~166 000 (20.5–20.8x) — separated by a flat 17% and **fixed per JVM**: three processes ran six
  windows of 300 traversals each and every window in a process stayed in one regime. Roughly two
  runs in seven take the slow one (4 of 14 observed processes), so graph.md's published `< 20x` is met in one regime and breached
  in the other. The TCK's Community bound is therefore **23x as a regression bound**, ~10% above the
  observed slow-regime ceiling and tripped by a mutation adding 128 bytes per returned row (26.6x);
  graph.md's 20x stays the contract and is reported alongside every measurement. Which number is
  honest to publish, and whether the slow regime can be removed, is recorded in the ROADMAP as
  1.0-blocking on the claims side. Separately, graph.md's assertion that the TCK emits
  `EX-GRPH-5005` is corrected: nothing throws `ExcessiveAllocationException` anywhere.

- **The diagnostics CLI died on `listProviders`, and took the caller's session with it.** The
  shipped executable pinned its own Jackson 2 for the NDJSON codec while the kernel it boots uses
  Jackson 3. Those are not independent: both resolve `com.fasterxml.jackson.core:jackson-annotations`,
  of which Maven keeps one version, and the CLI's direct Jackson 2 outranked the kernel's transitive
  Jackson 3 by proximity — pinning annotations to 2.18.7, below the 2.21 `jackson-databind` 3.x
  needs. Every kernel mapper built at runtime then failed on `NoClassDefFoundError: JsonSerializeAs`,
  which killed `listProviders` (the only method that instantiates every provider) and, because the
  dispatch guard caught only `JsonProcessingException`, the process. A consumer that caches the child
  across calls lost every later request too, not just that one. The CLI now uses the kernel's Jackson,
  declared directly so it cannot be outranked again; `handle()` catches `LinkageError` and
  `ServiceConfigurationError` alongside `RuntimeException`, so one broken provider degrades one
  method; and the shaded jar shrinks by 2.4 MB with the second databind gone. Affected 0.10.2 through
  0.12.0-SNAPSHOT — on 0.10.2 masked by the preview-flag failure that ADR-066 closed at 0.11.0.

- **Nothing ever ran the artifact this module ships.** Its only test drove `handle()` against a fake,
  so no kernel booted, no provider class initialiser ran, and the defect above stayed green through
  three published versions. Two live suites now close that: `DiagnosticsCliLiveKernelTest` boots the
  kernel in-process on the resolved classpath (default build), and `DiagnosticsCliShadedJarIT` spawns
  the packaged jar over stdio at `verify` — where shading, the merged `META-INF/services`, and the
  manifest are first observable, and where the distributed artifact's preview-cleanliness (ADR-066)
  becomes an executed claim rather than a scanned one.

- **The HTTP client dialled the address its own server listened on.** Every document called the
  client "single-host", and each engine did reach one host, but it read that host from a listen
  address: `CommunityHttpClientEngine` has no public constructor, its only reachable path took
  `targetHost` from `HttpConfig.bindHost` — documented as the SERVER/DUAL *listener* address — and
  no client-target key existed anywhere. So the engine the kernel binds as `HTTP_CLIENT_ENGINE`,
  built from `http.bindHost` and `http.port`, dialled in `CLIENT` mode the one peer written into
  those keys. In `DUAL` mode it could not start at all: its transport was a second `DUAL` carrier
  that nothing gave a stream handler (see "A kernel booted with `http.mode=DUAL` starts", which
  records that it now does). Any other peer took an engine of its own, built
  through `HttpProvider.createClientEngine` with that peer's host and port written into
  `HttpConfig.bindHost` and `port` — one engine per peer, as the S3 driver below did.
  `HttpConfig.defaultClient()` (bindHost `null`, port `-1`) produced an engine that could not send
  at all. An unaddressed request is now refused rather than sent somewhere the caller never named,
  and `Host` follows the request's authority instead of `TransportConnection.remoteAddress()`, whose
  SPI contract documents it as an *address* (`e.g. 192.168.1.1`) — building the header that selects
  a name-based virtual host out of an address breaks vhosting by construction.
- **The S3 blob-storage driver and the OIDC JWKS fetch both reached their endpoint by the same
  coincidence**, and both now state it. Each built a CLIENT engine with `bindHost` set to the
  address it wanted to dial. `CommunityS3Client`'s own javadoc gave that as the load-bearing reason
  it owns a private engine — "an engine is bound to a single host, so a shared application client
  cannot address the storage endpoint at all" — which ADR-074 retires; the remaining reason,
  head-of-line isolation for large object transfers, stands on its own and is now the one stated.

### Decided

- **ADR-077 — a route declares how it executes, and the dispatcher draws the connection
  consequence.** Closes RFC-2026-08-26 (now ACCEPTED) and the cycle's only 1.0-CRITICAL item.
  `CommunityHttpRequestDispatcher` binds a `PersistenceSessionBox` around every non-streaming
  request, unconditionally and with no configuration key anywhere, so a handler that blocks holds its
  pooled connection across the block while the work it waits on draws from that same pool — the first
  cross-runtime benchmark result where the kernel loses categorically rather than by a margin.

  The decision builds the seam and leaves the default: `RouteRequirement` gains an execution facet,
  `PROMPT` (today's behaviour, the default) or `LONG_RUNNING`. **`spi.http` does not name a
  connection** — the facet describes the route, and the Community dispatcher makes the inference,
  because an HTTP SPI naming a pool concept is a Wall breach. Every existing static factory keeps
  returning `PROMPT`, so a policy implementation that never names execution is unaffected. The
  request-scoped promise in `persistence.md` is narrowed to `PROMPT` routes rather than retracted,
  and `CommunityRequestScopeBypassIsolationIT`'s backend-PID assertion is not edited.

  Two questions the RFC handed the ADR by name are settled. **Release ownership never moves to the
  handle** — a `LONG_RUNNING` route has no box, so `openConnection` returns an owning handle, which
  is not a new model but the one every non-request path already runs, flow threads included. And the
  **default flip is gated on three named artefacts**, not on "a measurement": the acquire-rate
  multiplier inside `[1.0×, 3.17×]` measured as reuses crossing a transaction boundary, the
  interceptor's session-key cost at that rate, and a saga-benchmark re-run with `ConnectionHold`
  enabled so the request-side and flow-side holds are apportioned rather than assumed.

  Re-verifying the RFC's six constraints at their declaration sites produced one correction:
  `NonOwningPersistenceConnection` is a private static nested class inside `PersistenceSessionBox`,
  not a top-level type — nothing outside the box can reference it, which is exactly why release
  ownership cannot migrate to the handle. Decision only; no source touched.

- **Heterogeneous multi-hop graph traversal moves into 1.0 scope; not into 0.12.** The ROADMAP
  entry (surfaced by dogfooding, 2026-07-31) previously read *post-1.0*, on the ground that graph
  the subsystem is in 1.0 while this particular contract widening is surface the scope ruling never
  assessed. Two things that post-date that reading overturn it. The benchmark track hit the same
  wall from the cost side: the graph arm used to run inside the saga scenario, and splitting the
  two left a standalone graph scenario that cannot run yet, because client-side hop composition is
  precisely what it would be measuring. And the corrected churn TCK (above) prices the unit — a
  1-hop traversal returning one id costs ~11.7 KB of allocation for 16 bytes of payload, so
  composing a two-hop query client-side over 500 intermediate nodes costs ~5.8 MB where an
  engine-side path costs ~142 KB. A fortyfold allocation penalty on the canonical graph use case is
  a No-Waste-Compute question, not a scope one. Recorded with the correction that half the original
  ruling's evidence — "GRAPH-111's zero-alloc and churn-ratio TCKs" — included the churn TCK shown
  above to have measured a sampler draw. The RFC that entry requires is still unwritten, so the
  commitment is to the GA cut, not to a named release.

- **ADR-074 — a request names its own peer.** Discharges the one question RFC-2026-06-29 left
  explicitly owed: its split disposition made multi-peer addressing 1.0 scope but fixed *when*, not
  *how*. A code spike moved the problem before the option table was written. Every document here
  calls the client *single-host*; each engine does reach one host, but reads it from a listen
  address. `CommunityHttpClientEngine` has **zero public constructors**, its only reachable path
  takes `targetHost` from `HttpConfig.bindHost` — documented as the SERVER/DUAL **listener** address
  — and no client-target configuration key exists anywhere in the tree. The engine the kernel binds
  dials `http.bindHost:http.port` — in `CLIENT` mode the one peer written into those keys; in `DUAL`
  mode it could not start (see "A kernel booted with `http.mode=DUAL` starts") — and any other peer
  needs an engine of its own with that peer's
  address written into `HttpConfig.bindHost`, one engine per peer.
  Decision: `HttpRequest` gains a nullable `authority` component with
  the previous canonical constructor retained as a bridge; `Host` and TLS peer verification follow
  the authority rather than the connection; the enricher observes the final authority so an outbound
  credential's audience can bind to the peer it is sent to. Two spike findings decided it against the
  per-host-engine alternative: `send` already opens a fresh connection per call, so there is no pool
  the alternative would preserve, and `HttpClientRequestEnricher.enrich` receives only the request,
  which makes audience binding structurally inexpressible when the peer lives on the engine.
  Implementation follows; this slice is the decision.

### Added

- **The Maven Central publication path exists, is gated, and has produced nothing yet.** Every
  coordinate now carries the metadata Central validates per artifact (`url`, `scm`, `developers`,
  `organization` — none of which existed before), a `release` profile produces sources and javadoc
  jars and GPG-signs every file including the SBOM, and `central-publishing-maven-plugin` uploads
  with `autoPublish=false` so a human reviews the portal's validation before anything becomes
  permanent. SLSA build provenance is attested through Sigstore keyless signing on the release
  workflow's OIDC identity, which answers what a GPG signature does not: which workflow, at which
  commit, produced the file. **No release has been published through it** — the secrets are not set,
  and the first one is manual by design.
- **A release-readiness gate**, `tools/release-readiness/release-readiness.sh`, asserting that every
  coordinate has a pom, jar, sources jar, javadoc jar and SBOM and that each verifies against the
  signing key. It found two real defects on its first run, both of which would have failed the
  upload rather than the build — see below.
- **A digest assertion tying the uploaded artifacts to the gated ones.** Maven re-runs the lifecycle
  up to `deploy` and central-publishing stages its bundle during that phase, so there is no way to
  upload previously built artifacts — the release workflow necessarily builds twice, and without
  this the gate and the provenance attestation would describe a different build than the one Central
  receives. The second build now runs `clean` and every jar, pom and SBOM is asserted byte-identical
  to the gated set.

### Fixed

- **The release build produced no SBOMs at all, and the SBOM gate could not see it.**
  `cyclonedx-maven-plugin`'s `skipNotDeployed` defaults to `true`, and
  `central-publishing-maven-plugin` sets `maven.deploy.skip` because `<extensions>true</extensions>`
  makes it replace the deploy step. So `mvn -P release verify` emitted eleven signed artifacts and
  zero SBOMs, while the CI SBOM gate — which runs the ordinary build, where nothing skips deploy —
  stayed green. Every Central release would have shipped SBOM-less with nothing reporting it.
  `skipNotDeployed` is now `false`, and the release-readiness gate checks the SBOM alongside the
  files Central itself requires.
- **The shaded CLI jar was not reproducible across a second build over a dirty `target/`.** Two
  clean `-P release` builds are byte-identical across all 69 files except the `.asc` signatures,
  which carry a creation timestamp by design. A second build without `clean` re-shades an
  already-shaded jar, and `exeris-kernel-diagnostics-cli` came out different — caught by the digest
  assertion on its first run, which is what that assertion is for.

### Changed

- **The kernel is now Apache License 2.0, unmodified.** The Commons Clause condition is gone,
  so the open kernel is open source by the OSI definition for the first time — the previous
  terms withheld the right to sell the software as a competing product, which is a condition
  Apache-2.0 does not carry and which corporate licence scanners correctly flagged as
  non-permissive. Every source file now carries `SPDX-License-Identifier: Apache-2.0` (1 285
  files) in place of a six-line prose header, and `LICENSING.md` maps the open-core boundary
  for a legal review while `TRADEMARK.md` states what Apache-2.0 §6 explicitly does not grant:
  the name.
- **The Apache 2.0 text itself was wrong, and that is the larger half of this change.** What
  shipped through v0.11.0 as "Apache License Version 2.0" was an abridged paraphrase, not the
  licence. It dropped the definition of "submitted" and the "Not a Contribution" carve-out from
  §1, two sentences from §4(d) including "the contents of the NOTICE file … do not modify the
  License", and the whole "Notwithstanding the above" sentence from §5 — the clause that lets a
  separate contributor agreement coexist with the inbound-equals-outbound default. `LICENSE`
  now matches the canonical text byte for byte, verified against four independent Apache-2.0
  copies rather than against a transcription. The five files that carried it (root plus the
  four module copies) are identical again.
- **The licence header check now covers the module that ships the header.**
  `exeris-kernel-build-config` is parented to the root POM while the check is declared in
  `exeris-kernel-parent`, so its own four sources sat outside the gate — and kept the old
  header through a reformat that rewrote 1 275 files. `tools/jfr-reporter` was outside it too
  and carried no header at all. Both now declare the check themselves, reading the one header
  file rather than a second copy.
- **Two published coordinates declared no licence at all.** `<licenses>` lived in
  `exeris-kernel-parent`, but `exeris-kernel-bom` and `exeris-kernel-build-config` parent to the
  root POM — so their effective POMs carried none, while every other module inherited one
  (`help:effective-pom` resolved 1 for spi, 0 for both of those). The block moves to the root,
  where all ten coordinates inherit it. This is also what Maven Central validates: per artifact,
  not per reactor.

### Added
- **`FlowDefinitionBuilder.version(int)`** (ADR-064 amendment). ADR-064 made `(name, version)` the
  plan's identity and called the version "explicit, application-declared" — but the builder, the only
  supported way to assemble a definition and the one every generated saga uses, had no way to set it.
  Every definition built through the fluent API was version 1. The workaround — build unversioned,
  rebuild the record by hand through the five-argument `FlowDefinition` constructor — worked only by
  side effect, because a definition's transitions are recorded when `build()` runs and read back at
  compile: a hand-built record for a name never built through a builder compiled into a plan with
  steps and **no declared edges**, silently — which is not a stalled saga but a linearised one, since
  a step with no outgoing transition falls back to `index + 1`. A definition whose edges are already
  sequential is unaffected; one that declares a skip or a branch runs a path it never declared. The new method is `default` and throws
  (out-of-tree-implementation compatibility, same constraint as `FlowExecutionPlan.definitionVersion()`);
  unlike that one it refuses rather than returning a default, because silently ignoring a requested
  version would build a v1 definition claiming to be v3. `AbstractFlowDefinitionVersioningTck` now
  assembles every plan through the builder and pins the builder → definition → plan carry.
- **The two PostgreSQL session keys the RLS contract rests on are constants**
  (`ConnectionInterceptor.SESSION_KEY_TENANT_ID`, `SESSION_KEY_SHARED_SCOPE`). The name is a contract
  between code the kernel ships and SQL it does not — the SPI itself says it cannot introspect a
  deployment's policy — so both sides spelled the string by transcription with no compiler across the
  gap. When they disagree the failure is the worst available: zero rows read, every write refused,
  nothing pointing at the five characters responsible. A generator or migration tool can now reference
  them; `RlsConnectionInterceptor` builds its statement from them.
- **Every published coordinate carries a CycloneDX SBOM, and builds are reproducible.** The SBOM is
  attached under classifier `cyclonedx`, so `mvn deploy` publishes it beside the jar with no
  workflow change; the invariant is exceptionless, and the pom-packaged coordinates carry an SBOM
  with an empty component list rather than an exemption. Reproducibility is the half that had to
  come first: an SBOM describing an artifact nobody else can rebuild identically documents a jar
  instead of attesting to one. `project.build.outputTimestamp` alone would not have done it —
  `maven-jar-plugin` carried no version anywhere in the reactor and resolved through Maven's
  super-POM to 3.1.2, which predates reproducible archive support, so the pins are what make the
  property hold rather than hygiene standing next to it. Measured, not assumed: on the previous
  commit two consecutive builds differed in all 9 jars; they are now byte-identical, as are the 11
  SBOMs. A new `Supply-Chain Gate` runs `artifact:check-buildplan` and `tools/sbom-gate` on every
  pull request. Artifact signing and provenance attestation are the next slice and are **not** in
  this one — an SBOM establishes what an artifact contains, not who built it.

### Fixed
- **A malformed HTTP request body is answered `400` again, not `500`** (ADR-036 amendment). Since
  ADR-036 landed, every request body that failed to parse reached the caller as a server error: the
  decoder contract asked drivers to wrap binding exceptions in a `java.*` `RuntimeException` and named
  `IllegalStateException`, which is also what a *missing* decoder raises — so the status mapping the
  same ADR places on the handler ("bad bytes ⇒ 400, no codec ⇒ 5xx") had one type for two meanings and
  could not be performed. A body the decoder cannot bind now surfaces as
  `spi.exceptions.http.RequestBodyDecodeException` (`EX-HTTP-4013`; `rawArgs` carry the target type
  name and body size, never body content); a missing or unresolvable decoder stays
  `IllegalStateException`. The TCK asserts the classification rather than the type family, and the
  wrapping rule now reads `java.*` **or** SPI-owned — driver opacity never required the former.
  Generated handlers need no change: their existing catch order already maps everything that is not an
  `IllegalStateException` to `400`.
- **The RLS policy the kernel publishes now matches the one it tests.** The conforming-policy example
  in `RlsConnectionInterceptor`'s Javadoc — the thing a deployment copies into its own migrations —
  showed `CREATE POLICY` and nothing else, while all three integration tests holding this contract
  issue `ENABLE` **and** `FORCE ROW LEVEL SECURITY` and connect as a non-owner role. PostgreSQL exempts
  a table's owner from its own policies unless the table is forced, so an application connecting as the
  role that owns its tables — the default in every quick-start — got a policy that is enabled, listed in
  `pg_policies`, and never applied: no error, other tenants' rows in every read. The example also
  compared `tenant_id` to `current_setting(...)` without stating that it assumes a `TEXT` column; a
  deployment casting to `uuid` needs the empty-string guard on the tenant arm too, since the interceptor
  publishes the key unconditionally. Both are now stated. `docs/subsystems/persistence.md` carries the
  enforcement requirement.
- **Two versions of one flow definition no longer consume each other's declared edges.** The handover
  from `FlowDefinitionBuilder.build()` to `compile()` was keyed by definition *name* while the plan
  catalog is keyed by `(name, version)`, so building two versions before compiling either — the shape
  ADR-064 coexistence asks for, and one only reachable once the builder could express a version —
  left the second plan with no declared edges. Not a stalled saga: a step with no outgoing transition
  falls back to `index + 1`, so a sequential definition is unaffected and one declaring a skip or a
  branch silently runs a path it never declared. Keyed by `(name, version)` now, pinned by a TCK case
  whose declared edge skips a step, because a sequential one cannot observe the loss.

### Fixed

- **`transport.idleTimeoutMillis` reclaims idle connections, which it had never done.** The key was
  read by both config resolvers, validated against `>= 0`, carried into `HttpConfig`, copied into
  `TransportConfig` and printed by `toString()` — and compared to nothing. No code outside
  construction read `TransportConfig.idleTimeoutMillis()`, so no connection was ever closed for
  idleness at any setting, while `HttpConfig`'s javadoc documented the semantics of the limit in
  detail (*"0 = no timeout"*). A carried knob is worse than a missing one: the operator sets it,
  sees it echoed back, and diagnoses the resulting connection leak against `maxConnections`, which
  is enforced.

  `NativeTcpIdleReaper` now sweeps each reactor's own selector keys after dispatch — one instance
  per reactor, no timer thread, no scheduled task, no shared state — closing streams whose last
  read or queued write is older than the configured span. The sweep is gated to `idleTimeout / 4`
  clamped to [250 ms, 5 s], the same cadence shape `CommunityTenantPoolRegistry` uses and for the
  same reason: a reactor returns from `select` thousands of times a second under load, and an
  ungated O(keys) walk would put a scan of every connection on the hot path to enforce a limit
  measured in seconds.

  **What counts as activity is asymmetric between the directions, deliberately.** On ingress only
  an attempted `read()` counts, never bytes merely arriving — which is what makes the same stamp
  bound a slow-loris hold, since dribbling a byte a second is precisely what defeats a timeout that
  trusts arrival. On egress both the attempted write and bytes actually leaving the socket count,
  so a large response draining to a slow client keeps its own connection alive instead of being cut
  off mid-transfer. The first cut of this had the egress half wrong in a way worth recording,
  because it is this entry's own subject one layer down: `write()` reaches `queueWrite` **only on
  the TLS branch**, so on a plaintext stream — `CommunityHttpExchange`'s path, and the default one —
  answering a request moved bytes without counting as activity, and idle reclamation silently
  became a property of whether TLS was configured. Found in review of the PR that fixes it.

  Teardown reuses `closeKeyStream` and is abortive, for the reason that method's contract already
  states: a graceful close waits on queued egress, and a peer quiet enough to be reclaimed may
  never drain it.

  `0` still means no timeout (ADR-071's capacity/timeout class), and negatives are still refused by
  `HttpConfig`. New JFR event `eu.exeris.kernel.transport.CommunityConnectionIdleTimeout` carries
  the observed idle span *and* the configured limit, because the ratio is what tells an operator
  whether a fleet is being trimmed on a threshold or is reclaiming dead peers.

  Coverage: `NativeTcpIdleTimeoutTest` — reclamation with the event asserted, `0` reclaiming
  nothing, **a connection reading every 166 ms under a 500 ms timeout surviving**, and **a
  connection the server only writes to surviving**. The last two are what make the first two mean
  anything: a carrier reclaiming every connection on a timer passes reclamation-and-disabled
  identically, and the read-driven case alone leaves the entire egress half of the contract
  unexercised by data movement — which is exactly how the plaintext `write()` gap survived the
  first cut of this change.

### Fixed — verification

- **Four carrier-level TLS tests had never run, anywhere, and reported success by skipping.**
  `NativeTcpClientServerE2e{,MultiReactor2,MultiReactor4}IntegrationTest` read their server
  certificate from `../native-libs/certs/server.{crt,key}` behind an `assumeTrue`. That directory is
  **in no commit, no `.gitignore`, no script, no document and no workflow** — it was one developer's
  local path that never entered the repository, so the assumption never held for anyone. The classes
  carry no `@Tag`, so they run in the default `mvn clean install`: every build executed them, every
  build skipped them, and every build reported green. A skip is the one outcome that reads like a
  pass in a summary line.

  The material is now generated per run by `TlsTestCertificate` (BouncyCastle `bcpkix-jdk18on`,
  **test scope only**, pinned to the `bcprov` version already managed by the BOM) into a JUnit
  `@TempDir`. Generating beats committing on two counts: a checked-in `PRIVATE KEY` block trips
  secret scanners for no benefit, and a checked-in certificate expires — turning a passing suite
  into a dated time bomb. The seven tests in those three classes now run with **zero skips**.

- **The established-callback one-shot is guarded for the first time**
  (`NativeTcpTlsEstablishedOnceIntegrationTest`). `NativeTcpStream.fireEstablishedOnce()` is
  CAS-guarded, and the guard was untested because of a path asymmetry: on plaintext the method is
  reached from `markRegistrationReady()`, once per connection, so the CAS is unreachable a second
  time; on TLS it is reached from `readTlsIngressFromFd()`, which the reactor calls per drained
  record. `NativeTcpCarrierIngressIntegrationTest` asserts "exactly once" but runs plaintext, so
  **deleting the CAS leaves that entire class green** — the assertion could not fail. The new test
  drives spaced TLS records and reddens under the same mutation with `expected: 1 but was: 3`,
  which is one connection announcing itself three times to a `ConnectionHandler`.
### Changed

- **Two operational knobs stop being reachable only by `-D`, and two are refused with a reason**
  (T1-4, ADR-071). `transport.socket.backend` and `memory.jfr.sampleEvery` now resolve through
  `ConfigProvider` first, falling back to the system properties that were the published surface —
  `-Dexeris.community.transport.socket.backend` (with its two env aliases) and
  `-Dexeris.community.memory.jfr.sampleEvery` — so nothing that worked stops working. What changes
  is that the keys are reachable from a config file and the environment at all, and that they
  appear in `config.md`, which had never listed either. Both objects are built inside the boot
  scope, so `CURRENT_CONFIG` is bound where they read it; a driver constructed outside a boot
  falls through to the property exactly as before.

  **`transport.maxTlsRecordsPerRead` and `transport.queueBackpressureEnabled` are not promoted, and
  the reason is lifecycle rather than taste.** They are `static final` fields on `NativeTcpCarrier`
  and `NativeTcpStream`, resolved when the class loads — before any `ConfigProvider` exists, and
  once per JVM for whatever touches the class first. Reading the provider at class initialisation
  would not fix that; it would freeze whatever happened to be bound at that moment, which is worse
  than an honest `-D` because it looks configurable and is not. Doing it properly means moving them
  to instance state on the ingress path, which is a hot-path change owing a measurement. They join
  `http.stream.creditWindowBytes` and `transport.acceptedSendBufferBytes` in the documented
  direct-`-D` category instead, where their siblings already were.

  Recorded while cataloguing them: with `queueBackpressureEnabled` at its default `false` the TLS
  ingress queue is **count-unbounded**, not merely large. That is defensible rather than a defect —
  every entry is an off-heap loan the watermark arbiter accounts for, so PAQS still sheds under
  memory pressure — but the default deserves to be stated rather than discovered.

  Coverage: `CommunityMemoryJfrSamplingConfigTest` (provider wins over `-D`, absent key falls
  through to `-D`, neither set yields the default, and no provider bound still resolves `-D`) and
  three cases in `NativeTcpCarrierBackendSelectionTest`. Both promotions are mutation-checked: with
  the provider read disabled, exactly the provider-dependent cases redden and the fallback cases
  stay green.
### Added

- **The SQL translation cache gets a bound an operator can raise, and the other three constants get
  reasons** (T1-4 close). `persistence.sqlTranslationCacheMaxEntries` replaces a private `1024` in
  `JdbcPersistenceConnection`. The limit matters more than its size suggests, because **the cache
  never evicts**: past the bound an application retains the earliest statements it happened to see
  rather than the hottest, and re-translates everything else on every call. `0` disables caching —
  coherent for a workload with unbounded statement variety — and a negative value is refused rather
  than replaced by the default, which would leave a misconfigured deployment believing it had set
  something.

- **`eu.exeris.kernel.flow.ProgressDisabled`** — `FlowProgressPublisher` probes a bounded window of
  hash-derived event ordinals and, when every candidate collides, disables `FlowProgress`
  publication for the life of the process. Nothing recorded that: `publishProgress` afterwards
  returns on a cached sentinel, so a subscriber never receives anything, which is indistinguishable
  from a system in which no flow ever terminated. Emitted once, at the transition, not per call.

### Decided

- **Three of the four catalogued "hardcoded limits" did not become keys, and the reasons differ.**
  `DEFAULT_NETWORK_OFF_HEAP_THRESHOLD` needs no key because one exists —
  `MemoryProviderConfig.networkOffHeapThreshold` is an SPI record component that the Community
  allocator *refuses* any non-default value for, explicitly, and reads nowhere at runtime; a new key
  would publish a setting the driver declines. `FLOW_PROGRESS_ORDINAL_PROBE_LIMIT` bounds a
  collision probe an operator has no basis for sizing — its defect was silence, now fixed above.
  `MAX_RECLAIM_CADENCE_MS` clamps a *derived* value (`tenantIdleTtl / 4`) whose input is already
  configurable; a knob on the output would let the two disagree. With `PaqsScheduler.SPIN_THRESHOLD`
  from #372, that is **three of twelve catalogued items that were not what the catalogue said** —
  recorded because the pattern matters more than any one of them.

### Security

- **The four dependencies carrying published advisories are bumped, and one of them was not
  four packages.** `jackson.version` 3.1.1 → 3.2.3 (3.2.3 also closes GHSA-wv8q-qhhj-9h54 and
  GHSA-cxp5-3px4-pw24, two high advisories against `jackson-databind` ≤ 3.2.2),
  `postgresql.version` 42.7.11 → 42.7.13, and `lz4.version` 1.10.2 → 1.12.0 in
  `exeris-kernel-bom`, which is what fixes them for every
  distributed coordinate; `tools/jfr-reporter` moves 2.18.7 → 2.22.3 on its own pinned Jackson 2,
  where 2.22.3 closes the same two advisories for `com.fasterxml.jackson.core:jackson-databind`
  ≤ 2.22.2.
  The lz4 pin is not decorative — `at.yawk.lz4:lz4-java` reaches the tree only as a runtime
  transitive of `kafka-clients`, and it is this BOM entry that fixed it at the vulnerable version.

  **The alert count describes `main`, not this line.** Dependabot scans the default branch, which
  still carries 0.11.0, so seven of the alerts it reports are against a
  `exeris-kernel-diagnostics-cli` that no longer exists as described: the CLI's Jackson 2 was
  removed on this branch when the module moved to the kernel's Jackson 3. Those seven close on
  release integration, with no bump owed. What was actually open here is the BOM and the reporter.

- **Every other BOM-managed dependency is on its latest release within its major version.**
  Agrona 2.6.1, JCTools 4.0.7, Bouncy Castle 1.86, HikariCP 7.1.0, Jedis 7.5.3, Commons Pool
  2.13.1, the Neo4j driver 6.3.0, `kafka-clients` 4.3.1, SLF4J 2.0.20, Logback 1.6.4, Nimbus JOSE
  JWT 10.10; for tests, JUnit 6.1.3 (a release where the BOM named the 6.1.0-M1 milestone), Mockito
  5.24.0 and ArchUnit 1.5.1; Flyway 11.20.3, the latest 11.x. Two major versions are not taken:
  Flyway 13 (no module uses Flyway) and Testcontainers 2 (it renames the modules the Kafka and
  PostgreSQL integration tests depend on). AssertJ stays on 4.0.0-M1: it is the only 4.x
  published, and moving to 3.27.7 is a major-version step down. The PostgreSQL driver, Java UUID
  Generator, Janino, JMH and Testcontainers 1.21.4 are already the latest in their line.

- **Versions pinned outside the BOM, and the build plugins other than Surefire and Failsafe, are on
  their latest release within their major.** Test dependencies pinned in a module: H2 2.3.232 →
  2.5.252 (Community) and, in `tools/jfr-reporter`, JUnit 6.0.3 → 6.1.3. Plugins: compiler 3.16.0,
  Javadoc 3.12.0, JAR 3.5.1, Source 3.4.0, Resources 3.5.0, Install and Deploy 3.2.0, Shade 3.6.2,
  `license-maven-plugin` 4.6, `exec-maven-plugin` 3.6.4, CycloneDX 2.9.3, JaCoCo 0.8.15 and the
  Sonar scanner 5.8.0.7211; the lint engines PMD 7.28.0 and Checkstyle 13.11.0. The Checkstyle, PMD,
  GPG and Central publishing Maven plugins were already the latest. No plugin moves to a new major,
  and the 4.0.0 betas of the Apache plugins are not taken. Surefire and Failsafe stay on 3.2.5
  (3.5.6 in `tools/jfr-reporter`): under 3.6.0 the Community `default-test` execution selects 2293
  tests where 3.2.5 selects 2155, including classes tagged `default-trust`, `openssl-matrix` and the
  stream loopback suite that `excludedGroups` keeps out of it, so the move changes what each gate
  runs.

- **`tools/jfr-reporter` stays on Jackson 2, deliberately.** The case for finishing the migration
  was that the distribution should not carry two Jackson generations — and it no longer does: the
  reporter has its own POM, inherits neither the parent nor the BOM, is outside the reactor, and is
  never deployed. It is built and executed only by the JFR job in CI. Rewriting a report writer
  whose output feeds that job, to remove a dependency no consumer resolves, buys nothing a version
  bump does not. Verified by running the shaded jar against a real recording rather than by
  building it: 180 allocation events through the streaming generator, all five JSON artefacts
  written, exit 0 — the check the CLI regression taught, where a jar that assembled was executed
  nowhere.

### Fixed

- **One HTTP/1.1 parse exception, and it will not guess whose fault a framing violation is** —
  `Http1ParseException` takes a `FaultOrigin` in every constructor and offers none without one. It
  had two that defaulted to `SYSTEM`, and a nested `Http1RequestParser.Http1ParseException`
  subclass that existed to pin `CALLER` on the inbound path, which meant two types with one simple
  name in one package: inside the parser it resolved inward to the subclass, everywhere else
  outward to the base, so identical source text classified a failure oppositely depending on where
  it was written. Neither the defaults nor the subclass had a production caller that needed them —
  every outbound site already passed `SYSTEM` explicitly. The classification moved from the type to
  the call, where the compiler requires it, and every inbound case now reads the origin back.

### Documentation

- **Published Javadoc states contracts instead of reporting implementations** — `spi`, `tck`, `core`,
  `community`, `community-testkit`, `community-kafka` and `diagnostics-cli` brought to 0 doclint
  errors and 0 warnings. `spi` and `tck` are held there by a `javadoc-gate` profile under
  `failOnWarnings`; the other five carry no such profile and are measured, not gated. All 374
  `javap` dumps byte-identical, so the published API did not move. (#456, #464, #465, #469)
- **`spi-contract-blindness-check.sh`** — fails a build when an SPI sentence states what one binding
  happens to do instead of what the contract requires.
- **Prose audited against the code rather than proofread** — 156 corrections across 24 living
  documents, then every surviving sentence put to an adversary reading the source. `last-verified`
  on a page means a human checked it. (#474)
- **`docs/subsystems/` covers websocket and diagnostics** — the two subsystems that shipped without
  a page. (#481, closes #477)
- **The documentation standards run on every pull request** — five reusable workflows from
  `exeris-systems/.github`: frontmatter and registry, commit format, pull-request body, the ADR-085
  §J.33 documentation review, and the §F.21 Javadoc gate. At the release, the `development/0.12.0`
  ruleset requires `docs / docs-lint`, `javadoc / javadoc-gate` and `docs-review / publish /
  verdict`, and `main`'s requires the verdict; commit format and pull-request body are required on no
  branch. (#452)
- **The agent layer is vendor-neutral, with an L0 runtime layer beneath it** — role profiles at
  `.agents/agents/<name>/AGENT.md` declaring capabilities rather than one runtime's tool names,
  three decision schemas, nineteen behaviour tests, four nested `AGENTS.md`, and four L0 hooks that
  divide the work: one denies an action no policy permits, one blocks a session from reporting
  itself finished while an owed check has not run, and two record the state it reads. The shared
  half is imported from `exeris-agents` 2.1.0, pinned, vendored and digest-verified; this repository
  no longer carries a renderer of its own. That bundle's base schemas close nothing on their own, so
  each composed schema here carries its own closers — one per object rather than one per file,
  because the keyword stops at the object it sits in and a root closer leaves every array item
  taking any property. (#449, #478)
- **One review, one verdict, one publisher** — this repository no longer runs a review workflow of
  its own (ADR-087 §A.3: the reviewer may not publish). Its review rules reach the organisation's
  shared routine as `docs/repo-review-rules.md`, applied after that routine's own steps and under
  its severity tags and verdict schema, and its mechanical gates reach the reviewer as output CI
  produced — the runner's harness denies a shell, so a routine that asks the model to run a script
  gets a review reporting its own checks as `not-run`. The verdict is posted under the
  organisation's identity and validated against the shared base, and `docs-review / publish /
  verdict` is red when it is BLOCKED, absent, or rests on a mandatory gate that did not run. It is a
  required context on `main` and on `development/0.12.0`.
- **The diagnostics NDJSON session is driven with a malformed line mid-session** — through `serve()`
  for the first time, from the CLI documentation pass. (#479)

Measurements, method and what is explicitly not done are in
[`docs/release/v0.12.0-release-notes.md`](docs/release/v0.12.0-release-notes.md); this file does not
restate them.

## [0.11.0] — 2026-08-11

### Added
- **The distributed artifact no longer requires `--enable-preview`, and baselines on JDK 25 LTS**
  (ADR-066). `--enable-preview` is a whole-compilation and whole-JVM flag whose bytecode is stamped
  and major-pinned, so a published artifact carrying it forces every consumer's entire build under the
  same flag and the same exact JDK. As of 0.11.0: 2 286 classes of ours across the eight published modules, class-file major 69, zero preview-stamped — and 15 185 classes scanned in total, because the gate checks the dependencies the diagnostics CLI shades in as well: a vendored stamped class breaks a consumer exactly as one of ours would. Enforced by a CI gate that reads the published
  JARS rather than the sources, scoped to the reactor's declared modules so a partial build fails
  instead of passing on whatever is on disk (`tools/preview-bytecode-scan/`). The JDK baseline moves 26 → 25, which is a widening for
  consumers. A second artifact, `0.11.0-preview`, carries `StructuredTaskScope` on the newest JDK for
  JVM-controlled deployments.
- **Flow resume binds to identity, not position** — `FlowSnapshot` gains three components across v0.11:
  `currentStepName` (ADR-062), `definitionVersion` (ADR-064) and `compensationStepNames` (ADR-064
  amendment A5). Each replaces an inference the runtime used to make from a bare index: which step a
  saga parked at, which definition version it parked under, and which steps its compensation stack
  would roll back. All three fail closed on resume when absent or contradicted, and the 0.10.0
  constructor descriptor is retained as an overload so code compiled against it still builds. A
  parallel `FlowMigrationState` component makes a migration transform declare — and the runtime
  validate — the identities behind any stack it renumbers. Durable stores gain `step_name`,
  `definition_version` and `compensation_step_names` columns (`V0.11.0`–`V0.11.2`).
- **SPI compatibility gate** — `tools/spi-api-diff/` compiles `exeris-kernel-spi` at any two revisions
  straight from git (the module depends only on `java.*`/`jdk.*`, so every revision in history builds
  with nothing but a JDK) and diffs them with japicmp, classifying each finding by the maturity label
  declared in `docs/stability-matrix.md`. An incompatible change to a surface declared `stable` fails
  CI (`spi-compatibility-gate` job); `preview`/`experimental` changes are reported, not gated. The
  gate asks that in **both** senses — binary and source — because they disagree on the change a
  stability promise most needs to catch: adding an abstract method to an interface is binary
  compatible (an existing implementor's class file still links, then fails at invoke time with
  `AbstractMethodError`), so a binary-only check speaks to callers and says nothing to implementors.
  `FlowExecutionPlan.definitionVersion()` landed abstract on a `stable` surface during this milestone
  and the binary-only gate reported it green.
  A second check fails the build when any SPI class resolves to no maturity label — which is how
  `spi.scheduling` and `spi.storage.blob` were found missing from the matrix, and then 25
  unclassified `eu.exeris.kernel.spi.http` classes (including the `HttpRequest` / `HttpResponse` /
  `HttpStatus` carriers the `stable` engine contracts are written in terms of) once the check was
  tightened from package to class granularity (ADR-065).
- **Generated compatibility record** — `docs/release/spi-api-history.md`: one row per release
  transition from 0.5.0 to 0.10.2, produced by the gate rather than by review. No `stable` surface has
  taken a binary-incompatible change since the stability matrix was first published in v0.9.0.
- **Upgrade guide 0.5.x → 0.10.x** — `docs/release/upgrade-0.5-to-0.10.md`, covering the three
  breaking transitions in that range and what to write instead.
- **Reconstructed v0.6.0 release notes** — `docs/release/v0.6.0-release-notes.md`. v0.6.0 shipped
  without notes and predates this changelog, while carrying the only pre-declaration removal of
  `stable`-surface SPI types; the record is now closed.

### Fixed

Found by a pre-release review of the cut itself. Grouped because they share one shape: in most
cases the code was right and the thing that should have caught it could not see it.

- **Two off-heap refcount leaks in the in-memory event bus.** A `Throwable` escaping a handler left
  every unreached wrapper open in `publishAndAwait`, and the identical defect sat five lines away in
  `publish`, where a failing `retain()` or a thread that cannot start stranded every ref taken so far.
- **A settled job kept the application's body and the submitter's identity**, once per job the
  scheduler had ever run, for the scheduler's whole life. A *repeating* job refused for having no
  captured context also never retired — and since the context is captured once at submission, it was
  re-refused on every interval forever.
- **A failed standalone write poisoned its pooled connection.** With the pool's `autoCommit=false`
  baseline every statement opens a real transaction; there was no rollback counterpart on the failure
  path, so the connection returned to the pool inside an aborted transaction and the next request to
  receive it died on its first statement. An RLS `WITH CHECK` rejection — the security control working
  as designed — reached this the ordinary way.
- **Streaming routes were not authorized.** The stream branch returned before the request dispatcher
  was reached, so a bound route policy and the security interceptor were both skipped and an SSE
  handler ran with no principal bound. See the security section below.
- **The blob store's private files were reachable as objects**, because staging and sidecar files were
  named by appending a suffix to the object's own path — endings a tenant may legitimately use.
- **A migrated saga's first checkpoint lost the optimistic-lock race**, arriving one version behind
  the row the migration had just written.
- **Four drain defects**, from an engine that could not be stopped to a request dropped in silence.
- **Signed-URL validity below one second** was rejected by one driver and silently mishandled by
  another; the floor now lives in the SPI and is anchored in the TCK.

### Fixed — verification

The review's recurring finding was not in the code:

- **The preview-bytecode gate could report success on work it had not done.** It scanned a directory
  glob, and `exeris-kernel-tck` has no `src/main` at all — so 55 of its classes shipped
  preview-stamped for the whole milestone that advertised the opposite, invisible by construction. It
  now reads the published jars, scoped to the reactor's declared modules.
- **The flow-versioning TCK covered migration exhaustively while every case passed against a real
  bug**, because `FlowSnapshot` lets an in-memory store ignore `schemaVersion` and every binding's
  store does. A version-enforcing store now ships in the TCK so bindings inherit the instrument.
- **The security-interceptor TCK's propagation cases asserted a property of `ScopedValue`, not of the
  kernel** — a `ThreadLocal`-based implementation would have certified green. They now assert what
  separates the two: the binding is gone once the request is.

### Changed
- **Stability matrix** — added the missing `…spi.scheduling` and `…spi.storage.blob` rows (both
  `preview`, since 0.11.0, ADR-057 / ADR-056); the `…spi.http` per-surface breakdown is now
  **exhaustive** (every class in the package appears in exactly one row), which added rows for two
  surfaces it had never described — client retry (ADR-045) and route authorization (ADR-061); and
  the pre-1.0 framing now distinguishes "no consumer under a support contract" from "no consumers",
  and points at the generated record.

- **`EventBus.publishAndAwait` runs handlers on the calling thread**, in subscription order (ADR-066).
  Handler durations now sum rather than overlap, and a slow handler delays its successors; `publish`
  is unchanged. This is what preserves the path's `ScopedValue` contract without a preview API — a
  handler observes every value the publisher bound, including ones the kernel cannot name, which no
  fork-based GA mechanism can deliver.
- **Subsystem start runs on the booting thread** in dependency-safe rounds, so a phase takes the sum
  of its subsystems' start times rather than the longest — once per JVM, and `FOUNDATION` was already
  sequential. Forking with a rebuilt kernel carrier was implemented and booted the HTTP subsystem with
  no handler bound, because `HTTP_SERVER_HANDLER` is bound by the application around `boot()`.
- **A failed subsystem in a parallel phase now throws `BootstrapException`** instead of escaping as
  the unchecked preview type `StructuredTaskScope.FailedException` — which had also made the
  orchestrator's own failure-collection path unreachable. Callers catching that preview type should
  remove it.

## [0.10.2] — 2026-07-19

Patch release. Community-internal allocation discipline on the JSON-encode and memory-allocator hot paths; additive, SPI-unchanged, default byte-identical. Detail + notes: [`docs/release/v0.10.2-release-notes.md`](docs/release/v0.10.2-release-notes.md).

### Changed
- **Zero-copy JSON body encoding** — `JsonBodyEncoder` (#241) and `CommunityJsonRequestBodyEncoder` (#242) stream Jackson straight into the loaned off-heap buffer via `SegmentSink`, dropping the per-request heap `byte[]` + `MemorySegment.copy` (~11432 → ~1192 B/op/encode; byte-identical output, no SPI change).
- **Allocator release accounting** — `CommunityMemoryAllocator` folds per-buffer release bookkeeping into `CommunityLoanedBuffer.onRelease()` via a shared `CommunityReleaseAccounting`, dropping the per-buffer close-action object (−80 B/op per allocation, system-wide; `stats()`/JFR identical) (#244).

### Added
- **JSON-encode JMH benchmark** — `JsonBodyEncoderBenchmark` (streaming vs materialize-and-copy), plus a documented negative result that Jackson `ObjectWriter` reuse is allocation-neutral (#243).

## [0.10.1] — 2026-07-19

Patch release. Community-internal, additive, default byte-identical (no SPI change). Detail + notes: [`docs/release/v0.10.1-release-notes.md`](docs/release/v0.10.1-release-notes.md) (ADR-052).

### Added
- **Configurable Community JSON mapper** — `eu.exeris.kernel.community.json` `JsonMapperCustomizer` (ServiceLoader) + per-quadrant `JsonMapperScope`; `CommunityHttpProvider` / `CommunityEventProvider` source each codec's Jackson `ObjectMapper` through the seam instead of a hardcoded `new ObjectMapper()`, so an application can (e.g.) register Blackbird for `invokedynamic` accessors on the response-encode hot path. With no customizer registered every mapper is byte-for-byte the prior default; Jackson stays a Community driver detail (The Wall holds). Note: "byte-identical" is about serialized output — each HTTP quadrant now builds its own mapper instead of one shared instance, so per-mapper serializer caches are no longer shared across quadrants (bootstrap/JVM-warmup only) (ADR-052).

## [0.10.0] — 2026-07-02

Minor release. SPI-additive (pre-1.0; no external consumers). The **Events** subsystem gains its ordering/OCC and codec fundament; **Security** gains a dedicated identity SPI; **HTTP** gains streaming, retry, and boot-path routing. Detail + merge gates: [`docs/release/v0.10.0-release-notes.md`](docs/release/v0.10.0-release-notes.md).

### Added
- **IdentityProvider SPI + Community OIDC driver** — `eu.exeris.kernel.spi.security` identity dispatcher; OIDC+JWKS first driver; Keycloak IT (ADR-040, #218).
- **HTTP server-push / SSE streaming** — `HttpStreamExchange` SPI + Core SSE framing + Community binding, respond-once invariant preserved (ADR-043, #214).
- **HTTP client retry** — `HttpRetryPolicy` SPI + `KernelWebClient` retry loop + Community default (ADR-045, #220).
- **Event-Payload Codec SPI** — `EventPayloadCodec` + registry + Community JSON driver + TCK; bootstrap binding + encode-failure JFR (ADR-046, #222/#223).
- **Events log-ordering & OCC boundary** — `EventStreamAppender` append-with-expected-version + per-`StreamId` total ordering SPI; Community JDBC/Postgres **and** Kafka bindings (≥2-binding gate closed) (ADR-049, #225–#228).
- **Binding-agnostic `topic`** — optional `EventTypeSpec.topic` (per-type) + `hasTopic()` + 3-arg factories; Kafka honours the override on publish and subscribe (ADR-050, #229).
- **HTTP generated-app boot-path** — `{id}` path-parameter routing + request-decoder request-scope (W7, #224).

### Changed
- **Open-core provider priority aligned** — Community=`0` / Enterprise=`100`; stale `100/200` text swept (#217).

### Fixed
- **Saga version-blind resume** — fail-closed `SCHEMA_MISMATCH` on a version-blind saga resume rather than silent divergence (#215).

### Direction (RFC / decision — implementation in later versions)
- **Shared-scope isolation tier** — `RFC-2026-07-02` (**ACCEPTED**): the shared-world tier is an *orthogonal row-visibility dimension* (`sharedScopeKey`/`SHARED_WORLD`), not a fourth `IsolationStrategy`; kernel-neutral name (game-domain "Universe" stays SDK-side). SPI carrier + RLS mode land later as an ADR-012 amendment.
- **WebClient service addressing** — `RFC-2026-06-29` relocated to the kernel repo (owning-repo-holds-the-SPI-RFC convention, #230).

## [0.9.0] — 2026-06-18

Minor release. SPI-backwards-compatible apart from one pre-1.0 diagnostics trim (no external consumers). Detail + migration notes: [`docs/release/v0.9.0-release-notes.md`](docs/release/v0.9.0-release-notes.md).

### Added
- **Diagnostics SPI + CLI** — `eu.exeris.kernel.spi.diagnostics.*` (first explicitly-**stable** new surface) + `exeris-kernel-diagnostics-cli` artifact (ADR-033).
- **`@Immutable`** config-key sealing — `spi.config.Immutable` + `ConfigProvider.guardImmutable` (preview); compile-time + watcher-refusal enforcement.
- **`TransportStream.reset(long)`** — Wall-safe `default` (graceful); Community abortive (RST) override.
- **`DEGRADED`** reversible subsystem-health state + Community health watcher (Core-internal — no SPI change) → readiness drains, liveness holds.
- Tracked docs: `stability-matrix.md`, `support-matrix.md`, `operations/reference-deployment.md`.
- Security: JWKS key rotation (Community). Crypto: OpenSSL 4 multi-version (3.0–4.x, ADR-008 refresh).
- Operational-continuity CI gate (`recovery-continuity-gate`, Testcontainers restart/degraded ITs).

### Changed
- **Diagnostics SPI trimmed** (pre-1.0): `listCapabilities()` / `CompositionSnapshot` / `CapabilityDescriptor` removed.
- TLS reactor efficiency: closed-engine read-spin fix (#202), egress frame coalescing (#199), ingress loop-drain (#197), reactor dispatch + atomic cleanup (#195/#196).

### Fixed
- **Saga recovery stale-write fence** (#208) — a worker abandoned past `close()` on a closed `CoreFlowRuntime` could re-persist a `PARKED` checkpoint after a rebuilt runtime had already reclaimed the row on `complete()`, resurrecting it (surfaced as a load-sensitive flake on 2-vCPU CI). `persistSnapshot` now fences non-terminal writes from a non-active runtime (`!isActiveLifecycle && !isTerminal`); terminal finalizations are exempt.

### Direction (RFC — implementation in later versions)
- **IdentityProvider SPI** — `RFC-2026-06-08` (ACCEPTED); ADR-040 reserved; SPI + driver in v0.10.
- **HTTP streaming (SSE-first)** — `RFC-2026-06-18`; ADR-043 reserved; brought earlier than the planned v0.12 (target v0.10/v0.11).

## [0.8.1] — 2026-06-08

Patch release. Backwards-compatible SPI addition; no contract removals.

### Added — tier-blind connection unwrap seam (ADR-017 JDBC bridge)

- `PersistenceConnection.unwrap(Class<T>)` — a default, implementation-blind seam
  (`java.sql.Wrapper` idiom, but the SPI names no driver type) returning
  `Optional<T>`. Lets integration bridges reach a provider-specific backing object
  without the SPI referencing JDBC. The Community JDBC connection unwraps to
  `java.sql.Connection`; the per-request forwarding wrapper delegates the unwrap to
  its backing connection so the seam survives request-session wrapping.

### Fixed

- Request-session `PersistenceConnection` (the non-owning forwarding wrapper bound
  by the HTTP dispatcher) now forwards `unwrap(Class)` to its backing connection
  instead of opaquely hiding it. This is the kernel-side SPI enablement: a
  forwarding wrapper no longer severs the unwrap seam, so a provider-specific
  backing object remains reachable while a request session is active. (End-to-end
  JDBC-bridge wiring is completed by the corresponding `exeris-spring-runtime`
  consumer; this release ships only the kernel SPI surface.)
- `KernelStart` JFR now reports the real artifact version. The bootstrap version
  stamp is sourced from a Maven-filtered `exeris-kernel.properties`
  (`kernel.version=${project.version}`) instead of a hand-maintained constant that
  had drifted to `0.7.0-SNAPSHOT`; falls back to `unknown` outside a Maven build.

## [0.8.0] — 2026-06-03

Production-correctness release. Completes the HTTP body-codec **SPI** matrix (all
four {request,response}×{encode,decode} quadrants now have SPI seams; the
server-side generator that consumes the new request decoder is a later cycle),
introduces a
tier-neutral `KernelWebClient` facade in Core, wires compile-time RBAC into the
runtime decision path, and hardens the Transport / Flow / Graph paths with new
TCK suites — plus a non-blocking reactor-driven client ingress fix that removes
the virtual-thread carrier-pinning stall under constrained cores.

See `docs/release/v0.8.0-release-notes.md` for the per-stream narrative, the full
SPI surface delta, the gate posture, and the carry-over to v0.9. Per-PR detail is
in the git log. Compare: `v0.7.1...v0.8.0`
(`https://github.com/exeris-systems/exeris-kernel/compare/v0.7.1...v0.8.0`).

### Added — HTTP body-codec SPI matrix — fourth quadrant (Sprint 6/7, ADR-034 + ADR-036)

- Client-side body codec SPI (ADR-034): `HttpRequestBodyEncoder` (outbound payload
  encode) and `HttpResponseBodyDecoder` (inbound payload decode), each with a
  descending-priority `*Registry` and an encode/decode `*Context` record, in
  `eu.exeris.kernel.spi.http`. With the pre-existing `HttpResponseBodyEncoder`
  (0.5.0, ADR-009) this closes three of the four codec quadrants.
- `KernelWebClient` — tier-neutral typed HTTP-verb facade in **Core**
  (`eu.exeris.kernel.core.http.client`), composing `HttpClientEngine` +
  request-encoder/response-decoder registries + an `HttpClientRequestEnricher`.
  Supersedes the ADR-026 `CommunityWebClient` placement so generated client code
  no longer encodes tier identity in its symbols (ADR-034 §Decision). Its
  `WebClientException` carries status predicates (`isNotFound`/`isClientError`/
  `isServerError`/`isConflict`/`isValidationError`/…).
- Server-side request body decode SPI (ADR-036, Sprint 7 HTTP-138): the fourth and
  final quadrant — `HttpRequestBodyDecoder` + `HttpRequestBodyDecoderRegistry` +
  `HttpRequestDecodingContext` (`method, path, headers, allocator`), mirroring the
  response-decoder triplet. Community driver `CommunityJsonRequestBodyDecoder`
  keeps Jackson behind the SPI; `JsonBodyCodecs` extracted to dedup the JSON
  codec helpers. `AbstractHttpRequestBodyDecoderTck` + Community binding,
  CI-bound. The lockstep `exeris-tooling` generator rewrite (TOOL-139) and the
  Enterprise stub are snapshot-gated and land in a later consumption cycle.
- `HttpClientRequestEnricher` SPI (ADR-032, Sprint 6) — implementation-blind
  `enrich(HttpRequest)` functional interface with `noop()` / `chain(List)`
  factories, for implicit outbound context propagation (tenant / principal
  identity; future W3C `traceparent`). Immutable rebuild, zero body interaction,
  CR/LF/NUL header-value rejection. `AbstractHttpClientRequestEnricherTck`.

### Added — Diagnostics SPI decision (Sprint 6, ADR-033)

- ADR-033 (`KernelDiagnostics` SPI — read-only out-of-process runtime
  introspection) accepted, driven by RFC-2026-05-18, with the ADR-025 link stub.
  The SPI itself (`eu.exeris.kernel.spi.diagnostics`), the Community provider and
  the CLI artefact are scoped to v0.9 — only the decision record lands here.

### Changed — HTTP/2 admission and h2c upgrade conformance (Sprint 5/6)

- HTTP-112: RFC 7540 §5.1.1/§5.1.2 stream-identifier admission on the Community
  HTTP/2 path (odd-ascending client stream IDs; `PROTOCOL_ERROR` on violations).
- HTTP-137: cleartext h2c `Upgrade` path now consumes the connection preface,
  applies the peer `HTTP2-Settings`, and synthesises the original request as
  stream 1 per RFC 7540 §3.2 — `curl --http2` against a cleartext endpoint no
  longer fails with `GOAWAY error=1`. Prior-knowledge / ALPN HTTP/2 unaffected.

### Fixed — Non-blocking client ingress (Sprint 7 TCK-064)

- Production fix for the TCK-064 virtual-thread carrier-pinning stall on the Community TCP **client** ingress path. Previously each outbound stream ran a virtual thread that looped on a **blocking** native `recv()` via Panama FFM: the plain client `SocketChannel` was left in blocking mode after `connect()`, so the seam's `EAGAIN → 0` retry branch was unreachable and the carrier thread was pinned for the syscall duration. On a 2-vCPU runner (default carrier pool = 2) a handful of clients exhausted the pool and deadlocked.
- `NativeTcpCarrier.connect()` now flips the connected channel to **non-blocking** unconditionally (not just for TLS-FD) before registration, and registers the client channel on a **client-side reactor** — CLIENT/DUAL engines stand up the same reactor model previously reserved for SERVER/DUAL. Client ingress is now reactor-driven (OP_READ) against a non-blocking FD; no virtual thread blocks on `recv()`.
- Client **egress** is unified onto the reactor key (`requestWriteInterest` → reactor arms OP_WRITE → `flushStream`), matching the server path. The separate per-stream client ingress/writer virtual-thread pumps (`runClientIngressLoop`, `runClientWriterLoop`, `requestClientWriteFlush`) and their `ChannelRuntimeRegistry` thread plumbing were deleted, removing the split-ownership hazard of a writer VT racing the reactor on one FD.
- CLIENT/DUAL outbound runtime intentionally uses a **single** reactor (server reactor count is unchanged) to avoid spawning surplus reactor platform threads that would oversubscribe constrained cores and re-introduce VT-carrier starvation.
- Community-internal transport change only — no SPI/Core contract change (The Wall, ADR-006), no admission/ADR-010 interaction.
- CI: removed the `-Djdk.virtualThreadScheduler.parallelism=16 / maxPoolSize=64` workaround and the escalated `-Dexeris.tck.transport.drainTimeoutSeconds` overrides from both the `build-and-verify` and `transport-stress-gate` jobs in `.github/workflows/maven.yml`. `CommunityTransportCarrierPinningTckTest` (+ MultiReactor2/4 variants) and `NativeTcpTransportStressTest` pass at the default VT carrier pool and the strict default drain budget.

### Security — @RequiresRole runtime wiring (Sprint 4 SEC-080)

- `eu.exeris.kernel.core.security.GeneratedRoleRegistryLoader` (new, Core) resolves the build-time generated `eu.exeris.kernel.security.generated.RoleCheckRegistry` reflectively (by FQN string — no compile edge on `exeris-kernel-build-config`, preserving the processor's reactor-cycle avoidance) and binds its five static accessors (`requiredAny`/`requiredAll`/`matchIsAll`/`methodCount`/`roleNameToBit`) to `MethodHandle`s once at bootstrap, exposed as a `RoleRegistry`. The per-request accessors use `invokeExact` — no `Method.invoke`, allocation-free. ADR-014 §3.
- When no `@RequiresRole` is compiled anywhere (the common case) the loader returns a **fail-closed empty registry** singleton (`methodCount() == 0`, all required masks `0L`, `matchIsAll == false`, `roleNameToBit == -1`) — never allow-all. A `ClassNotFoundException` or signature mismatch both fall through to the same fail-closed empty registry.
- New one-shot JFR event `eu.exeris.kernel.security.RoleRegistryLoaded` (`@StackTrace(false)`, single-phase commit) records whether the generated class was found and its `methodCount`, letting operators distinguish "no annotations" from "load failed".
- `SecurityInterceptor` gains a `(SecurityProvider, RoleRegistry)` constructor (the existing single-arg constructor now delegates with the fail-closed empty registry). On `intercept(...)` / `interceptPreAuthenticated(...)`, when `methodCount() > 0` it resolves the principal's role names through `registry.roleNameToMask(...)` and binds a new Core-internal `MaskedPrincipal` (delegating `PrincipalContext` wrapper) carrying the precomputed `roleMask()`; an empty registry binds the original principal unchanged (no allocation, mask stays `0L`). `runAsSystem(...)` is left untouched so a pre-masked system principal is never wrapped or downgraded.
- `CommunityHttpRequestProcessor` wires the bootstrap-loaded registry into the constructed `SecurityInterceptor`.
- No SPI change: `RoleRegistry`, `PrincipalContext.roleMask()`, and `RoleCheckEnforcer` are unchanged — Sprint 4 only makes the enforcer's inputs live. New TCK coverage: `AbstractGeneratedRoleRegistryLoaderTck` + `AbstractRoleMaskPopulationTck` with Community bindings; existing `AbstractRequiresRoleTck` stays green.
- **Descoped (Sprint 4 finding):** the kernel HTTP dispatcher remains scope/path-based; kernel-edge URL→`methodId` enforcement for path-routed handlers is a codegen concern owned by `exeris-tooling` (cross-repo), not `CommunityHttpRequestDispatcher`. See `docs/subsystems/security.md`.

### Performance — Zero-allocation ingress read (Sprint 6 PERF-072)

- `NativeTcpStreamPlainSocketIo` seam and NIO read paths no longer allocate a redundant `NativeMemorySegmentImpl` wrapper per read: `target.asSlice(0, maxBytes)` is elided to `target` when `maxBytes == target.byteSize()` (always true for the carrier's full-slab ingress read). Egress sub-range slices are unchanged. Community-internal; no SPI/Core contract change. See `docs/ROADMAP.md` → "Transport: Zero-Allocation Ingress Read".

### Fixed — Flow snapshot store wiring gap (Sprint 0b)

- `CommunityFlowSubsystem.initialize()` now selects `JdbcFlowSnapshotStore` when a Community `PersistenceEngine` is bootstrapped alongside, instead of always falling back to the in-memory `CommunityFlowSnapshotStore`. Parked saga snapshots now survive a kernel restart whenever `flow.persistenceEnabled=true` and a JDBC-backed engine is present (ADR-022 §1). The in-memory store remains the fallback when no engine is available.
- `JdbcFlowSnapshotStore` constructor migrated from `javax.sql.DataSource` to the `PersistenceEngine` SPI — the durable store now routes all connection acquisition through `engine.openConnection()` and the `PersistenceStatement` / `QueryResult` SPI surface (ADR-022 §3).

### Added — Persistence SPI extensions (ADR-022)

- `PersistenceStatement.bindInstant(int, Instant)` — typed `Instant` binder with `null` → SQL NULL semantics (encoded as `TIMESTAMP WITH TIME ZONE` NULL in Community).
- `RowCursor.getInstant(int)` — typed `Instant` reader returning `null` for SQL NULL (reference-typed; no NPE coercion). Caller maps NULL to a sentinel value (e.g. `Instant.MAX` for "no timeout") at the call site.
- Both methods are additive — existing SPI implementations only require a forward-compatible compile-time addition; no behavioural change at the call site for non-timestamp columns.

### Sprint 0a — TCK-064 transport stress + Surefire IO corruption fixes

- Configurable test-scale knobs on `NativeTcpTransportStressTest` (`exeris.tck.transport.stress.clients` / `serverReactors` / `clientTimeoutSeconds`) — enable operators to scale the stress matrix without recompilation.
- Configurable drain budget on `TransportCarrierPinningTck` (`exeris.tck.transport.drainTimeoutSeconds`) — accommodates constrained CI runners under thread pressure (default 5s for local boxes, override to 30s on 2-vCPU GitHub Actions).
- New `transport-stress-gate` CI job (`.github/workflows/maven.yml`) bumps VT carrier pool to `parallelism=16 / maxPoolSize=64` — works around blocking-`recv()` pinning in the Panama FFM ingress pump (mid-test jstack diagnosis: client ingress VTs pin carriers on `recv()` syscall; default 2-vCPU CI carrier pool exhausts before all clients connect). Production fix (non-blocking `recv()` + selector wakeup) deferred to Sprint 6 transport hardening.
- HotSpot `-Xlog:jfr+startup=off` in root POM — suppresses native log stream that bypassed Surefire IO redirect and surfaced as "Corrupted channel" warnings.

### Changed — Production-correctness TCK hardening (Sprint 7 GRAPH-111 + FLOW-110)

- GRAPH-111: bound `ExecutionGraphZeroAllocTck` and `GraphChurnRatioTck` with
  Community bindings (`CommunityExecutionGraphZeroAllocTckTest`,
  `CommunityGraphChurnRatioTckIT`); also fixed a latent JDK-26
  `ObjectAllocationSample` defect in the abstract churn TCK. No SPI change.
- FLOW-110: added restart-under-load and outcome-correctness (unresolved vs
  failed vs compensated) Flow TCK suites and made them CI gates. No SPI change.

### Performance — Async telemetry + Kafka decode (Sprint 3)

- PERF-070: `AsyncTelemetrySink` ring migrated from `ArrayBlockingQueue` to an
  Agrona `MpscArrayQueue` for lock-free multi-producer enqueue.
- PERF-071: `KafkaEventCodec` zero-copy decode path (decode directly off the
  consumer record buffer; no intermediate copy).

### Observability — Save/publish JFR + event-queue overflow (Sprint 5)

- JFR-091: publish-side JFR instrumentation plus a non-OCC save-side JFR event on
  the persistence path.
- EVENT-111: `CommunityEventQueueOverflowEvent` JFR (single-phase commit,
  `@StackTrace(false)`) records bounded-queue overflow drops for operator
  visibility.
- DOC-090: HikariCP prepared-statement cache defaults documented + Javadoc.

### Changed — Persistence admission tunability forward-port (Sprint 0b, ADR-035)

- Forward-ported the ADR-035 admission-control recalibration from `main` (v0.7.1)
  onto the 0.8.0 line: operator-tunable `persistence.admission.*` knobs via
  `CommunityAdmissionConfig`, depth-allowance shedding, and the
  `PersistenceEngine#canServiceRequest` Javadoc MUST→SHOULD relaxation. Also
  forward-ported the VT-JFR single-phase-commit fix for the connection-acquire
  event. See `docs/adr/ADR-035-persistence-admission-control-tunability.md`.

### Internal — Quality / decomposition / CI (Sprint 1/3/6)

- `GodClass` decompositions QA-010..018, one PR per class
  (`CommunityPersistenceEngine`, `CommunityHttpRequestProcessor`,
  `Slf4jTelemetrySink`, `NativeTcpCarrier` → `NativeTcpSocketBackend`/`Probe` +
  `NativeTcpReactor`, `OutboxOrchestrator`, `CommunityHttpClientEngine`,
  `NativeTcpStream`, `JdbcFlowSnapshotStore` codec extract,
  `CommunityHttp2SessionProcessor` seams, `SubsystemOrchestrator` +
  ADR-026 amendment record). Refactor-only — see git log for per-PR detail.
- Supply chain: `kafka-clients` → 4.0.2 (SEC-100/BUILD-101 + CVE-2026-35554 producer buffer-pool race fix).
- CI: SNAPSHOT publish to GitHub Packages; JaCoCo per-module + `-Pcoverage`
  (C-P0-01); revived Kafka integration tests in CI (C-P0-02); plus CI hotfixes.

## [0.7.1] — 2026-05-30

Patch release. Persistence admission-control recalibration (ADR-035) plus a JFR/virtual-thread
crash fix on the connection-acquire path. No new SPI surface; one SPI Javadoc contract relaxation
(`PersistenceEngine#canServiceRequest` MUST → SHOULD). See `docs/adr/ADR-035-persistence-admission-control-tunability.md`.

### Fixed

- Connection-acquire JFR event now commits single-phase, avoiding a carrier-bound `EventWriter`
  SIGSEGV when a virtual thread unmounts mid-event under an active Recording (`ConnectionAcquireEvent`).
- Constrained-profile (`-XX:ActiveProcessorCount=1`, 16-client) `entity-read-by-id` regression to
  ~92% `503`s since v0.6.0: the admission gate shed on the first queued acquire while the adaptive pool
  collapsed to 2 connections. The gate now admits while pending acquires stay within a pool-size-scaled
  allowance and sheds only on a genuinely deep queue (ADR-035).

### Changed

- Community admission thresholds are operator-tunable (`persistence.admission.*`) via a new
  `CommunityAdmissionConfig` `@Dynamic` record (first production `@Dynamic` consumer; startup-only in
  Community, hot-reload in Enterprise). Default `queueDepthAllowanceRatio=8.0`; set `0` to restore the
  strict pre-035 "shed on first waiter" behavior (`CommunityAdmissionConfig.STRICT`).
- `AbstractPersistenceEngineAdmissionControlTck` relaxed to cross-tier invariants only; tier-specific
  shed thresholds moved to the Community admission tests. Shedding under a deep queue is now a per-binding
  obligation recorded in ADR-035 §Consequences (Enterprise binding must carry an equivalent shed test).
- `PersistenceEngine#canServiceRequest` Javadoc: dangling "ADR-010" reference corrected to ADR-035.

## [0.7.0] — 2026-05-10

### Added — Distributed saga state (EPIC-1)

- `FlowSnapshotStore.listParked()` SPI extension with default returning `List.of()` for in-memory implementations (Sprint 1, ADR-013 §3).
- `FlowSnapshot.schemaVersion` field for optimistic-locking CAS at the JDBC layer (Sprint 1, ADR-013 §3).
- `JdbcFlowSnapshotStore` Community implementation backed by `exeris_saga_state` DDL with auto-DDL bootstrap (Sprint 3).
- `lookupParked` snapshot fallback for cross-restart choreography wake (Sprint 4).
- Bounded terminal-state catalog retention (`FlowEngineConfig.terminalCatalogMaxSize`) with snapshot-store-backed idempotency fence (Sprint 4).
- Saga TTL enforcement (`FlowEngineConfig.defaultSagaTimeoutShort` / `defaultSagaTimeoutLong`) and `FlowTimeoutEvent` JFR (Sprint 4).
- `FlowEngineShutdownEvent` JFR with operational fields (Sprint 4).
- `AbstractDistributedFlowSnapshotStoreTck` + `AbstractSagaRecoveryTck` abstract suites with Community JDBC bindings (Sprint 3, Sprint 4).
- ADR-013 *Distributed Saga State Distribution Model* signed off (Sprint 1, decision recorded 2026-04-27).

### Added — Distributed events (EPIC-2)

- `EventStreamReader` and `EventStreamAppender` SPI skeletons (implementation-blind) (Sprint 5a, EVENT-203).
- `KafkaEventEngine` Community provider in new `exeris-kernel-community-kafka` module (Sprint 5b, EVENT-204).
- `EventEngine` backpressure knob and Community-tier delivery semantics (Sprint 5b).
- `AbstractKafkaEventEngineTck` + Community Testcontainers Kafka 3.x binding (Sprint 5b, EVENT-206).
- TCK closure for registry ordinal conflict (`EX-EVENT-6003`) and backpressure (`EX-EVENT-6002`) `rawArgs` contracts (Sprint 5a, EVENT-205).

### Added — Flow + Events distributed integration (EPIC-3)

- Kafka choreography smoke integration test (Sprint 6a).
- Kafka empty-subscription guard and re-enabled wake-on-event integration test (Sprint 6b).
- Cross-engine choreography end-to-end test demonstrating two-process saga handoff (Sprint 6c, DIST-302 closure).
- Distributed-saga JFR events per ADR-013 §8 (Sprint 6 telemetry).

### Added — Telemetry, observability, exceptions (Sprint 7)

- Environment-aware exception disclosure mode with `AbstractDisclosureModeTck` (Sprint 7a).
- `HealthEndpointHandler` + `HealthProbe` SPI for embedded readiness/liveness on the Community runtime (Sprint 7b).
- `AsyncTelemetrySink` dispatcher with bounded ring and explicit drop policy; `AbstractTelemetryRingBufferTck` and `TelemetryZeroAllocTck` Community bindings green (Sprint 7c).
- Prometheus metrics export baseline (Sprint 7d).

### Added — Compile-time RBAC (Sprint 8)

- `@RequiresRole` annotation in `exeris-kernel-spi` (Sprint 8a, ADR-014 §3).
- APT processor in `exeris-kernel-build-config` generating `RoleCheckRegistry` for compile-time bitmask O(1) checks (Sprint 8b-i, ADR-014 §3 + §8).
- Runtime decision integration with `RoleCheckEnforcer.isAllowed`; zero-allocation hot-path TCK (Sprint 8b-ii, ADR-014 §5–§6).
- ADR-014 *@RequiresRole Compile-Time RBAC* signed off (Sprint 8a, decision recorded 2026-04-27).

### Changed / Quality

- Performance follow-up sweep: PERF-061 per-frame HTTP/2 buffer reuse, PERF-062 TLS plaintext slab, PERF-063 NIC reactor MPSC bounded queue (`MpscUnboundedArrayQueue`), PERF-064 `LongAdder.reset()` race fix via baseline snapshot per generation (Sprint 2).
- TCK-064 transport stress harness rework + `transport-stress-gate` job (Sprint 2).
- HEUR-061 transport class decomposition (`NativeTcpCarrier` / `NativeTcpStream` size + collaborator review) (Sprint 2).
- TCK-061 `BootstrapProviderSelector` enforces `TransportProvider.isAvailable()` filter (Sprint 1).
- DOC-061..064 subsystem doc fixes (`persistence.md`, `transport.md`, `security.md`, `crypto.md`) (Sprint 1).
- SQ-005..011 quality batch: `catch(Throwable)` → `catch(Exception)` + semantic suppressions, `RuntimeFlowInstance` constructor arity reduction, `Math.clamp` adoption with `S2184` overflow guard, `tools/jfr-reporter` SonarCloud cleanup, `Thread.sleep` → `LockSupport.parkNanos` + bounded settle-window in tests, S5778 single-throwing-call discipline (Sprint 8c).
- QA-008 `CommunityGraphCypherHelper` decomposed into `CypherExecutor` interface + `CommunityGraphCypherReader` + `CommunityGraphCypherWriter` + `CypherIdentifiers`; orchestrator preserves transactional cohesion via shared executor (Sprint 8d).
- Hot-Path Collections Review (Sprint 8e) — design note recorded; no further runtime changes justified for v0.7 (`docs/release/hot-path-collections-review.md`). v0.8 watch-items: idempotency-guard packed `long[]`, `pendingWriteInterest` identity keyset, miss-cache ring rewrite.
- Security: `kafka-clients` 3.9.1 → 3.9.2 (CVE-fixed: GHSA-5qcv-4rpc-jp93 producer message corruption via buffer pool race; GHSA-wf66-mphr-4c4r sensitive info exposure in DEBUG logs). 3.9.x line retained for broker compatibility; 4.x bump deferred to v0.8.
- CI: `.github/workflows/claude-code-review.yml` — added `id-token: write` to job permissions. The action falls back to OIDC even with `claude_code_oauth_token` configured; missing permission caused "Failed to get OIDC token" check failures.

### Deferred — re-triaged to v0.8

- QA-009 PMD suppression count target ≤ 100 — partial close; carries forward as QA-010..018 (nine remaining `GodClass` decompositions, one PR each).
- Hot-path collections watch-items above (idempotency packed bitmap; reactor `pendingWriteInterest`; miss-cache ring) — deferred until profile signal justifies.

### Notes

- See `docs/release/v0.7.0-release-notes.md` for the full per-EPIC narrative, gate-by-gate readiness summary, and the single-release-vs-patch-sequence decision (single 0.7.0).
- ADR-013 / ADR-014 are tracked under `docs/adr/`.
- v0.6.0 is the previous shipped baseline; commits under `5.x` correspond to the v0.6.0 cycle.
