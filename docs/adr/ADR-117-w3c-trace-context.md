---
title: "ADR-117: Carry W3C trace context and a causation id in one scoped value"
type: adr
visibility: public
owning-repo: exeris-kernel
status: active
slug: adr/ADR-117
---

# ADR-117: Carry W3C trace context and a causation id in one scoped value

| Attribute       | Value                                                                                     |
|:----------------|:------------------------------------------------------------------------------------------|
| **Status**      | **ACCEPTED** (2026-12-23)                                                                 |
| **Deciders**    | Arkadiusz Przychocki                                                                      |
| **Date**        | 2026-12-23                                                                                |
| **Scope**       | `kernel/telemetry`                                                                        |
| **Owning Repo** | `exeris-kernel`                                                                           |
| **Driven By**   | [RFC-2026-12-23](../rfc/RFC-2026-12-23-telemetry-contract-and-tracing.md) (rulings R3, R4 and R6 to R9); issue #828 |
| **Compliance**  | [ADR-005](ADR-005-jfr-first-telemetry-strategy.md), [ADR-065](ADR-065-spi-compatibility-gate.md), [ADR-100](ADR-100-spi-surfaces-stable-at-1-0.md) |

## Context and Problem Statement

The kernel has no trace context. No SPI type carries one, `KernelProviders` has no slot for it,
`EventDescriptor`, `EventStore.OutboxEvent` and the `exeris_outbox` table hold no trace or causation
value, and `ExerisKernelException.traceId()` is a random id minted per exception. An inbound request,
the events it publishes, the flow they start and the calls that flow makes cannot be tied together.

`ScopedValue` bindings do not cross the kernel's thread hand-offs, so a context bound at ingress is
lost at the first one: `InMemoryEventBus.publish`, `CommunityEventLoop`, `OutboxOrchestrator`,
`CommunityJobScheduler` and `CoreFlowRuntime` each start their work with no inherited binding.

The surfaces involved (`spi.telemetry`, `spi.context`, `spi.config`, `spi.events`, `spi.flow`,
`spi.http`, `spi.persistence`) are `stable`, and ADR-065 gates incompatible changes to them from the
first release candidate.

The question this ADR answers: **which type carries trace and causation identity, where it is bound,
how it crosses each hand-off, and what an inbound caller is trusted with.**

## 🏁 The Decision

**One immutable `TraceContext` record, bound as `KernelProviders.TRACE_CONTEXT`, carries W3C trace
identity and a causation id. The kernel captures it at every hand-off it owns and rebinds it where
the work runs. It adopts a valid inbound trace id, makes its own sampling decision, and sends
`traceparent` and `tracestate` outbound by default.**

`EventDescriptor` does not change. Parsing, formatting and id generation live in Core, so drivers
share one implementation.

### SPI surface

```java
package eu.exeris.kernel.spi.telemetry;

public record TraceContext(
        long traceIdHigh,
        long traceIdLow,
        long spanId,
        int traceFlags,
        String traceState,
        long causationIdHigh,
        long causationIdLow) {

    public static final int FLAG_SAMPLED = 0x01;
    public static final int MAX_TRACE_STATE_CHARS = 512;
    public static final int MAX_TRACE_STATE_MEMBERS = 32;

    public TraceContext;                 // compact constructor, validation below
    public boolean isSampled();          // (traceFlags & FLAG_SAMPLED) != 0
    public boolean hasCausationId();     // (causationIdHigh | causationIdLow) != 0
    @Override public String toString();  // ids and flags; never traceState
}
```

The compact constructor refuses:

| Input | Refusal |
|:--|:--|
| `traceIdHigh` and `traceIdLow` both zero | `IllegalArgumentException` |
| `spanId == 0` | `IllegalArgumentException` |
| `traceFlags` outside `0..255` | `IllegalArgumentException` |
| `traceState == null` | `NullPointerException` (absent is `""`) |
| `traceState` longer than 512 characters, holding more than 32 comma-separated members, or holding a character outside `0x20..0x7E` | `IllegalArgumentException` |

