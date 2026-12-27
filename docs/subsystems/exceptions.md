---
title: "Kernel Subsystem: Exceptions (L0 Foundation)"
type: subsystem
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-25
---

# Kernel Subsystem: Exceptions (L0 Foundation)

**Physical Layout:**

- SPI: `eu.exeris.kernel.spi.exceptions.*` (Domain exceptions, Error codes, GlassBox support)
- Core: `eu.exeris.kernel.core.telemetry.*` (Error mappers, Registry)

> **Note:** `ConfigProviderException` is a nested static class inside `eu.exeris.kernel.spi.config.ConfigProvider` — it is not in the `spi.exceptions` package tree.

**Layer:** L0 (Foundation)
**Status:** Validated Architectural Prototype (TRL-3)

---

## Overview

The **Exceptions subsystem** provides a unified hierarchy and error-mapping framework designed for high-density
environments. It introduces **Zero-Allocation Telemetry** capabilities by capturing raw context without string
formatting. It implements:

- **Standardized Error Codes:** All exceptions enforce the `EX-[DOMAIN]-[ID]` format (e.g., `EX-MEM-1001`).
- **Glass Box Telemetry Support:** Base exceptions capture a `rawArgs: Object[]` payload of raw primitives (`long`,
  int`, `Enum`) instead of concatenated Strings, enabling binary crash logs to be structured and processed efficiently.
- **Centralized Error Mapper Registry:** Translates internal Kernel states to **Abstract Transport Codes**, which
  drivers later translate into protocol-specific responses (e.g., HTTP 503 or HTTP/3 `H3_EXCESSIVE_LOAD`).
- **Environment-Aware Disclosure:** PROD/TEST surface only the opaque `errorCode` + `traceId` envelope and suppress stack traces; DEV surfaces the original message, `rawArgs`, and full stack trace. The redaction policy lives in `eu.exeris.kernel.spi.exceptions.ExceptionDisclosure` and is consumed by every Community sink that produces operator-visible artifacts (see [Disclosure rendering](#disclosure-rendering) below).
- **Distributed Tracing:** Every exception automatically captures a UUID `traceId`.

---

## Core Philosophy: Every Exception is a Data Frame

- **Glass Box Pattern:** We store raw primitives (`long`, `int`, `Enum`) in `rawArgs[]`. Binary crash logs are dumped
  in nanoseconds — `StringBuilder` and `String.formatted()` are strictly banned in constructors.
- **Autoboxing on the Exception Path:** `rawArgs: Object[]` requires autoboxing primitives (e.g., `long` → `Long`)
  at the throw site — a deliberate, bounded cost accepted because exceptions are not steady-state data flow.
- **Protocol Blindness:** Core is blind to HTTP, QUIC, or Database protocols. It speaks only in the
  abstract states `TransportErrorCode` actually declares (`INTERNAL_ERROR`, `RESOURCE_EXHAUSTED`,
  `BIND_FAILURE`, `SEND_FAILURE`, `RECEIVE_TIMEOUT`, `BOOTSTRAP_FAILURE`, `SECURITY_VIOLATION`,
  `PERSISTENCE_FAILURE`, `CARRIER_PINNED`). Each Driver independently translates these to its native
  protocol codes.
- **Privacy-First Telemetry (CWE-532 Contract):** Any configuration value, connection URL, or persistence argument
  captured in `rawArgs` **MUST** be redacted or truncated by the caller before emission. Emitting raw secrets,
  credentials, or tokens into the binary telemetry dump constitutes a CWE-532 violation against the Exeris Security
  Contract. See `EX_CFG_1002` in `KernelErrorCodes.java` for the canonical example.

---

## Responsibilities

**What Exceptions SPI DOES:**

1. Define `ExerisKernelException` base class and all domain exception subclasses.
2. Enforce the presence of an `EX-` error code constant (from `KernelErrorCodes`) and `traceId` on every instance.
3. Define the `rawArgs: Object[]` structure — the binary contract between throw-site and Glass-Box decoder.

**What Exceptions Core DOES:**

1. Maintain the `ErrorMapperRegistry` mapping Kernel exceptions to generic `TransportErrorCode` enums.
2. Map external library exceptions (e.g., `SQLException`, `TimeoutException`) to Exeris domain exceptions.

---

## Standardized Error Codes (The `EX-` Prefix)

> **Source of truth:** `KernelErrorCodes.java` in `exeris-kernel-spi`. This table is a human-readable index.
> The `rawArgs` binary layout per code is defined in the Javadoc of each constant and must not diverge.

### Memory (`EX-MEM-`)

| Code          | Description             | Glass-Box Payload                               |
|:--------------|:------------------------|:------------------------------------------------|
| `EX-MEM-1001` | Off-heap Exhausted      | `[0] long reqBytes, [1] long availBytes`        |
| `EX-MEM-1002` | Buffer Leak Detected    | *(JFR-only — no rawArgs)*: never thrown; the Core leak tracker records the JFR event `eu.exeris.kernel.core.BufferLeak` with typed fields `bufferLabel` (String), `allocationStack` (String, `"<sampled>"` under `SAMPLED`), `capacityBytes` (long) |
| `EX-MEM-1003` | Peek-View Ownership Misuse | *(JFR-only — no rawArgs)*: `retain()` or `addCloseAction()` on a `peek()` view; never thrown under this code. The JFR event `eu.exeris.kernel.core.PeekViewMisuse` carries `errorCode` (String) and `callerMethod` (String, `retain` or `addCloseAction`) |

### Bootstrap (`EX-BOOT-`)

| Code           | Description                  | Glass-Box Payload                                |
|:---------------|:-----------------------------|:-------------------------------------------------|
| `EX-BOOT-0001` | DAG Cycle Detected           | *(JFR-only — no rawArgs)*: the type actually thrown, `SubsystemCircularDependencyException`, is a plain `RuntimeException`, not an `ExerisKernelException` — it carries no `rawArgs` at all. The JFR event `eu.exeris.kernel.bootstrap.CircularDependencyDetected` records `cycleMembers` as one `String`, the names from `SubsystemCircularDependencyException.cycleMembers()` joined with `", "`, plus `errorCode`. |
| `EX-BOOT-0002` | Subsystem Init Failure       | `[0] String subsystemName, [1] Phase phase (INITIALIZE\|START\|STOP), [2] String detail` — the sole thrower, `SubsystemException`, uses this fixed 3-slot layout every time. The missing-dependency abort cites the code in its message text only and carries no `rawArgs`. |
| `EX-BOOT-0003` | Subsystem Init Deadline Exceeded | `[0] String subsystemName, [1] long deadlineMs` — the sole thrower, `SubsystemInitDeadlineException`, uses this fixed 2-slot layout |
| `EX-BOOT-0004` | Memory Provider Init Failure | `[0] String providerName, [1] long reqBytes`     |
| `EX-BOOT-3001` | Telemetry Provider Failure   | `[0] String providerName, [1] String reason`     |

### Licensing / Execution Contract (`EX-LIC-`)

Thrown as `eu.exeris.kernel.spi.exceptions.contract.ContractBreachException` (an `ExerisKernelException`,
fault origin `SYSTEM`) by the Phase 0 contract gate of `KernelBootstrap.boot()` and by
`ExecutionContract.assertCapability` / `assertEnvironment` at `HARD` enforcement (ADR-088, ADR-089). A gate
refusal reaches the caller of `boot()` unwrapped, before any subsystem is initialized. After the gate, a `HARD`
breach travels like any other failure from where it is raised: from a subsystem's `initialize()` or `start()` it
is the cause of an `EX-BOOT-0002`; from `kernelMain` it reaches the caller of `boot()` unwrapped. An unknown
value of the `environment` key fails the gate earlier, as `ConfigProviderException` `EX-CFG-1002`. A manifest
that breaks the scope of the key that signed it is refused in the order the verifier checks: signature and
schema (`EX-LIC-0001`, `EX-LIC-0002`), then the scope (`EX-LIC-0009`, `EX-LIC-0010`, `EX-LIC-0011`, then
`EX-LIC-0013` for a key with a ceiling and `EX-LIC-0001` for a key without one that sets the workload envelope
to `HARD`), then the validity window (`EX-LIC-0006`, `EX-LIC-0003`).

| Code          | Description                               | Glass-Box Payload                                  |
|:--------------|:------------------------------------------|:---------------------------------------------------|
| `EX-LIC-0001` | Manifest rejected                         | `[0] String source` (file path, or `classpath:license-manifest.json`) when the manifest could not be read or exceeds 64 KiB, or when more than one distinct `license-manifest.json` is on the classpath (the message lists every URL), or `license.manifest.path` when that key is bound to a blank value; no `rawArgs` for invalid UTF-8 or JSON, a v1 schema violation (a missing `issuer` block or `keyId` included), a failed Ed25519 signature, or an embedded trust root that cannot be decoded — the message names the field or rule |
| `EX-LIC-0002` | Unknown issuer key                        | `[0] String keyId` — the manifest's `issuer.keyId` names no trusted issuer key; a missing `issuer` block or `keyId` is a schema violation, `EX-LIC-0001` |
| `EX-LIC-0003` | Manifest expired beyond grace             | `[0] String contractId, [1] Instant validUntil, [2] int gracePeriodDays` — evaluated after `validUntil + gracePeriodDays` |
| `EX-LIC-0004` | Capability not entitled (`HARD`)          | `[0] String capabilityId` |
| `EX-LIC-0005` | No manifest where an entitlement is required | `[0] String environment, [1] List<String> requiredCapabilities` (sorted) — an `EntitlementRequirement` on the classpath and no manifest, in any environment |
| `EX-LIC-0006` | Manifest not yet valid                    | `[0] String contractId, [1] Instant validFrom` — evaluated before `validFrom`; the grace period never applies here |
| `EX-LIC-0007` | Environment not authorized (`HARD`)       | `[0] String environment` |
| `EX-LIC-0008` | Invalid entitlement requirement           | `[0] String provider` — the `EntitlementRequirement` class that throws or declares `null`, nothing, a malformed capability identifier or a `null` entitlement class, or declares one identifier under a class other than the one an earlier provider declared (the second provider is named); the service name when a provider cannot be loaded. Raised in every environment |
| `EX-LIC-0009` | Environment outside the key's scope (`HARD`) | `[0] String keyId, [1] List<String> environments` outside the scope, sorted — a manifest `execution.environments` value the signing key may not authorize, or the declared environment of the running kernel. No enforcement rule softens it |
| `EX-LIC-0010` | Validity outside the key's maximum (`HARD`) | `[0] String keyId, [1] Instant issuedAt` (`null` when absent), `[2] Instant` the last instant the manifest boots (`validUntil` plus the grace period, `Instant.MAX` with no end), `[3] long maxValidityDays` — `issuer.issuedAt` missing, `validFrom` before it, `PERPETUAL_INTERNAL` or no `validUntil`, or the span from `issuedAt` to the last boot instant above the maximum; the message names the rule |
| `EX-LIC-0011` | Workload envelope above the key's ceiling, or absent (`HARD`) | `[0] String keyId, [1] long maxThroughputRps, [2] int maxConnections, [3] int growthAllowancePercent`, as read; `Long.MAX_VALUE` and `Integer.MAX_VALUE` when absent, `0` for an absent growth allowance |
| `EX-LIC-0012` | Requirement class outside the key's scope (`HARD`) | `[0] String keyId, [1] String` entitlement class identifier, `[2] String` provider class name — raised for every declared requirement, whether or not the manifest lists its capabilities |
| `EX-LIC-0013` | Rule below `HARD` under a key with a ceiling | `[0] String keyId, [1] String` rule name (`capability` or `environment`), `[2] String` level as read — a developer key's manifest may not soften the checks that keep it out of production |

### Runtime (`EX-RUN-`)

| Code          | Description             | Glass-Box Payload                                    |
|:--------------|:------------------------|:-----------------------------------------------------|
| `EX-RUN-3002` | Carrier Thread Pinning  | `[0] long blockMs, [1] String carrierThreadName`     |

### Network / Transport (`EX-NET-`)

| Code          | Description                 | Glass-Box Payload                                     |
|:--------------|:----------------------------|:------------------------------------------------------|
| `EX-NET-2001` | TLS wrap (encrypt) or handshake failure | `[0] int nativeCode, [1] String detail` — `SSL_write` path, and a failed or refused client handshake, where `[1]` is a `TlsFailureDetail` string and `[0]` what it names: the `X509_V_*` code for `peer certificate verification failed`, the `SSL_get_error` code for `handshake failed`, `-1` for the four refusals (`peer identity rejected`, `authority host is neither a DNS name nor an IP literal`, `client engine has no expected peer identity`, `bound crypto provider cannot verify an outbound peer`); see [crypto.md](crypto.md#error-codes) |
| `EX-NET-2002` | Crypto Provider Init Failure| `[0] String providerName, [1] String reason`          |
| `EX-NET-2003` | TLS unwrap (decrypt) failure| `[0] int nativeCode, [1] String detail` — `SSL_read` path |
| `EX-NET-4001` | Transport Handshake/Bind    | `[0] String transportName, [1] int port`              |
| `EX-NET-4002` | Transport Send Failure      | `[0] String transportName, [1] long bytesSent`        |
| `EX-NET-4003` | Transport Receive Timeout   | `[0] String transportName, [1] long timeoutMs`        |
| `EX-NET-4004` | Transport Engine Bootstrap  | `[0] String transportName, [1] String reason`         |
| `EX-NET-4005` | Transport Engine Start      | `[0] String transportName, [1] int port`              |
| `EX-NET-4006` | PAQS Load Shedding          | `[0] String transportName, [1] long streamId` — the exception carrier's schema (`TransportException.streamShed`, streaming stream-open path); PAQS request-edge shedding throws nothing and both paths record the JFR event `eu.exeris.kernel.core.transport.StreamShed` (`streamId`, `priority`, `shedReason`, `engineName`, `activeStreamCount`) |
| `EX-NET-4007` | Buffer Exhaustion (reserved) | *(reserved — no rawArgs)*: no kernel code path raises this code, so it publishes no layout; one is defined with its first thrower |
| `EX-NET-4008` | Transport stream closed by peer | *(no rawArgs)*: the thrower, `TransportStreamClosedException`, is an `IllegalStateException` subclass, not an `ExerisKernelException`. The remote end was observed, or the transport tore the stream down without a local close request, before the stream was closed through this endpoint. Core's PAQS records a handler ending with it as `StreamLifecycle` outcome `PEER_CLOSED`, not as a handler failure |
| `EX-NET-4009` | Transport stream closed locally | *(no rawArgs)*: same thrower; the stream was closed through this endpoint (`close()`, `reset(long)`, or the connection's `close()`) first, before any remote end was observed or any transport teardown |

### HTTP (`EX-HTTP-`, codec-level violations 4001..4006; subsystem, streaming and request-decode faults 4007..)

| Code           | Description                                  | Glass-Box Payload                      |
|:---------------|:---------------------------------------------|:---------------------------------------|
| `EX-HTTP-4001` | Huffman Decode/Encode Violation              | `[0] String detail`                    |
| `EX-HTTP-4002` | HPACK Decode Violation                       | `[0] String detail`                    |
| `EX-HTTP-4003` | HTTP/2 SETTINGS Validation                   | `[0] String settingName, [1] long actualValue, ...` |
| `EX-HTTP-4004` | HTTP/1.1 Parse Violation (malformed/DoS)     | empty (0 elements), `[0]` offending domain value (e.g. length, status code), pairs (e.g. `[0] foundLength, [1] parsedLength` or `[0] expected, [1] limit`), or triples (`[0] offset, [1] requestedEnd, [2] bufferSize`) |
| `EX-HTTP-4005` | HTTP/2 CONTINUATION Sequence Violation       | `[0] String detail`                    |
| `EX-HTTP-4006` | HTTP/2 Frame Encoding Violation              | `[0] String detail`                    |
| `EX-HTTP-4007` | HTTP Provider Bootstrap Failure, including a refused client TLS requirement (`HttpClientTls`) | `rawArgs[0]: String providerName`       |
| `EX-HTTP-4008` | HTTP Server Engine Start Failure             | `rawArgs[0]: String providerName, rawArgs[1]: int port` |
| `EX-HTTP-4009` | HTTP Client Engine Connection Failure        | `rawArgs[0]: String providerName, rawArgs[1]: String host, rawArgs[2]: int port` |
| `EX-HTTP-4010` | HTTP/2 Rapid Reset Flood Defense (CVE-2023-44487) | *(JFR-only — no rawArgs)*: unlike the codes around it, this one is never thrown; `Http2RapidResetFloodEvent` emits `resetCount: int, lastProcessedStreamId: int` directly, in this order |
| `EX-HTTP-4011` | Stream Emit After Close (ADR-043)            | `rawArgs[0]: long eventsEmitted`        |
| `EX-HTTP-4012` | Stream Principal Expired Mid-Stream (ADR-012 §5) | `rawArgs[0]: long streamAgeMillis, rawArgs[1]: long eventsEmitted` |
| `EX-HTTP-4013` | Request Body Decode Failure (caller fault → 400, ADR-036) | `rawArgs[0]: String targetTypeName, rawArgs[1]: long bodySize` |
| `EX-HTTP-4014` | WebSocket Send After Close (ADR-084 §8)      | `rawArgs[0]: long connectionAgeMillis, rawArgs[1]: long messagesSent, rawArgs[2]: int closeCode` |
| `EX-HTTP-4015` | WebSocket Protocol Violation (caller fault, RFC 6455) | `rawArgs[0]: int closeCode`             |

### Security (`EX-SEC-`)

| Code          | Description                  | Glass-Box Payload                                           |
|:--------------|:-----------------------------|:------------------------------------------------------------|
| `EX-SEC-2001` | PrincipalContext Missing      | *(no rawArgs)*                                              |
| `EX-SEC-2002` | Token Validation Failed       | `[0] String tokenType, [1] String failureReason`            |
| `EX-SEC-2003` | Insufficient Privileges       | `[0] String requiredRole`                                   |
| `EX-SEC-2004` | StorageContext Missing        | *(no rawArgs)*                                              |

### Persistence (`EX-PERS-`)

| Code           | Description                    | Glass-Box Payload                                                    |
|:---------------|:-------------------------------|:---------------------------------------------------------------------|
| `EX-PERS-5001` | Provider Bootstrap Failure     | `[0] String providerName, [1] String sanitizedConnectionUrl`         |
| `EX-PERS-5002` | Connection Pool Exhausted      | `[0] String providerName, [1] long timeoutMs, [2] int activeConns`   |
| `EX-PERS-5003` | Query Execution Failure        | `[0] String sqlState, [1] String detail`                             |
| `EX-PERS-5004` | Authentication Failure         | `[0] String authMechanism, [1] String serverMessage`                 |
| `EX-PERS-5005` | Persistence Transport Failure  | `[0] String transportName, [1] long fd, [2] int errno`               |
| `EX-PERS-5006` | Interceptor Init Failure       | `[0] String interceptorClass, [1] String isolationKey` — **or**, from `PersistenceProviderException.dedicatedDatasourceNotFound()`, `[0] String providerName, [1] String dataSourceKey`. Two shapes share this code (both `String, String`); only the message text tells them apart. |
| `EX-PERS-5007` | No Provider on Classpath       | `[0] String message`                                                 |
| `EX-PERS-5008` | Unsupported Column Type (ADR-080 §2) | `[0] String declaredTypeName, [1] Integer columnIndex, [2] String accessor` |
| `EX-PERS-5009` | Role Bypasses Row-Level Security (ADR-012 §4c.4) | `[0] String providerName, [1] String roleName, [2] String attribute` (`SUPERUSER`, `BYPASSRLS` or `SUPERUSER,BYPASSRLS`) |

### Graph (`EX-GRPH-`)

| Code           | Description                | Glass-Box Payload                                                |
|:---------------|:---------------------------|:-----------------------------------------------------------------|
| `EX-GRPH-5001` | Engine Bootstrap Failure   | `[0] String providerName, [1] String reason`                     |
| `EX-GRPH-5002` | Query Execution Failure    | `[0] String queryType, [1] String detail`                        |
| `EX-GRPH-5003` | Dual-Write Sync Failure    | `[0] String edgeType, [1] String detail`                         |
| `EX-GRPH-5004` | Path Not Found             | `[0] long sourceMost, [1] long sourceLeast, [2] long targetMost, [3] long targetLeast` |
| `EX-GRPH-5005` | Excessive Allocation       | `[0] String driverName, [1] long bytesAllocated, [2] long xfer` (reserved; not thrown) |

### Events (`EX-EVENT-`)

| Code            | Description              | Glass-Box Payload                                               |
|:----------------|:-------------------------|:----------------------------------------------------------------|
| `EX-EVENT-6001` | Generic Engine Failure   | *(no rawArgs)* — set by the message constructors of `EventEngineException` and `EventBusException`, which leave `rawArgs` empty; the diagnostic is `getMessage()`, an upstream failure is `getCause()` |
| `EX-EVENT-6002` | Queue Overflow           | `[0] String eventType, [1] long depth, [2] long capacity`       |
| `EX-EVENT-6003` | Registry Conflict        | `[0] String eventType, [1] int ordinal`                         |
| `EX-EVENT-6004` | Provider Creation Failure| `[0] String providerName, [1] String reason`                    |
| `EX-EVENT-6005` | Outbox Dead-Letter Queue | `rawArgs[0]: String eventType, rawArgs[1]: String reason, rawArgs[2]: int retryCount` |
| `EX-EVENT-6006` | Projection Handler Threw | `rawArgs[0]: String projectionName, rawArgs[1]: int eventTypeOrdinal` |
| `EX-EVENT-6007` | Event-Loop VT Uncaught Exception | `rawArgs[0]: String loopName, rawArgs[1]: String exceptionType` |
| `EX-EVENT-6008` | Append Version Conflict (ADR-049) | `[0] String streamType, [1] long expectedVersion, [2] long actualVersion` |
| `EX-EVENT-6009` | Bus Publish Failure      | `[0] int eventTypeOrdinal, [1] String reason` — the bus did not accept the event, for a reason other than a full queue; an upstream failure is `getCause()`. The kernel's bindings emit `reason` `"delivery-failed"` (the queue or broker client threw; cause attached), `"interrupted"` (interrupted while waiting for queue space; no cause, interrupt status left set), `"unregistered-type"` (ordinal not registered; no cause), `"unregistered-isolation-key"` (the bound storage context's isolation key is not registered; no cause) and `"isolation-mismatch"` (the descriptor's isolation ordinal is non-zero and does not match the bound context, or no context is bound; no cause) |
| `EX-EVENT-6010` | Event Handlers Failed    | `[0] int eventTypeOrdinal, [1] int failedHandlerCount` — `publishAndAwait` delivered the event and handlers threw; each handler's exception is in `getSuppressed()`, no cause. A retry runs again the handlers that succeeded |
| `EX-EVENT-6011` | Subscription Rejected    | `[0] String eventType` — `subscribe` could not register the handler; the in-memory bus raises it for a type not registered in the `EventRegistry`. `subscribeScoped` raises it when no storage context is bound, the bound isolation key is empty or unregistered, or the bus does not support scoped subscriptions |
| `EX-EVENT-6012` | Isolation Key Conflict   | `[0] String isolationKey, [1] int ordinal` — `IsolationKeyRegistry.register` refused a key already held under a different ordinal, or an ordinal already claimed by a different key |

### Flow / Saga (`EX-FLOW-`)

| Code           | Description               | Glass-Box Payload                                                               |
|:---------------|:--------------------------|:--------------------------------------------------------------------------------|
| `EX-FLOW-7001` | Provider Engine Failure   | `[0] String providerName, [1] String reason`                                    |
| `EX-FLOW-7002` | Engine Lifecycle Failure  | `[0] String engineName, [1] String phase, [2] String reasonCode, [3] int ctx` — **except `phase="WAKE"`, which carries five slots**: `[3] long instanceIdMost, [4] long instanceIdLeast` (since 0.12; a flow identity is 128 bits and does not fit the `int`). Read this layout by phase, not by arity; index 2 is the reason code on every phase. `phase` is one of `START`, `COMPILE`, `SCHEDULE`, `WAKE`, `OPTIMISTIC_LOCK_CONFLICT` (since 0.7), `SCHEMA_MISMATCH` (since 0.10, the phase behind eight of `FlowEngineException`'s fourteen factory methods). An instance built by a public constructor rather than a factory carries empty `rawArgs` |
| `EX-FLOW-7003` | Step Execution Failure    | `[0] String definitionName, [1] long instanceIdMost, [2] long instanceIdLeast, [3] int stepIndex, [4] String staticReasonCode ("STEP_FAILED" \| "COMPENSATION_FAILED"), [5] String causeType (cause.getClass().getName() or "none")` |
| `EX-FLOW-7004` | Registry Conflict         | `[0] int stepId, [1] String reason`                                             |

### Config (`EX-CFG-`)

| Code          | Description              | Glass-Box Payload                                                             |
|:--------------|:-------------------------|:------------------------------------------------------------------------------|
| `EX-CFG-1001` | Missing Property         | `[0] String missingKey, [1] String providerName`                              |
| `EX-CFG-1002` | Type Mismatch            | `[0] String key, [1] String expectedType, [2] String actualValue` ⚠️ redact  |
| `EX-CFG-1003` | Hot-Reload Read Error    | `[0] String filename, [1] String reason`                                      |
| `EX-CFG-1004` | Immutable Key Reload Refused | *(JFR-only — no rawArgs)*: never thrown; `DynamicConfigFileWatcher` logs the refusal at `WARNING` with this code and records the JFR event `eu.exeris.kernel.config.ImmutableReloadRefused`, whose typed fields are `file` and `key` (never the value) |

### Blob Storage (`EX-BLOB-`)

| Code            | Description                          | Glass-Box Payload                                                              |
|:----------------|:-------------------------------------|:--------------------------------------------------------------------------------|
| `EX-BLOB-8001` | Object Not Found                     | `[0] String providerName, [1] String container`                                 |
| `EX-BLOB-8002` | No Isolation Key (ADR-056 §5)        | `[0] String providerName, [1] String denyReason`                                |
| `EX-BLOB-8003` | Transfer I/O Failure                 | `[0] String providerName, [1] String container`                                 |
| `EX-BLOB-8004` | Declared/Actual Length Mismatch      | `[0] String providerName, [1] long declaredLength, [2] long actualLength`       |
| `EX-BLOB-8005` | Single-Object Ceiling Exceeded       | `[0] String providerName, [1] long declaredBytes, [2] long ceilingBytes`        |
| `EX-BLOB-8006` | Remote Store Refused                 | `[0] String providerName, [1] String container, [2] int statusCode`             |
| `EX-BLOB-8007` | No Provider on Classpath             | `[0] String component`                                                          |
| `EX-BLOB-8008` | Provider Id Does Not Resolve         | `[0] String configKey, [1] String configuredId, [2] String availableIds`        |
| `EX-BLOB-8009` | Required Configuration Key Unset     | `[0] String configKey, [1] String expected`                                     |

### Job Scheduling (`EX-JOB-`)

`9001` and `9003` are **JFR-only**: a dispatched job runs on its own thread and has no caller to
throw to, so both are recorded on `eu.exeris.kernel.scheduling.JobFailure` rather than carried on an
exception, and neither has a `rawArgs` layout. `JobFailureEvent` carries `schedulerName`, `jobName`,
`jobId`, `errorCode` and `reason` for **both** codes — `CommunityJobScheduler` calls
`emitFailure(..., EX_JOB_9001, "no-captured-context")` with a fixed reason string, and
`emitFailure(..., EX_JOB_9003, e.getClass().getName())` with the job body's thrown exception's class
name as the reason.

| Code           | Description                                | Glass-Box Payload                              |
|:---------------|:-------------------------------------------|:------------------------------------------------|
| `EX-JOB-9001` | Dispatch Refused — No Identity (ADR-057 §5) | *(JFR-only — no rawArgs)*                      |
| `EX-JOB-9002` | Submission to a Closed Scheduler            | `[0] String schedulerName, [1] String jobName` |
| `EX-JOB-9003` | Job Body Threw                              | *(JFR-only — no rawArgs)*                      |
| `EX-JOB-9004` | No Provider on Classpath                    | `[0] String component`                         |

### Diagnostics audit (`EX-DIAG-`, ADR-033)

**Not exceptions.** Each out-of-process `KernelDiagnostics` call emits one INFO-level JFR event so
operators can audit who introspected the kernel; the codes exist to name those events in the same
namespace as failures. Cold path, so emission allocation is acceptable (ADR-033 Obligation 2).

| Code            | Description                    | Glass-Box Payload |
|:----------------|:-------------------------------|:--------------------|
| `EX-DIAG-1001` | `listProviders()` invoked      | *(no rawArgs)*     |
| `EX-DIAG-1003` | `getBootstrapDag()` invoked    | *(no rawArgs)*     |
| `EX-DIAG-1004` | `describeSubsystem()` invoked  | *(no rawArgs)*     |
| `EX-DIAG-1005` | `getJvmErgonomics()` invoked   | *(no rawArgs)*     |

`EX-DIAG-1002` is a **reserved gap**, not an omission: the `listCapabilities()` method it audited was
removed pre-1.0 and the number was left rather than renumbered, so `1003..1005` stay stable.

### Unclassified (`EX-UNK-`)

| Code           | Description                                | Glass-Box Payload |
|:---------------|:-------------------------------------------|:--------------------|
| `EX-UNK-0000` | Telemetry record carried no code of its own | *(no rawArgs)*     |

---

## Fault origin — whose fault it was (ADR-083)

An error code says *what* failed. `faultOrigin()` says **who has to change something for the
operation to succeed**, which is the question a protocol adapter answers before it picks a status:

| Constant | Meaning |
|---|---|
| `FaultOrigin.CALLER` | the request, its arguments or its credentials are at fault; repeating it unchanged fails identically |
| `FaultOrigin.SYSTEM` | the runtime, its configuration or its dependencies are at fault; the caller can do nothing about it |

**`SYSTEM` is the default and an unclassified subclass keeps it.** That is what the runtime did
before the method existed, so classifying more subclasses later adds information rather than
changing behaviour. The asymmetry is deliberate: reporting a caller's mistake as a server error is a
worse message, while reporting a broken deployment as the caller's mistake hides an outage behind a
`4xx` nobody pages on.

**Classify at a catch site with `FaultOrigin.classify(throwable)`, not with `instanceof`.** A handler
catches throwables, not kernel exceptions, and anything that is not one carries no origin — guessing
one from a JDK type is how a bare `NoSuchElementException` from an unbound kernel binding came to be
answered as a bad request.

```java
} catch (RuntimeException failure) {
    respond(FaultOrigin.classify(failure) == FaultOrigin.CALLER
            ? HttpStatus.BAD_REQUEST
            : HttpStatus.INTERNAL_SERVER_ERROR);
}
```

The origin is **not** a status code. HTTP reads `CALLER` as `4xx` but picks between `400`, `401`,
`403` and `409` from the exception itself; a non-HTTP binding maps it elsewhere. Keeping status out
of the SPI is the same constraint that put status mapping on the handler in ADR-036.

Five subclasses declare `CALLER` unconditionally today — `RequestBodyDecodeException`,
`SecurityAuthenticationException`, `InsufficientPrivilegesException`,
`EventStreamAppendConflictException` (all four in `exeris-kernel-spi`), and
`eu.exeris.kernel.core.websocket.WebSocketProtocolException` in `exeris-kernel-core` — a Core-only
type (it never reaches a handler; the engine catches it itself), carrying `EX-HTTP-4015`.
`eu.exeris.kernel.core.http.http1.Http1ParseException` is one type answering for both directions,
and it takes the origin rather than defaulting to one: `CALLER` for a request this server could not
frame, because a remote client sent it, and `SYSTEM` for a response this client could not frame,
because an upstream dependency returned it. Same failure, opposite ends of a connection. There is
no origin-less constructor, so a throw site states which end it is on or does not compile, and each
inbound site is read back by a test — an origin stated per site is only as good as what checks it.
**A new subclass should state its origin when the answer is clear from its own contract, and leave
the default when it is not**; a wrong `CALLER` is worse than an unclassified `SYSTEM`.

## Code Examples

### 1. The Glass-Box Ready Exception (SPI)

// NOTE: Illustrative pseudocode — VirtualThreadPinningException is NOT present in exeris-kernel-spi. For a real SPI example, see MemoryExhaustedException.

```java
package eu.exeris.kernel.spi.exceptions;

