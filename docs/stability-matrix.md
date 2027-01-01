---
title: "Exeris Kernel — SPI Stability Matrix"
type: reference
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-10-28
---

# Exeris Kernel — SPI Stability Matrix

**Status:** Tracked / consumer-facing
**Applies to:** open-core kernel (`exeris-kernel-spi` surface)
**First published:** v0.9.0
**Roadmap source:** `docs/ROADMAP.md` §"SPI Stability Declaration"

---

## What this document is

This matrix is the **single authoritative declaration** of which kernel SPI surfaces are
`stable`, which are `preview`, and which are `experimental`. It is a **forward-looking signal
for consumers** — primarily `exeris-ai-bridge`, downstream host runtimes, and provider
implementors — telling them how much they can lean on each contract today and what the
compatibility intent is for v1.0.

It is **not** a present-day semver guarantee. Exeris is pre-1.0 / TRL-3, and per `CHANGELOG.md`
minor versions may still carry observable contract additions. The maturity labels below describe
**stability intent**, not a binding patch-line promise. See [Semver policy](#semver-policy) for
exactly what each label commits to.

Intent alone is not checkable, so it is paired with evidence: every release transition is diffed at
the bytecode level and published in [`release/spi-api-history.md`](./release/spi-api-history.md), and
an incompatible change to a surface declared `stable` fails CI ([ADR-065](./adr/ADR-065-spi-compatibility-gate.md)).
The gate asks that in both senses — binary *and* source. They diverge on the change a stability
promise most needs to catch: adding an abstract method to an interface is binary-compatible, since an
existing implementor's class file still links and only fails at invoke time with `AbstractMethodError`.
Checking binary compatibility alone speaks to callers and says nothing to implementors.
Consumers upgrading across several minors should start from
[`release/upgrade-0.5-to-0.10.md`](./release/upgrade-0.5-to-0.10.md).

> **One namespace, one source of truth.** When a subsystem or module doc says a surface is
> `stable` / `preview` / `experimental`, it MUST match this table. If they ever disagree,
> this table wins and the drifting doc is the bug.

---

## Maturity levels

| Level | Meaning | Compatibility intent |
|---|---|---|
| **stable** | Contract shape is settled; covered by an accepted ADR and executable TCK. Safe to build on. | Semver-binding from v1.0. Breaking change requires a major bump + deprecation window. |
| **preview** | Shape is largely settled but a known, scheduled change is still in flight (a sprint or ADR that will touch the contract). Build on it, but pin and watch the changelog. | Semver-binding from a follow-up version (typically the version that promotes it to `stable`). Breaking change is allowed pre-stable. |
| **experimental** | Seam exists but the shape is not yet exercised end-to-end or has no committed consumer. | No guarantees in any version. Use at your own risk; expect churn. |

A `mixed` package contains surfaces at more than one level — see the per-surface rows.

---

## SPI surface matrix

Package root: `eu.exeris.kernel.spi.*`. "TCK" lists the `Abstract*Tck` contract suites in
`exeris-kernel-tck` that pin observable behavior. "Enterprise overlay" notes whether a
higher-priority Enterprise provider is expected (cross-repo, `exeris-kernel-enterprise`);
this is informational and **not** a dependency of the open-core surface.

| SPI package | Level | Since | Anchor ADR | TCK coverage | Enterprise overlay |
|---|---|---|---|---|---|
| `…spi.diagnostics` | **stable** | 0.9.0 | ADR-033 | `AbstractKernelDiagnosticsTck` (+ JSON schema fixture) | `KernelDiagnosticsProvider` priority=100 (follow-up) |
| `…spi.persistence` | **stable** | 0.5.0 | ADR-012, ADR-022, ADR-080 [^rowcursor] [^scopetag] [^tenantless] | `AbstractPersistenceProviderTck`, `…EngineTck`, `…OutboxGuaranteeTck`, `AbstractRowCursorTypeSetTck`, `AbstractRlsBypassRoleCheckTck`, `AbstractDedicatedRoutingTck`, +7 | yes (slab/FFM tier) |
| `…spi.flow` | **stable** | 0.5.0 | ADR-013 [^flowterminal] | `AbstractFlowEngineTck`, `…SagaRecoveryTck`, `…IdempotencyGuardTck`, +6 | v0.11 record-component note below |

> **`spi.flow` in v0.11 — `FlowSnapshot` gains three record components.** `currentStepName` (ADR-062), `definitionVersion` (ADR-064) and `compensationStepNames` (ADR-064 amendment A5) move the canonical constructor from eleven parameters to fourteen. The 0.10.0 constructor descriptor is **restored as an overload**, so code compiled against 0.10.0 still constructs snapshots — and all three new components default to their fail-closed sentinels (`Optional.empty()`, `VERSION_ABSENT`, an empty identity array), so the bridge buys compilation and never a bypass of the resume guards those decisions added (`AbstractFlowDefinitionVersioningTck$StabilityCompatibility` asserts both halves). The intermediate twelve- and thirteen-parameter descriptors never shipped in a release, so no further bridge is owed — one overload covers the whole step from 0.10.0.
>
> `FlowMigrationState` also gains a component in A5 and deliberately gets **no** overload: the record is `@since 0.11` and carried that component in its first release, so nothing compiled against a released artifact constructs it without that component, and a bridge defaulting the identities to absent would hand a migration transform the one input the new guard exists to refuse.
>
> What the overload cannot restore, stated rather than glossed: adding a component changes the record's **component list**. Record deconstruction patterns and reflection over `RecordComponent[]` observe a different shape, and no overload can hide that — it is irreducible for a record.
>
> **No automated gate reports this.** A binary-compatibility diff (japicmp) finds nothing, because nothing was removed: the 0.10.0 constructor descriptor is still present and the new components only add accessors. A source diff of the record declaration does show the components arriving, but not that anything downstream depends on their number or order. So this row is the record — not a redundant human note ahead of a machine that would have caught it anyway.
>
> The same asymmetry governs `FlowExecutionPlanFactory.registerMigration`, added to this package in v0.11: an abstract method on an interface is *binary*-compatible (implementors link until it is invoked) and *source*-incompatible. It ships with a refusing default so implementors keep compiling — again a change no binary gate would have flagged.
> 
> **`spi.flow` in v0.12 — `FlowDefinitionBuilder.version(int)`.** Same shape, same reason: a `default` method rather than an abstract one, so out-of-tree builders keep both linking and compiling. The default *throws* instead of returning a value, which is the deliberate difference from `registerMigration`'s and `FlowExecutionPlan.definitionVersion()`'s: a builder that silently ignored a requested version would produce a v1 definition claiming to be v3 — the exact confusion ADR-064 exists to prevent. Additive in both senses the gate asks, so it passes clean; the note is here because the *behaviour* of the default is the contract, and no diff reports that.
>
> **`spi.flow` in 1.0 — `FlowSnapshot` gains five record components, `FlowSnapshotStore` eight operations (ADR-116).** `scope`, `dueAt`, `suspendedAt`, `stepAttempts` and `traceContext` move the canonical constructor from fourteen parameters to nineteen, with the fourteen-parameter one restored as an overload passing the empty values. Record deconstruction patterns stop compiling, which no binary gate reports. The new store operations are `default` methods: `supportsDurableExecution()` answers `false` and the rest throw, so an existing store keeps compiling and linking.
| `…spi.memory` | **stable** | 0.5.0 | — (foundational) | `AbstractMemoryAllocatorTck`, `…LoanedBufferTck`, `…MemoryGovernorTck`, +5 | yes (slab pools) |
| `…spi.transport` | **stable** | 0.5.0 | ADR-007 | `AbstractTransportProviderTck`, `…EngineTck`, `…StreamTck`, `…ConnectionTck`, `AbstractBootedTransportTck` | yes (`io_uring`/QUIC) |

> **`spi.transport` in 1.0 — `TransportKernelProviders`.** The slot `TRANSPORT_STREAM_HANDLER`, through which a booted application supplies its `StreamHandler`, is new in 1.0 and stable with the package; `AbstractBootedTransportTck` pins it.
>
> **`spi.transport` in v0.13 — the stream write contract and a `TransportConfig` component.** `TransportStream` states three implementor obligations that `AbstractTransportStreamTck` pins: every transition that ends a stream wakes the threads blocked in `read` or `write`; `queueWrite` never waits for the peer (the one wait it may make is for the connection to be established, `EX-NET-4003`) and releases a loan once its bytes have left the stream's queue or the stream ends, not before; `write` blocks at `TransportConfig#maxQueuedWriteBytes()` and never on an event-loop thread. A transport whose `queueWrite` sends synchronously no longer conforms. `TransportConfig` gains the component `maxQueuedWriteBytes` (ADR-071), which moves the canonical constructor from nine parameters to ten. The 0.12 nine-argument descriptor is **restored as an overload**, and it and the eight-argument bridge apply the 256 KiB default, so code compiled against 0.12 still constructs the record and is bounded. A record deconstruction pattern or reflection over the component list sees a different shape and no bridge can hide that; **no automated gate reports it**, which is why the note is here. The changes are behaviour and an additive overload, so the gate passes clean.
| `…spi.exceptions`² | **stable** | 0.5.0 | — (Glass-Box contract); ADR-083 (fault origin) [^eventbuscode] [^eventisolationcode] | `AbstractDisclosureModeTck` (+ `ExerisKernelExceptionGlassBoxTckTest` in TCK, incl. `$FaultOriginContract`) | — |
| `…spi.telemetry` | **stable** | 0.5.0 | — (Glass-Box contract) | `AbstractTelemetryProviderTck`, `…SinkTck`, `…RingBufferTck`, `…JfrTelemetrySinkTck` | yes (binary glass-box sink) |
| `…spi.bootstrap` | **stable** | 0.5.0 | ADR-007 | `AbstractBootstrapOrchestratorTck`, `…SubsystemLifecycleTck`, `…FailurePolicyTck`, `…SubsystemErrorRoutingTck`, +4 | — |
| `…spi.context` | **stable** | 0.5.0 | ADR-007 (ScopedValue propagation) | exercised via bootstrap/diagnostics TCKs | — |
| `…spi.config` | **stable**¹ | 0.5.0 | — | `AbstractConfigProviderTck`, `…DynamicConfigRegistryTck` | — |
| `…spi.contract` | **preview** | 0.13.0 | ADR-088 / ADR-089 | `AbstractExecutionContractTck`, `…LicenseManifestCryptoTck` (Tests 1–8: the key scope and the gate in every environment), `…EntitlementRequirementTck` (entitlement class); `WorkloadAdmission` by `AbstractWorkloadAdmissionTck` (HTTP) and `AbstractTransportWorkloadAdmissionTck`, bound in Community | — |
| `…spi.events` | **stable** | 0.5.0 | ADR-101 [^eventbusawait] [^eventisolation] [^eventbuspublish] | `AbstractEventBusTck`, `…EventLoopTck`, `…KafkaEventEngineTck`, +6 | — |
| `…spi.graph` | **preview** | 0.5.0 | ADR-102 [^graphpath] [^graphscope] | `AbstractGraphProviderTck`, `…GraphEngineTck`, `…GraphDialectTck`, +4 | — |
| `…spi.security` | **stable** | 0.5.0 | ADR-012, ADR-014 (RBAC) | `AbstractSecurityProviderTck`, `…RequiresRoleTck`, `…CitadelGuardTck`, +6 | — |
| `…spi.security.identity` | **stable** | 0.10.0 | ADR-040 | `AbstractIdentityProviderTck` | — |
| `…spi.crypto`⁴ | **stable** | 0.5.0 | ADR-008 (TLS engine) | `AbstractCryptoEngineTck` | yes (FFM crypto) |
| `…spi.scheduling` | **stable** | 0.11.0 | ADR-057 | `AbstractJobSchedulerTck`, `AbstractBootedSchedulingTck` | — |
| `…spi.storage.blob` | **stable** | 0.11.0 | ADR-056 | `AbstractBlobStorageTck` | — |
| `…spi.time` | **preview** | 0.12.0 | ADR-082 | — (no provider contract; `TimeSource` is bound, not discovered) | — |
| `…spi.websocket`³ | **preview** | 0.12.0 | ADR-084 | `AbstractWebSocketExchangeTck`, `…WebSocketProviderTck` | — |
| `…spi.http` | **stable** | 0.5.0 | ADR-009 / ADR-032 / ADR-034 / ADR-043 | see per-surface rows below | yes (HTTP/3 path) |
| `…spi.util` | _internal_ | 0.5.0 | — | — | — |

"Since" is the version that first shipped the surface. `…spi.http`, `…spi.security` (with
`…security.identity`), `…spi.events`, `…spi.crypto`, `…spi.scheduling` and `…spi.storage.blob` are
`stable` from 0.13.0 ([ADR-100](./adr/ADR-100-spi-surfaces-stable-at-1-0.md)); the other `stable` rows
carry that label from their first release. `…spi.contract`, `…spi.graph`, `…spi.time` and
`…spi.websocket` stay `preview`.

**Consumers waiting on promotion.** The consumers that build on a `preview` surface, so that the label
is read against who it affects (ADR-100 §4):

| `preview` surface | Consumers waiting on its promotion |
|---|---|
| `…spi.contract` | none recorded |
| `…spi.graph` | the HLA capability `contact-graph` |
| `…spi.time` | none recorded |
| `…spi.websocket` | Platform LSP and Studio (see ³) |

**Slot holders.** A `stable` signature names no `preview` type (ADR-100 §3). The `ScopedValue` slots
of the `preview` surfaces therefore live in the package that owns their type:
`…spi.contract.ContractKernelProviders` (`EXECUTION_CONTRACT`, `WORKLOAD_ADMISSION`), `…spi.graph.GraphKernelProviders`
(`GRAPH_PROVIDER`, `GRAPH_ENGINE`) and `…spi.time.TimeKernelProviders` (`TIME_SOURCE`). The graph and
time members released in 0.5 and 0.12 stay on `KernelProviders` as `@Deprecated(forRemoval = true)`
bridges that are the holders' own `ScopedValue` instances, and are removed in the first 1.0 release
candidate. `StableSignatureArchitectureTest` fails a `stable` class whose public or protected
signature names a `preview` or `experimental` type.

² `exceptions`: ADR-083 (0.12.0) added `FaultOrigin` and a non-final `ExerisKernelException.faultOrigin()`
to this `stable` surface. Both are **additive**: the method carries a default, so every existing
subclass compiles and behaves exactly as before, and the compatibility gate reports
**`stable-breaks=0` / `stable-src-breaks=0`** against `v0.11.0`. The residual risk the gate cannot
see is source-level and out-of-tree, in the same way ADR-074's was: an out-of-repo subclass that
already declares its own `faultOrigin()` with an incompatible return type would stop compiling.
Nothing in this repository does — checked, not assumed. The Glass-Box contract itself (error code,
`rawArgs`, disclosure) is unchanged and remains ADR-less by design.

³ `websocket`: `preview` for a stated reason rather than a default one. The merge gate is a
TCK and a binding, and **a contract test proves a shape is honoured, not that it survives** — for a
long-lived duplex protocol that is exactly where the two diverge. Promotion to `stable` is gated on
benchmark evidence (concurrent connections, frame throughput, backpressure under a slow reader,
teardown of a dead peer), not on the TCK going green (ADR-084 §10). Its first-party consumers —
Platform LSP and Studio — are therefore building on a surface declared to move, which is recorded
rather than left to be discovered.

⁴ `crypto`: 0.12.0 amends the javadoc of `KernelCryptoProvider#createTlsEngine`,
`TlsEngine#beginHandshake` and `CryptoProviderConfig#tcpClient()` (ADR-074 Amendment A1) and changes
no signature; the compatibility gate reports no API change. The behaviour they now state is new: a
provider that verifies server identity returns a client engine from a client configuration — which
names no peer — whose `beginHandshake` throws `TlsHandshakeException` (`EX-NET-2001`) once bound,
instead of completing unauthenticated. The Community provider does; a caller that handshakes a client
engine takes `CommunityKernelCryptoProvider#createClientTlsEngine`, which accepts the expected peer.
`beginHandshake` also names `CLOSED` as the status of a failed handshake, which it already was.

¹ `config`: `ConfigProvider` / `KernelProfile` / `Dynamic` are mature 0.5.0 contracts and treated
as `stable`. The `@Immutable` annotation + watcher-refusal semantics (since 0.9.0, v0.9 Sprint 5) are
**additive** and classified `preview` — enforced by `ImmutableConfigProcessor` (compile-time) and
`DynamicConfigFileWatcher` (runtime `EX-CFG-1004` refusal), pending a dedicated `AbstractConfigProviderTck` binding.

### `…spi.http` per-surface breakdown

> **ADR-074 added a component to two `stable` records without breaking either, and it was measured
> rather than asserted.** `HttpRequest` gained `authority` and `HttpConfig` gained
> `defaultAuthority`; both retain their previous canonical constructor as a bridge, so the SPI
> compatibility gate reports **`stable-breaks=0` / `stable-src-breaks=0`** against `v0.11.0`.
> One residual risk the gate cannot see is source-level and out-of-tree: a record **deconstruction
> pattern** (`case HttpRequest(m, p, v, h, b)`) or a `HttpRequest::new` canonical-constructor
> reference would not compile. Neither appears anywhere in this repository — checked, not assumed.
> The other is behavioural, which no signature check can see: `HttpConfig`'s bridge yields an engine
> with no default peer, and `HttpRequest`'s a request naming none, so an unaddressed request sent
> through such an engine is refused at send where v0.11 dialled `bindHost:port`. The code compiles
> unchanged and fails at its first unaddressed send; the v0.12.0 release notes' upgrade step names
> the fix (an `HttpConfig` constructor taking `defaultAuthority`, or `withAuthority` per request).

The package is `stable` as a whole; the breakdown below is informational detail on the anchor ADR and
the TCK that pins each surface.

| HTTP surface | Level | Since | Anchor ADR | TCK |
|---|---|---|---|---|
| `HttpClientEngine`, `HttpServerEngine`, `HttpProvider`, `HttpExchange`, `HttpHandler` | **stable** | 0.5.0 | ADR-009 | `AbstractHttpClientEngineTck`, `…HttpServerEngineTck`, `…HttpProviderTck`, `…HttpExchangeTck`, `…HttpHandlerTck` |
| ↳ `HttpExchange.remoteAddress()` / `remotePort()` — immediate transport peer, no forwarded-header interpretation | **stable** | 0.13.0 | ADR-009 | `AbstractHttpServerPeerAddressTck`, bound by `CommunityHttpServerPeerAddressTckTest`; `HttpRouterTest` |
| Request/response carriers: `HttpRequest`, `HttpResponse`, `HttpTypedResponse`, `HttpStatus`, `HttpMethod`, `HttpVersion`, `HttpHeader` | **stable** | 0.5.0 | ADR-009 | exercised through the engine/exchange/handler TCKs above |
| ↳ `HttpRequest.authority()` / `HttpConfig.defaultAuthority()` / `HttpClientEngine.defaultAuthority()` | **stable** | 0.12.0 | ADR-074 | `AbstractHttpClientEngineTck$PeerAddressing` (also bound to the engine a booted kernel binds, by `DeferredHttpClientEngineTckTest`), `AbstractHttpProviderLoopbackTck`, `KernelWebClientRetryTest#enricherObservesTheResolvedAuthority`, `CommunityHttpBootstrapIntegrationTest#bootedClientEnricherSeesConfiguredDefaultAuthority` (the engine a booted kernel binds) |
| ↳ `HttpClientEngine.send(HttpRequest)` server verification over TLS (`@implSpec`, javadoc only): the chain against the engine's trust and the subject alternative names against the effective authority's host — DNS against DNS entries, sent as SNI; an IP literal against IP entries, no SNI; never the common name — failing with `TlsHandshakeException` (`EX-NET-2001`) before any request byte is sent. **Behavioural change**: the Community engine verified nothing before 0.12.0 | **stable** | 0.12.0 | ADR-074 (A1) | `AbstractHttpClientTlsPeerVerificationTck`, a suite apart from `AbstractHttpClientEngineTck`, bound by `CommunityHttpClientTlsPeerVerificationTckTest`; also `CommunityTlsPeerVerificationTest`, `CommunityHttpDualSelfDialTest`. The Enterprise engine is outside it and binds no suite |
| ↳ `HttpClientEngine.send(HttpRequest)` request-body ownership: the caller of `send` keeps ownership of the request body and releases it after `send` returns or throws; the engine reads it during `send` and neither closes nor retains it | **stable** | 0.12.0 | ADR-034 (A1) | `AbstractHttpClientEngineTck$RequestBodyOwnership`, `AbstractHttpProviderLoopbackTck` |
| ↳ `HttpProvider.createClientEngine(HttpConfig, HttpClientTls)` / `HttpClientTls` — the outbound TLS requirement of one client engine; a default method that refuses a stated value, so existing providers compile unchanged | **stable** | 1.0.0 | ADR-074 (A4) | `AbstractHttpProviderTck` (the default), `AbstractHttpClientTlsRequirementTck`, bound by `CommunityHttpClientTlsRequirementTckTest` |
| `HttpConfigValidation` | _internal_ | 0.12.0 | ADR-074 | — (package-private; `HttpConfig`'s own construction-time validation, extracted rather than published) |
| Engine wiring: `HttpConfig`, `HttpMode`, `HttpKernelProviders` | **stable** | 0.5.0 | ADR-009 | `AbstractHttpProviderTck`, `…HttpProviderLoopbackTck`; the three HTTP/2 header limits (`maxHeaderBlockSize`, `maxHeaderListSize`, `maxStringLiteralSize`, ADR-071) by `AbstractHttp2HeaderLimitTck` |
| `HttpClientRequestEnricher` | **stable** | 0.8.0 | ADR-032 | `AbstractHttpClientRequestEnricherTck` |
| Body codecs: `HttpRequestBodyEncoder`, `HttpRequestBodyDecoder`, `HttpResponseBodyEncoder`, `HttpResponseBodyDecoder`, `HttpRequestBodyEncoderRegistry`, `HttpRequestBodyDecoderRegistry`, `HttpResponseBodyEncoderRegistry`, `HttpResponseBodyDecoderRegistry`, `HttpRequestEncodingContext`, `HttpRequestDecodingContext`, `HttpResponseEncodingContext`, `HttpResponseDecodingContext`, `HttpEncodedBody` | **stable** | 0.8.0 | ADR-034 / ADR-036 | `AbstractHttpRequestBodyEncoderTck`, `…RequestBodyDecoderTck`, `…ResponseBodyDecoderTck`, `…ResponseBodyEncoderTck`, `…ResponseBodyEncoderRegistryTck` (the unsupported-type cases run on no binding: Community supports every non-null type; TCK debt [#743](https://github.com/exeris-systems/exeris-kernel/issues/743)) |
| Client retry: `HttpRetryPolicy`, `RetryDecision`, `HttpAttemptOutcome` | **stable** | 0.10.0 | ADR-045 | `AbstractHttpRetryPolicyTck` |
| Route authorization: `HttpRoutePolicy`, `RouteRequirement` | **stable** | 0.11.0 | ADR-061, ADR-077 | `AbstractHttpRoutePolicyTck` |
| `HttpStreamExchange` / `HttpStreamHandler` / `StreamEvent` (SSE server-push) | **stable** | 0.10.0 | ADR-043 | `AbstractHttpStreamExchangeTck` |
| ↳ `HttpStreamExchange.remoteAddress()` / `remotePort()` — the same peer contract as `HttpExchange`'s pair | **stable** | 0.13.0 | ADR-043 | `HttpStreamEnginePeerTest` (Core), `PathParamStreamExchangeTest`; not in `AbstractHttpServerPeerAddressTck` — TCK debt [#746](https://github.com/exeris-systems/exeris-kernel/issues/746) |
| Stream-route resolution: `StreamRouteResolver`, `StreamMatch` | **stable** | 0.12.0 | ADR-043 (A1) | `AbstractStreamRouteResolverTck` |

> The streaming surface is wired end-to-end and TCK-pinned. On HTTP/2 each event is one or more `DATA`
> frames, an expired deadline ends the stream with `RST_STREAM(CANCEL)`, and `emit` parks on the flow-control
> window and the stream's credit. Two behaviours remain follow-ups and change no signature (ADR-043): the
> HTTP/1.1 wire framing is close-delimited, with per-event chunked framing still to come, and production
> dispatch passes no JWT-expiry deadline, so a stream route is not cut at the credential's expiry. See
> [`subsystems/http.md`](./subsystems/http.md) for the per-item delivery status.

`util` is excluded from the consumer matrix: `eu.exeris.kernel.spi.util` currently contains only
`SpiDiagnostics`, an internal helper — not a consumer-facing SPI surface.

---

## Semver policy

This is the canonical statement of what the maturity labels commit to. It supersedes any prose
elsewhere; `CHANGELOG.md` links here for the authoritative version.

- **stable** — Semver-binding **from v1.0**. After 1.0, a breaking change to a `stable` surface
  requires a **major** version bump and a published deprecation window. Pre-1.0, additive evolution
  is still possible per the project-wide pre-1.0 caveat, but the *shape* is considered settled.
- **preview** — Becomes semver-binding **from the follow-up version that promotes it to `stable`**
  (e.g. a surface that is `preview` in v0.9 and `stable` in v1.0 is binding from v1.0). Breaking
  changes are permitted while the label is `preview`; they will be called out in release notes.
- **experimental** — **No guarantees in any version.** A breaking change can land in any release,
  including a patch. The Javadoc carries an explicit "use-at-own-risk" disclaimer.

- **The BOM's test libraries are outside the compatibility surface.** `exeris-kernel-bom` manages
  the versions of the libraries the kernel's own tests use (Testcontainers, JUnit, Mockito, AssertJ,
  JMH, ArchUnit) as a convenience for the build. Those entries follow the kernel's tests and may
  change version or artifact name in any release; a consumer that depends on them pins its own
  versions. The compatibility surface of the BOM is the kernel's own artifacts and the runtime
  dependencies they need.

### Pre-1.0 / TRL-3 framing

Exeris is pre-1.0 / TRL-3, and no SPI consumer is under a support contract today. This matrix is a
**statement of intent for v1.0**, not a present-day patch-line guarantee — a patch release may still
carry an observable contract addition. v1.0 release notes will restate this framing explicitly.

"No support contract" is not the same as "no consumers": integrations against released versions
exist, both inside the ecosystem (`exeris-ai-bridge`, host runtimes) and outside it. The matrix
exists so that everyone integrating shares one honest picture of what is settled and what is still
moving — and, since v0.11, so does the generated compatibility record that backs it.

Where that record and this table disagree, the record wins and this table is the bug. The gate that
produces it (`tools/spi-api-diff/`) reads its labels from
`tools/spi-api-diff/stability-surfaces.conf`, which must be updated in the same commit as any
maturity change here.

---

## Maintenance

- This file is **tracked** (not LOCAL). Changes go through normal PR review.
- When a surface changes maturity (e.g. a `preview` surface promoted to `stable` after its sprint
  lands), update **this table first**, then the relevant `docs/modules/*.md` and
  `docs/subsystems/*.md` cross-references.
- Consistency convention, not an automated gate: every `## Stability` / `[stable|preview|experimental]`
  mention in module and subsystem docs is expected to resolve to a row here, checked in PR review
  (including by the shared review routine, which this repository extends in
  `docs/repo-review-rules.md`). Unlike the compatibility gate in
  [Semver policy](#semver-policy), no script in `tools/` or workflow in `.github/workflows/` parses
  `docs/modules/*.md` or `docs/subsystems/*.md` for these mentions and diffs them against this table.

---

## See also

- `docs/modules/*.md` — per-module stability cross-references.
- `docs/subsystems/*.md` — per-subsystem SPI status tags.
- `docs/ROADMAP.md` §"SPI Stability Declaration" — the originating gap entry.
- `CHANGELOG.md` — release history with pre-1.0 semver caveat.

[^rowcursor]: **Behavioural note, 0.12 (ADR-080).** `RowCursor.getString` narrows from "whatever the
    driver returns" to "the server's rendering for a measured type set, and a typed refusal
    (`EX-PERS-5008`) outside it". No signature changes, so the API-diff gate sees nothing — a total
    function narrowed to a partial one has the same signature, which is why this is recorded here
    rather than left to the gate. On PostgreSQL, reading a Tier C column (arrays, ranges, `inet`,
    `tsvector`, native `enum`, composites) through `getString` now throws where it previously
    returned a value. Other engines are unaffected: the guarantee is scoped to the server the set was
    measured on.

[^scopetag]: **Behavioural note, 0.13 (ADR-012 §4c.2).** `AbstractSharedScopeAccessMatrixTck` gains
    nine cells that pin the shared-scope tag of a written row and the template method
    `retagScope(StorageContext, String, String)`, whose default throws. An out-of-tree binding
    implements it and installs a `WITH CHECK` that admits only a tenant-private tag or the published
    scope. No SPI class changes.

[^tenantless]: **Behavioural note, 0.13 (ADR-012 §4c.3).** `AbstractSharedScopeAccessMatrixTck` gains
    four cells asserting that a read and a write from a tenant-less context fail with
    `PersistenceProviderException` (`EX-PERS-5003`), each next to a control under a tenant, and the
    template method `tenantlessOwner()`, whose default throws. `PersistenceIsolationLeakTck` gains the
    same two refusals. An out-of-tree binding installs a policy whose tenant arm raises on an absent
    key. No SPI class changes.

[^eventbuscode]: **Behavioural note, 0.12.** `EventBusException`'s two message constructors,
    `EventBusException(String)` and `EventBusException(String, Throwable)`, set `EX-EVENT-6001`
    instead of `EX-EVENT-6002`, and still leave `rawArgs` empty. `EX-EVENT-6002` is the queue
    overflow code, and its `[eventType, queueDepth, queueCapacity]` layout is filled only by
    `EventBusException.publishOverflow`. The kernel's own event-bus failures now carry codes of
    their own through three additive factories: `publishFailed` (`EX-EVENT-6009`),
    `handlersFailed` (`EX-EVENT-6010`) and `subscriptionRejected` (`EX-EVENT-6011`). No signature
    changes, so the API-diff gate sees only the additions; the note is here because an out-of-tree
    caller of those constructors, or a filter keyed on `EX-EVENT-6002`, observes a different code
    with no change a diff reports.

[^eventbusawait]: **Behavioural note, 0.12.** `EventBus.publishAndAwait`'s promise to block until
    every handler has finished, and its `EX-EVENT-6010` for failed handlers, are scoped to a bus
    that is not brokered, and the additive default method `EventBus.isBrokered()` (returning
    `false`) says which kind a bus is. On a brokered bus `publishAndAwait` blocks until the broker
    has acknowledged the publication, promises nothing about any handler, never throws
    `EX-EVENT-6010`, and its handlers observe none of the publisher's `ScopedValue` bindings; the
    broadcast retain protocol applies to the payload such a bus creates on consume, while the
    caller's reference is released exactly once. The Community Kafka bus reports `true`, and this
    is how it already behaved; the in-memory buses report `false` and are unchanged. The API-diff
    gate reports the new method; the note is here because the narrowed meaning of an existing
    method is the change, and no diff reports that. `AbstractEventBusTck` skips its five
    in-process cases on a brokered bus, through an assumption on `isBrokered()`, and adds one case
    every bus runs.

[^eventisolation]: **Behavioural note, 0.13 (ADR-101).** A publish is stamped with the isolation ordinal
    of the publisher's bound `StorageContext`, so a publish under a bound but unregistered isolation key
    is refused with `EX-EVENT-6009` (reason `"unregistered-isolation-key"`). Before 0.13 the same publish
    was accepted. Callers that publish under a tenant context must register each tenant key with
    `EventEngine.isolationRegistry()` first. The API-diff gate reports the additions; this note is here
    because the refusal is a behavioural change that no diff reports. `EventBus.subscribe` is unchanged
    and still receives every event. `EventDescriptor` gains an eighth record component,
    `isolationOrdinal`; its seven-argument constructor and `of` are retained. A record deconstruction
    pattern or reflection over the component list sees a different shape, and no automated gate
    reports it.

[^eventisolationcode]: **Additive, 0.13 (ADR-101).** `EX-EVENT-6012` (isolation key registry conflict,
    rawArgs `[String isolationKey, int ordinal]`) is new. `EX-EVENT-6009` gains the reasons
    `"unregistered-isolation-key"` and `"isolation-mismatch"`, and `EX-EVENT-6011` also covers a refused
    scoped subscription, with its existing `[eventType]` layout unchanged.

[^eventbuspublish]: **Behavioural note, 0.13 (ADR-101 Ruling 2).** On a brokered bus `EventBus.publish`
    returns once the binding's client has accepted the event, not once the broker has acknowledged
    it, and a failure the client reports after that return is never thrown to the caller. The Community Kafka
    bus records it as a `KafkaPublishFailedEvent` with `publishMode` `"publishAsync"` and counts it
    in `EventEngineStats.publishFailedTotal()`, a counter separate from `failedTotal`, which counts
    handler errors. `EventEngineStats` gains that component, and its seven-argument constructor is
    kept as a bridge that reports zero. The component sits at position 2, not at the end, so a record
    deconstruction pattern or reflection over the component list sees a different shape and the index of
    every later component shifts; no automated gate reports that. The API-diff gate reports the new component and constructor;
    the note is here because the narrowed promise of `publish` on a brokered bus is the change, and no
    diff reports that.

[^flowterminal]: **Behavioural note, 0.13 (ADR-013).** With a snapshot store bound, in either
    terminal-catalog mode, the engine calls `FlowSnapshotStore.save` with a `COMPLETED` snapshot when an
    instance completes, in place of leaving a stale `PARKED` row or no row; the engine no longer calls
    `FlowSnapshotStore.delete`. A store must accept and return a snapshot in any `FlowState`; one that
    keeps only `PARKED` rows, or filters `load` by state, loses the idempotency fence. The kernel
    reclaims no terminal row, so binders own retention, and deleting a row lets its id run again.
    Javadoc on `FlowSnapshotStore`, `FlowSnapshot`, `ChoreographyDecision.Start` and `FlowEngineConfig`
    no longer describes a save on eviction or a saga TTL retention, neither of which exists.
    `AbstractDistributedFlowSnapshotStoreTck` checks the store half. An out-of-tree
    `AbstractSagaRecoveryTck` binding must override the new `createBoundedEngine(int)`, whose default
    throws so the bounded cases fail rather than skip, and must satisfy
    `CompletedInstanceAcrossRestart`; `RestartUnderLoad` expects the `COMPLETED` row. No signature
    changes, so the API-diff gate reports nothing; the note is here because the stricter reading of
    `save`/`load` is a change in behaviour that no diff reports. **1.0:** `AbstractSagaRollbackTck`
    adds the rollback, close and capacity contract; a flow binding has to bind it.

[^graphpath]: **Contract widening and source-incompatible change, 0.13 (ADR-102).** `GraphHop`,
    `GraphPathSpec`, `GraphSession.traversePath`/`streamPathJson` and `GraphDialect.buildPathQuery` are
    added as abstract members; `findShortestPath(GraphEdgeDescriptor, UUID, UUID)` loses its default and
    becomes abstract; `findShortestPath(UUID, UUID)` becomes a refusing default, deprecated for removal;
    `GraphTraversal.includeStartNode`/`includePayload` are deprecated and have no effect. Every traversal
    now honours the descriptor's direction. An out-of-tree implementer must implement the new members.
    The surface stays `preview`; the anchor column names ADR-102 once all of its obligations have landed.

[^graphscope]: **Tenant scoping behaviour, 0.13 (ADR-102 Obligation 9).** Traversals under an ambient
    `StorageContext` that the binding cannot scope are refused before database I/O with
    `GraphQueryException` (`EX-GRPH-5002`, `queryType = "ISOLATION_SCOPE"`). Community SQL/PGQ serves
    `SEPARATED_SCHEMA` and `DEDICATED` and refuses `SHARED` tenant contexts; Community Cypher refuses
    every tenant context. SQL/PGQ also refuses a tenant context when no `PersistenceEngine` is bound in the
    calling scope, because the request-session fallback opens an unscoped connection. System-scope callers
    (`ImmutableStorageContext.GLOBAL`) are served on all backends. Under `SEPARATED_SCHEMA` the `search_path`
    is `<schema>, public`, so a graph table missing from the tenant schema resolves to the system graph:
    scoping holds only when every registered node and edge table exists in the tenant schema, and
    `registerNodes`/`registerEdges` create tables only in the scope they run under.
    The SPI compatibility gate reports no signature change.