Both causation halves zero means absent, and every value is accepted there.

```java
// eu.exeris.kernel.spi.context.KernelProviders
public static final ScopedValue<TraceContext> TRACE_CONTEXT = ScopedValue.newInstance();

// eu.exeris.kernel.spi.events.EventPayload
default Optional<TraceContext> traceContext() { return Optional.empty(); }

// eu.exeris.kernel.spi.config
public enum InboundTracePolicy { CONTINUE, TRUSTED, RESTART }

// eu.exeris.kernel.spi.config.ConfigProvider
record TelemetrySettings(
        boolean jfrEnabled,
        boolean metricsEnabled,
        boolean tracingEnabled,
        String nodeId,
        String region,
        double traceSamplingRatio,
        InboundTracePolicy inboundTracePolicy) {

    public TelemetrySettings {
        // traceSamplingRatio in [0.0, 1.0] and not NaN, else IllegalArgumentException
        // inboundTracePolicy non-null, else NullPointerException
    }

    public TelemetrySettings(boolean jfrEnabled, boolean metricsEnabled, boolean tracingEnabled,
                             String nodeId, String region) {
        this(jfrEnabled, metricsEnabled, tracingEnabled, nodeId, region,
             1.0d, InboundTracePolicy.CONTINUE);
    }
}
```

`TelemetrySettings.defaults()` keeps its current values and takes `1.0` and `CONTINUE` for the two
new components. `CommunityConfigProvider` reads them from `telemetry.traceSamplingRatio` and
`telemetry.inboundTracePolicy`.

`OutboxBrokerPort` and `OutboxEventStore` are Core interfaces; their changes are in obligation 13.

### Concrete obligations

**Carrier**

1. **SPI shape.** The types and members above, with those signatures and refusals. No SPI type named
   here references `jdk.jfr`, OpenTelemetry, protobuf or a framework type. `EventDescriptor`,
   `EventStore.OutboxEvent` and `EventStreamAppender` do not change.
2. **Every delegating payload forwards.** An `EventPayload` that wraps another forwards
   `traceContext()` or replaces it as obligation 10 says; none inherits the default by omission. This
   covers `InMemoryEventBus`'s tracking wrapper, `CommunityEventLoop`'s tracking payload and the TCK
   wrappers. `EventPayload.empty()` is shared and carries nothing, so a context travels with it only
   in a wrapper.
3. **Configuration.** `CommunityConfigProvider` builds `TelemetrySettings` with the seven-component
   constructor. A ratio that does not parse as a number or is outside the range, and an unknown
   policy name, fail bootstrap. It does not fall back to the default for either key, as it does for
   an unparseable integer.

**Parsing, trust and sampling**

4. **One parser, in Core.** It never throws on any input. Version `00` is exactly 55 characters of
   lowercase hex in `version-traceid-parentid-flags` form. Version `ff` and all-zero ids are invalid.
   A higher version is read from its first 55 characters and, if longer, is followed there by `-`.
   An invalid or repeated `traceparent` is ignored together with `tracestate`. Several `tracestate`
   fields are combined in order. The list is split at commas, spaces and tabs around each member are
   removed, empty members are skipped, and the rest are rejoined with `,` alone. A member is
   `key=value`:

   | Part | Grammar |
   |:--|:--|
   | `key` | `lcalpha 0*255(keychar)`, or `tenant "@" system` |
   | `tenant` | `(lcalpha / DIGIT) 0*240(keychar)` |
   | `system` | `lcalpha 0*13(keychar)` |
   | `keychar` | `lcalpha / DIGIT / "_" / "-" / "*" / "/"` |
   | `value` | 1 to 256 characters of `0x20..0x7E` except `,` and `=`, not ending in a space |

   A member outside the grammar, or a repeated key, drops the whole `tracestate`. An over-limit one
   is truncated by whole members, members over 128 characters first and then from the end, to 32
   members and 512 characters. CR, LF and NUL are rejected by the parser itself. No request is
   refused for a trace header, and raw header text is never logged or put in an event.
