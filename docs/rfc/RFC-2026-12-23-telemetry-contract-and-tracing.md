---
title: "RFC-2026-12-23: How do trace context, spans, metrics and events the kernel did not define ship in 1.0?"
type: rfc
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-12-23
---

# RFC-2026-12-23: How do trace context, spans, metrics and events the kernel did not define ship in 1.0?

|                    |                                                                                   |
|:-------------------|:----------------------------------------------------------------------------------|
| **Status**         | **ACCEPTED** — Option C; to be recorded in ADR-117 (trace context) and ADR-118 (telemetry contract) |
| **Author(s)**      | Arkadiusz Przychocki                                                              |
| **Date Opened**    | 2026-12-23                                                                        |
| **Date Closed**    | 2026-12-23                                                                        |
| **Target ADR(s)**  | ADR-117 (trace context), ADR-118 (telemetry contract); amendments to [ADR-005](../adr/ADR-005-jfr-first-telemetry-strategy.md) and [ADR-032](../adr/ADR-032-http-client-request-enricher-spi.md) |
| **Affected Repos** | `exeris-kernel`; `exeris-kernel-enterprise` (drivers, flow slab layout); `exeris-sdk` and `exeris-tooling` (sdk#278, per-event trace toggles withdrawn); `exeris-docs` (ADR index, HLA capability rows) |
| **Reviewers**      | —                                                                                 |

## Question

Tracing and the wider telemetry contract ship in 1.0, and the SPI shape is fixed at `1.0.0-RC1`.
**Which surface carries trace context, which surface lets an application or capability emit telemetry
of its own, where does OTLP live, and what has to be in the SPI before RC1?**

## Context

Issue #828 asks for a request-scoped, always-on W3C trace context and a causation id that are bound by
the HTTP driver, carried on outbox events and rebound for subscribers. The ROADMAP entries
[*OTLP Metrics Export and Distributed Tracing*](../ROADMAP.md#telemetry-otlp-metrics-export-and-distributed-tracing)
and *Telemetry: a contract for events the kernel did not define* cover the rest, and the second asks
for this RFC. All three are in 1.0.

[ADR-065](../adr/ADR-065-spi-compatibility-gate.md) amendment A1.2 gates binary-incompatible changes
to `stable` surfaces from the first release candidate. `spi.telemetry`, `spi.context`, `spi.config`,
`spi.events`, `spi.flow`, `spi.persistence` and `spi.http` are all `stable`
(`tools/spi-api-diff/stability-surfaces.conf`). This RFC plans for every change to those surfaces,
additive ones included, to be in place at RC1, so that the candidate exercises the shape 1.0.0 ships.

Evidence tags used below: **[read]** read from code or documents in this tree; **[assumed]** not
verified. Nothing is **measured**: no build, test or benchmark was run for this RFC.

## Investigation

### What has a runtime consumer today

| Element | Runtime consumer in main sources [read] |
|:--|:--|
| `TelemetryProvider` | Only `CommunityProviderInventory`, which reads names and priorities for diagnostics. No caller of `createSinks` |
| `TelemetrySink` | None. Nothing binds `KernelProviders.TELEMETRY_SINKS` or `TELEMETRY_PROVIDER`; there is no `telemetry` subsystem |
| `TelemetryConfig` | Only `CommunityTelemetryProvider.createSinks`, which is uncalled |
| `PrometheusMetricsSink`, `PrometheusMetricsHandler` | Never constructed; application code wires them |
| `AsyncTelemetrySink` | `start` is called from tests only |
| `ConfigProvider.TelemetrySettings.jfrEnabled` | `CommunityMemorySubsystem` |
| `TelemetrySettings.metricsEnabled`, `tracingEnabled`, `nodeId`, `region` | None. Parsed by `CommunityConfigProvider` and read by nothing. The record's Javadoc calls only `tracingEnabled` and `region` reserved |
| `HttpClientRequestEnricher` | `KernelWebClient.addressAndEnrich` calls it. No implementation ships; `CommunityKernelContextEnricher`, which ADR-032 describes, is not in the tree |
| `EventDescriptor` | Both buses, the codecs, the outbox relay. It has no trace or causation component |
| `EventCodecContext` | Payload codecs. Format only: content type and type name |
| `EventStore.OutboxEvent` | `CommunityJdbcEventStore`, the outbox relay. No trace component |
| Outbox schema, Kafka binding | `exeris_outbox` has `isolation_ordinal` and no trace column; `KafkaIsolationHeader` is the one Exeris record header for event metadata |
| `KernelProviders` | No trace slot |

Further findings [read]:

- `ExerisKernelException.traceId()` is a random UUID minted per exception. It is not a distributed
  trace id and it is not part of `rawArgs[]`. The ROADMAP resolution text, which propagates a
  `traceId` "carried in JFR `rawArgs[]`", describes something that does not exist.
- A search for `class … extends Event` in main sources, TCK and native smoke excluded, finds more than 130 JFR
  event classes. They reach JFR only.
- `TelemetrySink.increment`, `gauge` and `latency` take a name and a number. `PrometheusMetricsSink`
  keys its maps on the name alone.
- One `TelemetryProvider` is meant to win on priority and build the whole sink list, so a capability
  cannot add an output without replacing the provider.
- Request bindings are made in one place for HTTP/1.1 and HTTP/2:
  `CommunityHttpRequestDispatcher.dispatch` and `dispatchStream`.
- `ScopedValue` bindings do not cross the kernel's thread hand-offs: `InMemoryEventBus.publish`
  starts bare virtual threads, `CommunityEventLoop` and `OutboxOrchestrator` open scopes without
  bindings, and each flow runs on a bare virtual thread (`CoreFlowRuntime.start`, ADR-082).

### Constraints

- **The Wall.** SPI types name no `jdk.jfr`, OpenTelemetry, protobuf or framework type.
- **[ADR-005](../adr/ADR-005-jfr-first-telemetry-strategy.md).** Kernel subsystems emit through JFR;
  Prometheus and OTLP "bridge from JFR"; it states that an OpenTelemetry bridge is **enterprise-tier**.
- **[ADR-039](../adr/ADR-039-open-core-observability-boundary.md).** It governs the
  `exeris-telemetry-spec` wire format: the open kernel produces `.ring` crash files, ships no decoder,
  and has no live-stream producer. It does not mention OTLP. It therefore rules out an open-core
  emitter of the enterprise live stream and a kernel-bundled decoder, and it neither permits nor
  forbids an OTLP exporter. The tier of an OTLP bridge is set by ADR-005.
- **[ADR-100](../adr/ADR-100-spi-surfaces-stable-at-1-0.md) §3.** A `stable` signature names no
  `preview` type.
- **[ADR-033](../adr/ADR-033-kernel-diagnostics-spi.md).** `KernelDiagnostics` carries no event surface.
- **[ADR-101](../adr/ADR-101-events-spi-contract-anchor.md).** Metadata crosses the broker as record
  headers and leaves both value frames byte-identical.

### W3C Trace Context rules this design has to meet

From the [W3C Recommendation](https://www.w3.org/TR/trace-context/): version `00` `traceparent` is
`version-traceid-parentid-flags` in lowercase hex; version `ff` and all-zero ids are invalid; a higher
version is parsed by its first 55 characters; an invalid `traceparent` also discards `tracestate`;
`tracestate` holds at most 32 members, at least 512 characters should be propagated, and truncation
removes whole entries. The specification warns against continuing a public caller's sampled flag
without protection, and allows restarting a trace at a trust boundary.

## Options Considered

The three options differ in how telemetry the kernel did not define gets out. Trace context
propagation is needed under each and is settled separately below.

| Criterion | A: widen `TelemetrySink` | B: JFR is the one ingestion point | C: two surfaces, one export mapping |
|:--|:--|:--|:--|
| Kernel hot path [assumed] | A sink iteration at every emit site, plus a carrier object for typed events | Unchanged at emit sites; cost moves to a consumer thread | Unchanged at kernel sites; an instrument update is a counter update on a pre-resolved series |
| The Wall | Holds if typed events are SPI records; JFR classes need a second representation | Holds; capabilities write `jdk.jfr.Event`, a JDK type | Holds; instruments are plain SPI types |
| Cardinality owner | Every sink, separately | The exporter, after the fact | The declaring instrument, enforced by one kernel registry |
| OTLP | A sink inside the kernel's fan-out | A `RecordingStream` consumer above the kernel | A consumer above the kernel reading JFR and instruments |
| Works with JFR off | Yes | No | Metrics yes; events and spans no |

### Option A: Widen the sink contract

A typed event and dimensioned metrics on `TelemetrySink`, with the kernel's JFR events routed through the
fan-out.

**Pros:** one path; every sink sees everything.

**Cons:** touches every emit site; puts a fan-out where a disabled JFR event costs one check today;
works against ADR-005; needs a sink stack that nothing builds today on paths that already run.

**Cost:** high, and concentrated in hot-path code with no benchmark yet.

### Option B: JFR as the single ingestion point

Sinks and exporters consume a `RecordingStream`. Applications emit by declaring JFR events.

**Pros:** no emit site changes; matches ADR-005 as written.

**Cons:** metrics become events that a consumer must aggregate, with dimensions read from event fields
by name; nothing bounds cardinality where the value is produced; all export stops when JFR is off;
delivery lags by the JFR flush interval [assumed]; event streaming under the native-image build
([ADR-103](../adr/ADR-103-native-image-opt-in-build.md)) is unverified [assumed].

**Cost:** low in the kernel, high in every exporter.

### Option C: Two surfaces, one export mapping

JFR stays the path for **discrete events**, kernel and application alike. A small **instrument SPI** is
added for **dimensioned metrics**. An exporter reads both and owns the mapping to the wire.

**Pros:** kernel emit sites stay as they are; an application event needs no new SPI; cardinality is
declared where the metric is declared.

**Cons:** two surfaces to document and keep consistent; typed domain events reach only consumers that
read JFR.

**Cost:** a new SPI package, a registry, a TCK and one exporter.

### Do nothing

#828 stays open, the SDK withdraws its toggles with nothing replacing them, and dimensions keep being
baked into metric names inside a frozen `TelemetrySink`.

## Testing

| What | How |
|:--|:--|
| Parse and format | Property tests over the W3C rules, including every malformed case below; no input throws |
| Propagation | `AbstractTraceContextPropagationTck`: in over HTTP, out through `publish`, `publishAndAwait`, a batch processor, the outbox relay, a flow park and resume, and an outbound call. Bound for Community and Enterprise drivers; the Kafka path runs in `kafka-integration-gate` |
| Isolation | A context never appears on a thread serving another request or event; reverting one rebind turns the case red |
| Cardinality | `AbstractMeterTck`: the series bound holds, overflow is counted, and `add` on a resolved series allocates nothing |
| Cost when off | A case in the existing zero-allocation TCKs for publish with no context bound |
| Export | A collector-container test showing one parent and child across an inbound request, an event handler and an outbound call |

The per-request cost of minting and binding cannot be judged before an implementation exists. The
fallback, if a JMH comparison shows it matters, is a configuration switch that disables minting for
requests with no inbound `traceparent`.

## Recommendation

**Option C: keep JFR as the event path, add dimensioned instruments as a separate preview SPI, keep
exporters outside SPI and Core, and put one small stable trace-context type in the SPI.**

### Why not the alternatives?

- **Option A** — pays on every kernel emit site for uniformity that only an exporter needs.
- **Option B** — sufficient for events, which is why C reuses it for them, and insufficient for metrics,
  because it leaves cardinality to whoever reads the recording.

### Trace context carrier

In `eu.exeris.kernel.spi.telemetry` (`stable`):

```java
record TraceContext(long traceIdHigh, long traceIdLow, long spanId, int traceFlags,
                    String traceState,                       // "" when absent
                    long causationIdHigh, long causationIdLow) // zero when absent
```

It is bound as `KernelProviders.TRACE_CONTEXT`. Parsing, formatting and id generation live in Core, so
drivers share one implementation. `spanId` is the current span, which becomes the outbound
`parent-id`. The trace id is the correlation id; no separate one is added.

**Causation id** names what caused the current work. During event dispatch it is the dispatched
event's `eventId`. At HTTP ingress it is the server span id widened to 128 bits. A persisted event
records the causation id bound when it was appended or published.

**`EventDescriptor` does not change.** The context does not route, `tracestate` is not a primitive,
and Core's 64-byte `EventDescriptorCodec` frame has no room for it. Handlers read the bound slot. For
`EventBatchProcessor`, which receives many events on one thread, `EventPayload` gains
`default Optional<TraceContext> traceContext()`.

### Where it is bound and how it travels

| Point | Behaviour |
|:--|:--|
| HTTP/1.1, HTTP/2 | `CommunityHttpRequestDispatcher.dispatch` and `dispatchStream` bind before authorization, so denials are correlated. A stream keeps its binding for its lifetime |
| Scheduler | `CapturedContext` captures it at submission. A one-shot job continues it; each run of a recurring job starts a new trace |
| Flow | Captured at `schedule`, held by the runtime instance, bound around every step and compensation |
| In-memory event dispatch | The bus captures at publish and binds around each handler in a new child span. Persistent events carry it through the queue on the payload |
| Outbox | `CommunityJdbcEventStore.append` reads the slot on the calling thread, as it does for the isolation ordinal. New nullable columns `traceparent`, `tracestate`, `causation_id` on `exeris_outbox` and `exeris_outbox_dlq`, through the schema ledger. `OutboxEvent` does not change. The relay puts the values on Core's `OutboxBrokerPort.OutboxEntry` |
| Kafka | Record headers `traceparent`, `tracestate`, `exeris-causation-id` (16 bytes) on the publish, appender and broker-port paths. The consumer loop binds them around the local republish. Absent or invalid means no inherited context. Raw records (`KafkaRecordChannel`) are untouched |
| Outbound HTTP | `KernelWebClient` adds `traceparent` and `tracestate` when a context is bound and the request carries none, one child span per attempt. A raw `HttpClientEngine` caller adds them itself. This amends ADR-032's opt-in rule for these two headers only |

`exeris_event_log` gains no column here: `EventStream` exposes payloads only, so nothing could read it.

**Flow persistence.** ADR-116 (durable flow, reserved) makes one `FlowSnapshot` change for 1.0. This
RFC adds one component to it, `Optional<TraceContext> traceContext`, which holds everything needed:
trace id (both halves), span id, trace flags, `tracestate`, causation id (both halves). The JDBC store
persists it as `trace_parent`, `trace_state` and `causation_id` on `exeris_saga_state`. The current
14-argument constructor stays as a bridge passing `Optional.empty()`. Unlike step identity, absence is
not a safety property: resume succeeds and carries no context. A wake caused by another trace does not
replace the flow's context; it is recorded as a link on the resume span. `opaqueState` is not used: it
belongs to the application. Record deconstruction patterns over `FlowSnapshot` break, as they did for
earlier components. How an Enterprise off-heap context slab holds up to 512 bytes of `tracestate` is
open [assumed].

### Inbound trust, malformed input, sampling, cost

**Trust.** By default the kernel adopts a valid inbound trace id and parent id, and makes its **own**
sampling decision: the inbound sampled flag is ignored. A configuration value selects
`continue` (default), `trusted` (honour the flag, for a mesh-internal listener) or `restart` (new
trace, inbound id kept as a link, `tracestate` dropped). Trace ids are never an authorization input
and never a metric attribute. No trace header is added to responses.

**Malformed input.** An invalid or repeated `traceparent` is ignored together with `tracestate`, and a
new trace starts. An over-limit `tracestate` is truncated by whole entries to 32 members and 512
characters, or dropped if it does not parse. A request is never refused for a trace header, and raw
header text is never logged. CR, LF and NUL are rejected by the HTTP/1.1 parser and, outbound, by the
enricher contract [read, ADR-032]; the HTTP/2 decode path was not checked, so the trace parser rejects
them itself.

**Sampling.** Head-based. A root decision, and the local decision for an untrusted inbound trace,
compares the locally generated span id with the configured ratio; the caller chooses the trace id, so
a decision based on it would let the caller force recording. In `trusted` mode, and between stages
inside one process, the parent's flag is followed. Sampling decides only whether spans are recorded;
context is always propagated.

**Spans.** A Core JFR event carries trace id, span id, parent span id, kind, name, start, duration and
status, committed once at the end. It is never held open across a blocking call on a virtual thread.
It is emitted only when the context is sampled and the event is enabled. `tracingEnabled` controls span
recording, not propagation.

**Cost with nothing listening** [assumed]. Per request: a header lookup, one `TraceContext`, one
`ScopedValue` binding, two random ids. No string is built unless the context leaves the process or is
persisted. With no context bound, publish and flow dispatch add one `isBound` check.

### Metrics and export

`eu.exeris.kernel.spi.metrics`, labelled **preview** at 1.0, with its own `MetricsKernelProviders`
holder so that no `stable` class names it:

- An instrument is registered with a name, unit, kind, attribute keys and a maximum series count.
- A caller resolves a series once from attribute values and updates it without allocation.
- A series beyond the bound goes to one overflow series and increments a kernel counter. The declaring
  module owns the bound; the registry enforces it. Tenant and trace identifiers are not attribute
  values.
- An exporter is discovered by `ServiceLoader` and **every** discovered one is started, so a capability
  adds an output without replacing a provider.

`TelemetrySink` keeps its current signature. The kernel needs a `telemetry` subsystem that builds the
sink stack, binds it, starts exporters and warms up the seven classes `CoreJfrEventCatalogue` holds
cold; none of that is an SPI change.

**OTLP** goes in an optional module above Core (`exeris-kernel-community-otlp`, in the manner of
`community-kafka`), reading spans and events from a JFR stream and metrics from the registry. It adds
no dependency to SPI, Core or `community`. The module is open-core.
ADR-005 is amended accordingly: it places an OpenTelemetry bridge in the enterprise tier today. The
bridge still reads from JFR and does not displace it, and ADR-039 is unaffected, because OTLP is not
the `exeris-telemetry-spec` wire format.

### What lands when

| Before the RC1 freeze (SPI shape) | RC2 or 1.0.0 |
|:--|:--|
| `TraceContext` and `KernelProviders.TRACE_CONTEXT` | OTLP exporter module and collector test |
| `EventPayload.traceContext()` default | Span emit sites beyond HTTP, event dispatch, flow step and outbound call |
| `FlowSnapshot` component, in ADR-116's single change | `trace_id` in `Slf4jTelemetrySink` output |
| `TelemetrySettings`: sampling ratio and inbound policy, with the five-argument constructor retained | Dimensioned series in `PrometheusMetricsSink` |
| `spi.metrics` and the exporter contract, with a label in `stability-surfaces.conf` | Trace columns on the event log; WebSocket binding |
| Propagation TCK and one consumer of each new contract, to test the shape | An application span API, in a preview package |

Recommended also for RC1, though no SPI depends on it: the HTTP, event, outbox, Kafka, flow and
outbound propagation paths, so the candidate exercises them.

### Risks of the recommendation

- A context type frozen with no production user may be wrong. The RC1 column's TCK and consumers are
  the mitigation.
- Accepting inbound trace ids lets a caller choose an id that collides with another trace.
- `TelemetrySettings`, `FlowSnapshot` and `EventPayload` change on `stable` surfaces shortly before the
  freeze.
- Events and spans are not exported when JFR is off.
- A third-party `EventStore` or bus propagates nothing until it reads the slot; the TCK shows this.
- ROADMAP's merge gate asks for zero allocation on both export paths. Under this design that applies to
  kernel emission; the exporter allocates on its own thread. The gate wording needs to say so.

## Decision Record

| Field                | Value |
|:---------------------|:------|
| **Outcome**          | Option C, with rulings R1 to R9 below |
| **Date**             | 2026-12-23 |
| **Resulting ADR(s)** | ADR-117 (trace context: carrier, binding, propagation, trust), ADR-118 (telemetry contract: instruments, exporters, OTLP module) |
| **Notes**            | ADR-005 is amended by R1 and ADR-032 by R4 |

**Rulings:**

- **R1. The OTLP bridge is open-core**, as an optional module above Core.
- **R2. The kernel owns propagation and ships the OTLP module.** Capabilities build on the exporter
  contract. The HLA's `exeris-caps-observability-bridge` forwards JFR to the ADR-018 wire, not to OTLP,
  and keeps that role.
- **R3. An inbound trace id is continued and sampled locally** (`continue`); `trusted` and `restart`
  are configurable.
- **R4. Outbound `traceparent` and `tracestate` are on by default**, with a per-client switch for calls
  to third parties.
- **R5. `spi.metrics` is `preview` at 1.0** and promoted in a 1.x minor.
- **R6. Batch processors read the context from a default method on `EventPayload`.**
- **R7. A context is minted when no valid one arrives, with tracing off as well.**
- **R8. Causation at HTTP ingress is the server span id** widened to 128 bits.
- **R9. `FlowSnapshot` gains the trace context inside ADR-116's single change.**

## Open questions / follow-ups

- **Enterprise flow slab.** How an off-heap context slab holds up to 512 bytes of `tracestate`. Owner:
  `exeris-kernel-enterprise`, before the `FlowSnapshot` component lands.
- **HTTP/2 header validation.** Whether the HTTP/2 decode path rejects control characters. The trace
  parser rejects them itself either way. Owner: HTTP subsystem.
- **Exception `traceId`.** It keeps its name and meaning. Log it beside the W3C trace id. Owner:
  telemetry subsystem.
- **Dormant settings.** `metricsEnabled`, `nodeId` and `region` have no consumer. The `telemetry`
  subsystem reads them, or their Javadoc says they are reserved. Owner: telemetry subsystem.
