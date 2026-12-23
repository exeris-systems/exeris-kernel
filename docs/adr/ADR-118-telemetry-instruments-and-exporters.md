---
title: "ADR-118: Add a preview instrument SPI and an exporter contract, and ship OTLP above Core"
type: adr
visibility: public
owning-repo: exeris-kernel
status: active
slug: adr/ADR-118
---

# ADR-118: Add a preview instrument SPI and an exporter contract, and ship OTLP above Core

| Attribute       | Value                                                                                     |
|:----------------|:------------------------------------------------------------------------------------------|
| **Status**      | **ACCEPTED** (2026-12-23)                                                                 |
| **Deciders**    | Arkadiusz Przychocki                                                                      |
| **Date**        | 2026-12-23                                                                                |
| **Scope**       | `kernel/telemetry`                                                                        |
| **Owning Repo** | `exeris-kernel`                                                                           |
| **Driven By**   | [RFC-2026-12-23](../rfc/RFC-2026-12-23-telemetry-contract-and-tracing.md) (Option C; rulings R1, R2 and R5) |
| **Compliance**  | [ADR-005](ADR-005-jfr-first-telemetry-strategy.md), [ADR-039](ADR-039-open-core-observability-boundary.md), [ADR-100](ADR-100-spi-surfaces-stable-at-1-0.md) |

## Context and Problem Statement

An application or capability has no supported way to emit telemetry of its own. `TelemetrySink`
takes a name and a number, so dimensions are baked into metric names, and `PrometheusMetricsSink`
keys its series on the name alone. Nothing bounds cardinality where a value is produced. One
`TelemetryProvider` wins on priority and builds the whole sink list, so an output cannot be added
without replacing it.

The stack is also not wired: no `telemetry` subsystem exists, nothing calls
`TelemetryProvider.createSinks`, and nothing binds `KernelProviders.TELEMETRY_SINKS` or
`TELEMETRY_PROVIDER`. Kernel subsystems emit JFR events, which reach JFR only.

The question this ADR answers: **which surface carries telemetry the kernel did not define, and where
the export to OTLP lives.**

## 🏁 The Decision

**JFR stays the path for discrete events. A preview SPI, `eu.exeris.kernel.spi.metrics`, adds
dimensioned instruments and an exporter contract. An exporter reads both and owns the mapping to the
wire. The kernel ships an open-core OTLP exporter as an optional module above Core.**

`TelemetrySink` keeps its signature. An application event is a `jdk.jfr.Event` subclass and needs no
new SPI.

The kernel owns trace propagation (ADR-117) and ships the OTLP module; capabilities build on the
exporter contract. `exeris-caps-observability-bridge` keeps its role of forwarding JFR to the ADR-018
wire.

### SPI surface (`preview`)

```java
package eu.exeris.kernel.spi.metrics;

public record InstrumentDescriptor(
        String name,
        String unit,
        List<String> attributeKeys,
        int maxSeries) {
    public static final int MAX_SERIES_CEILING = 10_000;
    public static final int MAX_TEXT_CHARS = 256;

    public InstrumentDescriptor;   // compact constructor, obligation 2
}

public interface MeterRegistry {
    int MAX_INSTRUMENTS = 1_024;
    int MAX_TOTAL_SERIES = 65_536;

    Instrument<Counter> counter(InstrumentDescriptor descriptor);
    Instrument<Gauge> gauge(InstrumentDescriptor descriptor);
    Instrument<Histogram> histogram(InstrumentDescriptor descriptor, long... upperBounds);
    void collect(MetricConsumer consumer);
}

public interface Instrument<S> {
    InstrumentDescriptor descriptor();
    S series(String... attributeValues);
}

public interface Counter   { void add(long delta); }
public interface Gauge     { void set(long value); }
public interface Histogram { void record(long value); }

public interface MetricConsumer {
    void counter(InstrumentDescriptor descriptor, List<String> attributeValues, boolean overflow,
                 long total);
    void gauge(InstrumentDescriptor descriptor, List<String> attributeValues, long value);
    void histogram(InstrumentDescriptor descriptor, List<String> attributeValues, boolean overflow,
                   long[] upperBounds, long[] bucketCounts, long count, long sum);
}

public record ExporterContext(ConfigProvider config, MeterRegistry meters) {}

public interface TelemetryExporter extends AutoCloseable {
    String exporterName();
    void start(ExporterContext context);
    @Override void close();
}

public final class MetricsKernelProviders {
    public static final ScopedValue<MeterRegistry> METER_REGISTRY = ScopedValue.newInstance();
    public static Optional<MeterRegistry> meterRegistry();
}
```