5. **Formatter.** It emits version `00` and sets only the sampled bit of the flags.
6. **Inbound policy, applied at HTTP ingress.** With no valid `traceparent`, a new trace starts
   under every policy.

   | Policy | Trace id | Inbound parent id | Inbound sampled flag | `tracestate` |
   |:--|:--|:--|:--|:--|
   | `CONTINUE` (default) | adopted | parent of the server span | ignored | kept |
   | `TRUSTED` | adopted | parent of the server span | followed | kept |
   | `RESTART` | new | kept with the inbound trace id as the server span's link | ignored | dropped |

   The policy is one value for the process and covers every HTTP listener. A process that serves a
   public listener and a mesh listener cannot trust one of them, and runs `CONTINUE` or `RESTART`.
   Every broker the kernel consumes from and every writer of the outbox tables is inside the trust
   boundary: trace id, sampled flag and causation id read from them are followed under every policy.
   A per-listener policy can be added later as a configuration key that the driver owning the
   listener reads through `ConfigProvider`, falling back to `TelemetrySettings.inboundTracePolicy`,
   so the record does not change.

7. **Sampling is head-based.** A root decision, and the local decision under `CONTINUE` and
   `RESTART`, is computed from the locally generated span id and `traceSamplingRatio`, never from the
   trace id, which a caller chooses. Ratio `1.0` samples every one and `0.0` none. While
   `tracingEnabled` is `false` a local decision is "not sampled", and no span is committed whatever
   the flag says (obligation 17). Between stages inside the kernel, and across the outbox and Kafka,
   the parent's flag is followed. Propagation, the flag included, does not depend on sampling or on
   `tracingEnabled`.
8. **A trace id is not an identity.** It is never an authorization input and never a metric
   attribute. The kernel adds no trace header to a response.

**Binding and causation**

9. **HTTP ingress.** `CommunityHttpRequestDispatcher.dispatch` and `dispatchStream` bind
   `TRACE_CONTEXT` before the route requirement is evaluated, so a denial runs under it, and before
   the handler. The binding of a stream lasts for the stream's life. The bound `spanId` is the server
   span id, and the causation id is that id widened to 128 bits (`causationIdHigh = 0`,
   `causationIdLow = spanId`). A context is minted when no valid one arrives, with tracing off too.
   Every driver that dispatches HTTP does the same. HTTP ingress and a scheduled job run
   (obligation 11) are the places that start a trace; an event publication and a flow schedule never
   do.
10. **In-memory event dispatch.** `InMemoryEventBus` and Community's queueing bus capture the bound
    slot on the publishing thread, in `publish` and `publishAndAwait`, before the queue push and
    before any handler starts. The persistent-event rule below governs what each delivery sees. What
    a delivery from the bus reports is derived from the slot at publish, never from the payload
    instance the publisher passed. `publishAndAwait` still runs handlers on the publisher's thread
    with every other binding intact; `TRACE_CONTEXT` alone is rebound per handler.

   `publish` hands each handler the published instance, so to report `H` it wraps it. That wrapper,
   and the one the queueing bus puts on a queue entry, forwards `segment`, `length`, `retain`,
   `close`, `refCount` and `isAlive` unchanged, every call to `close` included, and overrides only
   `traceContext()`. With nothing bound, `publish` wraps only a payload that itself reports a
   context, so that the delivery reports none; otherwise it passes the instance through.
11. **Scheduler.** `CapturedContext` captures the slot in `CommunityJobScheduler.submit`. A
    `JobTrigger.OneShot` run continues the captured trace and causation id under a new span. Each run
    of a `Cron` or `FixedInterval` job, and a one-shot submitted with nothing bound, starts a new
    trace with no causation id. A trace context alone does not make a job dispatchable:
    `CapturedContext.isEmpty` still considers only principal and storage context (ADR-057 §5).