public class VirtualThreadPinningException extends ExerisKernelException {

    public VirtualThreadPinningException(long blockTimeMs, String carrierName) {
        super(KernelErrorCodes.EX_RUN_3002, "Virtual Thread pinned the Carrier",
                blockTimeMs, carrierName);
    }
}
```

### 2. Error Mapper Registry (Core — Protocol Blindness)

// NOTE: this mirrors the real `ErrorMapperRegistry` (`exeris-kernel-core`) — it dispatches on the
// `errorCode` *string prefix*, not `instanceof`, and only to the `TransportErrorCode` values that
// enum declares. The real `mapCode` also returns `INTERNAL_ERROR` for a null or empty code.

```java
package eu.exeris.kernel.core.telemetry;

public final class ErrorMapperRegistry {

    public static TransportErrorCode map(ExerisKernelException exception) {
        if (exception == null) {
            return TransportErrorCode.INTERNAL_ERROR;
        }
        return mapCode(exception.errorCode());
    }

    static TransportErrorCode mapCode(String errorCode) {
        if (errorCode.startsWith("EX-MEM-")) {
            return TransportErrorCode.RESOURCE_EXHAUSTED; // e.g. MemoryExhaustedException
        }
        if (errorCode.startsWith("EX-SEC-")) {
            return TransportErrorCode.SECURITY_VIOLATION;  // e.g. PrincipalContextMissingException
        }
        // ... EX-NET-, EX-PERS-, EX-BOOT-, EX-RUN-, EX-CFG- each map to their own category
        return TransportErrorCode.INTERNAL_ERROR; // the default, including every EX-HTTP-* and EX-GRPH-* code
    }
}
```

> **Note:** `EX-EVENT-*` and `EX-FLOW-*` map to `INTERNAL_ERROR` explicitly, and every prefix the registry does not list
> (`EX-HTTP-*`, `EX-GRPH-*`, `EX-BLOB-*`, `EX-JOB-*`, `EX-LIC-*`, `EX-DIAG-*`, `EX-UNK-*`) falls through to it — these represent internal
> infrastructure failures not surfaced as distinct protocol-level codes.

---

## Disclosure rendering

Operator-visible artifacts (log lines, HTTP error bodies, console output) MUST be shaped by `eu.exeris.kernel.spi.exceptions.ExceptionDisclosure` so that no operational primitive leaks unless the active profile permits it. The helper is intentionally a static utility: redaction is a rendering concern at the sink boundary, never a hot-path decision.

| Helper | Contract |
|:--|:--|
| `discloseMessage(ex, profile)` | DEV → original `getMessage()`. PROD/TEST → `"<errorCode> [traceId=<uuid>]"` envelope (correlation preserved, primitives redacted). |
| `discloseRawArgs(ex, profile)` | DEV → original `rawArgs()` array reference (Glass-Box binary contract unchanged). PROD/TEST → `EMPTY_ARGS` sentinel. |
| `discloseStackTrace(profile)` | Tracks `KernelProfile.enablesFullErrorDisclosure()`. SLF4J-style sinks consult this to decide whether to forward the throwable to the underlying logger. |
| `activeProfile()` | Reads `KernelProviders.CURRENT_CONFIG.kernelSettings().profile()`. Falls back to `KernelProfile.PROD` when the slot is unbound (early bootstrap, unit tests outside a kernel scope) — PROD is the safe default. |

**Profile mapping** (from `KernelProfile`):

| Profile | `enablesFullErrorDisclosure` | Operator visible artifact |
|:--|:--|:--|
| `DEV` | `true` | message + rawArgs + stack trace |
| `TEST` | `false` | opaque envelope, redacted rawArgs, no stack trace |
| `PROD` | `false` | opaque envelope, redacted rawArgs, no stack trace |

Community bindings:

- `Slf4jTelemetrySink` resolves the active profile per emit and shapes the JSON line + throwable forwarding accordingly. The package-private 2-arg test constructor pins DEV so that existing serialization fixtures remain meaningful; production callers use the no-arg constructor which delegates to `ExceptionDisclosure::activeProfile`.
- `ConsoleSink` and `FileSink` are diagnostic-only paths; their disclosure adoption is tracked as Sprint 7 follow-up if a production deployment requires their output to be redacted.

TCK obligations:

- `AbstractDisclosureModeTck` (in `exeris-kernel-tck`) verifies the SPI helper across DEV/TEST/PROD and the unbound-scope fallback. Every binding that re-exports the helper must extend the abstract.
- `Slf4jTelemetrySinkDisclosureTest` (in `exeris-kernel-community`) pins the sink-level integration: PROD/TEST suppress the throwable and replace `rawArgs` with `[]`; DEV forwards both.

---

## Testing Strategy

### Unit Tests

- Exception construction verifies `traceId` generation.
- `KernelErrorCodes` constant assignment matches the declared `EX-` string value.
- Error mapper registry correctly maps all domain exceptions to `TransportErrorCode` enums.

### Integration Tests

- Full exception flow: throw → `ErrorMapperRegistry.map()` → respond via active Transport Driver. **(Target-state / not yet implemented)**
- Environment-aware disclosure: DEV exposes stack trace, PROD returns opaque error code only. Pinned by `AbstractDisclosureModeTck` (helper contract) and `Slf4jTelemetrySinkDisclosureTest` (sink boundary).
- Binary Glass-Box round-trip: `rawArgs[]` serialized → deserialized → fields match source primitives. **(Target-state / not yet implemented)**

---

## Summary

The Exceptions subsystem provides type-safe, traced, and environment-aware error handling. By enforcing the `EX-` code
standard, the `rawArgs` binary contract, and CWE-532 privacy rules, it ensures the Kernel leaves a structured,
low-allocation forensic trail on the ordinary throw path, and a genuinely zero-allocation one when a subclass uses the
Sentinel constructor — without coupling itself to any specific network protocol or database driver.

---

## Owning ADRs

- [ADR-083](../adr/ADR-083-exception-fault-origin.md) — A kernel exception says whose fault it is
- [ADR-088](../adr/ADR-088.link.md) / [ADR-089](../adr/ADR-089.link.md) — the `EX-LIC-` codes of the license manifest and the contract gate

## Stability

This subsystem's SPI surface (`eu.exeris.kernel.spi.exceptions.*`) is classified **stable** in the
[SPI Stability Matrix](../stability-matrix.md). See the matrix for the semver policy and TCK
coverage status.