### Concrete obligations

1. **Label and reach.** The package is `preview` at 1.0 and promoted in a 1.x minor. It enters
   `tools/spi-api-diff/stability-surfaces.conf` and `docs/stability-matrix.md` in the commit that
   adds it. No type in a `stable` package names a type of this package, which is why the holder is
   its own class and not a `KernelProviders` slot. No signature names a `jdk.jfr`, OpenTelemetry,
   protobuf or framework type.
2. **Registration.** `name` is non-blank, `unit` non-null, `attributeKeys` non-null, copied, with no
   blank or repeated key; name and keys are at most `MAX_TEXT_CHARS` long, and `maxSeries` is from 1
   to `MAX_SERIES_CEILING`, else `IllegalArgumentException` or `NullPointerException`. The instrument
   kind is fixed by the registration method. Registering an equal definition again returns the same
   instrument; the same name with a different descriptor, kind or bounds throws
   `IllegalStateException`, and so does a new instrument past `MAX_INSTRUMENTS`. No new type is added
   to `spi.exceptions`, which is `stable`.
3. **Series and values.** `series` refuses a value count different from the key count, and a `null`
   value. A series is resolved once and held by the caller. `add`, `set` and `record` on a resolved
   series allocate nothing and are safe from any thread. A negative counter delta throws
   `IllegalArgumentException` and adds nothing. Histogram bounds are strictly ascending and
   inclusive, and may be empty. `bucketCounts` has one element more than `upperBounds` and is not
   cumulative: element `i` counts values above bound `i - 1` and at most bound `i`, and the last
   counts values above the last bound. `count` is the sum of the delivered buckets. Counter and
   histogram values are totals since registration. The arrays are valid only during the call.
4. **Cardinality.** The declaring module owns `maxSeries`; the registry enforces it, and enforces
   `MAX_TOTAL_SERIES` across instruments. A combination past either bound, or with a value longer
   than `MAX_TEXT_CHARS`, returns the instrument's overflow series. A counter or histogram overflow
   series is delivered with `overflow` set and an empty `attributeValues`. A gauge has no overflow
   value: an update through its overflow series is dropped. The kernel counter
   `exeris.metrics.overflow`, keyed by `instrument`, counts each redirected `series` call and each
   dropped gauge update. It holds at most `MAX_INSTRUMENTS` series, is outside both registry
   ceilings, and its name is refused to callers. No kernel instrument declares a tenant, principal,
   trace or span identifier as an attribute, and the registry's documentation requires the same of
   its callers.
5. **Access.** A capability or application reads `MetricsKernelProviders` where it is composed inside
   the boot scope and keeps the series. The binding is visible from `Subsystem.start()` on, not
   during `initialize()`. A handler thread is not promised it.
6. **Exporters.** Every `TelemetryExporter` found by `ServiceLoader` is started, in no promised
   order. There is no priority selection. A provider that cannot be instantiated
   (`ServiceConfigurationError`), exporter or `TelemetryProvider`, is reported through a JFR event
   and skipped. An exporter whose `start` throws is reported the same way and closed. Neither fails
   bootstrap or the other exporters, and each constructed exporter is closed exactly once. `start`
   returns without waiting on the network. Export runs on the exporter's own threads, its buffering
   is bounded, and a failed or dropped export is recorded, never thrown into emitting code. An
   exporter that has no destination configured does nothing.