12. **Outbound HTTP.** When a context is bound, `KernelWebClient` adds `traceparent`, and
    `tracestate` when non-empty, to each attempt after the enricher has run, with a new span id per
    attempt as `parent-id`. A request that already carries `traceparent` (name compared without case)
    is left alone. The per-client switch is
    `public KernelWebClient withTracePropagation(boolean enabled)`, on by default and preserved by
    `withAuthority`. A caller of `HttpClientEngine` adds the headers itself. This amends
    [ADR-032](ADR-032-http-client-request-enricher-spi.md).

**Persistence and brokers**

13. **Outbox.** `CommunityJdbcEventStore.append` reads the slot on the calling thread, as it reads
    the isolation ordinal. `exeris_outbox` and `exeris_outbox_dlq` gain nullable columns
    `traceparent`, `tracestate` and `causation_id` through the schema ledger (ADR-073), with the
    migration registered in `CommunityPersistenceEngine` and in the native-image resource metadata.
    Core's `OutboxBrokerPort.OutboxEntry` gains the context as a component, keeping its two-argument
    constructor; `CommunityJdbcOutboxEventStoreAdapter` fills it from the row.
    `OutboxEventStore` gains an overload, which `OutboxBatchFlusher` calls and the JDBC adapter
    overrides; other stores compile unchanged:

    ```java
    // eu.exeris.kernel.core.events.outbox.OutboxBrokerPort
    record OutboxEntry(EventDescriptor descriptor, EventPayload payload,
                       Optional<TraceContext> traceContext) {
        public OutboxEntry(EventDescriptor descriptor, EventPayload payload) {
            this(descriptor, payload, Optional.empty());
        }
    }

    // eu.exeris.kernel.core.events.outbox.OutboxEventStore
    default void moveToDlq(EventDescriptor descriptor, EventPayload payload, String reason,
                           Optional<TraceContext> traceContext) {
        moveToDlq(descriptor, payload, reason);
    }
    ```

    `CommunityEventBusOutboxBrokerPort` binds the entry's context around the republish. A row with no
    values, or values that do not parse, is relayed with nothing bound.
14. **Kafka.** `KafkaPublishBus`, `KafkaEventStreamAppender` and `KafkaEventBrokerPort` write the
    record headers `traceparent`, `tracestate` and `exeris-causation-id` (16 bytes, big-endian); the
    first two from the stored context, the third only when a causation id is present.
    `KafkaEventBrokerPort` runs on the outbox orchestrator's thread and takes all three from the
    `OutboxEntry`; the other two writers read the slot on the publisher's thread. Both value
    frames stay byte-identical (ADR-101). The consumer loop binds the decoded context around the
    local republish; absent or invalid headers bind nothing. `KafkaRecordChannel` records are
    untouched. The log replay path reads no header.
15. **Flow.** A flow instance takes its context once, when it is created, from the slot on the
    thread calling `schedule`. A later `schedule` for the same key neither replaces it nor adds one.
    With nothing bound the instance carries no context: nothing is minted or bound, no span is
    emitted, and `schedule` and each run add one `isBound` check or one field test, with no
    allocation. With a context, `CoreFlowRuntime` binds it around the whole run, so the kernel's own
    `FlowProgress` events carry it, and binds a new child span of it around each step and each
    compensation. Each of those costs one span id, one `TraceContext`, one `ScopedValue` binding
    and, when sampled, one span event. The causation id is the captured one. A wake made under
    another trace does not replace the context. The waker's trace id and span id, read on the thread
    calling `wake` and held with a deferred wake, are the link on the first step or compensation span
    of the run that wake launches.

    `TraceContext` is an `eu.exeris.*` object, so a tier that returns `supportsZeroGcHotPath()`
    `true` claims zero allocation for flows that carry no context, which is what `FlowZeroAllocTck`
    measures. A flow that carries one allocates per step and is outside that claim.
