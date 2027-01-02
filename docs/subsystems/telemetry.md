---
title: "Kernel Subsystem: Telemetry (L1 Observability)"
type: subsystem
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-25
---

# Kernel Subsystem: Telemetry (L1 Observability)

**Physical Layout:**

- SPI: `eu.exeris.kernel.spi.telemetry.*` (`TelemetryProvider`, `TelemetrySink`, `KernelEvent`, `TelemetryConfig`, `EventLevel`)
- Core: `eu.exeris.kernel.core.telemetry.*` (`JfrTelemetrySink`, `ErrorMapperRegistry`, `TelemetryJfrEvents`, `TransportErrorCode`)
- Community: `eu.exeris.kernel.community.telemetry.*` (`CommunityTelemetryProvider`, `JfrTelemetrySink` (wrapper), `Slf4jTelemetrySink`, `ConsoleSink`, `FileSink`)

**Layer:** L1 (Observability)  
**Status:** Validated Architectural Prototype (TRL-3)

---

> **ℹ️ Implementation Note — Telemetry SPI Status:**
> The telemetry contracts (`TelemetryProvider`, `TelemetrySink`, `KernelEvent`, `TelemetryConfig`) are
> defined under `eu.exeris.kernel.spi.telemetry.*` and are covered by `exeris-kernel-tck`
> (including `AbstractTelemetrySinkTck`, `AbstractTelemetryProviderTck`).
> `JfrTelemetrySink` is the reference implementation in `exeris-kernel-core`.
> `GlassBoxSerializer` (structured JFR streaming over off-heap ring buffer) is a planned TRL-4
> type — not yet implemented in this repository.
>
> Implications for contributors:
> - `TelemetryProvider` is meant to be discoverable via `ServiceLoader` from L1+ code, and Community
>   already registers `CommunityTelemetryProvider` under `META-INF/services`. `exeris-kernel-core`
>   does provide a `KernelBootstrap` implementation, but neither it nor `SubsystemOrchestrator` yet
>   wires a Telemetry subsystem that calls that `ServiceLoader` lookup or binds
>   `KernelProviders.TELEMETRY_PROVIDER` / `TELEMETRY_SINKS` — no production code path in this repo
>   binds either slot today. Treat this discovery path as forward-looking.
>   New sink implementations belong in `exeris-kernel-community`, guarded
>   by the existing TCKs.
> - The `KernelProviders.TELEMETRY_PROVIDER` `ScopedValue` slot holds the factory (bound once at bootstrap).
>   The pre-built sink list is available via `KernelProviders.TELEMETRY_SINKS`. Hot-path code should use
>   `TELEMETRY_SINKS` to emit — iterating the pre-built list incurs no factory calls. Accessing either
>   slot before bootstrap completes is a programming error and will surface as `NoSuchElementException`.
> - Note: there is **no** `TelemetryRouter` or `TelemetryEvent` type in the telemetry SPI. The SPI
>   entry points are `TelemetryProvider` (factory) and `TelemetrySink` (emit/increment/gauge/latency),
>   and the canonical event envelope is `KernelEvent`. Any `TelemetryRouter` mentioned later in this
>   document or in diagrams is a Core-only routing/orchestration helper built on top of `TelemetrySink`,
>   not an SPI interface.

---

## Overview

The **Telemetry subsystem** is the **Zero-Allocation Observability Pipeline** for the Exeris Kernel.
It is designed around a single invariant: **no `String` concatenation and no heap allocation may occur
on the event-emission hot-path**.

The core mechanism is the **Glass-Box Observability Pattern**: every `ExerisKernelException` subclass
carries a `rawArgs: Object[]` payload that encodes domain context as **raw primitives** (`long`, `int`,
`Enum`). These are serialised directly into a deterministic binary frame — bypassing `toString()`,
`StringBuilder`, and `Formatter` entirely.

> **Why "Glass-Box"?** Traditional observability hides system state behind gigabytes of string-formatted
> logs where GC pauses distort timings and `StringBuilder` allocations corrupt the failure path.
> Exeris builds systems from glass and steel: every allocation, every `rawArg`, every byte entering the
> ring buffer is **visible, deterministic, and measurable in nanoseconds**. Nothing is hidden under the
> Garbage Collector's carpet.

---

## Design Principles