7. **The `telemetry` subsystem.** It is a `FOUNDATION` subsystem with an empty `dependsOn()`: it
   reads the bound configuration and needs nothing another subsystem owns. It builds the sink stack,
   binds `TELEMETRY_PROVIDER` and `TELEMETRY_SINKS`, creates the registry, starts the exporters, and
   warms the sink-stack classes `CoreJfrEventCatalogue` holds cold. With no `TelemetryProvider` it
   binds neither slot. It changes no SPI. `TelemetrySettings.metricsEnabled`, `nodeId` and `region`
   are either read by it or documented as reserved.

   **Order.** It initialises and starts before every subsystem that can emit, and stops after them.
   The dependency graph does not give this: `SubsystemTopologicalSorter` breaks ties by name, so
   `memory` and `scheduling` would precede it, and `SubsystemOrchestrator.shutdown` runs that order
   in reverse. The orchestrator therefore adds `telemetry`, when the registry holds it, to
   every non-empty selection and places it before all other subsystems. `BootstrapSelector.none()`
   still activates nothing. No `dependsOn()` changes. Every `initialize()` runs before any
   `start()`, so an event another subsystem emits while initialising is visible to JFR and not
   promised to an exporter.

   **Sinks.** `TelemetryConfig` is built from `TelemetrySettings`: `jfrSinkEnabled` is `jfrEnabled`,
   the console and file sinks and the off-heap buffer are off, and the queue depth is that of
   `TelemetryConfig.defaults()`. `TelemetryConfig` refuses a configuration with no sink, so with
   `jfrEnabled` `false` none is built, `createSinks` is not called and neither slot is bound. The
   registry and the exporters start all the same.

   **Shutdown.** The subsystem owns the sinks it builds. It closes the exporters first, concurrently,
   each on its own virtual thread and waited for at most 5 s; then the sinks, in the same way, at
   most 2 s. The `close()` that follows a failed `start()` has the same 5 s limit. A `close()` still
   running at its deadline is abandoned and recorded in a JFR event that names it. When the boot
   fails after the subsystem initialised, the orchestrator stops it too, although it is not running.
8. **Kernel emission stays on JFR.** Kernel emit sites do not move to `TelemetrySink` or to a sink
   fan-out. Discrete events, spans included, reach an exporter through JFR; dimensioned metrics
   reach it through `collect`.
9. **OTLP module.** `exeris-kernel-community-otlp`, open-core, sits above Core in the manner of
   `exeris-kernel-community-kafka`. It reads spans and events from a JFR stream and metrics from the
   registry. SPI, Core and `exeris-kernel-community` gain no dependency on it or on any OTLP or
   protobuf library. It reads from JFR and does not displace it; it is not the
   `exeris-telemetry-spec` wire format and provides no decoder or live stream of it (ADR-039).
10. **What JFR off means.** Metrics still export; events and spans do not. The module's documentation
    says so.
11. **Allocation gate wording.** The ROADMAP merge gate that asks for zero allocation on both export
    paths is reworded to apply to kernel emission; an exporter allocates on its own threads.

## Consequences

### ✅ Positive Outcomes

- **[+] Cardinality is declared and enforced where the metric is declared.**
- **[+] A capability adds an output** without replacing a provider.
- **[+] Kernel emit sites are unchanged**, and Core gains no export dependency.
- **[+] OTLP is available in the open-core distribution.**

### ⚠️ Trade-offs

- **[-] Two surfaces** to document and keep consistent: events through JFR, metrics through the
  registry.
- **[-] Typed domain events reach only JFR consumers.**
- **[-] Events and spans are not exported when JFR is off.**
- **[-] `preview` metrics may change** within 1.x, and every capability built on them follows.

### 📋 What is NOT in scope

- Trace context, its propagation and `TelemetrySettings` sampling: ADR-117.
- Widening `TelemetrySink`.
- A diagnostics event surface on `KernelDiagnostics` (ADR-033 stands).

### 🚫 Non-Goals

- Java-agent or bytecode instrumentation.
- A log export pipeline.

### ⚠️ Risks and Assumptions

- **Assumes:** JFR event streaming works in every shipped packaging. Under the native-image build
  (ADR-103) this is not verified; the OTLP module verifies it or documents the limit.
- **Assumes:** delivery delayed by the JFR flush interval is acceptable for events and spans (not
  measured).
- **Reversed by:** a required consumer that cannot read JFR and needs typed events, or an instrument
  shape that cannot express a real capability's metric while the package is `preview`.
- **Risk:** the exporter contract is exercised only by a test exporter until the OTLP module lands.

## Cross-references