16. **Flow persistence.** `FlowSnapshot` gains `Optional<TraceContext> traceContext`, inside the
    single change ADR-116 makes to that record for 1.0; ADR-116 owns the resulting canonical shape.
    The fourteen-argument constructor stays and passes `Optional.empty()`. Every main-source site
    that rebuilds a snapshot passes the component on, `CoreFlowRuntime.applyHop` included, since a
    bridge call there would compile and drop it. `equals` and `hashCode` include it; `toString` never
    prints `tracestate`. The JDBC store persists `trace_parent`, `trace_state` and `causation_id` on
    `exeris_saga_state`. A snapshot without a context resumes without one; absence is never a reason
    to refuse a resume. `opaqueState` is not used.

**Spans**

17. **One JFR event per span.** A Core event, `eu.exeris.kernel.telemetry.Span`, is committed once,
    when the span ends, and never held between `begin()` and `commit()` across a blocking call on a
    virtual thread. Its event name and fields are a documented surface: `preview` until `1.0.0` and
    changed only additively after it.

    | Field | Type | Encoding |
    |:--|:--|:--|
    | `traceIdHigh`, `traceIdLow` | `long` | the two halves of the trace id |
    | `spanId` | `long` | this span |
    | `parentSpanId` | `long` | `0` when the span has no parent |
    | `kind` | `String` | `SERVER`, `CONSUMER`, `INTERNAL` or `CLIENT` |
    | `name` | `String` | bounded by what the application declares, never a raw path or an id |
    | `startEpochNanos` | `long` | wall-clock start, nanoseconds since the Unix epoch |
    | `durationNanos` | `long` | measured on the monotonic clock |
    | `status` | `String` | `OK` or `ERROR` |
    | `linkTraceIdHigh`, `linkTraceIdLow`, `linkSpanId` | `long` | all `0` when there is no link |

    | Emit site | `kind` | `spanId`, parent | `name` | `ERROR` when |
    |:--|:--|:--|:--|:--|
    | HTTP server | `SERVER` | server span id, inbound parent id; `0` under `RESTART` or with no valid `traceparent` | method, and the route pattern where one matched | the handler throws or the status is 500 or above |
    | Event delivery | `CONSUMER` | `H.spanId`, `S.spanId` | event type name | the handler or processor throws |
    | Flow step and compensation | `INTERNAL` | child span id, the flow's span id | definition name and step name | the action fails |
    | Outbound attempt | `CLIENT` | attempt span id, current span id | method | the attempt throws or the status is 400 or above |

    The JFR names `startTime`, `duration`, `eventThread` and `stackTrace` are not used as fields. The
    class is listed in `CoreJfrEventCatalogue`. A span is committed only when `tracingEnabled` is
    `true`, the context is sampled and the event is enabled.

### The persistent-event rule

Call the values captured when an event is published or appended its **stored context** `S`: the
publisher's trace id, span id, flags, `tracestate`, and the causation id that was bound for the
publisher.

1. **`S` is what is written.** The outbox row, the queue entry and the Kafka headers hold `S`. The
   causation id of a stored event therefore names what caused the event, never the event itself.
2. **A delivery runs under a derived context `H`:** the trace id, flags and `tracestate` of `S`; a
   new span id whose parent is `S.spanId`; and a causation id equal to the delivered event's
   `eventId` (`EventDescriptor.eventIdHigh`, `eventIdLow`).
3. **An `EventHandler` sees `H`** in `KernelProviders.TRACE_CONTEXT`, and `payload.traceContext()`
   returns the same value.
4. **An `EventBatchProcessor` reads `H` from each payload.** The slot is unbound on its thread,
   because one batch holds events of many traces. A processor binds `payload.traceContext()` around
   the writes it makes for that event; a write made without that binding records nothing.
5. **A handler's own writes record `H`:** the same trace id, the handler's span id, and the handled
   event's `eventId` as causation id. `S.causationId` is never copied forward.
6. **Each delivery has its own span.** Two handlers, a handler and a batch processor, or a
   redelivery see the same trace id and causation id and different span ids.
7. **No stored context means no delivery context.** An event published with nothing bound is
   delivered with `TRACE_CONTEXT` unbound and an empty `traceContext()`.

## Consequences

### ✅ Positive Outcomes

- **[+] One identifier follows the work** from an inbound request through events, the outbox, Kafka,
  flows, jobs and outbound calls, with tracing off as well.