| Principle                          | Implementation                                                                     |
|:-----------------------------------|:-----------------------------------------------------------------------------------|
| Zero string formatting on hot-path | `rawArgs[]` are never concatenated inside `ExerisKernelException`                  |
| JFR-First                          | Every critical lifecycle event emits a typed `@jdk.jfr.Event` subclass             |
| Pluggable sinks                    | `TelemetrySink` SPI — Community: JFR/SLF4J/Console/File sinks                     |
| Async dispatch *(implemented since 0.7.0)* | `eu.exeris.kernel.core.telemetry.AsyncTelemetrySink` (Core-internal) wraps a list of downstream sinks. Producers enqueue into a bounded heap ring; a dedicated virtual-thread consumer drains the ring and fans out to every wrapped sink. Synchronous fan-out via `KernelProviders.TELEMETRY_SINKS` remains the baseline — the async wrapper is opt-in. See [Async dispatch](#async-dispatch) below. |
| Structured error codes             | `EX-[DOMAIN]-[ID]` format enables log-scraper pattern matching without regex       |

---

## The Glass-Box Observability Pattern

### Safety Contract (Non-Negotiable)

`String.formatted()`, `String.valueOf()`, and `StringBuilder` are **strictly banned** inside
`ExerisKernelException` constructors. This is not a style preference — it is a **Safety Contract**.
When the system is under memory pressure (the most likely moment to throw `MemoryExhaustedException`),
a `StringBuilder` allocation on the exception-construction path would add GC pressure to an already
stressed allocator. The failure path must never worsen the failure.

### The Problem (Legacy "Muddy Water" Pattern)

```java
// ❌ BANNED — allocates StringBuilder + String on every exception construction:
throw new RuntimeException(
    "Memory exhausted: requested %d bytes, available %d bytes"
            .formatted(requestedBytes, availableBytes));
```

### Solution: rawArgs Binary Layout

```java
// ✅ CORRECT — zero String allocation. rawArgs stored as primitives:
public MemoryExhaustedException(long requestedBytes, long availableBytes) {
    super(KernelErrorCodes.EX_MEM_1001, "Off-heap allocator exhausted", null,
            requestedBytes, availableBytes);
}
```

The `Object[]` varargs boxing (autobox of `long` → `Long`) is the only permitted allocation
per throw, because exceptions are **never thrown on the allocation hot-path** — they represent
exceptional failure states, not normal operation.

## Error Code Registry

Every `ExerisKernelException` subclass MUST declare its `rawArgs` binary layout in a Javadoc comment
**and** register its error code in `KernelErrorCodes`. The table below indexes a subset of the codes —
`KernelErrorCodes.java` is the source of truth for the binary decoder and lists every code.

```
EX-MEM-1001  Off-heap exhausted             rawArgs[0]=long requestedBytes,    [1]=long availableBytes
EX-MEM-1002  Buffer leak detected           (no rawArgs — JFR-only: BufferLeak event fields bufferLabel, allocationStack, capacityBytes)
EX-MEM-1003  Peek-view ownership misuse     (no rawArgs — JFR-only: PeekViewMisuse event fields errorCode, callerMethod)
EX-BOOT-0001 DAG cycle detected             (no rawArgs — the exception is a plain RuntimeException; JFR CircularDependencyDetected field cycleMembers is one ", "-joined String)
EX-BOOT-0002 Subsystem lifecycle failure    rawArgs[0]=String subsystemName,    [1]=Phase phase,            [2]=String detail
EX-BOOT-0003 Bootstrap deadline exceeded    rawArgs[0]=String subsystemName,    [1]=long deadlineMs
EX-BOOT-0004 Memory provider bootstrap      rawArgs[0]=String providerName,     [1]=long requestedBytes
EX-BOOT-3001 Telemetry provider failure     rawArgs[0]=String providerName,     [1]=String reason
EX-NET-2001  TLS wrap/handshake failure     rawArgs[0]=int nativeErrorCode,     [1]=String detail          (a client refusal's detail names what [0] holds; see crypto.md → Error Codes)
EX-NET-2002  Crypto provider bootstrap      rawArgs[0]=String providerName,     [1]=String reason
EX-NET-2003  TLS unwrap (decrypt) failure   rawArgs[0]=int nativeErrorCode,     [1]=String detail
EX-NET-4001  Transport bind/handshake       rawArgs[0]=String transportName,    [1]=int port
EX-NET-4002  Transport send failure         rawArgs[0]=String transportName,    [1]=long bytesSent
EX-NET-4003  Transport receive timeout      rawArgs[0]=String transportName,    [1]=long timeoutMs
EX-NET-4004  Transport engine bootstrap     rawArgs[0]=String transportName,    [1]=String reason
EX-NET-4005  Transport engine start         rawArgs[0]=String transportName,    [1]=int port
EX-NET-4006  PAQS load shedding             rawArgs[0]=String transportName,    [1]=long streamId          (exception carrier only — the JFR StreamShedEvent for this code has its own typed fields; see the JFR Events table)
EX-NET-4007  Buffer exhaustion              (reserved — raised by no kernel code path; no rawArgs layout)
EX-NET-4008  Transport stream closed by peer (no rawArgs — IllegalStateException subclass)
EX-NET-4009  Transport stream closed locally (no rawArgs — IllegalStateException subclass)
EX-SEC-2001  PrincipalContext missing        (no rawArgs)
EX-SEC-2002  Token validation failure       rawArgs[0]=String tokenType,        [1]=String failureReason
EX-RUN-3002  Carrier pinned                 rawArgs[0]=long blockTimeMs,        [1]=String carrierThreadName
EX-EVENT-6001 Generic event failure         (no rawArgs — the diagnostic is getMessage())
EX-EVENT-6002 Bus queue overflow            rawArgs[0]=String eventType,        [1]=long queueDepth,        [2]=long queueCapacity
EX-EVENT-6003 Registry conflict             rawArgs[0]=String eventType,        [1]=int ordinal
EX-EVENT-6004 Provider boot failure         rawArgs[0]=String providerName,     [1]=String reason           ← intentional duplicate of EX-FLOW-7001 schema; different subsystem domain
EX-EVENT-6009 Bus publish failure           rawArgs[0]=int eventTypeOrdinal,    [1]=String reason           (reason: delivery-failed | interrupted | unregistered-type | unregistered-isolation-key | isolation-mismatch)
EX-EVENT-6010 Event handlers failed         rawArgs[0]=int eventTypeOrdinal,    [1]=int failedHandlerCount  (handler exceptions in getSuppressed())
EX-EVENT-6011 Subscription rejected         rawArgs[0]=String eventType
EX-EVENT-6012 Isolation key conflict        rawArgs[0]=String isolationKey,     [1]=int ordinal
EX-FLOW-7001 Provider boot failure          rawArgs[0]=String providerName,     [1]=String reason           ← intentional duplicate of EX-EVENT-6004 schema; different subsystem domain
EX-FLOW-7002 Lifecycle / schedule fail      rawArgs[0]=String engineName,       [1]=String phase,           [2]=String staticReasonCode, [3]=int contextVal   (phase WAKE: [3]=long idMost, [4]=long idLeast)
EX-FLOW-7003 Step execution failure         rawArgs[0]=String defName,          [1]=long idMost,            [2]=long idLeast,            [3]=int stepIdx, [4]=String reason, [5]=String causeType
EX-FLOW-7004 Registry conflict              rawArgs[0]=int stepId,              [1]=String reason
```

> **Note — `EX-EVENT-6004` / `EX-FLOW-7001` Identical Schema:** These two codes share the same
> `rawArgs` layout (`providerName`, `reason`) intentionally. They model the same class of failure
> (provider boot) in two distinct subsystem domains (Event Bus vs. Flow Engine). The duplication
> is deliberate and not a copy-paste error — each code maps to a different binary domain prefix
> (`EX-EVENT` vs. `EX-FLOW`) in the Glass-Box struct header, allowing domain-scoped filtering
> in the `exeris-decoder` CLI without string parsing.

---

## Glass-Box Telemetry Pipeline

The diagram below shows the full lifecycle of an observability event — from exception construction
to binary ring buffer storage. The branching point is the `TelemetrySink` SPI: Community routes to
JFR/SLF4J sinks.

```mermaid
flowchart LR
    A["Exception Thrown\n<b>ExerisKernelException</b>\ne.g. MemoryExhaustedException\nEX-MEM-1001"]

    B["rawArgs array\n<b>primitives only, zero alloc</b>\nlong · int · Enum · String constants\nNo StringBuilder · No toString()"]

    C{"<b>KernelProviders</b>\nTELEMETRY_SINKS\n<i>(pre-built sinks list · ScopedValue slot)</i>"}

    D["<b>JfrTelemetrySink</b>\nTyped jdk.jfr.Event\ncommit() → JFR stream\n<i>[Community]</i>"]

    E["<b>Slf4jTelemetrySink</b>\nStructured JSON line\nMDC fields from rawArgs\n<i>[Community fallback]</i>"]

    G[("Off-heap Ring Buffer\n<b>MemorySegment</b>\nO(1) write · zero GC\nnanosecond-stamped frames")]

    H[/"Memory-Mapped File\n<b>Crash Buffer</b>\nVarHandle.releaseFence()\nOS page-dirty durability\n<i>[TRL-4 Requirement]</i>"/]

    A --> B --> C

    C -->|"Community Tier"| D & E

    G -.->|"background flush\nStructuredTaskScope"| H

    style A fill:#3a1a1a,color:#ffb3b3,stroke:#e74c3c
    style B fill:#1a1a2e,color:#e0e0ff,stroke:#7c7cff
    style C fill:#1a1a2e,color:#ffe066,stroke:#ffe066,stroke-width:2px
    style D fill:#0f3460,color:#e0e0ff,stroke:#4a90d9
    style E fill:#0f3460,color:#e0e0ff,stroke:#4a90d9,stroke-dasharray: 4 4
    style G fill:#1a3a2a,color:#b3ffcc,stroke:#2ecc71,stroke-width:2px
    style H fill:#1a3a2a,color:#b3ffcc,stroke:#2ecc71,stroke-dasharray: 4 4
```

> **Key invariant (hot path):** The path `Exception → rawArgs → emitEvent()` performs **no String
> formatting and no transient per-emit heap allocations beyond construction of the `KernelEvent`
> carrier (and, when JFR is enabled, the corresponding JFR `Event` inside `JfrTelemetrySink`)**.

---

## JFR Events (JFR-First Mandate)

Every critical lifecycle transition MUST emit a typed JFR event. No `Logger.info()` substitution.

### Required Events

| Event Class             | When Emitted                                    | Key Fields                                            |
|:------------------------|:------------------------------------------------|:------------------------------------------------------|
| `BootstrapJfrEvents.SubsystemInitDeadlineExceededEvent` *(eu.exeris.kernel.core.bootstrap.jfr; JFR event name `eu.exeris.kernel.bootstrap.SubsystemInitDeadlineExceeded`)* | Emitted by the initialization-deadline watchdog when a subsystem's `initialize()` runs past its deadline (EX-BOOT-0003), while `initialize()` may still be blocked | `subsystemName`, `deadlineMs`, `errorCode` |
| `BootstrapJfrEvents` *(eu.exeris.kernel.core.bootstrap.jfr; JFR event names `eu.exeris.kernel.bootstrap.*`)* | `SubsystemInitialized`, `SubsystemStarted` and `SubsystemStopped` for each subsystem; `KernelBootReady` when the boot is complete; `KernelShutdownComplete` at the end of the shutdown | see each event |
| `TelemetryJfrEvents.KernelLifecycleJfrEvent` *(eu.exeris.kernel.core.telemetry.jfr)* | `JfrTelemetrySink` is given a `KernelEvent` that none of the typed events covers. The kernel itself sends no `KernelEvent` to a sink; it reports its own lifecycle through `BootstrapJfrEvents` | `errorCode`, `level`, `component`, `message` |
| `CommunityAllocationEvent` *(implemented, community module; `eu.exeris.kernel.community.memory.CommunityAllocationEvent`)* | Community-tier buffer allocation (when `jfrEnabled=true`, sampled) | `allocationBytes`, `totalCount` |
| `TelemetryJfrEvents.MemoryExhaustionJfrEvent` *(eu.exeris.kernel.core.telemetry.jfr; JFR event name `eu.exeris.kernel.telemetry.MemoryExhaustion`)* | On every `MemoryExhaustedException` (EX-MEM-1001), by the allocator that throws it. If the heap is exhausted as well, the event can be lost; the exception is not | `errorCode`, `requestedBytes`, `availableBytes`, `component` |
| `LeakDetectedEvent` *(eu.exeris.kernel.core.memory)* | `LeakTracker` detection (PARANOID/SAMPLED mode) | `bufferLabel (String)`, `allocationStack (String)`, `capacityBytes (long)` |
| `TelemetryJfrEvents.TransportBindJfrEvent` *(eu.exeris.kernel.core.telemetry.jfr; JFR event name `eu.exeris.kernel.telemetry.TransportBind`)* | A listener started (`errorCode` empty, `port` as bound), or a transport engine could not start (EX-NET-4001/4005, `port` as configured). An outbound connect that fails is not recorded here | `errorCode`, `transportName`, `port`, `component` |
| `StreamShedEvent` *(eu.exeris.kernel.core.transport.jfr)* | Shared by two independent admission paths: every PAQS load-shed, and every SSE stream-open admission gate shed. Only the SSE path throws a `TransportException`; the PAQS path closes the stream directly with no exception thrown | `streamId`, `priority`, `shedReason`, `engineName`, `activeStreamCount` |
| `TelemetryJfrEvents.CarrierPinnedJfrEvent` *(eu.exeris.kernel.core.telemetry.jfr)* | `JfrTelemetrySink` is given a `KernelEvent` with EX-RUN-3002. The kernel sends none: the JVM records a pinned carrier itself, as `jdk.VirtualThreadPinned` | `errorCode`, `blockTimeMs`, `carrierThreadName`, `component` |
| `RouteExecutionEvent` *(implemented, community module; `eu.exeris.kernel.community.http.RouteExecutionEvent`; since 0.12.0, ADR-077)* | A route declared `LONG_RUNNING` finishes — the duration is what reveals a declaration that has gone stale. **Carries a request path**, the first kernel event that does; see the class Javadoc for why and what it exposes | `method`, `path`, `declaredExecution`, `handlerDurationNs` |
| `CommunityHttpHandlerFailureEvent` *(JFR event name `eu.exeris.kernel.http.HandlerFailure`; community module; since 1.0)* | A `RuntimeException` leaves a request handler or an SSE stream handler, over HTTP/1.1 or HTTP/2, whether or not it had responded; a stream handler always had. A client disconnect from a stream is not one. Exception class only, never the message; the path carries no query string, and control characters in it are replaced by `?` | `method`, `path`, `protocol`, `exceptionClass`, `alreadyResponded` |
| `AsyncTelemetryDropEvent` *(eu.exeris.kernel.core.telemetry; since 0.7.0)* | Emitted on every drop by `AsyncTelemetrySink` when the bounded ring is full | `sinkName`, `eventCode`, `totalDrops`, `ringCapacity` |
| `CommunityTlsHandshakeEvent` *(implemented, community module; present in this repo)* | Each `SSL_do_handshake` invocation | `complete`, `opensslError` |
| `TlsPhaseTransitionEvent` | Every `TlsStateMachine` phase transition | `fromPhase`, `toPhase` |
| `TlsEngineCloseEvent` | `OffHeapTlsEngine` → CLOSED | `sslPtr`, `graceful`, `finalPhase` |
| `TlsHandshakeEvent` | Start and end of TLS handshake | `sslPtr`, `mode`, `protocol`, `cipher`, `negotiatedAlpn`, `durationNanos` |
| `TlsHandshakeFailureEvent` *(JFR event name `eu.exeris.kernel.tls.HandshakeFailure`)* | A handshake step failed, or a completed client handshake was refused because verification failed | `sslPtr`, `mode`, `errorCode` (`EX-NET-2001`), `failureReason` (OpenSSL's text for a verification failure), `sslErrorCode`, `verifyResult` (`X509_V_*` for a client that expected a peer, else `-1`) |
| `TransportTlsClientPostureEvent` *(community module; JFR event name `eu.exeris.kernel.transport.TransportTlsClientPosture`; since 0.12.0)* | Once per `CLIENT` or `DUAL` carrier, when it is built: what its outbound connections do | `transportMode`, `requirement` (`AMBIENT`, `PLAINTEXT`, `VERIFIED`: what the carrier's owner required), `posture` (`VERIFIED`, `PLAINTEXT_DECLINED`, `PLAINTEXT_NO_CRYPTO_PROVIDER`, `PLAINTEXT_NO_LISTENER_MATERIAL`, `PLAINTEXT_REQUIRED`, `REFUSED_FOREIGN_PROVIDER`, `REFUSED_DECLINED`, `REFUSED_NO_CRYPTO_PROVIDER`), `trustSource`, `configBound`, `defaultCertFile`, `defaultCertDir`, `defaultTrustPresent` |
| `DynamicReloadEvent.DynamicFieldReloadedEvent` *(eu.exeris.kernel.core.config.jfr; JFR event name `eu.exeris.kernel.config.DynamicFieldReloaded`)* | A `@Dynamic` config field is atomically updated from a file change | `file`, `key`, `durationUs` |
| `DynamicReloadEvent.DynamicReloadFailedEvent` *(eu.exeris.kernel.core.config.jfr; JFR event name `eu.exeris.kernel.config.DynamicReloadFailed`)* | A `@Dynamic` reload fails (`EX-CFG-1003`); the previous value is kept | `file`, `key`, `reason` |
| `OutboxDlqEvent` *(eu.exeris.kernel.core.events.jfr)* | An outbox entry is moved to the dead-letter store after its retries are exhausted or a retry fails unrecoverably | `eventType`, `streamIdHigh`, `streamIdLow`, `reason`, `retryCount` |
| `SagaLifecycleEvent` *(planned, TRL‑4 target; not yet implemented)* | Saga state transition | `sagaType`, `status`, `durationNanos`, `stepIndex` |
| `TelemetryJfrEvents.KernelMetricJfrEvent` *(eu.exeris.kernel.core.telemetry.jfr; JFR event name `eu.exeris.kernel.telemetry.KernelMetric`)* | Emitted on `increment()` / `gauge()` calls | `metricName`, `metricType (COUNTER/GAUGE)`, `value` |
| `TelemetryJfrEvents.KernelLatencyJfrEvent` *(eu.exeris.kernel.core.telemetry.jfr; JFR event name `eu.exeris.kernel.telemetry.KernelLatency`)* | Emitted on `latency()` calls | `metricName`, `nanoseconds` |
| `CommunityEventQueueOverflowEvent` *(eu.exeris.kernel.events.CommunityEventQueueOverflow; community module, since v0.8 Sprint 5 — EVENT-111)* | `CommunityEventQueue.push` refuses a fail-fast publish because the queue is at capacity (paired with `EX-EVENT-6002`) | `engineName`, `eventType`, `queueDepth`, `queueCapacity` |
| `KafkaPublishFailedEvent` *(eu.exeris.kernel.events.kafka.PublishFailed; community-kafka module, pkg-private, since v0.8 Sprint 5 — JFR-091)* | `KafkaEventEngine.KafkaPublishBus` `publish` / `publishAndAwait` catch block, before wrapping as `EventBusException` (`EX-EVENT-6009`, reason `delivery-failed`); and the `publish` send callback, for a send the producer completes exceptionally after `publish` has returned (`publishMode` `"publishAsync"`, no exception thrown). Payload bytes NEVER logged (Glass-Box secret-safe). | `engineName`, `topic`, `eventTypeOrdinal`, `publishMode`, `exceptionClass`, `exceptionMessage` |
| `FlowSnapshotSaveFailedEvent` *(eu.exeris.kernel.flow.FlowSnapshotSaveFailed; community module, public, since v0.8 Sprint 5 — JFR-091)* | `JdbcFlowSnapshotStore.save` non-OCC `PersistenceProviderException` rollback path. OCC race losers continue to emit `OptimisticLockConflictEvent` (no overlap). | `engineName`, `sqlState` (`SQLSTATE_UNKNOWN` sentinel when no `SQLException` in cause chain), `exceptionClass`, `exceptionMessage` |
| `CommunityBlobFailures.BlobIsolationDeniedEvent` *(eu.exeris.kernel.storage.BlobIsolationDenied; community module, pkg-private, since v0.11 — ADR-056)* | A blob operation is refused because the ambient `StorageContext` carries no isolation key, or because a resolved path would leave the tenant directory. Object keys NEVER recorded (they can carry application data). Cold path, `@StackTrace(false)`, single-phase commit. | `providerName`, `operation`, `reason` (`no-isolation-key` / `path-escape`), `strategy` |
| `CommunityBlobFailures.BlobTransferFailedEvent` *(eu.exeris.kernel.storage.BlobTransferFailed; community module, pkg-private, since v0.11 — ADR-056)* | A Community blob store fails an I/O operation (init / upload / download / stat / delete), or a remote store refuses the request. Emitted from the same choke point that builds the exception, so the two cannot drift. | `providerName`, `operation`, `container`, `exceptionClass`, `exceptionMessage`, `remoteStatus` (`0` when the failure was local) |
| `CommunityBlobFailures.BlobCeilingExceededEvent` *(eu.exeris.kernel.storage.BlobCeilingExceeded; community module, pkg-private, since v0.11 — ADR-056)* | A driver refuses a transfer larger than its configured single-object ceiling. A refusal by policy rather than a failure, which is why it is its own event and not a `BlobTransferFailed` with a special reason. | `providerName`, `operation`, `container`, `declaredBytes`, `ceilingBytes` |
| `CommunityJobJfrEvents.JobDispatchEvent` *(eu.exeris.kernel.scheduling.JobDispatch; community module, pkg-private, since v0.11 — ADR-057 §8)* | The scheduler dispatches a job onto a virtual thread. Single-phase commit — contractual here, since a scheduler is the subsystem most exposed to the VT straddle. | `schedulerName`, `jobName`, `jobId` |
| `CommunityJobJfrEvents.JobCompletionEvent` *(eu.exeris.kernel.scheduling.JobCompletion; community module, pkg-private, since v0.11 — ADR-057 §8)* | A dispatched job body returns normally. Duration measured with plain nanos and attached at commit, never spanning `begin()`/`commit()`. | `schedulerName`, `jobName`, `jobId`, `durationNanos` |
| `CommunityJobJfrEvents.JobFailureEvent` *(eu.exeris.kernel.scheduling.JobFailure; community module, pkg-private, since v0.11 — ADR-057 §5/§8)* | A job body throws (`EX-JOB-9003`, reason = exception class), or a dispatch is refused because the submission captured no identity context (`EX-JOB-9001`, reason = `no-captured-context`). The error code is what distinguishes a kernel refusal from a crash — at the SPI level both look identical. | `schedulerName`, `jobName`, `jobId`, `errorCode`, `reason` |
| `SchedulingBootstrapSelectedEvent` *(eu.exeris.kernel.scheduling.SchedulingBootstrapSelected; core module, public, since v0.11 — ADR-057 §1)* | Bootstrap selects a `JobSchedulerProvider` through `BootstrapProviderSelector`. Which provider won a ServiceLoader race is otherwise invisible after the fact. Single-phase commit on the bootstrap thread. | `providerClass`, `providerId`, `priority`, `schedulerName` |
| `CommunityConnectionRefusedEvent` *(eu.exeris.kernel.transport.CommunityConnectionRefused; community module, pkg-private, since v0.11)* | `NativeTcpCarrier` accepts a connection at TCP level and immediately closes it because the carrier is at `TransportConfig.maxConnections()`. Previously silent — no log, no event, and `TransportStats.totalRejected` counted only PAQS load-sheds, so the field an operator consults read zero while every connection was refused. One event per refusal (the path only runs at the ceiling); no peer identity, which is not yet resolved at that point. | `bindAddress`, `port`, `activeConnections`, `maxConnections`, `totalRefused` |
| `CommunityAcceptFaultEvent` *(eu.exeris.kernel.transport.CommunityAcceptFault; community module, pkg-private, since v0.11)* | A connection was accepted but threw during setup (channel configuration, peer resolution, stream construction, registration). Previously discarded entirely by the accept loop's `catch (RuntimeException)`. Distinct from `CommunityConnectionRefused`: that is a policy decision at a ceiling, this is a defect — and it is deliberately **not** counted in `TransportStats.totalRejected`, which means work *declined*. Exception class only, never the message. | `bindAddress`, `port`, `faultClass`, `totalFaults` |
| `FlowProgressDisabledEvent` *(eu.exeris.kernel.flow.ProgressDisabled; core module, pkg-private, since v0.12)* | `FlowProgressPublisher` could not claim an event ordinal within its probe window and disabled progress publication for the life of the process. It is the only trace of that: `publishProgress` afterwards returns on a cached sentinel, so a subscriber to `FlowProgress` simply never receives anything — indistinguishable from a system in which no flow ever terminated. Emitted once, on the transition, not per call. | `eventTypeName`, `baseOrdinal`, `probeLimit` |
| `CommunityConnectionIdleTimeoutEvent` *(eu.exeris.kernel.transport.CommunityConnectionIdleTimeout; community module, pkg-private, since v0.12)* | `NativeTcpIdleReaper` reclaimed a connection that moved no bytes for `transport.idleTimeoutMillis`. It is the **only** signal that the timeout did anything: no handler runs, and at the peer the reset is indistinguishable from any other — so without it an operator who lowers the limit cannot tell whether it took effect or the traffic changed. Both the observed idle span and the configured limit are carried, because the ratio is the diagnostic: spans clustered just past the limit mean a fleet trimmed on a threshold, spans far past it mean dead peers. No threshold is baked in. One event per reclaimed connection; no peer identity. | `streamId`, `reactorIndex`, `idleMillis`, `configuredTimeoutMillis` |
| `CommunityKernelDiagnosticsEvent` *(eu.exeris.kernel.diagnostics.KernelDiagnostics; community module, pkg-private, since v0.9 — ADR-033 §EP step 8)* | One INFO audit event per out-of-process `KernelDiagnostics` call (codes `EX-DIAG-1001..1005`, where `EX-DIAG-1005` is the `getJvmErgonomics()` runtime-ergonomics snapshot), so operators can audit who introspected the kernel. Cold path, `@StackTrace(false)`, single-phase commit. | `errorCode`, `method` |

> `AbstractMemoryAllocatorTck` and `AbstractTransportEngineTck` require `MemoryExhaustion` and
> `TransportBind` from every driver. A host that also passes the exception to a `JfrTelemetrySink` gets a
> second event for the same failure.

> The four TLS rows above are committed from `TlsStateMachine` / `OffHeapTlsEngine`, with
> `CommunityTlsHandshakeEvent` on the Community path. `TlsPhaseTransitionEvent` names the transition;
> the state machine's identity is the engine's, not a field on every phase change. `SagaLifecycleEvent`
> is absent: no kernel code commits an event of that name.

### JFR Event Pattern (Zero-Allocation)

```java
// JFR event: allocated per emission — JFR framework copies fields on commit().
// Exceptions are never on the hot-path; the single allocation here is acceptable.
// Do NOT share event instances across threads (JFR events are not thread-safe).
@jdk.jfr.Label("Memory Exhaustion")
@jdk.jfr.Category({"Exeris Kernel", "Memory"})
@jdk.jfr.StackTrace(false)  // suppress: stack trace = O(n) allocation
public final class MemoryExhaustionEvent extends jdk.jfr.Event {
    @jdk.jfr.Label("Requested Bytes")
    long requestedBytes;
    @jdk.jfr.Label("Available Bytes")
    long availableBytes;
    @jdk.jfr.Label("Allocator Name")
    String allocatorName;
}

static void emitExhaustion(long requested, long available, String name) {
    var event = new MemoryExhaustionEvent();
    event.requestedBytes = requested;
    event.availableBytes = available;
    event.allocatorName  = name;
    event.commit();
}
```

**Rule:** JFR `Event` subclasses must set `@StackTrace(false)` on all hot-path events.
Stack trace capture is O(depth) allocation — it is reserved for `LeakTracker` and `CarrierPinnedEvent` only.

### Hot-path event classes are initialised when their subsystem starts

A `jdk.jfr.Event` subclass registers itself with the JFR metadata repository from its own static
initialiser, and has to be loaded from the jar first. A virtual thread running a `<clinit>`
**cannot unmount** — the JVM reports `VM call to <class>.<clinit> on stack` — and every other virtual
thread that reaches the same class in that window blocks in `Object.wait` inside class
initialisation, pinned as well (`Waited for initialization of <class> by another thread`). JEP 491
unpinned `synchronized` and `Object.wait`; it did not unpin class initialisation. So the first emit
of a cold event class stalls a carrier, and where carriers are scarce the waiters hold the carriers
the initialiser needs.

**Turning JFR off does not avoid it.** Every emit site here is a static method — some on the event
class itself (`SomeEvent.emit(...)`), most of the nested ones on an enclosing holder that declares
several (`SecurityJfrEvents.emitPrincipalBound(...)`). Either way the `FlightRecorder.isInitialized()`
or `isEnabled()` guard inside the method runs after the class has already initialised. Measured over
103 event classes: 79 ms with a recording running, 108 ms without — what dominates is the class load,
not the JFR registration.

**A nested name warms its holder too.** JLS 12.4.1: initialising `Outer$Inner` does not initialise
`Outer`. Where the emit helper sits on the holder — nearly all of the kernel's nested event classes — the
first emit therefore still ran the holder's `<clinit>` on a virtual thread, including the
`EventType.getEventType(...)` registration `AdmissionDecisionEvent` and
`PersistenceAdmissionStageEvent` cache in a static field. `JfrEventWarmup` walks the declaring chain
with `Class.getDeclaringClass()` and initialises it outermost-first, which is the order the first
emit would have taken.

Three catalogues carry the answer, and every event class in the kernel is in exactly one of their
buckets:

| | |
|:--|:--|
| `CoreJfrEventCatalogue` (`eu.exeris.kernel.core.telemetry.jfr`) | 97 event classes — 50 warmed, 47 deliberately cold |
| `CommunityJfrEventCatalogue` (`eu.exeris.kernel.community.telemetry`) | 37 event classes — 33 warmed, 4 deliberately cold |
| `KafkaJfrEventCatalogue` (`eu.exeris.kernel.community.kafka`) | 3 event classes — all warmed, in two groups because the driver has two seams: `kafka-engine` warms at `KafkaEventEngine.start()`, `kafka-appender` at `KafkaEventStreamAppender` construction. The driver ships its own catalogue and its own guard, because the Community guard runs in the module it depends on and cannot see it |

A class is **warmed** when a virtual thread can reach it on a path that produces it concurrently —
per request, per stream, per step, per allocation. It is left **cold** when it is emitted once per
process, from a bootstrap or maintenance thread, or only by a path whose own cost dwarfs a
millisecond. Cold is a decision, not an omission: a cold event is fully supported and exactly as
observable, it simply pays its own initialisation the first time it fires. Warming everything
instead would cost upwards of 100 ms of start-up for classes a given process may never emit.

One group is cold for a second reason: the event is on a hot path, but the kernel has no seam to
warm it from. The catalogue says so per entry rather than per group, because the entries do not
share a reason and one sentence covering both was false for six of the seven:

- `AsyncTelemetryDropEvent` — nothing in the reactor constructs an `AsyncTelemetrySink` at all.
  `AsyncTelemetrySink.start` is called from `AsyncTelemetrySinkTest` and
  `CoreAsyncTelemetryRingBufferTckTest` and from nowhere else, so there is no construction site.
- The six `TelemetryJfrEvents` — a main source *does* construct the sink that emits them.
  `CommunityTelemetryProvider.createSinks` builds a `JfrTelemetrySink` whenever
  `TelemetryConfig.jfrSinkEnabled()`, and those six are exactly what that sink emits, from
  `increment`/`gauge`/`latency` and from the typed error events. What makes them cold sits one level
  further out: nothing in this kernel calls `createSinks`, nothing binds `TELEMETRY_SINKS`, and no
  `Subsystem` reports the name `telemetry`, so there is no start to hang a warm-up off. A host that
  stands the sinks up initialises them where it builds them.

The seam itself is not implemented: it belongs to the telemetry bootstrap that would call
`createSinks` (tracked in `docs/ROADMAP.md`, *Telemetry: a contract for events the kernel did not
define*). Until something in the kernel stands the sink stack up, there is nothing here to warm from.

`JfrCommitDropEvent` was in this bucket and should not have been: it
fires from `JfrEventCommitter.offer` when the ring overflows, on the same request virtual thread as
the persistence events feeding that ring, so it is warmed with the subsystem that stands the
committer up.

The warm-up runs on the thread that starts the subsystem. `SubsystemOrchestrator.doStart` warms
Core's set for the subsystem it has just started, keyed by `Subsystem.name()`; each Community
subsystem that owns a driver event group warms it from its own `start()`. Not every subsystem does:
this module declares no event class under `graph` or `persistence`, so those two carry no call. A
call for a group that does not exist resolves to an empty list on every boot and satisfies the
coverage guard while warming nothing, so the guard fails a call it can prove is a no-op.

The call sits in each subsystem rather than in a shared base class, because three subsystems
implement `Subsystem` directly and a single hook in `AbstractCommunitySubsystem` does not reach them
— memory among them, whose allocation events are the hottest path the catalogue names.
`JfrEventCatalogueCoverageTest` fails the build if a subsystem that owns a group does not warm it, in
addition to failing on an unclassified event class.

A subsystem that found no provider warms nothing, and that holds for **both** halves of the warm-up.
On the Community side every subsystem puts the call behind the check it already had — an early
return, or the condition `markRunning` takes. On the Core side the orchestrator asks
`Subsystem.isRunning()`, which is the same check `shutdown()` already trusts to decide what it has to
stop; that is only readable once `start()` has run, which is why the Core warm-up follows `start()`
rather than preceding it. It also means a subsystem that never overrides `isRunning()` loses its Core
warm-up entirely — `CommunityMemorySubsystem` did, and the same default had been costing it its
`stop()` since long before any of this. Two guards now cover that: the lifecycle TCK asserts
`isRunning()` after `start()` against what each binding declares, and an ArchUnit check requires
every concrete Community subsystem to declare the method somewhere in its own hierarchy rather than
inherit the interface default.

The warm-up call has its own `try`/`catch` inside `doStart`, separate from the one that routes a
failed `start()` to `handleFailure`. A diagnostic that throws must not mark a subsystem that started
cleanly as `FAILED`; it is logged at WARNING and the events initialise at their first emit, which is
the behaviour the warm-up improves on rather than a new failure. Without both halves behind their
checks, a kernel with `http.mode=DISABLED` loads the whole HTTP event group on its way to returning.

Warming after `start()` returns has one limit: a
subsystem that emits one of its own Core events from *inside* `start()` still initialises that class
wherever that emit lands. Transport is the one place that happens, and `NativeTcpCarrier.start()`
warms both of its groups itself for exactly that reason.

`JfrEventCatalogueCoverageTest` reads the Community call out of the `start()` that actually runs, not
out of the class, so a call left behind in `stop()` or on a dead branch does not satisfy it; it also
asserts that `doStart` carries both the Core warm-up call and the `isRunning()` check. That second
guard is structural — it reads the call graph, so it says both live in `doStart`, not that one is
nested inside the other.

An engine built without a kernel bootstrap warms its own: `NativeTcpCarrier.start()` does, because
CLIENT mode stands up no PAQS and an embedded engine has no subsystem starting it. It warms before
`initPaqs()` constructs a scheduler, so the scheduler's constructor does not repeat it — a
data-structure constructor is the wrong seam for a process-wide warm-up, and it fired on every
construction in the PAQS unit tests. The Kafka driver warms its three events at
`KafkaEventEngine.start()`, through a `JfrEventCatalogue` of its own, exactly as the other two
catalogues are built.

The catalogues hold fully-qualified **names**, not class literals: two thirds of the kernel's event
classes are package-private, so no single class can name them otherwise, and widening every one of them to
`public` to hold a warm-up list would be the worse change. Each catalogue resolves its names through
its own module's class loader, because a driver's events ship in the driver's artifact.
`JfrEventCatalogueCoverageTest` is what makes names safe — it resolves every one and matches the
union of both buckets against the event classes each module actually declares, so a new event class
that nobody classified fails the build, and so does a name left behind by a rename, a group keyed on
a subsystem name nothing reports, and a subsystem that never warms. Beyond warm-up safety, catalogue
names feed native-image reachability metadata generation: each module's reachability guard computes
the transitive enclosing-class closure for every catalogued event name and registers the resulting
types in `reachability-metadata.json`, ensuring complete JFR metadata under GraalVM without manual
reflection tables.

---

## SPI Architecture

```
TelemetryProvider (SPI interface — factory)
  │
  └─ createSinks(TelemetryConfig) → List<TelemetrySink>   // never empty; immutable list

TelemetrySink (SPI interface) — implemented by:
  ├─ [Community] JfrTelemetrySink          → writes to JFR event stream
  ├─ [Community] Slf4jTelemetrySink        → structured fallback via SLF4J + MDC
  ├─ [Community] ConsoleSink               → human-readable stdout diagnostics (optional)
  ├─ [Community] FileSink                  → human-readable file diagnostics (optional)
  ├─ [Community] PrometheusMetricsSink     → counter/gauge/latency exposition (see below)
  └─ [Core]      AsyncTelemetrySink        → async fan-out wrapper over any of the above (see below)
```

`CommunityTelemetryProvider.createSinks()` — the default Community `TelemetryProvider` — wires exactly
one of JFR or SLF4J (JFR when `TelemetryConfig.jfrSinkEnabled()`, SLF4J otherwise), plus `ConsoleSink`
and/or `FileSink` when their respective config flags request them; they are not all active
simultaneously by default. `PrometheusMetricsSink` is wired by application code directly (see
"Operational metrics export — Prometheus" below), not through this provider.

> **Why `List<TelemetrySink>` not a single sink?** `TelemetryProvider.createSinks()` returns a
> list to support fan-out (e.g., JFR + File simultaneously in Community). The list is built once at
> bootstrap and bound to `KernelProviders.TELEMETRY_SINKS`. Hot-path code iterates the pre-built
> list — zero factory calls, zero object creation per emission.

> **Note:** `eu.exeris.kernel.core.telemetry.JfrTelemetrySink` contains the full implementation. `eu.exeris.kernel.community.telemetry.JfrTelemetrySink` is a thin delegation wrapper (zero logic) that delegates to the Core implementation. New Community sinks should follow the same delegation pattern.

### ScopedValue Propagation

Both `TELEMETRY_PROVIDER` (the factory) and `TELEMETRY_SINKS` (the pre-built, ready-to-use list) are
declared as `ScopedValue` slots in `KernelProviders`, designed to be bound once during bootstrap; hot-path
subsystems are meant to use `TELEMETRY_SINKS` directly. As of this repo, no `KernelBootstrap` /
`SubsystemOrchestrator` code path actually binds either slot yet (see the Implementation Note above) —
this section describes the intended contract, which the Community TCKs (`AbstractTelemetrySinkTck`,
`AbstractTelemetryProviderTck`) exercise directly against sink/provider instances rather than through
a bootstrap-bound scope. **No static router singleton** — any static `TelemetryRouter.isEnabled()` method is banned.

> **Core-internal note:** `exeris-kernel-core` may use an internal fan-out helper to iterate over
> `TELEMETRY_SINKS`, but this is **not** an SPI type and is invisible to consumers of the public API.

```java
// ✅ CORRECT — emit to all configured sinks (no per-emission allocations):
for (TelemetrySink sink : KernelProviders.TELEMETRY_SINKS.get()) {
    sink.emit(event);
}

// ❌ BANNED (lambda captures `event` → allocates a new instance per call on some JVMs):
KernelProviders.TELEMETRY_SINKS.get()
        .forEach(sink -> sink.emit(event));

// ❌ BANNED (static singleton — violates The Wall):
TelemetryRouter.emitMetric(metric);
```

---

## Async dispatch

`AsyncTelemetrySink` (since 0.7.0) is the Core-internal asynchronous dispatcher that decouples the caller's critical path from sink fan-out. The synchronous fan-out over `KernelProviders.TELEMETRY_SINKS` remains the baseline — the async wrapper is opt-in for sites that benefit from amortising slow downstream sinks (e.g., SLF4J appenders).

### Pipeline

```
producer thread →  AsyncTelemetrySink.emit()
                       │
                       ▼
                bounded ring (heap, capacity configurable, default 4096)
                       │
                       ▼
                 dedicated VT consumer ──fan-out──→  JfrTelemetrySink
                                                  →  Slf4jTelemetrySink
                                                  →  …
```

### Drop policy

When the ring is full, `emit()` discards the incoming event (drop-newest), increments a `LongAdder` drop counter, and emits an `AsyncTelemetryDropEvent` JFR event with `sinkName`, `eventCode`, `totalDrops`, `ringCapacity`. Operators monitor this event to detect runaway emission rates and to size the ring appropriately. Drop-newest is preferred over drop-oldest because the oldest frames carry the causal context most useful for diagnosing the burst that caused the overflow.

### Metrics pass-through

`increment` / `gauge` / `latency` calls are forwarded synchronously to all wrapped sinks. These calls are already cheap (primitive args only) and asynchronous dispatch would add overhead without measurable benefit.

### Lifecycle

- Construction starts the VT consumer immediately.
- `close()` stops accepting new events, interrupts the consumer to wake it from `poll`, and waits up to the configured drain timeout (default 2 s) for in-flight events. A misbehaving downstream sink that throws on `emit()` has the `RuntimeException` swallowed by the consumer loop — `AsyncTelemetrySink` itself does not log it, but it cannot starve the consumer or other wrapped sinks; the throwing sink's own diagnostic channel (SLF4J, JFR) is expected to surface the failure.

### Validation gates

- `AsyncTelemetrySinkTest` (Core unit) covers correctness: fan-out delivery, drop counter on overflow, drain on close, metric pass-through, throwing-sink isolation, post-close emit no-op.
- `CoreAsyncTelemetryRingBufferTckTest` extends `AbstractTelemetryRingBufferTck` to prove the wrapper does not throw under 100k concurrent emissions and that `close()` returns within 100 ms after a burst; by the TCK's own class Javadoc, neither test establishes that the ring buffer retains every event without dropping under saturation, and the Core binding sizes its ring at 2x the emission count specifically to keep the drop path out of scope.
- `CoreTelemetryZeroAllocTckTest` continues to pin the underlying `JfrTelemetrySink` allocation discipline; the async wrapper inherits the contract for the caller path.

---

## Operational metrics export — Prometheus (since 0.7.0)

Operators scraping kernel metrics use the Prometheus pull model. The kernel ships two Community classes:

- **`eu.exeris.kernel.community.metrics.PrometheusMetricsSink`** — `TelemetrySink` that records counter/gauge/latency calls in concurrent maps and produces a Prometheus 0.0.4 text exposition snapshot on demand via `exposeText()`.
- **`eu.exeris.kernel.community.metrics.PrometheusMetricsHandler`** — `HttpHandler` that serves `GET /metrics` (path configurable) returning the snapshot as the HTTP response body. Path-mismatch → `404`; non-`GET` → `405` with `Allow: GET`. Pair with `HealthEndpointHandler` on the same HTTP engine.

### Why pull, not push

| Aspect | Prometheus pull (chosen) | OTLP push |
|:--|:--|:--|
| Client state | None — each scrape is stateless | Long-lived gRPC client + retry buffer |
| Dependencies | None beyond JDK | `opentelemetry-exporter-otlp` + Protobuf |
| Failure mode | Scraper observes scrape failure directly | Push retries can mask sustained failure |
| K8s integration | Pod annotation / `ServiceMonitor` | OpenTelemetry Collector sidecar |

The Community baseline ships pull because it adds zero new runtime dependencies and integrates with standard Kubernetes scraping out of the box. An Enterprise binding may add an OTLP exporter later without modifying this sink.

### Metric mapping

| `TelemetrySink` call | Prometheus type | Exposition shape |
|:--|:--|:--|
| `increment(name, delta)` | `counter` | `name <total>` |
| `gauge(name, value)` | `gauge` | `name <last_value>` |
| `latency(name, nanoseconds)` | `summary` | `name_count <count>` + `name_sum <sum>` (no quantiles in baseline) |

Latency without quantiles is intentional — streaming quantile sketches add allocation pressure on the hot path. Operators compute averages via PromQL: `rate(name_sum[1m]) / rate(name_count[1m])`. Quantiles are not implemented; they wait on a low-allocation sketch (e.g., DDSketch).

### Naming sanitisation

Caller-supplied names are mapped to the Prometheus name regex `[a-zA-Z_:][a-zA-Z0-9_:]*` — characters outside the set are replaced with `_`, and a leading digit/invalid first character is prefixed with `_`. The original name remains the lookup key in the concurrent maps so multiple `increment` calls on the same logical metric continue to accumulate as expected.

### Wiring example

```java
PrometheusMetricsSink metrics = new PrometheusMetricsSink();
List<TelemetrySink> sinks = List.of(metrics, new JfrTelemetrySink());

// ... bind sinks via KernelProviders.TELEMETRY_SINKS …

PrometheusMetricsHandler handler = new PrometheusMetricsHandler(metrics, allocator);
httpServerEngine.setHandler(handler);   // or compose into an application router
```

### Validation

- `PrometheusMetricsSinkTest` covers counter/gauge/latency exposition, sanitisation, deterministic ordering, concurrent updates (16 VTs × 1000 increments), and `close()` semantics.
- `PrometheusMetricsHandlerTest` covers routing (200/404/405), Content-Type, Content-Length, and custom paths.

---

## L0 Crash Observability — Memory-Mapped Crash Buffer (TRL-4 Requirement)

The Glass-Box in-RAM buffer used during L0 (pre-JFR) boot provides **zero durability** on a hard JVM crash.
To satisfy TRL-4 operator observability requirements, the L0 Glass-Box buffer **MUST** be backed by a
memory-mapped file. Full contract is defined in `docs/subsystems/bootstrap.md#l0-crash-observability`.

**Key points for Telemetry engineers:**

- The crash buffer uses the **same binary frame format** as `GlassBoxSerializer` (see Binary Struct Mapping above).
- Frames written to the mapped buffer use `VarHandle.releaseFence()` — not `msync` — to remain on the zero-syscall path.
  The OS page-dirty mechanism handles durability asynchronously.
- The crash buffer produces `.ring` files in the **shared `exeris-telemetry-spec` wire format**; the canonical
  open crash-file decoder (the open subset of the `exeris-enterprise-observability` decoder/forensics path)
  reads them — the kernel does not ship a second, kernel-local decoder. See the `Crash-file decoding` section below.
- **This is a hard TRL-4 requirement.** Exeris deployments without crash buffer support are limited to TRL-3 certification.

---

## Crash-file decoding — Canonical Open Decoder

> **Status: Planned / TRL-4**
> The open-core **L0 crash-buffer producer** is not yet implemented in this repo — when it lands it will
> write `.ring` files in the shared `exeris-telemetry-spec` wire format. Do not reference a decode step in
> build pipelines until the producer ships.

There is **exactly one canonical crash-file decoder** for the shared `.ring` wire format, and the kernel
does **not** ship a second, kernel-local implementation. The crash-FILE decode path is the **open** subset
of the `exeris-enterprise-observability` decoder/forensics tooling — `FrameDecoder`, `FrameValidator`, and
`CrashBufferReader` / scanner / timeline-reconstructor — consuming the neutral `exeris-telemetry-spec`
schema. The **live**-stream decode path is the Enterprise side. This file=open /
live=enterprise cut is recorded in [ADR-039](../adr/ADR-039-open-core-observability-boundary.md)
(Open-Core Observability Boundary).

The kernel's role is producer-only: the L0 crash buffer emits `.ring` files in the shared format, and the
canonical open decoder reads them. The kernel shares the `rawArgs` binary layout (Error Code Registry
above) with that decoder via `exeris-telemetry-spec` — there is no kernel-owned schema registry fork.

State vs events: live runtime *state* is read out-of-process through the `KernelDiagnostics` SPI
(ADR-033); crash *frames* / events stay in this binary Glass-Box format over `exeris-telemetry-spec`.
The two surfaces do not overlap.

### Optional build-time decode goal

If a Maven decode goal is desired for build pipelines, it MUST **wrap** the canonical open decoder rather
than reimplement it — it does not exist in the current codebase and is not part of the kernel reactor.

### Usage

```bash
# Decode a crash-buffer file with the canonical open decoder (exeris-enterprise-observability CLI)
exeris-decode /tmp/exeris-crash/kernel-12345.ring

# Decode with verbose rawArgs layout
exeris-decode --verbose /tmp/exeris-crash/kernel-12345.ring

# Decode from a Windows crash directory
exeris-decode %TEMP%\exeris-crash\kernel-12345.ring

# Filter by error domain
exeris-decode --filter EX-MEM /tmp/exeris-crash/kernel-12345.ring
```

### Output Format

Illustrative: the decoder is not part of this repository, so this block shows the shape of a
decoded frame rather than a captured run. Only a code thrown with `rawArgs` can appear with a
payload; `EX-BOOT-0001`, `EX-MEM-1002`, `EX-MEM-1003` and `EX-CFG-1004` carry none and are read from
their JFR events instead.

```
[0000000042ns] EX-BOOT-0002 [FATAL] Subsystem lifecycle failure
               rawArgs[0]: subsystemName=Flow
               rawArgs[1]: phase=INITIALIZE
               rawArgs[2]: detail=Snapshot store unreachable

[0000000107ns] EX-MEM-1001 [CRITICAL] Off-heap exhausted
               rawArgs[0]: requestedBytes=65536
               rawArgs[1]: availableBytes=4096

[0000001840ns] EX-NET-4006 [WARN] PAQS load shedding
               rawArgs[0]: transportName=CommunityTcpTransport
               rawArgs[1]: streamId=482910
```

---

## `Slf4jTelemetrySink` — SLF4J Fallback Binding

`Slf4jTelemetrySink` is the Community fallback sink for environments without JFR (e.g., container
runtimes with restricted JVM flags). It emits structured JSON lines and mirrors
canonical EX-* fields into MDC for downstream log pipelines.

| Aspect                    | Detail                                                                                                           |
|:--------------------------|:-----------------------------------------------------------------------------------------------------------------|
| **Status**                | Implemented in `exeris-kernel-community`                                                                          |
| **Role**                  | Fallback sink when `JfrTelemetrySink` cannot be used (JFR disabled/unavailable)                                  |
| **SLF4J version**         | SLF4J API 2.x                                                                                                     |
| **Dependency model**      | `exeris-kernel-community` declares `slf4j-api`; binding remains application-owned                                |
| **JSON semantics**        | JSON body with `timestamp`, `level`, `code`, `component`, `message`, `rawArgs`; MDC mirrors EX-* fields         |
| **Disclosure shaping**    | Per-emit, resolves the active `KernelProfile` via `ExceptionDisclosure::activeProfile`. PROD/TEST replace `message` with the opaque `"<errorCode> [traceId=<uuid>]"` envelope, set `rawArgs` to `[]`, and suppress the throwable forwarded to SLF4J (no stack trace). DEV forwards everything. See `docs/subsystems/exceptions.md#disclosure-rendering`. |

---

## Telemetry Lifecycle and L0 Integration

The telemetry subsystem is initialised as part of the **L1 boot layer** — after L0 (Config, Memory, Exceptions)
completes. This creates a deliberate gap: L0 subsystems cannot emit JFR events through the telemetry pipeline.

| Phase               | Telemetry Available                                    | Mechanism                                      |
|:--------------------|:-------------------------------------------------------|:-----------------------------------------------|
| **L0 boot (pre-JFR)** | ❌ JFR sink not yet bound                            | Glass-Box pre-allocated in-RAM buffer (L0-only) |
| **L1 boot**         | 🚧 Target: JFR sink bound; `KernelProviders.TELEMETRY_PROVIDER` populated | Designed as a `ScopedValue` slot bound by `KernelBootstrap`; not yet wired in this repo — see the Implementation Note above |
| **READY**           | ✅ Available Community sinks — `JfrTelemetrySink`, `Slf4jTelemetrySink`, `ConsoleSink`, `FileSink` — when application code constructs and wires them itself | Application-driven wiring today, not bootstrap-driven |
| **SHUTTING_DOWN**   | ✅ Until `releaseArenas()` call                         | Events after Arena release are lost             |

**L0 failure observability:** Any `ExerisKernelException` thrown during L0 (Config, Memory, Exceptions init)
is written to the pre-allocated Glass-Box in-RAM ring buffer. If JVM crashes before L1 completes, this
buffer is only durable if the TRL-4 memory-mapped crash buffer is active (`/tmp/exeris-crash/kernel-<pid>.ring`).
Without it, L0 crash data is lost on a hard JVM crash.

---

## Banned Patterns

| Pattern                                                      | Reason                                              | Replacement                                   |
|:-------------------------------------------------------------|:----------------------------------------------------|:----------------------------------------------|
| `String.formatted(...)` inside exception constructor         | Allocates StringBuilder                             | `rawArgs[]` primitives                        |
| `Map.of("key", value)` for metric tags on hot-path           | Creates anonymous Map class                         | Pre-allocated tag arrays or JFR fields        |
| `Logger.info("allocated {} bytes", size)` in allocation loop | SLF4J formats lazily but still allocates on enabled | JFR event with numeric fields                 |
| Static `TelemetryRouter.isEnabled()`                         | Breaks provider isolation (The Wall)                | `KernelProviders.TELEMETRY_PROVIDER.get().isEnabled()` |
| `Thread.currentThread().getStackTrace()` in hot-path events  | O(depth) object churn                               | Limit to `PARANOID` mode only                 |

---

## Testing Strategy

### Unit Tests

- Verify `rawArgs` index layout matches `KernelErrorCodes` Javadoc for every `ExerisKernelException` subclass.
- Verify `isEnabled() == false` results in zero allocations (measure via `Instrumentation.getObjectSize`).

### Integration Tests (TCK)

- `JfrTelemetrySink` correctly writes and the events are readable via `RecordingStream`.

> **TCK coverage table:**
> | TCK Abstract | Core binding | Community binding |
> |---|---|---|
> | `AbstractTelemetrySinkTck` | — | ✓ (`JfrTelemetrySinkTckTest`, `ConsoleSinkTckTest`, `Slf4jTelemetrySinkTckTest`, `FileSinkTckTest`) |
> | `AbstractTelemetryProviderTck` | — | ✓ |
> | `AbstractJfrTelemetrySinkTck` | ✓ | **MISSING** — Community wrapper not bound to typed JFR TCK |
> | `TelemetryZeroAllocTck` | ✓ | **MISSING** |
> | `TelemetryCarrierPinningTck` | — | **MISSING** |
> | `AbstractTelemetryRingBufferTck` | ✓ (`CoreAsyncTelemetryRingBufferTckTest`, since 0.7.0) | **MISSING** |
>
> Community TCK bindings for `AbstractJfrTelemetrySinkTck`, `TelemetryZeroAllocTck`, `TelemetryCarrierPinningTck`, and `AbstractTelemetryRingBufferTck` are open TCK debt.

### Load Tests

- Zero heap allocation delta (verified via `-Xverify:all` + JFR GC allocation profiler baseline).

---

## TCK Coverage

| TCK Suite | Module | Description |
|:---------|:-------|:------------|
| `AbstractTelemetrySinkTck` | `exeris-kernel-tck` | Core `TelemetrySink` contract: `emit()`, `increment()`, `gauge()`, `latency()` lifecycle |
| `AbstractTelemetryProviderTck` | `exeris-kernel-tck` | `TelemetryProvider` ServiceLoader discovery and `createSinks()` contract |
| `AbstractJfrTelemetrySinkTck` | `exeris-kernel-tck` | JFR-specific emission contract and `@StackTrace(false)` enforcement |
| `AbstractTelemetryRingBufferTck` | `exeris-kernel-tck` | Ring buffer back-pressure and off-heap write contract |
| `TelemetryZeroAllocTck` | `exeris-kernel-tck` | Hot-path zero-allocation assertion via JFR AllocationMonitor |
| `TelemetryCarrierPinningTck` | `exeris-kernel-tck` | Verifies telemetry emission does not pin Virtual Thread carrier |

Community bindings: `JfrTelemetrySinkTckTest`, `CommunityTelemetryProviderTckTest`, `FileSinkTckTest`, `Slf4jTelemetrySinkTckTest`, `ConsoleSinkTckTest` in `exeris-kernel-community`.

> **Gap:** `AbstractTelemetryRingBufferTck` has no Community-tier concrete binding. No Community concrete test exists in `exeris-kernel-community/src/test/`.

---

## Owning ADRs

- [ADR-005](../adr/ADR-005-jfr-first-telemetry-strategy.md) — JFR-First Telemetry Strategy
- [ADR-039](../adr/ADR-039-open-core-observability-boundary.md) — Open-Core Observability Boundary — Shared Telemetry Wire Contract & Crash-File Decoder Cut

## Stability

This subsystem's SPI surface (`eu.exeris.kernel.spi.telemetry.*`) is classified **stable** in the
[SPI Stability Matrix](../stability-matrix.md). See the matrix for the semver policy and TCK
coverage status.