- ADR-117 (trace context): the span events an exporter reads.
- [ADR-005](ADR-005-jfr-first-telemetry-strategy.md): amended; the OTLP bridge is open-core.
- [ADR-039](ADR-039-open-core-observability-boundary.md): unaffected.
- [ADR-100](ADR-100-spi-surfaces-stable-at-1-0.md) §3: a `stable` signature names no `preview` type.
- [ADR-103](ADR-103-native-image-opt-in-build.md): event streaming in a native image.
- [docs/subsystems/telemetry.md](../subsystems/telemetry.md).

## Engineering Protocol

**Enforcement.**

| Obligation | Test |
|:--|:--|
| 1, label and reach | `StableSignatureArchitectureTest`, `spi-api-diff.sh --verify-surfaces` |
| 2, registration | `AbstractMeterTck.invalidConflictingAndExcessRegistrationsAreRefused` |
| 3, series and values | `AbstractMeterTck.resolvedSeriesUpdatesAllocateNothing`, `AbstractMeterTck.negativeDeltaIsRefused`, `AbstractMeterTck.bucketsAreInclusiveAndNotCumulative` |
| 4, cardinality | `AbstractMeterTck.seriesPastABoundOverflowAndAreFlagged`, `AbstractMeterTck.gaugeUpdatePastTheBoundIsDroppedAndCounted` |
| 5, access | `TelemetrySubsystemTest.registryIsBoundFromStart` |
| 6, discovery and failure | `TelemetrySubsystemTest.everyExporterIsStarted`, `TelemetrySubsystemTest.failedStartIsClosedOnceAndOthersRun`, `TelemetrySubsystemTest.unconstructibleProviderIsSkipped` |
| 6, exporter behaviour | `OtlpExporterTest.startReturnsWithTheCollectorUnreachable`, `OtlpExporterTest.fullBufferDropsAndRecords`, `OtlpExporterTest.noDestinationDoesNothing` |
| 7, sinks and warm-up | `TelemetrySubsystemTest.sinksAreBoundAndClosedAfterExporters`, `TelemetrySubsystemTest.noProviderBindsNeitherSlot`, `TelemetrySubsystemTest.jfrDisabledBootsAndStartsExporters`, `JfrEventCatalogueCoverageTest` |
| 7, order | `TelemetrySubsystemOrderTest.startsFirstAndStopsLastInEveryNonEmptySelection`, `TelemetrySubsystemOrderTest.noneActivatesNothing` |
| 7, shutdown | `TelemetrySubsystemTest.hangingCloseIsAbandonedAtItsDeadline`, `TelemetrySubsystemOrderTest.failedBootClosesTheSinks` |
| 8, emission stays on JFR | `KernelEmissionArchitectureTest.noEmitSiteCallsATelemetrySink` |
| 9, no dependency | a `maven-enforcer` `bannedDependencies` execution, `ban-otlp-dependencies`, on SPI, Core and `exeris-kernel-community` |
| 10, JFR off | `OtlpCollectorIT.jfrOffExportsMetricsAndNoSpans` |
| 11, allocation gate | `AbstractMeterTck.resolvedSeriesUpdatesAllocateNothing` and the existing zero-allocation TCKs |

`OtlpCollectorIT.oneTraceAcrossRequestHandlerAndCall` runs a collector container and shows one
parent and child across an inbound request, an event handler and an outbound call.

**Order of work.** Each PR is branched from the integration branch after the PRs it needs have
merged. No PR is opened on another PR's branch. `T` numbers are ADR-117's.

| PR | Content | Needs |
|:--|:--|:--|
| M1 | `spi.metrics`, its label, the Core registry, `AbstractMeterTck`, the overflow counter as first instrument | — |
| M2 | `telemetry` subsystem and its place in `SubsystemOrchestrator`, exporter discovery and lifecycle, a test exporter; the subsystem in `docs/subsystems/telemetry.md` and in the Javadoc of `BootstrapPhase` and `BootstrapSelector` | M1 |
| M3 | `exeris-kernel-community-otlp` and the collector test; ROADMAP gate wording; the OTLP text of `docs/subsystems/telemetry.md` and the metrics and tracing rows of `docs/architecture.md` | M2, T3, T4, T5 |
| M4 | Dimensioned series in `PrometheusMetricsSink` | M2 |

**Before `1.0.0-RC1` (SPI shape, required):** M1 and M2, so that the SPI, its label and one consumer
of each new contract are in the candidate.

**May follow RC1, required for `1.0.0`:** M3.

**May follow (RC2 or `1.0.0`):** M4.