- **[+] Causation is recoverable from stored rows** without a span backend.
- **[+] Drivers cannot drift on the wire format**: one Core parser and one TCK.

### ⚠️ Trade-offs

- **[-] Each request now pays** a header lookup, one `TraceContext`, one binding and two random ids,
  and each delivery or flow step under it allocates a child context. None of this is measured.
- **[-] Three `stable` types change shortly before the freeze** (`TelemetrySettings`,
  `FlowSnapshot`, `EventPayload`). Record patterns over the two records stop compiling.
- **[-] A caller can choose a trace id** that collides with another trace.
- **[-] A third-party bus, event store or HTTP driver propagates nothing** until it reads the slot.
- **[-] Events published and flows scheduled with nothing bound carry no context**, and nothing they
  cause joins a trace.

### 📋 What is NOT in scope

- Metrics, exporters, the OTLP module and the `telemetry` subsystem: ADR-118.
- A trace column on `exeris_event_log`: `EventStream` exposes payloads only.
- WebSocket binding and an application span API: after the RC1 surface.
- `ExerisKernelException.traceId()`: it keeps its name and meaning.

### 🚫 Non-Goals

- A separate correlation id: the trace id is it.
- Tail-based sampling.
- Refusing a request because of a trace header.

### ⚠️ Risks and Assumptions

- **Assumes:** W3C Trace Context level 1 wire format, and one `ScopedValue` rebind per hand-off.
- **Assumes:** the HTTP/2 decode path may admit control characters (not checked); obligation 4 does
  not depend on it.
- **Reversed by:** a JMH comparison showing minting costs too much on requests with no inbound
  `traceparent` (the fallback is a switch that disables minting for them), or an Enterprise context
  slab that cannot hold the flow's context.
- **Risk:** a context type frozen with no production user is wrong in a way the TCK does not show.

### Open questions

- How an Enterprise off-heap flow context slab holds up to 512 bytes of `tracestate`. It is answered
  before obligation 16 lands.

## Cross-references

- ADR-118 (telemetry instruments and exporters): reads the span events.
- ADR-116 (durable flow, number reserved): owns the `FlowSnapshot` change.
- [ADR-005](ADR-005-jfr-first-telemetry-strategy.md): spans are JFR events.
- [ADR-032](ADR-032-http-client-request-enricher-spi.md): amended for the two trace headers.
- [ADR-057](ADR-057-job-scheduler-spi.md): what a job captures and when it fails closed.
- [ADR-101](ADR-101-events-spi-contract-anchor.md): metadata crosses the broker as record headers.
- [W3C Trace Context](https://www.w3.org/TR/trace-context/).

## Engineering Protocol

**Enforcement.** `AbstractTraceContextPropagationTck` (abbreviated `Propagation` below) is bound by
Community and Enterprise drivers. `EventBusZeroAllocTck` and `FlowZeroAllocTck` publish and schedule
with nothing bound and keep their budgets.

| Obligation | Test |
|:--|:--|
| 1, SPI shape | `TraceContextTest.constructorRefusesInvalidInput` |
| 2, forwarding | `Propagation.everyDelegatingPayloadReportsItsContext` |
| 3, configuration | `TelemetrySettingsTest.refusalsAndBridgeDefaults`, `CommunityConfigProviderTest.unparseableRatioOrPolicyFailsBootstrap` |
| 4, parser | `TraceContextParserPropertyTest.noInputThrowsAndMembersFollowTheGrammar` |
| 5, formatter | `TraceContextFormatterTest.writesVersion00AndTheSampledBit` |
| 6, inbound policy | `Propagation.continueIgnoresTheInboundFlag`, `Propagation.trustedFollowsTheInboundFlag`, `Propagation.restartLinksTheInboundTraceAndSpan` (the server span has no parent) |
| 7, sampling | `TraceSamplerTest.decidesFromTheSpanIdNotTheTraceId` |
| 8, not an identity | `Propagation.responseCarriesNoTraceHeader` |
| 9, HTTP ingress | `Propagation.denialAndStreamRunUnderTheServerContext`, `Propagation.tracingOffStillMintsAndPropagates` |
| 10, event dispatch | `Propagation.publishAndAwaitRebindsOnlyTheTraceContext`, `Propagation.publishForwardsRetainAndTwoCloses` (with a context bound, a handler retains and closes twice, and the reference count reaches zero) |
| 11, scheduler | `Propagation.oneShotContinuesAndRecurringRunStartsATrace` |
| 12, outbound HTTP | `Propagation.eachAttemptCarriesItsOwnSpanId`, `KernelWebClientTest.disabledPropagationSurvivesWithAuthority`, `KernelWebClientTest.existingTraceparentIsKept` |
| 13, outbox | `Propagation.outboxRelayCarriesTheStoredContext`, `CommunityOutboxTraceTest.dlqRowKeepsTheTraceColumns` |
| 14, Kafka | `AbstractKafkaEventEngineTck.traceContextCrossesTheBroker` (in `kafka-integration-gate`), `KafkaEventBrokerPortTest.headersComeFromTheOutboxEntry` |
| 15, flow | `Propagation.flowParkAndResumeKeepsTheContext`, `Propagation.flowScheduledWithNothingBoundStaysUntraced`, `Propagation.secondScheduleKeepsTheFirstContext`, `Propagation.wakeFromAnotherTraceIsLinked` |
| 16, flow persistence | `AbstractDistributedFlowSnapshotStoreTck.traceContextRoundTrips`, `Propagation.snapshotWithoutAContextResumesUntraced`, `AbstractFlowDefinitionVersioningTck.migrationHopKeepsTheTraceContext` |
| 17, spans | `Propagation.spanEventCarriesItsFields` (read from a JFR recording), `Propagation.tracingOffCommitsNoSpanForATrustedSampledRequest`, `JfrEventCatalogueCoverageTest` |
| Persistent-event rule, clauses 1 to 7 | `Propagation.storedContextAndDeliveryContextFollowTheRule`, one nested case per clause; the clause 7 case publishes a payload that reports a context |
| No leak between requests | `Propagation.noContextAppearsOnAnotherRequestOrEvent` |

**Order of work.** Each PR is branched from the integration branch after the PRs it needs have
merged. No PR is opened on another PR's branch.

| PR | Content | Needs |
|:--|:--|:--|
| T1 | `TraceContext`, the slot, `EventPayload.traceContext()` with wrapper forwarding, Core parser, formatter and ids | — |
| T2 | `InboundTracePolicy`, `TelemetrySettings` and its configuration keys | — |
| T3 | Span event, HTTP binding, the TCK's ingress cases | T1, T2 |
| T4 | Outbound propagation in `KernelWebClient`, the switch, its span | T3 |
| T5 | Event bus and event loop, with their batch-processor TCK cases | T3 |
| T6 | Outbox columns and relay | T5 |
| T7 | Kafka headers | T5 |
| T8 | Flow binding and the `FlowSnapshot` component | T3, ADR-116's record change, the slab question |
| T9 | Scheduler | T3 |

**Before `1.0.0-RC1` (SPI shape, required):** T1, T2, T3 (the TCK and the first consumer of the
carrier), T5 (the consumer of `EventPayload.traceContext()`) and the `FlowSnapshot` component of T8,
with one consumer of each new member so the shape is exercised.

**Recommended for RC1, required for `1.0.0`:** the propagation paths of T4 and T6 to T9.

**Documentation.** T3 adds the carrier and the span event to
[docs/subsystems/telemetry.md](../subsystems/telemetry.md) and replaces the distributed-tracing row
of [docs/architecture.md](../architecture.md), which names `ExerisKernelException.traceId`. The OTLP
text of both documents changes with M3 (ADR-118).

**May follow RC1 (RC2 or `1.0.0`):** span emit sites beyond the four in obligation 17, `trace_id` in
`Slf4jTelemetrySink` output, trace columns on the event log, WebSocket binding, and an application
span API in a preview package.
