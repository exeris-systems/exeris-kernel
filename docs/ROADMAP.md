---
title: "Exeris Kernel Open-Core Roadmap"
type: roadmap
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-08
---
# Exeris Kernel Open-Core Roadmap

> This roadmap applies only to the **open-core / foundation / community** scope of Exeris Kernel.
> Benchmarking strategy, perf-box planning, benchmark semantics, and release benchmark gates are tracked separately.

---

## Scope of This Roadmap

### In scope
- **Foundation:** `memory`
- **Core runtime:** `bootstrap`, `config`, `transport`, `http`, `security`, `persistence`, `telemetry`
- **Product-critical subsystem:** `flow`
- **Product-important subsystems:** `events`, `graph`
- **Cross-cutting work:** refactoring, static analysis, CI hardening, documentation truthfulness, open-core / enterprise separation

### Explicitly out of scope
- Proprietary / Enterprise runtime work
- `io_uring`, QUIC/HTTP3, NUMA-aware slab management, native DB driver, QPACK
- strict Enterprise-only zero-allocation / zero-copy guarantees
- benchmark implementation repository itself

### Community Contract Stance
Community tier follows a **best-effort performance contract**:

- explicit ownership and bounded resource use by design,
- zero-copy / zero-allocation where practical and measurable,
- correctness, portability and maintainability take precedence over strict purity,
- NIO-backed implementations are acceptable in Community where they preserve clarity and cross-platform behavior.

### Milestone Gate Policy
- **Hard gate:** required to close a milestone.
- **Best-effort:** planned optimization/hardening; does not block a correctness release if explicitly deferred.
- Any SPI-observable behavior extension requires Abstract*Tck coverage and Community binding before an SPI minor release.
- Enterprise bindings are out-of-repo, but remain contractual obligations for every new abstract TCK suite.

---

## Known Gaps / Future Work planned for v0.6

### Flow: Terminal-State Catalog Bounded Retention

`CoreFlowRuntime` maintains an in-process `terminalStateCatalog` (`ConcurrentHashMap<FlowKey, FlowState>`) as an idempotency fence that prevents re-scheduling or re-waking flows that have already reached a terminal state (`COMPLETED`, `FAILED_ROLLEDBACK`). Entries accumulate for the entire runtime lifetime and are only cleared on `close()`.

**Current contract:** runtime-lifetime scoped — acceptable for the current operational model of bounded-duration runtime instances.

**Gap:** For long-running runtimes processing high flow throughput, unbounded accumulation may become a memory concern before a planned `close()`. A proper bounded-retention policy is not yet designed.

**Owner:** Core / Flow subsystem.

**Resolution:** Add a design decision in `docs/subsystems/flow.md` and introduce a `FlowEngineConfig` limit for terminal catalog retention. Preserve correctness guarantees — retention policy must not re-enable execution of already terminal flows.

**Merge Gate:** Architecture sign-off on retention semantics in subsystem docs; if SPI/config surface changes, extend Flow TCK before release.

**Status (v0.13): DELIVERED — exercised by `CoreFlowRuntimeTerminalFenceTest`, with row retention owned by the binder.**
`FlowEngineConfig.terminalCatalogMaxSize` bounds `CoreFlowRuntime`'s terminal-state catalog as an LRU
(`0`, the default, is unbounded; `enterpriseDefaults` sets 100 000) and bounds memory only; `flow.md`
§"Terminal-State Catalog Retention" records the semantics (v0.7.0, ADR-013). With a snapshot store bound,
completion replaces the instance's row with a `COMPLETED` snapshot in both modes, so a finished flow stays
finished after an eviction or a restart. The Merge Gate's second clause is met by
`CoreFlowRuntimeTerminalFenceTest` (both modes, and a Start naming another definition), the
`AbstractSagaRecoveryTck` bounded cases, its `CompletedInstanceAcrossRestart` case and the terminal-snapshot
cases of `AbstractDistributedFlowSnapshotStoreTck`. The kernel reclaims no terminal row (the saga TTL
eviction half was never built), so storage retention belongs to the store's binder.

See also: [Flow Subsystem](./subsystems/flow.md) — Known Constraints.

---

### Flow: Cross-Restart Choreography via `lookupParked` Snapshot Consultation

`FlowScheduler.lookupParked(long, long)` currently resolves a parked flow context exclusively from the in-memory `parkedInstances` map. After a runtime restart, parked flows survive only as snapshots in `FlowSnapshotStore`; `lookupParked` returns `Optional.empty()` for them, so event-driven choreography cannot wake flows that were parked before restart.

**Gap:** `lookupParked` does not consult `snapshotStore` as a fallback. Cross-restart choreography wake is therefore not supported.

**Owner:** Core / Flow subsystem.

**Resolution:** Extend `lookupParked` to load a snapshot when the in-memory map has no entry, filter for `FlowState.PARKED`, and return its `FlowContext`. Keep the O(1) in-memory fast path; `snapshotStore` load is fallback-only on miss. Document/configure the persistence enablement flag in config docs.

**Merge Gate:** Add restart-aware choreography coverage in Flow TCK (via `AbstractFlowChoreographyTck` and/or `AbstractSagaRecoveryTck`) and require Community binding pass in CI.

See also: [Flow Subsystem](./subsystems/flow.md) — Known Constraints.

---

### Flow: Missing TCK Bindings — `IdempotencyGuard` and `FlowZeroAllocTck`

`AbstractIdempotencyGuardTck` and `FlowZeroAllocTck` exist in `exeris-kernel-tck` but have no Community-tier concrete binding in `exeris-kernel-community/src/test/`. The `IdempotencyGuard` contract (`eu.exeris.kernel.spi.flow.IdempotencyGuard`) is covered in Core but not bound in Community.

**Gap:** No `CommunityFlowIdempotencyGuardTckTest` extends `AbstractIdempotencyGuardTck`. No `CommunityFlowZeroAllocTckTest` extends `FlowZeroAllocTck`.

**Owner:** Core / Flow subsystem.

**Resolution:** Add `CommunityFlowIdempotencyGuardTckTest` in `exeris-kernel-community` passing `CoreIdempotencyGuard` as the SUT. Add `CommunityFlowZeroAllocTckTest` asserting low-allocation / zero-allocation behavior on the scheduler hot path for Community tier.

**Merge Gate:** Both Community bindings must pass in CI before the next Flow SPI minor bump. Enterprise binding obligation applies for out-of-repo implementations.

**Status (v0.13): DELIVERED, with one deviation from the Resolution.**
`CommunityFlowIdempotencyGuardTckTest` extends `AbstractIdempotencyGuardTck` and
`CommunityFlowZeroAllocTckTest` extends `FlowZeroAllocTck` (bounded budget of 10 allocations per
iteration); both run in the default build. The idempotency binding exercises a guard defined inside
the test rather than `CoreIdempotencyGuard`, which `CoreIdempotencyGuardTckTest` binds in Core.

See also: [Flow Subsystem](./subsystems/flow.md) — TCK Coverage.

---

### Flow: `FlowEngineShutdownEvent` Not Implemented

`FlowEngine.close()` does not emit a JFR event. The SPI Javadoc references a `FlowEngineShutdownEvent` class that does not yet exist as an implementation.

**Gap:** No `FlowEngineShutdownEvent` JFR class; `close()` path has no Flow lifecycle shutdown telemetry.

**Owner:** Core / Flow subsystem.

**Resolution:** Create `FlowEngineShutdownEvent` in `eu.exeris.kernel.core.flow.jfr`, emit it at the start/end of `close()`, and include operationally useful fields (`engineName`, `parkedFlowCount`, `interruptedFlowCount`, `shutdownDurationNs`).

**Merge Gate:** Extend `AbstractFlowEngineTck` with `RecordingStream` assertion for shutdown event emission; require Community binding pass.

**Status (v0.6): DELIVERED** — entry left stale until 2026-08-08, when the v0.11 FlowJournal RFC's inventory of flow JFR events contradicted it. `FlowEngineShutdownEvent` shipped in 0.6.0 (`5c56395d`) as `eu.exeris.kernel.core.flow.FlowEngineShutdownEvent` — package-private, `@Name("eu.exeris.kernel.flow.Shutdown")`, `@StackTrace(false)` — emitted from `CoreFlowEngine.close()` once at the end of the drain, carrying the elapsed close duration. Two deviations from the Resolution above, kept because the delivered shape is the better one: the class sits in `core.flow` rather than a `core.flow.jfr` sub-package (matching the six sibling flow events), and the counter set is `activeFlows` / `parkedFlows` / `completedFlows` / `failedFlows` plus `persistenceEnabled` / `compensationEnabled` rather than the proposed `parkedFlowCount` / `interruptedFlowCount` — a full `FlowEngineStats` snapshot instead of two hand-picked numbers. The merge gate is met on both sides: `AbstractFlowEngineTck` asserts the event via `RecordingStream` within 5 s of `close()`, and `CoreFlowRuntimeTest` carries two Core-side assertions.

See also: [Flow Subsystem](./subsystems/flow.md) — JFR Events.

---

### Security: `CitadelGuard` Abstract TCK Suite Added

`CitadelGuard` (Core: `eu.exeris.kernel.core.security.CitadelGuard`) now has a shared `AbstractCitadelGuardTck` in `exeris-kernel-tck` plus Community and Core bindings.

**Status:** Contract closure is in place for v0.6; alternative RBAC gate implementations can now prove compliance through the shared harness.

**Owner:** Core / Security subsystem.

**Resolution:** Create `AbstractCitadelGuardTck` in `exeris-kernel-tck` covering: `preAllocate` before `seal`, rejection of unknown roles after `seal`, `requireRole` throws `SecurityException` on insufficient privilege, `EX-SEC-2003` emission, and steady-state allocation discipline on `requireRole`.

**Merge Gate:** Add `CommunityCitadelGuardTckTest` binding and enforce pass in CI. Enterprise binding obligation applies for out-of-repo implementations.

See also: [Security Subsystem](./subsystems/security.md) — Responsibilities.

---

### Security: `StorageContextBridge` Abstract TCK Suite Added

`StorageContextBridge.derive(PrincipalContext)` (Core: `eu.exeris.kernel.core.security.StorageContextBridge`) now has a standalone `AbstractStorageContextBridgeTck` in `exeris-kernel-tck`, with Community and Core bindings.

**Status:** SHARED derivation and fail-closed null-principal handling are now covered directly for v0.6.

**Owner:** Core / Security subsystem.

**Resolution:** Create `AbstractStorageContextBridgeTck` in `exeris-kernel-tck`, with derivation correctness and low-waste checks on the hot path. Bind in Community with `CommunityStorageContextBridgeTckTest`.

**Merge Gate:** Community binding must pass in CI. Enterprise binding obligation applies for out-of-repo implementations.

See also: [Security Subsystem](./subsystems/security.md) — Responsibilities.

---

### Transport: `MpscArrayQueue` (Agrona) — Migration to Active Community Carrier

**Gap:** The Community transport carrier (`NativeTcpCarrier`) does not yet use a lock-free MPSC queue for cross-VT event handoff in the active ingress path. The absence of an efficient queue on carrier ingress handoff limits throughput and increases pinning risk under high concurrent stream arrival.

**Owner:** Core / Transport subsystem.

**Resolution:** Integrate `MpscArrayQueue` (or equivalent lock-free MPSC queue) into `NativeTcpCarrier` for cross-VT ingress handoff. If Agrona is adopted, keep it as a Community-internal detail and document dependency rationale.

**Merge Gate:** `TransportCarrierPinningTck` must pass with no pinning regressions; add community-scale sustained ingress load validation in CI/perf pipeline.

**Status (v0.11): DISCHARGED** — by PERF-063, not by a later slice of this entry, which is why it sat open: the work landed under a different name and nobody closed the row. `NativeTcpReactor.pendingRequests` is an `MpscUnboundedArrayQueue` (`NativeTcpReactor.java:66`), so the cross-VT handoff this entry describes is lock-free today. Both merge-gate halves exist: `CommunityTransportCarrierPinningTckTest` plus its 2- and 4-reactor variants, and `NativeTcpTransportStressTest` behind the dedicated `transport-stress-gate` CI job.

Two deviations from the text above, recorded so the row is not re-opened by someone diffing wording against code: the queue is **JCTools**, not Agrona (`org.jctools:jctools-core` is already a Community dependency, so no new one was taken), and it lives in `NativeTcpReactor` rather than `NativeTcpCarrier` — the reactor is where the cross-VT handoff actually is. No separate per-connection ingress queue was added and none is indicated; the Sprint-8e Hot-Path Collections Review discharged that question for the carrier as a whole.

See also: [Transport Subsystem](./subsystems/transport.md) — Testing Strategy / Load Tests.

---

### Transport: Community Socket Path Migration to Core FFM Syscalls

**Gap:** The active Community transport carrier still uses Java NIO socket primitives (`ServerSocketChannel`, `SocketChannel`, `Selector`) for bind / accept / connect / readiness management. Core already ships cross-platform POSIX / Winsock symbol loading in `CoreSyscallLoader`, but Community does not yet consume that socket path.

**Owner:** Core / Transport subsystem.

**Resolution:** Migrate the Community carrier incrementally from primary NIO socket lifecycle management to the Core-provided FFM syscall path backed by `CoreSyscallLoader`. Preserve SPI blindness, PAQS semantics, and current TLS FD-owner binding while moving socket bootstrap and readiness operations onto the shared POSIX / Winsock layer. Java NIO remains the explicit portability / compatibility fallback when FFM socket bootstrap is unavailable, unsupported, or temporarily disabled.

**Merge Gate:** Add Community integration and TCK coverage proving boot, bind, connect, ingress, and load-shed behavior through the FFM-backed socket path. Linux validation is mandatory; Windows-capable CI coverage is required for Winsock compatibility before milestone close.

**Status (v0.11): PARTIAL — validation seam delivered, carrier migration deferred to v0.12 candidate.**

What landed: `SyscallLoopbackRoundTripIT` drives the resolved handles through a real loopback connection — socket → bind → listen → connect → accept → send → recv with a byte-exact comparison, plus a refusal case with a positive control. Until it, the seam had only non-nullness assertions, so the build could not distinguish working socket handles from merely-present ones. That is the precondition for trusting the path enough to move a carrier onto it, and it is now in the default build (Failsafe, `**/*IT.java`).

What did not land, and why it is not a slip: migrating `NativeTcpCarrier` off NIO is a live-traffic change to the one component every request crosses, and it should not be attempted while the Winsock half of the seam is unexecuted anywhere. **Named precondition, verified rather than assumed:** every job in `.github/workflows/maven.yml` is `ubuntu-latest`. There is no Windows runner, so `CoreSyscallLoader.loadWindows` and the Windows branch of the new IT have never run in CI or locally here. The migration's own merge gate demands Winsock compatibility coverage before milestone close, which no v0.11 slice could have satisfied.

**v0.12 entry condition:** a Windows CI runner exists and the new IT is green on it. Absent that, the honest v0.12 scope is Linux-only migration behind a fallback, with NIO retained as the documented portability path — which the Resolution above already anticipates.

See also: [Transport Subsystem](./subsystems/transport.md) — Responsibilities / Zero-Copy Ingress.

---

### Quality: PMD Suppression Reduction and Structural Refactoring

**Gap:** A number of `@SuppressWarnings` / `//NOPMD` usages are justified by boundary-heavy or performance-sensitive code, but some still hide maintainability debt that could be removed through structural refactoring.

**Owner:** Cross-cutting / Core / Community.

**Resolution:** Audit all suppressions and classify them as:
- architectural justification,
- temporary debt,
- removable by refactor.

Reduce suppressions where possible without violating the Community best-effort performance contract. Any suppression retained for 1.0 should carry explicit rationale.

**Merge Gate:** Suppression audit completed; retained suppressions carry rationale.

---

### Quality: SonarQube Baseline and Quality Gate

**Gap:** The repository does not yet have a full maintainability / duplication / new-code quality gate beyond current static analysis and tests.

**Owner:** Build / Cross-cutting.

**Resolution:** Introduce SonarQube for open-core modules, establish a baseline debt profile, and gate new critical/blocker findings and new-code regressions before 1.0.

**Merge Gate:** SonarQube baseline established and enforced on new code.

**Status (v0.12): DELIVERED on `main` and `development/**`; `preview` excluded on purpose.** Analysis moved from
SonarQube Cloud Automatic Analysis to a CI-run scanner, and that is the half that came first: a
quality gate with five new-code conditions is evaluated on every pull request, JaCoCo coverage is
imported (it had never been — the `coverage` metric did not exist on this project at all, which is
different from reading zero), and all ten reactor modules are in scope where the previous
configuration named seven source roots by hand. The scanner is the Maven one, so the analysis
classpath comes from the reactor.

*Enforced* took a second step, and one correction. SonarQube Cloud does publish a status check here
— `SonarCloud Code Analysis`, from app `sonarqubecloud` — and an earlier draft of this entry claimed
it did not, having read the checks on a commit whose analysis had not finished. It is now a required
context on `main`, pinned to that app id so another app cannot satisfy it by reporting the same name.
It was verified non-vacuous before being required rather than after: on the head of PR #435, where
the quality gate failed on new-code security and reliability ratings, that check reported `failure`
with the title `Quality Gate failed`.

The workflow step keeps `continue-on-error: true`, and the two decisions now fit together rather than
competing. Enforcement sits in a check SonarQube Cloud publishes after processing the report, so the
step's own job — the pipeline root that every other job depends on — stays isolated from a SonarQube
outage. That also disposes of a property that used to matter: the step does not wait for the verdict
(`sonar.qualitygate.wait` is set nowhere), which is irrelevant once the verdict arrives as its own
check.

The development line is covered too, and as a pattern rather than a branch: a `development/**` rule
requires the same three contexts, so it survives the next milestone's branch instead of having to be
re-created for it. Confirmed to bind rather than assumed — the REST protection endpoint for
`development/0.12.0` now returns all three. Two settings differ from `main` deliberately: no
approving-review requirement, since this was about checks and not about who merges; and `strict` off,
because requiring every pull request to be up to date with a busy development branch serialises
merges, which is a real cost with many open at once and a small benefit when the checks themselves
re-run on the merge commit.

The protection itself lives in GitHub settings and so leaves no diff. Recorded here for that reason,
because a change nobody can read back is a change nobody can review: `main` keeps `strict` and its
review requirement and gains a third required context; a new classic rule on the `development/**`
pattern requires the same three with `strict` and reviews off. Every context is pinned to the app
that reports it — `github-actions` (15368) for the two build gates, `sonarqubecloud` (12526) for the
quality gate — so another app cannot satisfy one by reporting the same name. Only the narrow
`required_status_checks` sub-resource was written on `main`, leaving linear history, the review
requirement, conversation resolution and the force-push ban untouched; that was verified by reading
the protection back afterwards, not assumed from the call succeeding.

**What is not covered:** the `preview` branch has its own protection and requires only the two
GitHub Actions checks, not the SonarQube one. Left alone on purpose — that line builds on a newest-JDK
track with `--enable-preview`, where the analyser's behaviour is exactly what this milestone found it
cannot yet assume, so requiring the gate there should follow a run that shows what it reports.

---

### Product Boundary: Open-Core / Enterprise Separation Audit

**Gap:** Some documentation and historical backlog language still refers to proprietary Enterprise target-state in ways that blur the open-core/community roadmap.

**Owner:** Architecture / Docs.

**Resolution:** Audit docs and roadmap entries and classify each feature as:
- open-core supported,
- open-core planned,
- enterprise-only,
- out-of-repo.

Remove enterprise milestones from the open-core release path and keep out-of-repo obligations explicitly tagged.

**Merge Gate:** Docs audit complete; roadmap terminology consistently scoped to open-core.

---

## Known Gaps / Future Work planned for v0.7

> **Closeout (v0.7.0 release readiness — Sprint 8f, 2026-05-10):** all entries below are annotated with their delivery status. Items not closed in v0.7 are explicitly re-triaged into "Known Gaps / Future Work planned for v0.8". See `docs/release/v0.7.0-release-notes.md` and `CHANGELOG.md` for the per-EPIC narrative.

### Bootstrap / HTTP: Embedded Health Endpoint for Community Runtime

**Gap:** Community runtime still lacks a clearly defined, first-class embedded health endpoint model for production-style readiness/liveness integration.

**Owner:** Core / Bootstrap / HTTP.

**Resolution:** Provide an embedded health endpoint for Community runtime with explicit readiness/liveness semantics and correct interaction with bootstrap and degraded runtime state.

**Merge Gate:** Health endpoint behavior covered by HTTP/bootstrap tests and documented operational contract.

**Status (v0.7):** **DELIVERED** in Sprint 7b — `HealthEndpointHandler` + `HealthProbe` SPI integrated with the Community embedded HTTP runtime.

---

### Security: `@RequiresRole` APT Processor Not Yet Implemented

`@RequiresRole` annotation and the compile-time `RoleCheckRegistry` APT processor are described in `security.md` as the target mechanism for zero-reflection RBAC. Neither the annotation type nor the APT processor exists in `exeris-kernel-build-config` or `exeris-kernel-spi`.

**Gap:** The planned bitmask-based O(1) role check cannot yet be used. `CitadelGuard.requireRole()` remains the primary runtime enforcement path.

**Owner:** Build / Security subsystem.

**Resolution:** Implement `@RequiresRole` in SPI, add an APT processor in build config that generates `RoleCheckRegistry`, and integrate the generated registry into runtime RBAC enforcement.

**Merge Gate:** ADR update is required before implementation begins; TCK coverage path for generated role checks defined and CI-gated.

See also: [Security Subsystem](./subsystems/security.md) — `@RequiresRole` Processing.

**Status (v0.7):** **DELIVERED** under ADR-014 in Sprints 8a / 8b-i / 8b-ii. SPI annotation surface (Sprint 8a), APT processor generating `RoleCheckRegistry` in `exeris-kernel-build-config` (Sprint 8b-i), runtime decision via `RoleCheckEnforcer.isAllowed` with zero-allocation TCK coverage (Sprint 8b-ii). Operator wiring (`LazyConstant<RoleCheckRegistry>` bootstrap loader, `ImmutablePrincipal.roleMask()` integration) deferred to v0.8.

---

### Telemetry: Core-Internal Async Dispatch Not Yet Implemented

`telemetry.md` describes a planned Core-internal dispatcher that fans out telemetry events to registered `TelemetrySink` instances off the caller's critical path while preserving low overhead. The current reference implementation (`JfrTelemetrySink`) emits synchronously on the caller thread.

**Gap:** Under high event throughput, synchronous JFR emission adds latency to the hot path. No bounded-overhead async dispatch path exists yet in open-core runtime.

**Owner:** Core / Telemetry subsystem.

**Resolution:** Design and implement a Core-internal dispatcher using a pre-allocated queue/ring structure and dedicated consumer with explicit capacity/drop policy. Community target is bounded overhead and operational predictability.

**Merge Gate:** Validate async path with both `AbstractTelemetryRingBufferTck` (dispatch/ring contract) and `TelemetryZeroAllocTck` (caller-path allocation discipline). Keep synchronous path as supported baseline until async gate passes.

See also: [Telemetry Subsystem](./subsystems/telemetry.md) — Design Principles.

**Status (v0.7):** **DELIVERED** in Sprint 7c — `AsyncTelemetrySink` dispatcher with bounded ring and explicit drop policy; `AbstractTelemetryRingBufferTck` and `TelemetryZeroAllocTck` Community bindings green.

---

### Cross-Cutting Quality: Sprint 5 Deferred Items Carried Into v0.7

**Gap:** Sprint 5 was closed with P1 gates green; the remaining P2/P3 quality items were intentionally deferred and must stay visible in v0.7 release planning.

**Owner:** Cross-cutting quality backlog.

**Resolution:** Carry the Sprint 5 deferred quality backlog into v0.7 until each item is either completed or explicitly re-triaged in release planning.

**Merge Gate:** v0.7 planning retains these deferred Sprint 5 quality items until disposition is recorded.

- QA-008 Assess `CommunityGraphCypherHelper` decomposition for GodClass removal.
- QA-009 Continue PMD suppression reduction to `<= 100` main-source target.
- SQ-005 Replace `catch(Error)` / `catch(Throwable)` with `catch(Exception)` in HTTP and flow runtime.
- SQ-006 Reduce Cognitive Complexity in `CoreFlowRuntime` dispatch method.
- SQ-007 Reduce constructor arity in `RuntimeFlowInstance`.
- SQ-008 Replace `Math.min` / `Math.max` chaining with `Math.clamp`.
- SQ-009 Clean up `tools/jfr-reporter` SonarCloud issues.
- SQ-010 Replace `Thread.sleep()` with deterministic synchronization in tests.
- SQ-011 Document empty method stubs in tests.

**Status (v0.7):** **DELIVERED (mostly)**. SQ-005..011 closed in Sprint 8c (catch narrowing, `Math.clamp` adoption with `S2184` overflow guard, `tools/jfr-reporter` SonarCloud cleanup, `Thread.sleep` → `LockSupport.parkNanos` + bounded settle-window, S5778 single-throwing-call discipline, S6218 record-array equality suppressions). QA-008 closed in Sprint 8d (`CommunityGraphCypherHelper` decomposed into `CypherExecutor` + Reader + Writer + Identifier helpers). QA-009 **partial** — the aspirational ≤ 100 target re-triaged to v0.8 as QA-010..018 (nine remaining `GodClass` decompositions, one PR each).

---

### Cross-Cutting: v0.6.0 PR Review Follow-ups Carried Into v0.7

**Gap:** The v0.6.0 release-cut PR review (architect / TCK / performance / docs-adr passes) surfaced one P1 and several P2 items that were intentionally not blocking the merge but must stay visible in v0.7 planning. None of these block the v0.6.0 cut.

**Owner:** Cross-cutting (Core / Community / TCK / Docs).

**Resolution:** Carry the items below into v0.7 until each is closed, fixed in a v0.6.x patch, or re-triaged in release planning.

**Merge Gate:** v0.7 planning retains these items until disposition is recorded.

**P1 — Contract integrity:**

- TCK-061 `BootstrapProviderSelector` does not enforce `TransportProvider.isAvailable()` filter. SPI Javadoc (`exeris-kernel-spi/.../TransportProvider.java`) mandates "descending priority + first-available" but only `CommunityTransportSubsystem` applies the filter manually; other subsystems (`PersistenceBootstrap`, `FlowBootstrap`, `EventBootstrap`, `GraphBootstrap`) routed through the shared selector would silently bypass `isAvailable()` if those SPIs ever add the method. Either move the filter into `BootstrapProviderSelector` or document the filter as caller responsibility and add a binding test for each subsystem.

**P2 — Hot-path performance:**

- PERF-061 Per-frame `LoanedBuffer` allocation in `CommunityHttp2SessionProcessor.writeHttp2Frame` and helpers (`sendHttp2PingAck`, settings/handshake helpers); replace with a per-stream/session reusable outbound carrier sized to peer `MAX_FRAME_SIZE` and slice in place — removes 2N allocations + copies per response.
- PERF-062 Double allocate+copy in TLS ingress path (`NativeTcpStream.decryptIngress` / `readTlsIngressFromFd`) under `synchronized(tlsLock)` with per-record retain/close; pre-pin a per-stream plaintext slab and only retain when the queue takes ownership transfer.
- PERF-063 Unbounded `ConcurrentLinkedQueue` in reactor control path (`NativeTcpCarrier.pendingRequests`) allocates per-event (record + CLQ node); evaluate bounded `MpscArrayQueue` (JCTools) sized to max channels per reactor (subject to Hot-Path Collections Review constraints below). Also document that `CLQ.offer` is always-true to silence the CodeQL "ignored return" flag.
- PERF-064 `LongAdder.reset()` race during engine shutdown (`CoreFlowRuntime.resetLifecycleTotals` / `close`); JDK docs state `reset()` is only effective with no concurrent updates, but `runInstance` virtual threads may still be decrementing via `decrementLifecycleCounterOnExit`. Replace with snapshot+replace via `lifecycleGeneration` or skip the reset and rely on generation gating.

**P2 — TCK contract coverage:**

- TCK-062 `FlowEngineShutdownEvent` JFR emission is documented in SPI Javadoc as a contract obligation, but verification lives only in `CoreFlowRuntimeTest` (Core impl). An Enterprise `FlowEngine` could omit the event without TCK failure. Either lift the assertion into `AbstractFlowEngineTck` as a binding-agnostic JFR-stream check, or soften the SPI Javadoc to "implementations may emit".
- TCK-063 Restart-aware semantics in `CoreFlowRuntime` (counter reset on restart, parked-reschedule no-op, `lookupParked` snapshot-probe suppression) are tested only at Core impl level (`CoreFlowRuntimeTest.java:91-174`). If these are intended as cross-binding contract guarantees, lift to `AbstractFlowEngineTck` / `AbstractSagaRecoveryTck`; if Core-internal, keep current placement and clarify in the SPI Javadoc.
- TCK-064 `NativeTcpTransportStressTest.stressTest10ClientsWith4Reactors` deadlocks under constrained CI (2 vCPU GitHub Actions runner) past the 2-minute Future timeout, while the same test passes deterministically locally in <500 ms across 5/5 runs. Tagged `@Tag("stress")` and excluded from default Surefire runs in v0.6.0 to unblock the merge; a dedicated `transport-stress-gate` CI job (or nightly schedule) using `-DincludedGroups=stress -DexcludedGroups=` should be added once root cause is understood. Hypotheses to investigate: (a) thread-pressure deadlock with 10 client engines × 1 reactor + 4 server reactors + 10 ForkJoinPool workers on a 2-vCPU host, (b) `pendingRequests` CLQ ordering anomaly under reactor wakeup contention, (c) short-read assumption in client `stream.read(buf, MESSAGE_SIZE)` failing under load and the resulting AssertionError appearing as a Future timeout via test wrapper. Reproduction recipe: add CPU stress (`stress-ng --cpu N`) on host while running `mvn -DincludedGroups=stress test`. Outcome of investigation should produce either a structural test fix (single client engine + N streams, short-read loop) or a real transport fix.

**P2 — Documentation alignment:**

- DOC-061 `docs/subsystems/persistence.md:197` documents `StorageContext.attributes()` as `Map<String, Object>`; SPI declares `Map<String, String>` (Wall-protective). Correct the doc example.
- DOC-062 `docs/subsystems/transport.md` (Responsibilities section) lacks a paragraph describing `TransportProvider.isAvailable()` and the descending-priority + first-available selection contract. Mirror the snippet from the SPI Javadoc.
- DOC-063 `docs/subsystems/security.md` should explicitly link the `StorageContextBridge` null-principal path to `PrincipalContextMissingException` / `EX-SEC-2001`; currently only TCK note covers fail-closed behavior.
- DOC-064 (optional) `docs/subsystems/crypto.md` operator note for `SocketChannelFdReflectionResolver`: document the `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` and `--add-opens java.base/java.io=ALL-UNNAMED` requirement on closed JDKs, with `bindFileDescriptor(int)` as the explicit fallback.

**Heuristic — class-size decomposition:**

- HEUR-061 Two Community transport files exceed 1k LOC after the v0.6.0 rewrite: `NativeTcpCarrier.java` (1376) and `NativeTcpStream.java` (1229). The `>5 collaborators` heuristic (`.agents/policies/operating-standards.md`) flags both. Evaluate decomposition along reactor / FD-owner / PAQS-dispatch responsibility lines, analogous to SQ-006 for `CoreFlowRuntime`.

**Status (v0.7):** **DELIVERED**. P1 TCK-061 closed in Sprint 1 (`BootstrapProviderSelector` enforces `TransportProvider.isAvailable()`). P2 PERF-061..064 closed in Sprint 2 (HTTP/2 reusable buffer; TLS plaintext slab; NIC reactor `MpscUnboundedArrayQueue`; `LongAdder.reset` race fix via baseline snapshot per generation). TCK-062 (`FlowEngineShutdownEvent`) and TCK-063 (restart-aware semantics) lifted in Sprint 4. TCK-064 transport stress harness rework + `transport-stress-gate` CI job added in Sprint 2. DOC-061..064 (persistence/transport/security/crypto) corrected in Sprint 1. HEUR-061 transport class decomposition reviewed in Sprint 2; remaining transport `GodClass` items folded into v0.8 QA-010..018 batch.

---

### Runtime: Hot-Path Collections Review

**Gap:** Some Community runtime hot paths may justify a targeted collections review, but replacement structures must preserve current contracts and lookup semantics.

**Owner:** Core / Flow / Transport subsystem.

**Resolution:** Evaluate specialized runtime collections only where profiling shows real contention. Identity-based maps such as JCTools `NonBlockingIdentityHashMap` are not a fit for Flow registries/catalogs because those paths use value-semantic keys for restart, wake, and idempotency lookups; queue-oriented JCTools structures may still be assessed for bounded internal handoff paths as an implementation detail only.

**Merge Gate:** Any adoption must remain Community-internal, keep SPI/Core contracts unchanged, and show measurable benefit under representative profiling.

**Status (v0.7 Sprint 8e):** discharged via design note `docs/release/hot-path-collections-review.md`. No replacement justified for v0.7 beyond the previously merged PERF-063 NIC reactor MPSC queue; idempotency-guard packed-bitmap and `pendingWriteInterest` identity-keyset recorded as v0.8 watch-items.

---

### Telemetry: Operational Metrics Export Baseline

**Gap:** JFR-first telemetry is present, but Community runtime still lacks a clearly defined operational metrics export baseline suitable for platform integration.

**Owner:** Telemetry subsystem.

**Resolution:** Add a machine-readable metrics export path suitable for open-core runtime operations (Prometheus and/or OTLP depending on final implementation choice). Keep the Community contract best-effort and explicitly separate from proprietary Enterprise telemetry paths.

**Merge Gate:** Export contract documented and covered by integration tests.

**Status (v0.7):** **DELIVERED** in Sprint 7d — Prometheus export baseline; OTLP path remains open as a v0.8/v0.9 optional addition.

---

### Flow: Durable Community Snapshot Store

**Gap:** Flow is product-critical but Community snapshot durability still needs hardening beyond heap-only/in-memory behavior.

**Owner:** Flow / Persistence subsystem.

**Resolution:** Provide a JDBC-backed Community `FlowSnapshotStore`, validate restart behavior, and verify snapshot-backed wake/recovery semantics in tests.

**Merge Gate:** Restart/recovery tests pass for durable Community snapshot storage.

**Status (v0.7):** **DELIVERED** under EPIC-1 in Sprints 3 and 4 — `JdbcFlowSnapshotStore` + `exeris_saga_state` DDL + auto-DDL bootstrap (Sprint 3); `lookupParked` snapshot fallback, bounded terminal-state catalog, saga timeout enforcement, `FlowEngineShutdownEvent` JFR (Sprint 4). TTL-based eviction of `exeris_saga_state` rows was not built; retention of terminal rows belongs to the binder (see the 0.13 status of the terminal-state catalog item). `AbstractDistributedFlowSnapshotStoreTck` + `AbstractSagaRecoveryTck` Community Testcontainers PostgreSQL bindings green. ADR-013 signed off.

---

### Events: Core Scenario Hardening

**Gap:** Events support important product scenarios (outbox, projection, Flow integration), but practical runtime guarantees need to be hardened further.

**Owner:** Events subsystem.

**Resolution:** Prioritize outbox correctness, projection stability, event/Flow interaction, and visibility of queue/backpressure/retry behavior. Avoid broadening Events scope into full-platform work before practical runtime scenarios are stable.

**Merge Gate:** Runtime scenario tests for outbox/projection/Flow integration pass in CI.

**Status (v0.7):** **DELIVERED** in Sprints 5–6. Sprint 5a closed EVENT-202 SPI audit, EVENT-203 `EventStreamReader` / `EventStreamAppender` skeletons, and EVENT-205 registry/backpressure TCK. Sprint 5b shipped EVENT-204 (Community Kafka driver in new `exeris-kernel-community-kafka` module) and EVENT-206 (`AbstractKafkaEventEngineTck` + Testcontainers Kafka 3.x). Sprint 6a–6c closed DIST-302 cross-engine choreography handoff. Distributed-saga JFR events emitted per ADR-013 §8 (Sprint 6 telemetry). Outbox runtime hardening continues into v0.8 backpressure/projection follow-ups.

---

### Exceptions: Environment-Aware Disclosure Mode Not Ported

`exceptions.md` documents environment-aware disclosure as a goal: PROD returns opaque error codes, DEV exposes full stack traces. This is not yet implemented in active runtime code.

**Gap:** Transport-facing error disclosure is still insufficiently environment-aware.

**Owner:** Core / Exceptions subsystem.

**Resolution:** Implement environment-aware disclosure configuration and extend exception mapping tests to assert PROD/DEV behavior. `ExerisKernelExceptionGlassBoxTckTest` already covers rawArgs contract; add a dedicated abstract TCK for disclosure mode behavior.

**Merge Gate:** Dedicated disclosure-mode abstract TCK and Community binding must pass before milestone close.

See also: [Exceptions Subsystem](./subsystems/exceptions.md) — Overview.

**Status (v0.7):** **DELIVERED** in Sprint 7a — `EnvironmentDisclosurePolicy` + `AbstractDisclosureModeTck` and Community binding green; PROD opaque codes vs. DEV stack-trace surface separated.

---

### Events: Kafka/Redpanda Driver — Core-Shared Implementation Model

The Events subsystem documents Kafka and Redpanda as supported backends with zero-copy native flow via the Kafka wire protocol. No Kafka/Redpanda driver exists in Community or Core today. The architectural placement decision is: broker protocol orchestration logic belongs in **Core**, shared between Community and Enterprise bindings — following the same model as PAQS (Core-owned scheduler consumed by Community NIO and Enterprise native paths) and TLS (Core-owned FD-owner lifecycle consumed by both tiers).

**Placement decision:** Core owns the Kafka wire protocol session orchestration (`eu.exeris.kernel.core.events.kafka`): producer send lifecycle, consumer poll/commit cycle, at-least-once delivery guarantees, and `OutboxBrokerPort` integration. Community binds over Core using the Kafka Java client (NIO-backed, acceptable under the Community best-effort performance contract). Enterprise binds over the same Core orchestration using Panama FFM socket operations for native zero-copy page-cache delivery. SPI blindness is preserved — Core orchestrates through `OutboxBrokerPort` and `EventLoop` SPI contracts; broker transport details do not leak into Core or SPI.

**Gap:** No Kafka session orchestration exists in Core. Community `OutboxBrokerPort` is wired to the in-memory `EventBus` only (`CommunityEventBusOutboxBrokerPort`). `EventStreamReader` and `EventStreamAppender` SPI interfaces are described in `events.md` as target state but not yet defined in `exeris-kernel-spi`. There is no Kafka-backed `EventEngine` provider in Community or Enterprise for distributed architecture use.

**Owner:** Core / Events subsystem.

**Resolution:**
1. Define `EventStreamReader` and `EventStreamAppender` SPI skeletons in `exeris-kernel-spi` (implementation-blind; no Kafka/broker types in SPI).
2. Implement Core Kafka session orchestration in `eu.exeris.kernel.core.events.kafka` — producer lifecycle, consumer poll/commit, delivery acknowledgement, and `OutboxBrokerPort` contract integration. Core carries no dependency on the Kafka Java client; it defines the orchestration contract that both Community and Enterprise bindings wire into.
3. Add Community `KafkaEventBrokerPort` implementing `OutboxBrokerPort` backed by the Kafka Java client, wired to the Core orchestrator. Register as `EventProvider` via `ServiceLoader`.
4. Community `KafkaEventLoop` wraps the consumer group poll cycle with `StructuredTaskScope` — virtual thread per poll iteration, `EventQueue` backpressure on event arrival.
5. Enterprise binds the same Core orchestrator with a Panama FFM Kafka wire protocol transport (zero-copy, no Kafka Java client heap allocation). Out-of-repo obligation.
6. Kafka and Redpanda share the same driver path (Kafka protocol v2 compatible); no separate Redpanda-specific code.

**Merge Gate:** Architecture sign-off on Core placement and SPI extension surface before any implementation begins. `AbstractKafkaEventEngineTck` added to `exeris-kernel-tck`; Community binding passes with Testcontainers Kafka 3.x. Enterprise binding obligation declared in TCK. `events.md` updated to reflect Core placement and Community/Enterprise split.

See also: [Events Subsystem](./subsystems/events.md) — Multi-Provider Strategy, Zero-Copy Native Flow.

**Status (v0.7):** **DELIVERED** under EPIC-2 in Sprints 5a–5b. Community-tier Kafka driver in `exeris-kernel-community-kafka`; `AbstractKafkaEventEngineTck` Testcontainers binding green. Core-shared session-orchestration model recorded in EVENT-201 decision (2026-04-27). Enterprise FFM-backed path remains an out-of-repo obligation per the open-core model.

---

### Flow + Events: Distributed Saga State and Orchestration — Implementation Backlog

> **Status (v0.7):** **DELIVERED.** EPIC-1 (FLOW-101..108) closed across Sprints 1, 3, 4. EPIC-2 (EVENT-201..206) closed in Sprints 5a–5b. EPIC-3 (DIST-301..303) closed across Sprints 4 and 6 with ADR-013 sign-off. EPIC-4 (TCK-401, TCK-402) closed in Sprint 1. The detailed line items below remain as historical record of the v0.7 backlog scope.

> **Doc Impact:** `ADR_REVIEW_POSSIBLE` — this backlog formalises a change from the current architectural assumption ("saga state is in-process / heap-only") to "saga state may be distributed across restarts and services". A new ADR is required (see DIST-301) before implementation begins on any cross-service saga state work.
>
> **Code-verified gaps (as of v0.6):**
> - `CommunityFlowSnapshotStore` is a `ConcurrentHashMap` — no persistence, no cross-restart recovery.
> - `CommunityEventEngine` has no Kafka/Redpanda driver — only in-memory `EventBus` + JDBC Outbox.
> - `FlowSnapshot.opaqueState` is capped at 916 bytes — may be insufficient for rich distributed saga payloads (FLOW-101 must assess).
> - `FlowEngineConfig.persistenceEnabled` flag already exists — JDBC store is a drop-in replacement without SPI changes.
> - `CommunityEventBusOutboxBrokerPort` confirms the `OutboxBrokerPort` extension point is already architecturally reserved for broker delivery.

#### EPIC-1: Distributed Flow Snapshot Store (JDBC Community Tier)

**FLOW-101 — [ARCH][DECIDED] SPI audit: is `FlowSnapshotStore` sufficient for distributed state?**

- **Priority:** Critical / Blocker
- **Owner:** Exeris Architect
- **Description:** Analyse whether the current `FlowSnapshotStore` SPI (`save`, `load`, `delete`, `exists`) covers the needs of distributed saga state for v1.0. Specifically:
  - Does `list(FlowState)` / `listParked()` need to be added for post-restart recovery?
  - Does `loadByDefinition(String definitionName)` need to be added for admin-triggered drain?
  - Is `FlowSnapshot.opaqueState` (max 916 bytes) sufficient for user-level saga payload in distributed scenarios?
  - Is optimistic locking / a version field needed in `FlowSnapshot` to prevent lost-update under concurrent snapshot writes from multiple service instances?
- **Acceptance:** Architectural decision recorded in `flow.md`; SPI extension PR opened if API gaps confirmed.
- **Merge Gate:** Architecture sign-off required before any FLOW-102+ implementation begins.

> **[DECISION — 2026-04-27]**
>
> **`listParked()` → ADD to SPI.** Required for post-restart bulk recovery: Core must seed the in-memory parked map at startup; reactive per-instance miss fallback alone cannot enumerate all PARKED instances after a clean restart. Add `List<FlowSnapshot> listParked()` to `FlowSnapshotStore` with a `default` implementation returning `List.of()` so existing in-memory implementations do not break.
>
> **`loadByDefinition()` → DEFER.** Admin-triggered saga drain is an operator procedure today; the programmatic `loadByDefinition` API is only meaningful once Saga definition versioning exists (planned but not implemented). Adding it now would encode an API that anticipates a schema that does not exist. Defer to the definition-versioning epic.
>
> **`opaqueState` 916-byte cap → KEEP as hard limit.** The cap maps 1:1 to the Enterprise off-heap context slab stride (`FLOW_CONTEXT_STRIDE`). Increasing it in Community would break the Enterprise binary ABI. Documented guidance: store large business payloads in the domain aggregate table and reference them by a surrogate key serialised into `opaqueState`. This is idiomatic CQRS and does not require a cap change.
>
> **Optimistic locking → ADD `long schemaVersion` to `FlowSnapshot`.** Under Option A (multiple service instances sharing a JDBC snapshot store — see DIST-301), two nodes may race to write the same saga. DB PK prevents duplicate rows but not stale overwrites. `schemaVersion` enables `UPDATE … WHERE schema_version = ?` CAS at the JDBC layer. On conflict: throw `EX-FLOW-7002 / phase=OPTIMISTIC_LOCK_CONFLICT`. The `schema_version` DDL column is already in the FLOW-103 spec (upgrade its type to `BIGINT` — see FLOW-103 edit). In-memory `CommunityFlowSnapshotStore` ignores this field (single-process; unconditional overwrite is correct behaviour).
>
> **SPI changes required:** `FlowSnapshotStore.listParked()` (with default) + `FlowSnapshot.schemaVersion` field added to the record. Both unblock FLOW-102 through FLOW-106.

---

**FLOW-102 — [ARCH][DECIDED] Placement decision: JDBC `FlowSnapshotStore` in Community vs. new module**

- **Priority:** Critical / Blocker
- **Owner:** Exeris Architect
- **Description:** Community already has a JDBC Outbox (`CommunityJdbcOutboxEventStoreAdapter`). Decide whether `JdbcFlowSnapshotStore` belongs in `exeris-kernel-community` (consistent with the outbox pattern) or requires a new module. Evaluate:
  - Dependency footprint: can Community import JDBC without new transitive dependencies?
  - Is the `exeris_saga_state` DDL (referenced in `flow.md`) already defined anywhere?
  - Should `PersistenceEngine` SPI be used instead of raw JDBC to stay Wall-compliant?
- **Acceptance:** Placement decision documented in an ADR or as an authoritative note in `flow.md`.

> **[DECISION — 2026-04-27]**
>
> **`JdbcFlowSnapshotStore` → `exeris-kernel-community` (same module as JDBC Outbox).** Community already carries a JDBC dependency for `CommunityJdbcOutboxEventStoreAdapter`; adding `JdbcFlowSnapshotStore` in the same module adds no new transitive dependencies. Using raw JDBC (not `PersistenceEngine` SPI) is consistent with the existing outbox precedent and keeps the implementation simple. `PersistenceEngine` would be the correct path only if the store needed to participate in a managed transaction context — the snapshot store is an independent write path and does not require transaction composition with business logic.
>
> **`exeris_saga_state` DDL** is not yet defined anywhere in the repository; it is introduced by FLOW-103.
>
> **`PersistenceEngine` SPI → NOT required here.** Raw JDBC via injected `DataSource` is Wall-compliant: the snapshot store is a Community-internal detail and does not cross a SPI boundary. The `FlowSnapshotStore` SPI remains implementation-blind.
>
> **Unblocks:** FLOW-103, FLOW-104.

> **[REVISITED — 2026-05-11 / v0.8 Sprint 0b — ADR-022]** The "raw JDBC, no `PersistenceEngine`" call from 2026-04-27 stood until v0.8 Sprint 0b uncovered a wiring gap: `CommunityFlowSubsystem.initialize()` always bound the in-memory store regardless of JDBC availability because `JdbcFlowSnapshotStore` constructor required a raw `DataSource` and the `PersistenceEngine`-owned pool could not be exposed without breaking the swappable-engine contract. The decision was **reversed**: `JdbcFlowSnapshotStore` now consumes `PersistenceEngine.openConnection()`. Two additive SPI methods (`PersistenceStatement.bindInstant`, `RowCursor.getInstant`) were added under ADR-022 to support the timestamp columns that the previous raw-JDBC path used. The original rationale ("no managed transaction composition required") was correct in isolation; what the original decision missed was that routing through the SPI is the only way to wire the JDBC store from the bootstrap layer without leaking the pool. The placement decision (Community module, not a new module) **remains valid**.

---

**FLOW-103 — [IMPL] `exeris_saga_state` DDL schema and auto-DDL bootstrap**

- **Priority:** High
- **Depends on:** FLOW-101, FLOW-102
- **Owner:** Exeris Implementer
- **Description:** Define DDL for the `exeris_saga_state` table. Required fields: `instance_id_most` (BIGINT), `instance_id_least` (BIGINT), `definition_name` (TEXT), `current_step` (INT), `state` (TEXT), `last_update` (TIMESTAMPTZ), `timeout_at` (TIMESTAMPTZ nullable), `compensation_stack` (INT[] or packed BYTEA, decision in FLOW-101), `stack_pointer` (INT), `opaque_state` (BYTEA nullable), `schema_version` (BIGINT, default 1), PRIMARY KEY `(instance_id_most, instance_id_least)`. Add a partial index on `state = 'PARKED'` (most common recovery query pattern). Integrate with the existing auto-DDL bootstrap pattern used by `exeris_outbox_dlq`.
- **Acceptance:** DDL creates cleanly on a fresh DB; missing table does not throw on kernel start.

---

**FLOW-104 — [IMPL] `JdbcFlowSnapshotStore` implementation**

- **Priority:** High
- **Depends on:** FLOW-103
- **Owner:** Exeris Implementer
- **Description:** Implement `FlowSnapshotStore` backed by JDBC. Requirements:
  - `save()`: UPSERT (`INSERT ... ON CONFLICT DO UPDATE`)
  - `load()`: SELECT by primary key
  - `delete()`: DELETE by primary key
  - `exists()`: `SELECT 1` (not `SELECT *`)
  - `listParked()` if SPI extended in FLOW-101: `SELECT WHERE state = 'PARKED'`
  - Serialise `int[]` compensationStack per decision from FLOW-101
  - Serialise `Instant` → `TIMESTAMPTZ` via `java.sql.Timestamp.from()`
  - No `ThreadLocal`, no `ByteBuffer.allocate()` on any path
  - `DataSource` injected via constructor; no hard-wired connection management
- **Acceptance:** `AbstractSagaRecoveryTck` passes with `JdbcFlowSnapshotStore` as SUT (requires FLOW-106 TCK binding).

---

**FLOW-105 — [IMPL] `lookupParked` snapshot fallback for cross-restart choreography wake**

- **Priority:** High
- **Depends on:** FLOW-104
- **Owner:** Exeris Implementer
- **Description:** Implements the ROADMAP-tracked gap: `FlowScheduler.lookupParked()` must consult `snapshotStore` as a fallback when the in-memory parked map has no entry (post-restart recovery path). Requirements:
  - In-memory O(1) fast path unchanged
  - On miss: `snapshotStore.load(instanceIdMost, instanceIdLeast)` → filter `FlowState.PARKED` → reconstruct `FlowContext`
  - Negative cache for repeated misses to prevent store hammering under choreography polling
  - No allocation on in-memory hit path
  - Only active when `FlowEngineConfig.persistenceEnabled` is true; behaviour unchanged if persistence is disabled
- **Acceptance:** New test in `AbstractFlowChoreographyTck` or `AbstractSagaRecoveryTck` covering restart + choreography wake; Community binding passes in CI.

---

**FLOW-106 — [TCK] `AbstractDistributedFlowSnapshotStoreTck` + Community JDBC binding**

- **Priority:** High
- **Depends on:** FLOW-101, FLOW-104
- **Owner:** Exeris TCK/Test
- **Description:** New abstract TCK suite for persistence-backed `FlowSnapshotStore`:
  - `save → load` round-trip
  - `delete` removes the entry
  - `listParked` returns only PARKED instances (if API added)
  - Cross-restart simulation: save snapshot, new store instance, load → verify state intact
  - Concurrent saves under Virtual Thread concurrency: no data races
  - `CommunityJdbcFlowSnapshotStoreTckTest` in `exeris-kernel-community` extends this suite; uses embedded PostgreSQL (Testcontainers) or H2-compatible DDL fallback
- **Acceptance:** TCK passes in CI. Enterprise binding obligation recorded.

---

**FLOW-107 — [IMPL] Terminal-State Catalog bounded retention**

- **Priority:** Medium
- **Depends on:** FLOW-101 architecture sign-off
- **Owner:** Exeris Implementer
- **Description:** Implements the ROADMAP-tracked gap for `CoreFlowRuntime.terminalStateCatalog`. Add `terminalCatalogMaxSize` to `FlowEngineConfig` (default: unbounded for backward compatibility). When the limit is reached, apply LRU eviction. Correctness requirement: an evicted entry must be recoverable from `snapshotStore` (state = `COMPLETED` or `FAILED_ROLLEDBACK`) before the engine accepts a re-submit for that instance — the idempotency fence must not be weakened.
- **Acceptance:** `AbstractFlowEngineTck` test for bounded catalog + eviction; idempotency guarantees do not regress.

---

**FLOW-108 — [IMPL] `FlowEngineShutdownEvent` JFR implementation**

- **Priority:** Low
- **Owner:** Exeris Implementer
- **Description:** Implements the ROADMAP-tracked gap. Create `FlowEngineShutdownEvent` in `eu.exeris.kernel.core.flow.jfr`. Emit at `close()` completion. Fields (per `flow.md` JFR Events table): `engineName`, `activeFlows`, `parkedFlows`, `completedFlows`, `failedFlows`, `persistenceEnabled`, `compensationEnabled`. Additionally capture `shutdownDurationNs`.
- **Acceptance:** `AbstractFlowEngineTck` `RecordingStream` assertion for shutdown event emission; Community binding passes.

---

#### EPIC-2: Distributed Events — Kafka/Redpanda Community Driver

**EVENT-201 — [ARCH][DECIDED] Kafka driver placement: Community tier vs. Enterprise-only**

- **Priority:** Critical / Blocker
- **Owner:** Exeris Architect
- **Description:** `events.md` describes Kafka/Redpanda as a supported backend using "the Kafka wire protocol directly via Panama FFM socket operations". This capability does not exist in Community today. Decide:
  - Is a Panama FFM Kafka wire protocol driver realistic in the open-core Community tier?
  - Does Community receive a simplified Kafka driver (Kafka Java client, NIO-backed, no zero-copy) while Enterprise holds the native Panama FFM path?
  - Do ADR-007 or ADR-008 impose the Community/Enterprise split?
  - Is `CommunityEventBusOutboxBrokerPort` the correct extension point for a Kafka broker port binding?
- **Acceptance:** Decision recorded in ADR or authoritative note in `events.md`; placement is unambiguous.
- **Note:** The Core-shared placement decision (Core owns session orchestration; Community and Enterprise bind differently) has been established as the intended model — see "Events: Kafka/Redpanda Driver — Core-Shared Implementation Model" above. This item confirms and documents that decision with ADR backing.

> **[DECISION — 2026-04-27]**
>
> **Core placement → CONFIRMED.** `eu.exeris.kernel.core.events.kafka` owns the Kafka session orchestration (producer lifecycle, consumer poll/commit state machine, delivery acknowledgement, `OutboxBrokerPort` integration). Core carries zero dependency on `org.apache.kafka.*` — it orchestrates through existing `OutboxBrokerPort` and `EventLoop` SPI contracts. This is structurally identical to how Core drives TLS phase transitions without knowing which OpenSSL symbols Community or Enterprise use. Wall compliance: PASS.
>
> **Community implementation → Kafka Java client (NIO-backed).** ADR-008 explicitly reserves the "JDBC Tax" / "Syscall Tax" tolerance for Community. The Kafka Java client is the same allocation category as the existing JDBC outbox. Acceptable under the Community best-effort performance contract. The client must not appear in Core or SPI. Wall compliance: PASS.
>
> **`OutboxBrokerPort` as extension point → CONFIRMED.** `CommunityEventBusOutboxBrokerPort` already demonstrates the pattern. A `KafkaOutboxBrokerPort` implements the same contract and forwards batched entries to a Kafka producer instead of the in-memory bus. No new SPI interface is needed for the Outbox delivery path.
>
> **Module placement → NEW MODULE `exeris-kernel-community-kafka`.** The Kafka Java client transitive dependency tree (`kafka-clients` → `zstd-jni`, `lz4-java`, `snappy-java`, `jackson-databind`) must not pollute `exeris-kernel-community` for operators running single-node kernels. A separate Maven module `exeris-kernel-community-kafka` (depends on `exeris-kernel-community` + `kafka-clients`) is the correct isolation boundary, consistent with ADR-009's rationale for module separation. Registers `KafkaEventProvider` via `ServiceLoader`; automatic when JAR is on classpath. `exeris-kernel-bom` and root reactor `pom.xml` must declare the new module.
>
> **Kafka and Redpanda → single driver path.** Both brokers communicate over Kafka protocol v2; no separate Redpanda-specific code.
>
> **Unblocks:** EVENT-202, EVENT-203, EVENT-204.

---

**EVENT-202 — [ARCH] `EventEngine` SPI extension audit for multi-backend**

- **Priority:** High
- **Depends on:** EVENT-201
- **Owner:** Exeris Architect
- **Description:** Does the current `EventEngine` SPI (`EventBus`, `EventQueue`, `EventLoop`, `EventRegistry`) suffice for a Kafka-backed implementation? Specifically:
  - Is `EventBus.publish()` + off-heap `EventPayload` lifecycle compatible with Kafka producer send (may require serialise → `ProducerRecord` step)?
  - Does the `EventLoop` contract cover Kafka consumer group poll/commit cycles?
  - Are `EventStreamReader` / `EventStreamAppender` (currently "Target State — not yet implemented") required before a Kafka driver can be built?
  - Is `OutboxBrokerPort` the correct and sufficient extension point for Kafka delivery?
- **Acceptance:** SPI gap analysis recorded; list of required new SPI types produced, or confirmation that existing contracts suffice.

---

**EVENT-203 — [IMPL] `EventStreamReader` / `EventStreamAppender` SPI skeletons**

- **Priority:** High
- **Depends on:** EVENT-202
- **Owner:** Exeris Implementer
- **Description:** Define the SPI interfaces referenced in `events.md` as "Target State". `EventStreamReader`: `replayFrom(StreamId, Instant)`, `replayFromVersion(StreamId, long)`, `replayByType(String, Instant)` — all return `EventStream`. `EventStreamAppender`: `append(StreamId, EventDescriptor, EventPayload)`. Supporting types: `StreamId` as a primitive `record` (Valhalla-ready, no identity operations); `EventStream` as `Iterable<EventPayload>` with auto-close per payload. All interfaces are SPI-blind — no Kafka, JDBC, or broker-specific types in the SPI package.
- **Acceptance:** SPI compiles; no implementation yet (skeleton for TCK and downstream binding).

---

**EVENT-204 — [IMPL] Community Kafka/Redpanda `EventEngine` provider (NIO-backed)**

- **Priority:** High
- **Depends on:** EVENT-201, EVENT-202, EVENT-203
- **Owner:** Exeris Implementer
- **Description:** Implement `KafkaEventEngine` Community provider in `exeris-kernel-community` (or `exeris-kernel-community-kafka` submodule per FLOW-102 placement decision analogue). Requirements:
  - Kafka Java client (NIO-backed; acceptable under the Community best-effort performance contract)
  - `EventBus.publish()` → Kafka producer send (async; `StructuredTaskScope` for completion handling)
  - `EventLoop` → Kafka consumer group poll loop (one virtual thread per poll iteration; `EventQueue` backpressure on arrival)
  - `OutboxBrokerPort` → Kafka delivery adapter reusing the existing `OutboxOrchestrator`
  - `EventStreamReader` → Kafka consumer seek + poll
  - `EventStreamAppender` → Kafka producer with explicit partition/offset targeting
  - No `ThreadLocal`; consumer rebalance must not block carrier threads
  - Configuration via `EventEngineConfig` extensions: `bootstrap.servers`, topic prefix, `group.id`
  - Registered via `ServiceLoader` as `EventProvider`
- **Acceptance:** Integration test with embedded Kafka (`Testcontainers KafkaContainer`); `AbstractEventEngineTck` passes.

---

**EVENT-205 — [TCK] TCK gaps from `events.md` — registry conflict and backpressure**

- **Priority:** Medium
- **Owner:** Exeris TCK/Test
- **Description:** Implement TCK gaps explicitly flagged in `events.md`:
  - `EventRegistry` ordinal conflict: `EX-EVENT-6003` thrown on duplicate type registration
  - Backpressure: `EX-EVENT-6002` thrown with correct `rawArgs` (`eventType`, `queueDepth`, `queueCapacity`) when queue is at capacity
  - Both as abstract TCK suites with Community bindings
- **Acceptance:** CI passes; `rawArgs` layout matches `KernelErrorCodes.java` source of truth.

---

**EVENT-206 — [TCK] `AbstractKafkaEventEngineTck` + Community Kafka binding**

- **Priority:** High
- **Depends on:** EVENT-204
- **Owner:** Exeris TCK/Test
- **Description:** Abstract TCK suite for Kafka-backed `EventEngine`:
  - Publish + consume round-trip (at-least-once semantics)
  - Outbox guarantee: broker disconnect mid-flight → event not lost in DB outbox
  - Replay from offset and from timestamp
  - Dead Letter Queue transition on `max-retries` exhaustion
  - Consumer group rebalance does not pin carrier threads (`FlowCarrierPinningTck` pattern)
  - `CommunityKafkaEventEngineTckTest` in `exeris-kernel-community` using Testcontainers Kafka 3.x
- **Acceptance:** CI passes with Testcontainers Kafka 3.x. Enterprise binding obligation recorded.

---

#### EPIC-3: Flow + Events Integration for Distributed Architecture

**DIST-301 — [ARCH][DECIDED] Distributed Saga state distribution model → ADR-013**

- **Priority:** Critical
- **Owner:** Exeris Architect
- **Description:** Define the architectural model for passing saga state between distributed services and across restarts. Three options to evaluate:
  - **Option A:** `FlowSnapshotStore` JDBC-backed + choreography via Kafka Events (one topic per saga type). Each service runs its own `FlowEngine` instance; shared DB holds canonical saga state. Single-writer semantics enforced by DB PK constraints.
  - **Option B:** Centralised `FlowEngine` (single process / single writer per saga type) with distributed event bus (Kafka) for step triggers. Simpler consistency model; harder to scale.
  - **Option C:** Saga state in Kafka compacted topic (Kafka as snapshot store). Eliminates JDBC dependency; requires Kafka-backed `FlowSnapshotStore` implementation.
  - For each option: assess blast radius on The Wall (SPI blindness), impact on `IdempotencyGuard`, and compatibility with the existing `FlowChoreographyBridge`.
- **Acceptance:** New ADR-013 (or equivalent) produced with chosen option and rationale. ADR must be signed off before DIST-302 or DIST-303 implementation begins.

> **[DECISION — 2026-04-27]**
>
> **SELECTED: Option A** — JDBC-backed `FlowSnapshotStore` (shared DB) + Kafka Events for choreography wake.
>
> **Rationale:** Option A requires the smallest delta from the existing implementation. `FlowSnapshotStore` SPI already exists; `JdbcFlowSnapshotStore` (FLOW-104) is the only new persistence component. Kafka is added for choreography wake events only — `FlowChoreographyBridge` (Core-internal) already accepts any `EventBus`; wiring `KafkaEventEngine.bus()` into `registerChoreographyMapper` requires **zero Core changes**. Option B is a single point of failure incompatible with the per-service `FlowEngine` model. Option C is incompatible with the `schemaVersion` optimistic locking decision from FLOW-101-4: a Kafka compacted topic cannot enforce the CAS semantics needed to prevent lost-update races between service nodes. Option C is deferred post-v1.0.
>
> **Wall compliance:** PASS. Core orchestrates through `FlowSnapshotStore` and `OutboxBrokerPort` / `EventLoop` SPI contracts only. No JDBC or Kafka types in Core or SPI.
>
> **`IdempotencyGuard` impact:** Minor. Each service instance runs its own `CoreIdempotencyGuard` (heap-based CAS). Cross-instance idempotency is enforced by the `schemaVersion` optimistic lock at the DB layer — a second write for the same step from a second node conflicts on `schema_version` and throws `EX-FLOW-7002/OPTIMISTIC_LOCK_CONFLICT`. The `IdempotencyGuard` SPI contract is unchanged.
>
> **Core changes required:** None. `FlowChoreographyBridge` wires to Kafka `EventBus` without modification.
>
> **ADR-013 required:** YES. This decision changes the architectural assumption about saga state scope from "in-process / heap-only" to "distributed / DB-canonical" — a boundary change that the ROADMAP explicitly flags as requiring ADR treatment. ADR-013 must record: Option A selected; rationale against B and C; `schemaVersion` optimistic lock contract; Kafka choreography wake contract; v1.0 re-evaluation trigger for Option C.
>
> **Unblocks:** DIST-302, DIST-303 (after FLOW-104 and EVENT-204 complete).

---

**DIST-302 — [IMPL] Flow → Events: distributed choreography handoff**

- **Priority:** High
- **Depends on:** DIST-301, EVENT-204, FLOW-104
- **Owner:** Exeris Implementer
- **Description:** Implement the pattern where `FlowChoreographyMapper` consumes events from a Kafka `EventEngine` and wakes or starts saga instances. Requirements:
  - `FlowChoreographyBridge` (already in Core) must be wireable to a Kafka `EventLoop` consumer
  - Event payload → `ChoreographyDecision` deserialisation with minimal heap allocation on hot path
  - Cross-service saga instance routing: event payload must carry `instanceIdMost` / `instanceIdLeast` for wake routing
  - At-least-once delivery with `IdempotencyGuard` fence (already in SPI) preventing duplicate step execution
- **Acceptance:** Integration test: Service A starts saga and parks; Service B receives Kafka event, wakes saga; state persisted in `JdbcFlowSnapshotStore` and consistent across both service processes.

---

**DIST-303 — [IMPL] Long-running vs. short-lived saga TTL management**

- **Priority:** Medium
- **Depends on:** FLOW-101, FLOW-104
- **Owner:** Exeris Implementer
- **Description:** `FlowSnapshot.timeout` field exists but is not enforced at runtime. Implement:
  - `FlowEngineConfig.defaultSagaTimeoutShort` (e.g. 30 s for transactional sagas)
  - `FlowEngineConfig.defaultSagaTimeoutLong` (e.g. 30 days for long-running business process sagas)
  - Timeout enforcement in the scheduler: on wake, check `snapshot.timeout().isBefore(Instant.now())` → trigger compensation path
  - TTL-based eviction from `terminalStateCatalog` and `exeris_saga_state` table (configurable retention period). *Not built: timeout enforcement was delivered, row eviction was not, and retention of terminal rows belongs to the binder.*
  - JFR event: `FlowTimeoutEvent` with fields `definitionName`, `instanceIdMost`, `instanceIdLeast`, `timeoutAt`
- **Acceptance:** `AbstractFlowEngineTck` test for timeout-triggered compensation; TCK passes.

---

#### EPIC-4: Missing TCK Bindings (v1.0 quality gate prerequisites)

**TCK-401 — `CommunityFlowIdempotencyGuardTckTest`**

- **Priority:** High
- **Owner:** Exeris TCK/Test
- **Description:** Implements ROADMAP-tracked gap. Add `CommunityFlowIdempotencyGuardTckTest` in `exeris-kernel-community/src/test/` extending `AbstractIdempotencyGuardTck`. SUT: `CoreIdempotencyGuard`. No new SPI surface required.
- **Acceptance:** CI passes.

---

**TCK-402 — `CommunityFlowZeroAllocTckTest`**

- **Priority:** High
- **Owner:** Exeris TCK/Test
- **Description:** Implements ROADMAP-tracked gap. Add `CommunityFlowZeroAllocTckTest` extending `FlowZeroAllocTck`. Assert low-allocation / zero-allocation behaviour on the hot scheduler path for the Community tier. Allocation budget must be defined explicitly in the test.
- **Acceptance:** CI passes; allocation budget documented in test.

---

#### Validation Gates for EPIC-1 through EPIC-4

| Gate | Trigger |
|:-----|:--------|
| Architecture sign-off: FLOW-101, FLOW-102, EVENT-201, DIST-301 | **Blocker** — no implementation begins until all four decisions are recorded |
| `AbstractSagaRecoveryTck` + `AbstractDistributedFlowSnapshotStoreTck` CI pass | **Blocker** before FLOW-104 merges |
| `AbstractKafkaEventEngineTck` CI pass (Testcontainers) | **Blocker** before EVENT-204 merges |
| Performance/Memory audit of FLOW-104, FLOW-105, EVENT-204 | **Required** — distributed paths must not allocate on the in-memory fast path |
| ADR-013 review and sign-off (DIST-301) | **Required** before any cross-service saga state work starts; required before v1.0 |
| `flow.md` and `events.md` updated | **Required** after each EPIC merge |

---

## Known Gaps / Future Work planned for v0.8

### Quality: PMD Suppression Reduction Continuation (QA-010..018)

**Gap:** The aspirational v0.7 target of ≤ 100 PMD suppressions in main code was not reached. QA-008 closed one `GodClass` (`CommunityGraphCypherHelper`) in Sprint 8d using the `Executor` + Reader + Writer + Identifier helpers pattern; nine remaining `GodClass`-flagged classes still carry suppressions.

**Owner:** Cross-cutting quality backlog.

**Resolution:** Apply the QA-008 decomposition pattern to each remaining `GodClass`, one PR per class, preserving transactional/lifecycle cohesion via shared service interfaces:

- QA-010 `CommunityPersistenceEngine`
- QA-011 `CommunityHttpRequestProcessor`
- QA-012 `Slf4jTelemetrySink`
- QA-013 `NativeTcpCarrier`
- QA-014 `OutboxOrchestrator`
- QA-015 `CommunityHttpClientEngine`
- QA-016 `NativeTcpStream`
- QA-017 `JdbcFlowSnapshotStore`
- QA-018 `CommunityHttp2SessionProcessor` and `SubsystemOrchestrator`

**Merge Gate:** Each PR closes at minimum one `GodClass` suppression; cumulative effect must move the main-source suppression count toward the ≤ 100 target. Re-evaluate the target at v0.8 close.

**Status (v0.8):** **DELIVERED** in Sprint 1 / Sprint 3 — all nine decompositions landed (QA-010 `CommunityPersistenceEngine`, QA-011 `CommunityHttpRequestProcessor`, QA-012 `Slf4jTelemetrySink`, QA-013 `NativeTcpCarrier` → `NativeTcpSocketBackend`/`NativeTcpProbe` + `NativeTcpReactor`, QA-014 `OutboxOrchestrator`, QA-015 `CommunityHttpClientEngine`, QA-016 `NativeTcpStream`, QA-017 `JdbcFlowSnapshotStore` codec extract, QA-018 `CommunityHttp2SessionProcessor` four seams + `SubsystemOrchestrator` with ADR-026 amendment record). Refactor-only; per-PR detail in git log.

---

### Runtime: Hot-Path Collections Watch-Items (Sprint 8e carry-over)

**Gap:** The Sprint 8e Hot-Path Collections Review (`docs/release/hot-path-collections-review.md`) discharged the v0.7 gate with no replacements but recorded three watch-items for v0.8 if a future profile shows real contention.

**Owner:** Core / Flow / Transport subsystem.

**Resolution:** Each watch-item is gated on a measured profile signal — do not implement speculatively:

- **Idempotency-guard inner-map → packed `volatile long[]` bitmap** once plan-compile-time step count is reachable from `CoreIdempotencyGuard`. Removes inner `ConcurrentHashMap` and `Integer` autobox; gated on a measured allocation hit on the dispatch path.
- **`pendingWriteInterest` identity keyset** (NIC reactor) only if a stress profile shows the CHM keyset as a hot CAS site.
- **Parked-lookup miss-cache as ring buffer** only if the lock-guarded `ArrayDeque` shows up under contended bridge-miss workloads.

**Merge Gate:** Any adoption must remain Community-internal, keep SPI/Core contracts unchanged, and show measurable benefit under representative profiling — same gate as the parent "Runtime: Hot-Path Collections Review" entry.

**Status (v0.8):** **CARRIED** — each watch-item is gated on a measured profile signal that did not materialise in v0.8 (do-not-implement-speculatively). Re-evaluated at v0.9. (PERF-072 ingress-read elision below is the one allocation win that *was* signalled and landed.)

---

### Transport: Zero-Allocation Ingress Read — Elide Per-Read Segment Slice (Sprint 6 PERF-072)

**Gap:** The plain-socket ingress read path allocates a fresh heap `NativeMemorySegmentImpl` wrapper on **every** read. `NativeTcpCarrier.readIngress` calls `NativeTcpStream.readPlainIngress(slab.segment(), (int) slab.capacity())`, where `slab.capacity() == slab.segment().byteSize()` (`AbstractLoanedBuffer.capacity()`). Both seam and NIO read paths in `NativeTcpStreamPlainSocketIo` then evaluate `target.asSlice(0, maxBytes)` — but since `maxBytes == target.byteSize()`, the slice is base- and length-identical to `target`: a pure wrapper allocation with no semantic effect. A constrained `entity-read-by-id` JFR profile (`-XX:+UseSerialGC -XX:ActiveProcessorCount=1 -Xmx192m`, ~3.1k rps) attributed ~2,400 `ObjectAllocationSample` hits to `asSliceNoCheck`/`dup` under `trySocketSeamRead → readPlainIngress → readIngress`. STW pause is negligible (37 ms over 46 s) but the run was CPU-throttled 465/547 cgroup periods, so allocation→GC CPU (470 ms) competes directly with request servicing — reducing it tightens the throttled tail rather than the pause budget.

**Owner:** Transport subsystem (`exeris-kernel-community`).

**Resolution:** Guard the slice so it materialises only for a genuine sub-range: `MemorySegment dst = maxBytes == target.byteSize() ? target : target.asSlice(0, maxBytes)`, passing `dst` to the `recv` downcall (length is already a separate argument, so the full segment is safe) and to the NIO-fallback `asByteBuffer()`. The guard is also semantically required on the NIO path — a `ByteBuffer` over the full segment would have `capacity == byteSize`, letting `channel.read()` overrun `maxBytes`; eliding only on equality keeps behaviour identical. Egress `send`/write paths pass a real `(offset, length)` sub-range and are intentionally left unchanged.

**Merge Gate:** Community-internal only — no SPI/Core contract change, ownership and loaned-buffer lifecycle unchanged. Existing transport read/write coverage stays green (`NativeTcpClientServerE2eIntegrationTest`, stream wakeup tests). Validation: a re-run of the constrained `entity-read-by-id` JFR shows `NativeMemorySegmentImpl`/`asSliceNoCheck`/`dup` samples under the ingress read path drop to ~0; a JMH `-prof gc` harness over `readIngress` asserts `gc.alloc.rate.norm ≈ 0 B/op` on the seam-read path.

**Status (v0.8):** **DELIVERED** in Sprint 6 (PERF-072) — the full-slab `asSlice` wrapper is elided on the ingress read path; egress sub-range slices unchanged. Community-internal, no SPI/Core change.

---

### Security: `@RequiresRole` Operator Wiring

**Gap:** ADR-014 compile-time RBAC machinery is in place (Sprints 8a / 8b-i / 8b-ii) but the operator-side wiring deferred from Sprint 8b-ii has not landed: the `LazyConstant<RoleCheckRegistry>` bootstrap loader, automatic discovery and wiring of the APT-generated registry into runtime, and `ImmutablePrincipal.roleMask()` integration with the CitadelGuard fast path.

**Owner:** Core / Bootstrap / Security subsystem.

**Resolution:** Wire the APT-generated `RoleCheckRegistry` into the runtime via a `LazyConstant` bootstrap loader so consumers do not need to construct the registry manually. Integrate `ImmutablePrincipal.roleMask()` so `@RequiresRole`-annotated entry points resolve through the bitmask path without falling back to `CitadelGuard.requireRole`.

**Merge Gate:** Bootstrap regression tests pass with autoload; zero-allocation TCK continues to pass on the wired path.

**Status (v0.8):** **DELIVERED** in Sprint 4 (SEC-080, ADR-014 §3) — `GeneratedRoleRegistryLoader` resolves the APT-generated `RoleCheckRegistry` reflectively (FQN, no compile edge), binds its accessors to `MethodHandle`s once at bootstrap as a `RoleRegistry`, fail-closed empty singleton when no `@RequiresRole` is compiled. `SecurityInterceptor` populates `roleMask` via a Core-internal `MaskedPrincipal`; `RoleRegistryLoaded` JFR added. **Descoped:** kernel-edge URL→`methodId` enforcement is an `exeris-tooling` codegen concern (dispatcher is path/scope-based), not `CommunityHttpRequestDispatcher`. New TCKs: `AbstractGeneratedRoleRegistryLoaderTck` + `AbstractRoleMaskPopulationTck`.

---

### HTTP/2: Community Lifecycle Hardening

**Gap:** Community HTTP/2 support is already exercised in real scenarios, but stream lifecycle, shutdown/drain behavior, and ownership boundaries between transport and HTTP still need deeper hardening for production-candidate use.

**Owner:** HTTP / Transport subsystem.

**Resolution:** Harden stream table ownership, stream lifecycle transitions, GOAWAY/drain behavior, and concurrency controls on the Community transport path.

**Merge Gate:** Lifecycle and shutdown/drain behavior validated by regression/integration tests.

**Status (v0.8):** **PARTIAL** — RFC 7540 §5.1.1/§5.1.2 stream-identifier admission landed in Sprint 5 (HTTP-112, `Http2SessionContextAdmissionTest`) and the h2c upgrade path is the next entry. Deeper GOAWAY/drain ownership and concurrency-control hardening remain ongoing.

---

### HTTP/2: h2c Upgrade Path RFC 7540 §3.2 Compliance (Sprint 6 HTTP-137)

**Gap:** `CommunityHttp2SessionProcessor.handleUpgrade` (`exeris-kernel-community/src/main/java/eu/exeris/kernel/community/http/CommunityHttp2SessionProcessor.java:103-114`) violates RFC 7540 §3.2 by entering the HTTP/2 frame loop immediately after the `101 Switching Protocols` response. Three required transitions are missing:

1. **Connection preface not consumed.** After `101`, the client MUST send the 24-byte preface `PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n` before any frame. `handleUpgrade` skips straight to `processBufferedHttp2Frames`, which parses the first 9 bytes (`PRI * HTT`) as a frame header in `Http2FrameParser.parseAndValidate` — the parse throws, the loop returns `HTTP2_FRAME_LOOP_INVALID`, and the processor sends `GOAWAY PROTOCOL_ERROR` with `last_stream_id=0`. Symptom: `curl --http2 http://localhost/...` exits with `GOAWAY error=1 last_stream_id=0` on the first request.
2. **`HTTP2-Settings` header not applied.** `CommunityHttpH2cUpgradeDetector.isH2cUpgradeIntent` matches on `Upgrade: h2c` + `Connection: Upgrade` only — the base64url-encoded `HTTP2-Settings: ...` payload from the original HTTP/1.1 request is discarded instead of being decoded and applied as the client's initial SETTINGS frame via `Http2SessionContext.processSettingsPayload`.
3. **Original request not synthesized as stream 1.** RFC 7540 §3.2.1 requires the upgraded HTTP/1.1 request to be assigned stream identifier 1 with the client side implicitly half-closed; the response is then written on stream 1 as HEADERS + DATA + END_STREAM. The current implementation neither dispatches the originating request nor reserves the stream identifier, leaving the upgraded request silently dropped if the preface bug above is fixed in isolation.

Prior-knowledge HTTP/2 (`handlePriorKnowledge` lines 88-101) is unaffected — it is invoked only after `CommunityHttpH2cUpgradeDetector.isHttp2PriorKnowledgePreface` has matched the 24-byte preface, so the preface bytes are naturally outside the frame-loop window when control transfers. ALPN-negotiated HTTPS HTTP/2 reaches the same prior-knowledge path and is also unaffected. Scope therefore narrows to cleartext h2c Upgrade only — `curl --http2`, k6, wrk2 against cleartext endpoints, and dev/loopback flows.

**Owner:** HTTP / Transport subsystem.

**Status (v0.13):** **DELIVERED, with one item decided against.** The session consumes the 24-byte preface after `101` (a mismatch is `GOAWAY(PROTOCOL_ERROR)` with last-stream-id 0), requires the client's SETTINGS frame first, and answers the upgrade request on stream 1 once that SETTINGS frame is applied; a later HEADERS on stream 1 is a protocol error. The `HTTP2-Settings` header is not applied: the client's real SETTINGS frame is in force before stream 1 is dispatched, so nothing depends on it, and requiring it would refuse clients served today. The TCK item is open as #757; `Http2UpgradePrefaceTest` pins the Community engine.

**Resolution:** Three coordinated changes landing as a single PR:

1. **Detector — extract `HTTP2-Settings`.** Extend `CommunityHttpH2cUpgradeDetector.isH2cUpgradeIntent` (or a sibling extractor method) to capture the `HTTP2-Settings` header value when the upgrade intent is detected; thread the base64url-decoded payload and the parsed originating `HttpRequest` through `handleHttp1UpgradeToH2c` into `CommunityHttp2SessionProcessor.handleUpgrade`.
2. **Processor — consume preface + apply peer SETTINGS + synthesize stream 1.** Rewrite `handleUpgrade` so that, after writing `101 Switching Protocols`, it: (a) validates and consumes the 24-byte preface from the aggregate (or buffers additional reads until the preface is fully received), with mismatch → `GOAWAY PROTOCOL_ERROR last_stream_id=0`; (b) applies the decoded `HTTP2-Settings` payload via the existing `Http2SessionContext.processSettingsPayload(MemorySegment, int)` before entering the frame loop; (c) dispatches the original `HttpRequest` directly through `CommunityHttpRequestDispatcher` (no codec round-trip), writes the response back as `HEADERS` + `DATA` with `stream_id=1` and `END_STREAM`, and seeds `Http2SessionContext.lastProcessedStreamId = 1` so subsequent client streams must use odd identifiers `> 1` per RFC 7540 §5.1.1.
3. **TCK — adversarial h2c upgrade scenarios.** Extend `AbstractHttpServerEngineTck` (or `AbstractHttpProviderTck` if more appropriate) with a parameterized h2c upgrade scenario that performs the full `curl --http2`-equivalent flow over an in-process socket: HTTP/1.1 `POST` with `Upgrade: h2c`, `Connection: Upgrade`, `HTTP2-Settings: <base64url>`; expect `101 Switching Protocols`; send preface + (no further frames, the request body already crossed in HTTP/1.1 form); expect response on stream 1 carrying `END_STREAM`. Additional adversarial cases: corrupted preface (`PRI * HTTP/9.9...`), missing preface (TCP close before 24 bytes received), malformed `HTTP2-Settings` payload (odd byte length, unknown setting IDs handled per the existing `Http2SessionContext` rules).

**Merge Gate:** `curl --http2 http://localhost:<port>/...` against a `CommunityHttpServerEngine` returns the expected response (no `GOAWAY error=1`); h2c upgrade TCK scenarios green (positive + adversarial); HTTP/2 prior-knowledge tests remain green (no regression on the unaffected path); stream identifier accounting per RFC 7540 §5.1.1 verified via TCK assertion that stream 3 sent by the client immediately after upgrade is accepted while stream 2 is rejected with `PROTOCOL_ERROR`.

**Status (v0.8):** **NOT DELIVERED.** On the 0.8 line the detector matched the upgrade intent only: `HTTP2-Settings` was not extracted, the processor did not consume the connection preface, and the original request was not answered on stream 1, so cleartext `curl --http2` still ended in `GOAWAY error=1`. Prior-knowledge and ALPN paths were unaffected. The v0.13 status above records what is delivered.

---

### HTTP/2: Rapid Reset (CVE-2023-44487) Flood Defense

**Gap:** `CommunityHttp2SessionProcessor` handles each inbound `RST_STREAM` per-frame (`CommunityHttp2SessionProcessor.java:243`), and `Http2SessionContext.resetRequestStream` frees the stream's concurrency slot. There is **no per-window `RST_STREAM` budget** — a peer can open-then-immediately-reset streams without bound (the freed slot means `SETTINGS_MAX_CONCURRENT_STREAMS` is never reached), forcing unbounded request setup/teardown work. This is CVE-2023-44487 (the 2023 HTTP/2 Rapid Reset DoS). Surfaced by the v0.9 Sprint 4c Phase 2 adversarial sweep.

**Layer note — distinct from `TransportStream.reset(long)` (downstream issue #23):** this is an **inbound HTTP/2 codec** flood defense (peer floods *us* with `RST_STREAM` *frames* over one TCP stream); the transport-stream abort SPI is an **outbound transport-layer** capability (QUIC stream reset / TCP abortive close). Same word, different layer and direction — neither blocks the other. See the "Transport-Agnostic Stream Abort" entry.

**Owner:** HTTP subsystem (Community codec).

**Resolution:** Add a per-connection sliding-window `RST_STREAM` counter to `Http2SessionContext`; once inbound resets exceed a configurable budget within the window, emit `GOAWAY(ENHANCE_YOUR_CALM)` and stop admitting new streams on the connection. Surface a config knob (default tuned to a generous-but-finite per-connection reset rate) and a secret-safe JFR flood event (counts + connection id only). The executable spec already exists: `Http2RapidResetSpecTest` (`@Disabled`) encodes the open+reset flood pattern and the expected throttle — enable it when the seam lands.

**Merge Gate:** `Http2RapidResetSpecTest` enabled and green; config knob documented; JFR flood event emitted under attack and silent under normal load; no regression on legitimate `RST_STREAM` (client cancel) within budget.

**Status (v0.9):** **DELIVERED** — `Http2SessionContext` gained a per-connection **net** rapid-reset budget: each inbound `RST_STREAM` (`recordInboundRstStream()`) increments a counter, each request that reaches dispatch (`recordDispatchedRequest()`) credits it back (floor 0), so a peer doing real work — even one that cancels streams — keeps the net count low while an open-then-reset flood that performs no work drives it past the budget. Crossing `HTTP2_RAPID_RESET_BUDGET` (`200`, 2× the §6.5.2 concurrent-stream floor) makes `CommunityHttp2SessionProcessor` emit `GOAWAY(ENHANCE_YOUR_CALM)` (code `0x0B`) and stop the frame loop. **Net counter, not a time window:** decoupling the flood signal from completed work satisfies "no regression on legitimate `RST_STREAM` within budget" deterministically (no wall-clock / `Clock` dependency on the codec hot path). **Budget knob:** kept a codec-internal constant rather than an `HttpConfig` SPI field — this hardening is "no SPI change" (The Wall: an HTTP/2 logical stream is multiplexed over one TCP `TransportStream`, so there is no implementation-blind SPI seam), which also avoids an orphan config knob. Secret-safe single-phase JFR `Http2RapidResetFloodEvent` (net count + last processed stream id only) maps to `EX-HTTP-4010`. `Http2RapidResetSpecTest` un-`@Disabled` — flood-trips-at-budget + legitimate-cancels-do-not-trip, green; full HTTP suite (84 tests) green; `docs/subsystems/http.md` documents the defense.

---

### Persistence: Latency-Keyed Admission Fairness Gate (ADR-035 follow-up)

**Gap:** ADR-035 recalibrated Community admission so a full pool sheds only once `pendingAcquires > ceil(maxPool × queueDepthAllowanceRatio)` (default ratio `8.0`). Because *all* shed branches in `CommunityPersistenceAdmissionController` — including `REJECT_GUARD_BAND_FAIRNESS` and the early-guard-band check — are gated behind that single queue-depth allowance, the fairness/guard-band machinery (`FairnessTracker.indicatesAdmissionStress`, `shouldRejectEarlyInGuardBand`) is effectively dormant under the default ratio: it only re-arms when an operator lowers `queueDepthAllowanceRatio`, which *also* sheds the small-pool burst the recalibration exists to admit. The two shed signals (depth-based backpressure and fairness) cannot be tuned apart through one scalar knob. See ADR-035 §Consequences ("Fairness/guard-band machinery is intentionally dormant under the default ratio").

**Owner:** Core / Persistence subsystem.

**Resolution:** Gate the fairness/guard-band shed path on an observed wait-time signal (`queueWaitP95`, already computed by `FairnessTracker.computeSnapshot()` and emitted on `AdmissionDecisionEvent`) instead of on `queueDepthAllowance`. This lets sustained fairness inversion shed independently of `queueDepthAllowanceRatio`, so depth-based small-pool availability and latency-based fairness become separately tunable. Keep the decision non-blocking and zero-allocation on the hot path; expose any new threshold as a `persistence.admission.*` key consistent with the ADR-035 tunable surface.

**Merge Gate:** Community admission tests prove fairness sheds under sustained `queueWaitP95` stress while the default `queueDepthAllowanceRatio=8.0` still admits a transient small-pool burst (the constrained-benchmark regression guard stays green). No SPI field added — The Wall unchanged. Enterprise binding obligation per ADR-035 still applies.

**Status (v0.8):** **CARRIED TO v0.9** — Sprint 0b forward-ported the ADR-035 admission **tunability** (`persistence.admission.*`, depth-allowance shedding) from v0.7.1, but the latency-keyed (`queueWaitP95`) fairness/guard-band shed gate described here is not yet implemented; it remains a v0.9 follow-up.

---

### Persistence: Latency-Keyed Admission Fairness Gate (ADR-035 follow-up)

**Gap:** ADR-035 recalibrated Community admission so a full pool sheds only once `pendingAcquires > ceil(maxPool × queueDepthAllowanceRatio)` (default ratio `8.0`). Because *all* shed branches in `CommunityPersistenceAdmissionController` — including `REJECT_GUARD_BAND_FAIRNESS` and the early-guard-band check — are gated behind that single queue-depth allowance, the fairness/guard-band machinery (`FairnessTracker.indicatesAdmissionStress`, `shouldRejectEarlyInGuardBand`) is effectively dormant under the default ratio: it only re-arms when an operator lowers `queueDepthAllowanceRatio`, which *also* sheds the small-pool burst the recalibration exists to admit. The two shed signals (depth-based backpressure and fairness) cannot be tuned apart through one scalar knob. See ADR-035 §Consequences ("Fairness/guard-band machinery is intentionally dormant under the default ratio").

**Owner:** Core / Persistence subsystem.

**Resolution:** Gate the fairness/guard-band shed path on an observed wait-time signal (`queueWaitP95`, already computed by `FairnessTracker.computeSnapshot()` and emitted on `AdmissionDecisionEvent`) instead of on `queueDepthAllowance`. This lets sustained fairness inversion shed independently of `queueDepthAllowanceRatio`, so depth-based small-pool availability and latency-based fairness become separately tunable. Keep the decision non-blocking and zero-allocation on the hot path; expose any new threshold as a `persistence.admission.*` key consistent with the ADR-035 tunable surface.

**Merge Gate:** Community admission tests prove fairness sheds under sustained `queueWaitP95` stress while the default `queueDepthAllowanceRatio=8.0` still admits a transient small-pool burst (the constrained-benchmark regression guard stays green). No SPI field added — The Wall unchanged. Enterprise binding obligation per ADR-035 still applies.

---

### Flow: Production Correctness Hardening

**Gap:** Flow has proven product importance, but durability/recovery and E2E correctness confidence still need to move from exploratory evidence to production-candidate confidence.

**Owner:** Flow subsystem.

**Resolution:** Add restart-under-load tests, drain-semantics tests, durability benchmarks, and stronger validation of unresolved vs failed vs compensated outcomes.

**Merge Gate:** Restart/recovery and outcome correctness suites become mandatory CI gates.

**Status (v0.8):** **DELIVERED** in Sprint 7 (FLOW-110) — restart-under-load and outcome-correctness (unresolved vs failed vs compensated) Flow TCK suites added and promoted to mandatory CI gates. No SPI change. Follow-up: the `closeTimeoutNanos` aggregate-bound drain-semantics refinement carries to v0.9.

---

### Events: Backpressure and Projection Confidence

**Gap:** Events need stronger runtime confidence in their actual supported role for outbox/projection/Flow integration.

**Owner:** Events subsystem.

**Resolution:** Harden queue behavior, projection consistency, retry/dead-letter visibility, and event/Flow coordination under load.

**Merge Gate:** Backpressure and projection consistency tests pass at community target load.

**Status (v0.8):** **PARTIAL** — Sprint 5 added bounded-queue overflow visibility (EVENT-111 `CommunityEventQueueOverflowEvent` JFR) and Sprint 6 made the Kafka integration tests a CI gate (C-P0-02). The broader projection-consistency / retry / dead-letter-visibility-under-load hardening remains open and carries forward.

---

### Graph: Baseline Production Hardening

**Gap:** Graph already works and participates in real scenarios, but CI/TCK and operational confidence for baseline PGQ/Bolt paths still need hardening.

**Owner:** Graph subsystem.

**Resolution:** Prioritize baseline driver stability, correctness tests for exercised PGQ/Bolt paths, resource-usage visibility, and CI coverage for real product scenarios. Avoid broadening Graph scope beyond practical paths already in use.

**Merge Gate:** Baseline Graph correctness/stability tests pass in CI.

**Status (v0.8):** **DELIVERED** in Sprint 7 (GRAPH-111) — `ExecutionGraphZeroAllocTck` and `GraphChurnRatioTck` bound with Community bindings (`CommunityExecutionGraphZeroAllocTckTest`, `CommunityGraphChurnRatioTckIT`); fixed a latent JDK-26 `ObjectAllocationSample` defect in the abstract churn TCK. No SPI change.

---

### HTTP Server: Request Body Decode SPI — Completing the Codec Matrix (Sprint 7 HTTP-138 + ADR-036)

**Gap:** The HTTP body-codec surface is a 2×2 matrix — {request, response} × {encode, decode}. Three quadrants have SPI seams: `HttpRequestBodyEncoder` (0.8.0, ADR-034 — client sends), `HttpResponseBodyEncoder` (0.5.0, ADR-009 — server sends), `HttpResponseBodyDecoder` (0.8.0, ADR-034 — client reads). The fourth — server-side request-body **decode** — has none. `exeris-tooling/KernelHandlerGenerator.buildParseBody` inlines a static Jackson `MAPPER` + `JacksonException` catch into every generated controller (`LoanedBuffer → byte[] → String → readValue`): a build-time Wall breach (a concrete codec symbol baked into application source) plus a double-allocation on the server ingress hot path. The client side resolves cleanly from a registry (`KernelWebClient.decodeSuccessBody`); the server has no symmetric seam, so the asymmetry is real and has a design consequence.

**Owner:** kernel/transport. **Decision:** ADR-036 (server-side request body decoder SPI), resolution site (B) — the generated handler resolves; the kernel router stays type-blind.

**Resolution:**
- **HTTP-138 SPI triplet + driver (kernel).** Add `eu.exeris.kernel.spi.http.HttpRequestBodyDecoder` (`supports(Class<?>, String)`, `decode(LoanedBuffer, Class<?>, HttpRequestDecodingContext)`, `priority()`), `HttpRequestBodyDecoderRegistry` (`@FunctionalInterface resolve` + `empty()` + `of(List)` descending-priority stable sort), and the `HttpRequestDecodingContext` record (`method, path, headers, allocator`) — mirroring the response-decoder triplet verbatim, generics-free with a single confined cast at the resolution site. Wiring mirrors ADR-034: `HttpProvider.requestBodyDecoderRegistry()` default + `HttpKernelProviders.HTTP_REQUEST_BODY_DECODER_REGISTRY` ScopedValue slot + `Optional` accessor; bootstrap via `CommunityHttpProvider`. Community driver `CommunityJsonRequestBodyDecoder` keeps Jackson in the driver (SPI never sees `ObjectMapper` — The Wall, ADR-006). Observable status mapping is preserved by the generated handler (decode failure → `400`, unresolved decoder → `5xx`; no new `415` negotiation — deferred v0.9). `AbstractHttpRequestBodyDecoderTck` + Community binding, CI-bound (no orphan).
- **TOOL-139 `KernelHandlerGenerator` rewrite (cross-repo `exeris-tooling`).** Replace the inline `MAPPER.readValue` path in `buildParseBody` with `requestBodyDecoderRegistry.resolve(type, contentType).decode(body, type, ctx)`, dropping the static Jackson field + `JacksonException` constant from emitted code and letting the decoder consume the off-heap segment directly (eliminates the `byte[] + String` double-allocation on server ingress). Lockstep — a generated-output contract change; lands as a separate `exeris-tooling` PR sequenced after kernel-side SPI publication. Plus e2e fixture update + `docs/adr/ADR-036.link.md` stub. `exeris-kernel-enterprise` gets a one-line `ADR-036.link.md` stub.

**Merge Gate:** SPI triplet + `CommunityJsonRequestBodyDecoder` + `AbstractHttpRequestBodyDecoderTck` Community binding green and CI-bound; ADR-036 reserved in `~/exeris-systems/exeris-docs/adr-index.md` before content (done 2026-06-03); `exeris-tooling` generator PR opened and reviewed (does not block the kernel merge — the generator update lands in a subsequent kernel-snapshot consumption cycle, per the Sprint 6 HTTP-130..136 / TOOL-136 precedent).

**Status (v0.8):** **DELIVERED** in Sprint 7 (HTTP-138, ADR-036) — `HttpRequestBodyDecoder` + `HttpRequestBodyDecoderRegistry` + `HttpRequestDecodingContext` landed in `eu.exeris.kernel.spi.http`, completing the fourth (and final) body-codec quadrant. Community driver `CommunityJsonRequestBodyDecoder` keeps Jackson behind the SPI; `JsonBodyCodecs` extracted for dedup. `AbstractHttpRequestBodyDecoderTck` + Community binding CI-bound. The Wall held. **Lockstep CARRIED TO v0.9 (snapshot-gated):** the `exeris-tooling` `KernelHandlerGenerator` rewrite (TOOL-139, #67) and the `exeris-kernel-enterprise` ADR-036 stub (#30) consume the published SPI in a later snapshot cycle.

---

### Documentation Truthfulness Audit

**Gap:** By production-candidate phase, documentation must distinguish clearly between what is implemented, supported, preview, and deferred. Historical planned wording becomes misleading if left in place.

**Owner:** Docs / Architecture.

**Resolution:** Complete a full docs audit and align wording to actual open-core/community reality.

**Merge Gate:** Docs audit checklist closed; architecture and subsystem docs aligned with code reality.

---

### CI Quality Gate Expansion

**Gap:** CI is not yet the full 1.0-grade gate for maintainability, leak-detection expectations, contract coverage, and release-candidate quality.

**Owner:** Build / Cross-cutting.

**Resolution:** Expand CI to include SonarQube gating, stronger leak-detection expectations, required contract suites, and release-candidate quality checks.

**Merge Gate:** Expanded gates enforced for open-core merge path.

---

### HTTP: WebSocket and Server-Sent Events as Stream Handlers

**Gap:** Long-lived streaming endpoints (WebSocket per RFC 6455, Server-Sent Events per HTML Living Standard) are documented at TRL-5 in the comprehensive technical document but no `StreamHandler` variant exists in the Community HTTP runtime. The current request lifecycle assumes one request → one response; there is no contract for half-duplex (SSE) or full-duplex (WebSocket) frame routing, no upgrade negotiation path through `Http1RequestParser`, and no carrier-pinning policy for the long-lived virtual thread holding the upgraded stream.

**Owner:** HTTP / Transport subsystem.

**Resolution:** Define a `StreamHandler` SPI variant in `exeris-kernel-spi` that takes ownership of a stream after the handshake (WebSocket frame parser/serializer; SSE event emitter); implement Community bindings backed by the existing `LoanedBuffer` ingress path; specify and enforce carrier-pinning constraints so long-lived handlers do not starve the carrier loop; emit JFR lifecycle events (`StreamHandlerAttachedEvent`, `StreamHandlerDetachedEvent`).

**Merge Gate:** Abstract TCK for upgrade-negotiation contract and frame ordering passes; Community binding green; carrier-pinning regression test demonstrates no PAQS starvation under N concurrent long-lived streams.

**Status (v0.13): PARTIALLY DELIVERED, as two surfaces rather than one `StreamHandler`.** SSE is
`HttpStreamExchange` with Core's `HttpStreamEngine` and `SseEventEncoder` (ADR-043, v0.10.0),
covered by `AbstractHttpStreamExchangeTck` and `AbstractStreamRouteResolverTck` with Community
bindings, and JFR `StreamOpened`/`StreamClosed`/`StreamBackpressurePark`/`StreamAbortiveTeardown`
events. WebSocket is `spi.websocket` with its Community binding (ADR-084, preview, v0.12.0), covered
by `AbstractWebSocketExchangeTck` and `AbstractWebSocketProviderTck`; see *HTTP: `WebSocketProvider`
SPI (or SSE-Only Commitment)*. Not delivered: the carrier-pinning regression under N concurrent
long-lived streams that the Merge Gate names, and per-handler attach/detach events for WebSocket,
which emits engine start/stop only.

---

### HTTP: gRPC Streaming over HTTP/2

**Gap:** The comprehensive technical document targets gRPC streaming at TRL-5 as an HTTP/2 stream variant. The current `CommunityHttp2SessionProcessor` handles HTTP/2 framing but has no gRPC-aware path: no `application/grpc` content-type routing, no length-prefixed message framing (5-byte LP), no trailers handshake (`grpc-status` / `grpc-message`), no server-streaming / client-streaming / bidirectional-streaming variants.

**Owner:** HTTP / Transport subsystem.

**Resolution:** Add a gRPC-aware request adapter on top of `CommunityHttp2SessionProcessor` that recognises `application/grpc` content type, exposes a message-framed `StreamHandler` view (5-byte LP decoder/encoder), routes status via HTTP/2 trailers, and emits structured error codes (`EX-HTTP-43xx-GRPC-*`). Keep gRPC routing isolated in a new `eu.exeris.kernel.community.http.grpc` package; no gRPC types leak into Core or SPI.

**Merge Gate:** Interop tests against a reference gRPC client (e.g. `grpcurl`) cover unary, server-streaming, client-streaming, and bidirectional-streaming cases; HTTP/2 conformance tests remain green; abstract TCK for gRPC message framing passes.

---

### HTTP: Chunked Upload Aggregate Buffer Support

**Gap:** The comprehensive technical document targets at TRL-6 complete HTTP chunked-upload handling — the streaming-upload code path that aggregates chunked transfer-encoded request bodies into a bounded request-scoped aggregate buffer without single-allocation bloat or unbounded memory growth. Today the Community HTTP path handles fixed `Content-Length` bodies but lacks a production-grade `Transfer-Encoding: chunked` ingress aggregator with admission-controlled growth.

**Owner:** HTTP / Transport / Memory subsystem.

**Resolution:** Implement a chunked-body aggregator backed by `LoanedBuffer` chains with bounded growth checks tied to `WatermarkManager`; reject oversized aggregate bodies with `413 Payload Too Large` and a structured error code; surface the request-scoped aggregate via the existing handler API without forcing a single contiguous segment; correctly handle trailers per RFC 9112.

**Merge Gate:** Abstract HTTP TCK for chunked upload covers correct aggregation, trailer parsing, oversized-body rejection, and admission-control interaction; Community binding green; zero-leak assertion on the `LoanedBuffer` chain under PARANOID mode.

---

### HTTP Client: Generator-Support SPI Primitives (Sprint 6 HTTP-130..136 + ADR-032)

**Gap:** ADR-026 (`CommunityWebClient`, amended 2026-05-17) landed the typed HTTP-verb façade on top of `HttpClientEngine` SPI, but `exeris-tooling/KernelClientGenerator` emits per-entity client code that bypasses safety primitives the kernel does not yet provide: path-segment substitution is done as raw `BASE_PATH + "/" + id` (no RFC 3986 §2.3 percent-encoding — `id="../admin"` traverses the server-side route matcher), query strings are built as `"?page=" + page + "&size=" + size` (no escaping of filter values containing `&` or `=`, no nullable-filter skip), and outbound multi-tenant propagation is absent (no header enricher reads `KernelProviders.PRINCIPAL_CONTEXT` for `X-Tenant-Id` / `X-Principal-Id`). The single status-mapping predicate `WebClientException.isNotFound()` covers the one case the generator emits today but leaves no affordance for callers writing client code by hand. The `HttpClientEngine` factory/DI hook is verified existing (`HttpProvider.createClientEngine`, `HttpKernelProviders.HTTP_CLIENT_ENGINE` ScopedValue + `httpClientEngine()` accessor, `CommunityHttpSubsystem` ServiceLoader binding) — only documentation is missing. Two further gaps — symmetric body codec (Gson/Moshi/native alternatives to Jackson 3) and retry/backoff policy — are deferred to v0.9 (see entries below).

**Owner:** HTTP / Transport subsystem + cross-repo coordination with `exeris-tooling`.

**Resolution:** Six in-repo work items plus one cross-repo follow-up, all landing in Sprint 6 alongside the audit-absorbed quick-wins:

- **HTTP-130 `UriTemplate` SPI.** `eu.exeris.kernel.spi.http.UriTemplate` — immutable record exposing `of(String)`, `resolve(Map<String, ?>)`, `resolve(String, Object)`, and `escapePathSegment(String)`. RFC 3986 §2.3 unreserved-character passthrough; `/` in a substituted value is escaped to `%2F` to prevent path-segment traversal; missing variable throws `IllegalArgumentException` with the variable name. `AbstractUriTemplateTck` covers reserved-character round-trip, multi-variable substitution, missing/extra/null variable, and adversarial inputs (`id="../admin"`, `id="foo%2Fbar"`).
- **HTTP-131 `QueryParams` SPI.** `eu.exeris.kernel.spi.http.QueryParams` — fluent builder exposing `empty()`, `add(String, Object)` (null value → skip, idiomatic for nullable filters), `addAll(String, List<?>)` (multi-value `?tag=a&tag=b`), `render()` (returns `""` when empty, otherwise `"?k1=v1&k2=v2"` with RFC 3986 query-component percent-encoding), and `isEmpty()`. Insertion-order preservation for deterministic cache keys + test stability. `AbstractQueryParamsTck` covers round-trip against the existing server-side query parser, multi-value, null-value skip semantics, and adversarial inputs (`value="evil&injected=1"`).
- **HTTP-132 `WebClientException` predicate expansion (Community).** Add `isClientError()` (4xx), `isServerError()` (5xx), `isUnauthorized()` (401), `isForbidden()` (403), `isConflict()` (409), `isValidationError()` (422) to the existing `CommunityWebClient.WebClientException` inner class. No SPI surface change; no new exception types. Existing `isNotFound()` retained. Generator continues to use only `isNotFound()` for now; the additional predicates exist as ergonomic affordance for hand-written client code.
- **HTTP-133 `HttpClientRequestEnricher` SPI + ADR-032.** `eu.exeris.kernel.spi.http.HttpClientRequestEnricher` — functional interface `HttpRequest enrich(HttpRequest)` with `noop()` and `chain(List<...>)` factories. Contract enforces immutable rebuild (returns a new `HttpRequest` record), zero body interaction (`LoanedBuffer` ownership untouched), and CR / LF / NUL rejection in header values (CWE-93 outbound symmetry with Security S-P0-04). `AbstractHttpClientRequestEnricherTck` covers chain composition, header-injection rejection, `ScopedValue` read-when-bound vs noop-when-unbound semantics, and null-input rejection. ADR-032 documents the contract and the rejected alternatives.
- **HTTP-134 `CommunityKernelContextEnricher` (Community, opt-in).** Default-bundled enricher in `eu.exeris.kernel.community.http.client` reading `KernelProviders.PRINCIPAL_CONTEXT` to add `X-Tenant-Id` (from `tenantId().orElse-skip`) and `X-Principal-Id` (from `principalId()`). Unbound ScopedValue → silently skip; never throw. Bearer-token forwarding intentionally out-of-scope — the kernel does not hold the raw token (`PrincipalContext` is the parsed identity, not the JWT); applications shipping outbound Bearer must compose a custom enricher reading their own token store. No W3C `traceparent` header: no `TraceContext` ScopedValue slot exists; the slot belongs to *Telemetry: OTLP Metrics Export and Distributed Tracing*.
- **HTTP-135 `CommunityWebClient` new constructor + DI Javadoc.** Add `CommunityWebClient(HttpClientEngine, MemoryAllocator, ObjectMapper, HttpClientRequestEnricher)` as the four-arg constructor; the existing three-arg constructor delegates with `HttpClientRequestEnricher.noop()` to preserve ADR-026's "no implicit behaviour" surface. Extend `CommunityWebClientIntegrationTest` to assert tenant-scoped requests arrive at the in-process handler with `X-Tenant-Id` headers. Add `community/http/client/package-info.java` documenting the canonical engine acquisition pattern: `HttpKernelProviders.httpClientEngine().orElseThrow(...)` (engine is bound by `CommunityHttpSubsystem` when `HttpConfig.mode()` is `CLIENT` or `DUAL`) and a four-arg construction example showing `chain(...)` composition with a hypothetical `BearerForwardingEnricher`.
- **TOOL-136 `KernelClientGenerator` emission update (cross-repo `exeris-tooling`).** Update `exeris-tooling/exeris-codegen-java/src/main/java/eu/exeris/tooling/codegen/java/kernel/KernelClientGenerator.java` to emit `UriTemplate.of("/api/v1/widgets/{id}").resolve("id", id)` in place of `BASE_PATH + "/" + id` (lines 107, 173, 185 in current source) and `QueryParams.empty().add("page", page).add("size", size).render()` in place of `BASE_PATH + "?page=" + page + "&size=" + size` (line 131). Generator's `WEB_CLIENT` `ClassName` constant already migrated to `CommunityWebClient` via ADR-026 amendment; this change pins the emitted code to the new SPI primitives without touching that import. Lands as a separate PR in `exeris-tooling`, sequenced after the kernel-side SPI publication.

**Merge Gate:** All three new SPI primitives have abstract TCKs + Community bindings green; `CommunityWebClientIntegrationTest` covers four-arg-constructor with enricher; ADR-032 registered in `~/exeris-systems/exeris-docs/adr-index.md` before content lands; `exeris-tooling/KernelClientGenerator` PR opened and reviewed (does not block kernel merge — generator update lands in a subsequent kernel-snapshot consumption cycle).

**Status (v0.8):** **PARTIAL** — Delivered in Sprint 6: HTTP-133 `HttpClientRequestEnricher` SPI + `AbstractHttpClientRequestEnricherTck` + **ADR-032**; HTTP-132 `WebClientException` status predicates (`isNotFound`/`isClientError`/`isServerError`/`isConflict`/`isValidationError`/…). The verb facade itself was re-placed by **ADR-034** as the tier-neutral `KernelWebClient` in **Core** (`eu.exeris.kernel.core.http.client`), superseding the ADR-026 `CommunityWebClient` placement, and ships alongside the client-side body-codec SPI (`HttpRequestBodyEncoder` / `HttpResponseBodyDecoder` + registries + contexts). **CARRIED TO v0.9:** HTTP-130 `UriTemplate` SPI and HTTP-131 `QueryParams` SPI were **not** implemented (no such types in the source tree), and the HTTP-134 `CommunityKernelContextEnricher` default-bundled enricher did not land (only the enricher SPI + TCK). The TOOL-136 generator emission update follows the same snapshot-gated lockstep.

---

### Telemetry: OTLP Metrics Export and Distributed Tracing

**Gap:** The Prometheus metrics path was delivered in v0.7 Sprint 7d. The comprehensive technical document additionally targets two TRL-5 OTLP capabilities that v0.7 explicitly deferred: (a) `PrometheusOtlpTelemetrySink` — emitting `exeris_kernel_*` metrics in OTLP wire format with zero allocation on the emission path; (b) distributed tracing — propagating a W3C trace context through the kernel and into OTLP spans so a kernel request can be correlated with upstream/downstream services in a tracing backend (Jaeger / Tempo / equivalent).

**Owner:** Telemetry subsystem.

**Resolution:** [RFC-2026-12-23](rfc/RFC-2026-12-23-telemetry-contract-and-tracing.md). A W3C `TraceContext` is bound for every request and carried across the scheduler, flow, event dispatch, the outbox, Kafka and outbound HTTP. OTLP ships as an optional open-core module above Core that reads spans and events from JFR and metrics from the instrument registry.

**Merge Gate:** OTLP metrics integration test against an OpenTelemetry Collector container shows metrics arriving with correct labels; tracing integration test produces a parent-child span across kernel + downstream HTTP client; kernel emission on both paths is verified zero-allocation via TCK budget assertions; the exporter allocates on its own thread.

**Status (v1.0): DECIDED — not implemented.** The SPI shape (trace context, `spi.metrics`, exporter contract) lands before the 1.0.0-RC1 freeze; the OTLP module follows in RC2 or 1.0.0. The contract half is *Telemetry: a contract for events the kernel did not define*. Issue #828 asks for the event half.

**1.0 disposition:** **1.0-blocking**

---

### Telemetry: Glass-Box Binary Serializer and `exeris-decoder` CLI

**Gap:** `architecture.md` and the comprehensive technical document describe a deterministic Glass-Box binary crash buffer written to `/tmp/exeris-crash/` on failure before JFR is fully initialised, an off-heap ring buffer with VarHandle release-fence semantics (TRL-4 GlassBoxSerializer), and a companion `exeris-decoder` CLI (TRL-5) that renders binary `rawArgs[]` carriers without invoking `toString()` on production objects. None of the three is implemented in the open-core tree today.

**Owner:** Telemetry subsystem (kernel) + Operations tooling (`tools/exeris-decoder` planned).

**Resolution:** Define a stable, versioned binary record layout for `rawArgs[]` and ring-buffer entries; implement `GlassBoxSerializer` as an off-heap writer with VarHandle release fences; provide a fail-safe crash-buffer writer that runs before JFR is fully up; ship `exeris-decoder` as a separate CLI artefact reading the binary layout and rendering structured output (text + JSON) without classpath dependency on the kernel runtime.

**Merge Gate:** Crash-buffer writer survives a JFR-uninitialised failure path (test injects pre-JFR failure); `exeris-decoder` CLI round-trips binary samples produced by the kernel into stable structured output; binary layout documented and version-tagged so the CLI and the kernel can evolve independently.

---

### Telemetry: Slf4jTelemetrySink Structured-JSON for Log Aggregation

**Gap:** The comprehensive technical document targets `Slf4jTelemetrySink` emitting structured JSON suitable for Loki / Fluent Bit / generic log-aggregation pipelines at TRL-5. The current SLF4J sink emits human-readable text; field extraction by log-shippers requires regex.

**Owner:** Telemetry subsystem.

**Resolution:** Add a structured-JSON output mode to `Slf4jTelemetrySink` that serialises typed `rawArgs[]` fields as JSON object properties (event name, nanosecond timestamp, severity, error code, contextual fields) without `String.format` on the emission path. Toggle via `TelemetrySinkConfig`. Document the field layout so log-pipeline operators can parse it without per-event mappings.

**Merge Gate:** Sample-based test verifies stable JSON layout across typical event types; secret-safety assertion (CWE-532) confirms no token, key, or credential ever lands in the structured output.

---

### Config: `@Dynamic` Hot-Reload via `WatchService`

**Gap:** The comprehensive technical document targets at TRL-5 `@Dynamic` config annotation enforcement via `java.nio.file.WatchService` — keys flagged dynamic must be re-readable from file sources without a kernel restart. Currently, config is loaded once during bootstrap; there is no file-change watcher and no propagation channel from a re-read key to active subsystems.

**Owner:** Config subsystem.

**Resolution:** Implement a file-source `WatchService` driver that re-reads keys flagged `@Dynamic` on modification events; expose a `ConfigChangeListener` SPI for subsystems that opt into hot-reload (initial subsystems: log levels, telemetry sink targets, watermark thresholds); REQUIRED-but-not-dynamic keys remain bootstrap-only and reject re-read attempts with a structured error. Hot-reload remains best-effort under the Community contract; subsystems whose contracts forbid runtime mutation (crypto, security) explicitly opt out.

**Merge Gate:** Abstract TCK for hot-reload contract (dynamic-key change → listener notified; non-dynamic-key change → reject) passes; Community binding green; no leaked file handles under sustained churn.

**Status (v0.13): PARTIALLY DELIVERED — the registry reloads, the provider seam does not.** A
full boot starts Core's `DynamicConfigFileWatcher` (a `WatchService` on a virtual thread) whenever
the config directory exists (`exeris.config.dir`), on any tier; it reloads keys registered with
`KernelConfigRegistry` and refuses a non-dynamic key under `EX-CFG-1004`.
`AbstractDynamicConfigRegistryTck` is bound in Core. `ConfigProvider.watch`, the per-provider seam,
delivers nothing on Community: `CommunityConfigProvider.watch` is a no-op. Not delivered: a
`ConfigChangeListener` SPI, the log-level, telemetry-sink and watermark consumers, a Community
binding of the TCK, and the file-handle churn test.

---

### TCK: ABI Symbol Resolution Suite

**Gap:** The comprehensive technical document targets at TRL-5 an ABI-symbol TCK that verifies every required OpenSSL / FFM symbol is resolvable at cold start before the kernel claims `READY`. `CoreOpenSslLoader.verifyOpenSslVersion` covers a small subset; there is no exhaustive contract suite asserting that the full symbol set the kernel expects to call is present on the target platform's library variant. Coupled with the OpenSSL 4 migration entry under v0.9 §"Cryptography", this becomes a multi-variant matrix check.

**Owner:** TCK / Crypto / Transport subsystem.

**Resolution:** Add `AbstractAbiSymbolResolutionTck` enumerating every native symbol the kernel calls (OpenSSL TLS context, cipher, syscall path); each binding declares its required-symbol manifest as data; the TCK asserts that `SymbolLookup` returns a non-null address for each entry under the runtime's selected library. Run as part of the bootstrap acceptance test on every supported platform variant (Linux x86-64 / ARM64), and across OpenSSL 3.5 LTS and OpenSSL 4.0 once the cryptographic compliance workstream lands.

**Merge Gate:** Suite enumerates a complete and reviewed symbol manifest per binding; CI bootstrap acceptance is gated on the suite passing across the platform matrix; failure mode names the absent symbol. The loader's failure is the existing `CryptoBootstrapException` (`EX-NET-2002`, "Required OpenSSL symbol not found: <symbol>"), not a new `EX-CRY-ABI-MISSING` code, which would not match the error-code format and would widen the SPI exception surface; the suite's own failure lists every absent symbol at once.

**Status (v0.13): PARTIALLY DELIVERED — the suite and the three bindings that exist today; the platform matrix and the Enterprise bindings are not.** `AbstractAbiSymbolResolutionTck` takes a manifest the binding derives from its descriptor tables, never a hand-kept list: `OpenSslDowncall`, `SyscallDowncall` and `CommunityForeignCall` each state, per row, the library or platform it is looked up in and whether its absence is fatal, and `CoreOpenSslLoader` binds every OpenSSL row from those same attributes (the version probes, which fail the load with their own message, and the syscall rows, whose loader dispatches by operating system, carry them as pinned metadata that a test holds to the row names), so for the bound rows the manifest and the loader cannot disagree. `SyscallErrno` takes its errno candidates from the `errno` group. Four cases: the manifest is non-empty and unique; every `REQUIRED` symbol of the current platform resolves, every miss in one failure; every alternatives group (the errno accessors, of which one suffices) has a resolvable member; and, when the run is pinned to one OpenSSL major with `-Dexeris.test.expectedOpenSslMajor`, every `OPTIONAL` symbol resolves too, which is what lets the matrix fail on a major that no longer exports a symbol whose absence the loader otherwise tolerates. Bound by `CoreOpenSslAbiSymbolResolutionTckTest`, `CoreSyscallAbiSymbolResolutionTckTest` and `CommunityAbiSymbolResolutionTckTest`; a guard test reads the compiled `CoreOpenSslLoader` and fails on a table row it never binds or binds twice. The OpenSSL bindings run in the `tls-openssl-matrix` job on 3.5.6 and 4.0.0 with executed-test floors, measured on OpenSSL 3 and applied to both legs. **Not delivered:** a Linux ARM64 or Windows run (the matrix is x86-64 Linux, and Windows is not a verified target), and bindings for `exeris-kernel-enterprise`, whose native paths (`io_uring`, QUIC) are not in this repository. The suite is a test, not a bootstrap check: `READY` does not wait on it.

---

### Deployment: Helm Charts and Kubernetes Production Manifests

**Gap:** The embedded health endpoint shipped in v0.7 enables K8s readiness/liveness probes, but the comprehensive technical document additionally targets at TRL-5 a complete production-ready manifest set: Helm chart, `PodDisruptionBudget`, `HorizontalPodAutoscaler`, baseline `NetworkPolicy`, and `Resource` requests/limits tuned to the documented runtime profile.

**Owner:** Deployment / Operations interface.

**Resolution:** Provide a versioned Helm chart under `deploy/helm/` referencing the official kernel container image; include PDB (minAvailable ≥ N-1), HPA driven by Prometheus-exported `exeris_kernel_throughput_rps` with CPU fallback, default `resources.requests` / `resources.limits` matching the documented constrained 128 MB / 0.5 vCPU and full-path footprints; document the chart and a reference deployment in `docs/operations/` alongside the planned FIPS-mode operator guide.

**Merge Gate:** Chart installs cleanly on a fresh KIND or minikube cluster; HPA scales under synthetic load; PDB blocks a forced drain when below `minAvailable`; chart values reviewed against documented runtime profile.

---

### Test Coverage: JaCoCo Enforced Gate in Default CI (v0.8 Fast-Win #1)

**Gap:** The `jacoco-maven-plugin` is wired only in the opt-in `coverage` profile (root `pom.xml` lines ~75-115) and emits XML/HTML reports without any `<rule>` / `<limit>` / `<minimum>`. The default `Build & TCK Verification` job in `.github/workflows/maven.yml` does not pass `-Pcoverage`, so neither a coverage percentage nor a regression threshold is computed in CI today. Every line-coverage regression ships invisibly. Sourced from `docs/release/test-coverage-by-category-audit-v0.8.md` §1.3 / §5.3 (2026-05-16 fast-win #3).

**Owner:** Build / Cross-cutting.

**Resolution:** Add `<execution>` `jacoco:check` with a per-module `<rule>` block. Initial v0.8 thresholds (raised toward ~85% in the 1.0 GA ramp): SPI line ≥ 60%, Core ≥ 60%, Community ≥ 55%, TCK module ≥ 70%, Build-config ≥ 50%. Enable `-Pcoverage` in the default `build-and-verify` step so the gate fires on every push and PR. Introduce a separate `exeris-kernel-coverage-aggregate` module hosting `jacoco:report-aggregate` so a single rollup `coverage.xml` is generated for downstream tooling. Keep current opt-in HTML rendering for local inspection.

**Merge Gate:** `mvn verify` in the default CI job fails when any module drops below its declared threshold; per-module XML report + aggregate XML are uploaded as CI artifacts; thresholds documented in `docs/quality/coverage-gates.md`.

**Status (v0.8):** **DELIVERED** in Sprint 6 (Coverage C-P0-01) — `-Pcoverage` activates the JaCoCo agent + per-module `<check>` rule enforcement in the default `build-and-verify` job (`.github/workflows/maven.yml`); per-module LINE floors live in each module's `<jacoco.line.minimum>`.

---

### Test Coverage: Kafka Integration CI Gate (v0.8 Fast-Win #2)

**Gap:** Module `exeris-kernel-community-kafka` ships 3 `@Tag("integration")` Testcontainers tests (`CommunityCrossEngineChoreographyIT` — 304 LoC, cross-engine saga; `CommunityKafkaFlowChoreographyTckIT` — 92 LoC; `CommunityKafkaEventEngineTckIT` — 53 LoC) but the string `kafka` does not appear in `.github/workflows/maven.yml`. None of these tests runs in any CI job; the cross-engine saga that pins v0.7's flagship `AbstractFlowChoreographyTck` to a real Kafka broker is verified only on-demand by the author. Any regression in flow choreography between two `EventEngine` providers ships invisibly. Sourced from `docs/release/test-coverage-by-category-audit-v0.8.md` §2.2 / §2.4 (2026-05-16 fast-win #1).

**Owner:** Build / Events subsystem.

**Resolution:** Add a `kafka-integration-gate` GitHub Actions job mirroring the existing `persistence-rls-gate` shape: pre-install `exeris-kernel-community-kafka` with `-am -DskipTests` then run `mvn -pl exeris-kernel-community-kafka -DincludedGroups=integration -DexcludedGroups= test`. Run on push to `main` / `development/**` and on PRs targeting the same branches. Upload JFR recordings as artifacts on `push` events to `main` (mirroring `persistence-rls-gate`'s retention policy: 14 days).

**Merge Gate:** Job is required on PR merge for `exeris-kernel-community-kafka` paths; first green run includes all 3 Kafka ITs visible in CI logs; broken-choreography canary regression (simulated by reverting a `CrossEngineFlow` snapshot store change) fails the gate as expected.

**Status (v0.8):** **DELIVERED** in Sprint 6 (Coverage C-P0-02) — `kafka-integration-gate` job added to `.github/workflows/maven.yml`, mirroring `persistence-rls-gate`; runs all three `exeris-kernel-community-kafka` `@Tag("integration")` Testcontainers tests and uploads JFR recordings.

---

### Test Coverage: Core Integration CI Gate / OpenSSL TLS Loopback IT in Default CI (v0.8 Fast-Win #3)

**Gap:** `OffHeapTlsEngineLoopbackIT` (`exeris-kernel-core`, 567 LoC) performs a real OpenSSL TLS 1.3 handshake over a loopback TCP socketpair — the only end-to-end OpenSSL TLS regression test in the repo. It is tagged `@Tag("integration")`, the default `build-and-verify` Surefire selector excludes `integration`, and no core-level integration gate job exists. The test therefore runs nowhere in default CI. OpenSSL handshake regressions (cipher / ALPN / hostname-verify wiring) ship invisibly. Sourced from `docs/release/test-coverage-by-category-audit-v0.8.md` §2.2 / §2.4 (2026-05-16 fast-win #2).

**Owner:** Build / Crypto subsystem.

**Resolution:** Add a `core-integration-gate` GitHub Actions job that mirrors `persistence-rls-gate` for `exeris-kernel-core` module — `mvn -pl exeris-kernel-core -DincludedGroups=integration -DexcludedGroups= test`. Linux-only via the existing `@EnabledOnOs(LINUX)` + `@EnabledIfSystemProperty(named="exeris.tls.testOpenssl", matches="true")` (or equivalent) gating already present on the test class. Upload JFR recordings to artifact retention same as the other gates. Alternative implementation (no new job): drop the `@Tag("integration")` tag from `OffHeapTlsEngineLoopbackIT` and rely on the existing environment-gate annotations to skip it where OpenSSL is unavailable — this lets the existing `build-and-verify` job pick it up.

**Merge Gate:** OpenSSL TLS 1.3 loopback test runs and passes on every PR; a deliberate `SSL_VERIFY_PEER` regression (canary revert) fails the gate; JFR `TlsHandshakeEvent` and `TlsBindingEvent` records are present in the uploaded artifact.

**Status (v0.8):** **PARTIAL** — the *no-new-job* alternative (Resolution option B) was taken: `@Tag("integration")` was dropped from `OffHeapTlsEngineLoopbackIT` (Sprint 6 C-P0-02), so the default `build-and-verify` job now picks the IT up, gated by its `@EnabledOnOs(LINUX)` + OpenSSL env-property annotations (it executes where the runner has OpenSSL configured, skips otherwise). The dedicated `core-integration-gate` job (option A) was **not** added — so there is still no unconditional OpenSSL gate. Treat the always-on dedicated gate as carried to v0.9.

---

## Known Gaps / Future Work planned for v0.9

### Diagnostics: `KernelDiagnostics` SPI + Community Provider + CLI Artefact (ADR-033)

**Gap:** External consumers — primarily `exeris-ai-bridge` 0.4.0 (ADR-025) and any future operator CLI — currently have no contract-stable, cold-path surface to read kernel state out-of-process. The orchestrator's `SubsystemOrchestrator.subsystems()` / `.subsystem(name)` plus `MemoryAllocator.stats()` and `Provider.name()` accessors are sufficient ingredients but live in `exeris-kernel-core`, not in SPI; treating them as a public contract breaks the SPI/Core boundary and silently drifts on every orchestrator refactor. `exeris-ai-bridge`'s `kernel:*` MCP tool family (`kernel:list_providers`, `kernel:list_capabilities`, `kernel:get_bootstrap_dag`, `kernel:describe_subsystem`) returns `isError: true` placeholders until this gap is closed.

**Owner:** Diagnostics / Telemetry subsystem (kernel-architect lead).

**Resolution:** Implement [ADR-033](adr/ADR-033-kernel-diagnostics-spi.md) per RFC-2026-05-18:

1. **New SPI module / package** `eu.exeris.kernel.spi.diagnostics` in `exeris-kernel-spi`. Public types: `KernelDiagnostics` interface (4 methods — `listProviders`, `getBootstrapDag`, `describeSubsystem`, `getJvmErgonomics`; the originally-planned `listCapabilities` was removed pre-1.0 — see the ADR-033 v0.9.x amendment), `KernelDiagnosticsProvider` (ServiceLoader-discovered, `priority()` open-core hook), plus immutable snapshot records (`ProvidersSnapshot`, `BootstrapDagSnapshot`, `SubsystemSnapshot`, `RuntimeErgonomicsSnapshot`, nested descriptors). Every top-level snapshot carries `schemaVersion: String` (initial `"1.0"`, append-only growth policy) and `capturedAt: Instant`. No imports from `exeris-kernel-core`, no host-runtime types — Wall preserved.
2. **Community provider** `CommunityKernelDiagnosticsProvider` (`priority() = 0`) in `exeris-kernel-community`, reading from `KernelBootstrap` / `SubsystemOrchestrator` state. `META-INF/services/eu.exeris.kernel.spi.diagnostics.KernelDiagnosticsProvider` registration.
3. **CLI artefact** — new top-level Maven module `exeris-kernel-diagnostics-cli` in the root kernel reactor (sibling of `exeris-kernel-community`). Shaded executable JAR, `main` = `eu.exeris.kernel.diagnostics.cli.DiagnosticsCli`. Reads framed JSON requests on stdin, writes JSON responses on stdout; auth-free local-spawn mode (the spawning process is trusted). No separate Enterprise CLI — the same binary picks up `EnterpriseKernelDiagnosticsProvider` (priority 100) when the Enterprise jar is on the classpath, per the ADR-008 open-core extension model.
4. **TCK** — `AbstractKernelDiagnosticsTck` in `exeris-kernel-tck` plus a JSON schema fixture file asserted on every CI run; Community binding green; Enterprise binding obligation documented for `exeris-kernel-enterprise` 0.6 (Obligation 9 of ADR-033).
5. **JFR emission for diagnostic calls themselves** — codes `EX-DIAG-1001`..`EX-DIAG-1004` (one per method) emitted at INFO level so operators can audit out-of-process introspection. Zero-allocation contract holds because the call frequency is "per minute, not per request" (ADR-033 Obligation 2).

**Merge Gate:** SPI module compiles green with no `exeris-kernel-core` imports (ArchUnit check); Community provider passes `AbstractKernelDiagnosticsTck`; CLI artefact shades cleanly and runs as a child process under the `exeris-ai-bridge` integration test against a fixture kernel; JSON schema fixture asserted in CI; documentation drift swept against ADR-033's ten obligations.

**Cross-repo dependents:** `exeris-ai-bridge` 0.4.0 implements `src/transport/kernel-adapter.ts` against the CLI's stdio JSON protocol (ADR-025 §Engineering Protocol item 2 binding closure). `exeris-kernel-enterprise` 0.6 ships `EnterpriseKernelDiagnosticsProvider` (priority 100) returning the same record types with Enterprise-only fields populated where the ADR-033 §Obligation 6 use-case test applies; the Enterprise overlay is mirrored as a link stub at `exeris-kernel-enterprise/docs/adr/ADR-033.link.md`. Out-of-scope here: authenticated / remote diagnostic transport (lands in `exeris-ai-bridge` 0.6+ transport-auth work), any mutation surface, `bridge:health` synthetic derived checks (aggregator concern, not kernel SPI concern).

**Status (v0.9):** **DELIVERED** in Sprint 1 (ADR-033) — `eu.exeris.kernel.spi.diagnostics.*` is the first explicitly-**stable** new SPI surface; `CommunityKernelDiagnostics` + the shaded `exeris-kernel-diagnostics-cli` artifact + `AbstractKernelDiagnosticsTck` (+ pinned JSON schema fixture) landed. **Pre-1.0 trim:** `listCapabilities()` / `CompositionSnapshot` / `CapabilityDescriptor` were removed before the SPI froze (composition is a build-time/manifest concern); `EX-DIAG-1002` retired as a reserved gap.

---

### Diagnostics: JVM Runtime Ergonomics Snapshot (Introspective) + Recommended-Flags Baseline Doc

> **Sequencing:** depends on the base `KernelDiagnostics` SPI (previous entry; interface
> shipped in Sprint 1, PR #163) — the snapshot is a fifth method on that interface, so
> this entry must land after the base SPI in the same release window.

**Gap:** The kernel surfaces no read-only view of the JVM and container environment it
actually runs in: GC in use and heap geometry vs the cgroup `memory.max`,
`ActiveProcessorCount` vs `cpu.max` quota, large-pages state, CDS/AOT archive presence,
`cpuset` vs available cores. Operators diagnosing throughput problems have no
kernel-surfaced signal that the deployment is CPU-throttled or memory-squeezed by its own
container limits — the constrained `entity-read-by-id` JFR profile (Sprint 6 PERF-072
context) showed 465/547 cgroup periods throttled, competing directly with request
servicing, and nothing in the diagnostics surface would have said so. The Enterprise
preflight track (`exeris-kernel-enterprise` EPIC-E8, item E8.23) needs the same snapshot
shape; per ADR-008 the *introspective* surface belongs open-core while the *actionable*
tuning advisor (recommendation ladder, thresholds) stays Enterprise-private.

**Owner:** Diagnostics / Telemetry subsystem (kernel-architect lead).

**Resolution:**

1. **SPI surface** — a fifth method on `KernelDiagnostics`:
   `getJvmErgonomics() → RuntimeErgonomicsSnapshot`. Per ADR-033 §5 (Java interface =
   binary contract) adding a method is a binary-breaking change, so it ships with the full
   compatibility story: a `default` implementation returning a snapshot whose optional
   fields are all `Optional.empty()` (third-party providers stay binary-compatible), all
   known providers (Community, Enterprise) updated in lockstep, and the matching
   `AbstractKernelDiagnosticsTck` extension. Audit event code **`EX-DIAG-1005`** assigned
   to the new method and registered in the telemetry error-code registry
   (`docs/subsystems/telemetry.md` — the `CommunityKernelDiagnosticsEvent` row currently
   reads `EX-DIAG-1001..1004` and must extend to `..1005`).
2. **Snapshot type** — `RuntimeErgonomicsSnapshot` joins the ADR-033 snapshot family
   (`schemaVersion` + `capturedAt`, append-only growth, same policy as the existing
   records): GC name, heap max/committed, container limits from the cgroup-v2 unified
   hierarchy (membership resolved via `/proc/self/cgroup`, limit values read from
   `/sys/fs/cgroup/<path>/cpu.max`, `.../memory.max`, `.../cpuset.cpus.effective`),
   `availableProcessors`, large-pages/THP state, CDS/AOT presence. Strictly
   observational — no recommendation fields (those are the Enterprise advisor's surface,
   ADR-008).
3. **Community provider** — populate from `java.lang.management` + procfs/cgroupfs reads in
   `CommunityKernelDiagnosticsProvider`; per ADR-033 Obligation 5, legitimately absent
   data (non-Linux host, cgroup-v1-only hierarchy, no container limits) is modelled as
   `Optional.empty()` on the affected fields — no new sentinel type.
4. **Baseline doc** — `docs/operations/jvm-flags-baseline.md` (note: `docs/operations/` is
   a new docs sub-directory introduced by this entry): generic recommended flag baseline
   for Community deployments (GC choice guidance, container-awareness flags, large-pages
   prerequisites). Generic guidance only — no Enterprise-private thresholds.
5. **TCK** — extend `AbstractKernelDiagnosticsTck` with the new snapshot's schema fixture
   (append-only assertion), the `Optional.empty()`-degradation case, and a
   default-method-compat case (a provider that does not override `getJvmErgonomics()`
   still satisfies the contract).

**Merge Gate:** schema fixture asserts append-only growth; Community binding green
including the degradation and default-method cases; no `exeris-kernel-core` imports added
to SPI (existing ArchUnit check covers the module) and the ADR-033 §v0.9 guardrail rule
(`eu.exeris.kernel.spi.diagnostics.*` MUST NOT import `jdk.jfr.Event` or
`exeris-telemetry-spec` types) confirmed to cover the new snapshot type;
`docs/subsystems/telemetry.md` registry row extended to `EX-DIAG-1005`; ADR-033 amended in
the same PR: §Obligation 9 method count updated (four-method → five-method surface) and
Engineering Protocol step 8 error-code range extended (`EX-DIAG-1001..1004` →
`EX-DIAG-1001..1005`); Enterprise
companion PR reviewed for ADR-033 Obligation 6 compliance — same
`RuntimeErgonomicsSnapshot` record type, no fork, Enterprise-only threshold fields absent
from the record itself; baseline doc reviewed against ADR-008 (no Enterprise-private
tuning content).

**Cross-repo dependents:** `exeris-kernel-enterprise` EPIC-E8 E8.23 (`JvmErgonomicsProbe`)
consumes the same snapshot shape and layers the actionable `jvm.flags` advisory on top
(Enterprise-private thresholds) — lockstep provider update per Resolution item 1;
E8.22/E8.24 (cgroup probe, resource-driven runtime geometry) read the container-limit
fields as geometry inputs.

**Status (v0.9):** **DELIVERED** — `getJvmErgonomics()` added to `KernelDiagnostics` as the fifth
method, shipped as a `default` returning `RuntimeErgonomicsSnapshot.unknown()` (binary-compatible for
third-party providers per ADR-033 Obligation 5). `RuntimeErgonomicsSnapshot` joins the snapshot family
(`schemaVersion` first, append-only — `schemaVersion` held at `1.0` since v0.9.0 publishes the whole
surface as the first schema): GC name, heap max/committed, `availableProcessors`, cgroup-v2 `cpu.max`
(quota+period), `memory.max`, `cpuset.cpus.effective`, and best-effort large-pages / THP / CDS / AOT
state — all environment-sensitive fields `Optional.empty()` when undeterminable (non-Linux / cgroup-v1 /
no limits). `CommunityKernelDiagnostics` overrides it via `CommunityRuntimeErgonomics`
(`java.lang.management` + defensive procfs/cgroupfs reads; never throws), emitting audit code
**`EX-DIAG-1005`** (telemetry registry row extended `..1004` → `..1005`). The CLI gains a
`getJvmErgonomics` NDJSON method; `AbstractKernelDiagnosticsTck` gains the well-formedness,
`Optional.empty()`-degradation, and `default`-method-compat cases plus the append-only schema-fixture
growth; the JFR test asserts `EX-DIAG-1005`. Generic operator guidance landed at
`docs/operations/jvm-flags-baseline.md` (no Enterprise-private thresholds, ADR-008). ADR-033 amended in
the same change (Obligation 9 four-method → five-method; EP step 8 `EX-DIAG-1001..1004` →
`..1005`). Enterprise `JvmErgonomicsProbe` (EPIC-E8 E8.23) consuming the same record + layering the
`jvm.flags` advisory is a cross-repo follow-up.

---

### SPI Stability Declaration

**Gap:** No formal 1.0 support/stability declaration exists yet for open-core APIs and subsystem contracts.

**Owner:** Architecture / Build.

**Resolution:** Declare which SPI/API surfaces are stable, which are preview, and which remain experimental.

**Merge Gate:** Stability matrix published and referenced from module docs.

**Status (v0.9):** **DELIVERED** in Sprint 2 — `docs/stability-matrix.md` published as a tracked, consumer-facing artifact: per-package maturity (`stable` / `preview` / `experimental`), since-version, anchor ADR, TCK coverage, and Enterprise-overlay status, plus the canonical semver policy and pre-1.0 / TRL-3 framing. `diagnostics` is the first explicitly-`stable` surface (ADR-033); `events` / `graph` / `security` / `crypto` held at `preview` (scheduled v0.9 contract work); `http` is `mixed` (engines + enricher `stable`, ADR-034 body-codec quadrant `preview`). All 13 `docs/subsystems/*.md` and 5 `docs/modules/*.md` carry a `## Stability` cross-reference; `CHANGELOG.md` links the matrix as the semver-policy source. Drift sweep clean (whitepaper / architecture / performance-contract enumerate no per-surface levels to sync).

**Status (v0.13):** ADR-100 promotes `http` (the whole package), `security` with `security.identity`, `events`, `crypto`, `scheduling` and `storage.blob` to `stable`, joining transport, persistence, flow, memory and the foundation packages; `contract`, `graph`, `time` and `websocket` stay `preview` at 1.0. The compatibility gate fails a binary- or source-incompatible change to every `stable` package.

---

### Support Matrix Finalization

**Gap:** Product scope must be frozen explicitly before 1.0.

**Owner:** Architecture / Docs.

**Resolution:** Publish the final support matrix covering:
- foundation,
- core runtime,
- flow,
- events,
- graph,
- community-specific limits,
- enterprise-only out-of-scope items.

**Merge Gate:** Support matrix reviewed and approved with release criteria.

**Status (v0.9):** **DELIVERED** in Sprint 8 (#205) — `docs/support-matrix.md` published: supported runtime baseline (JDK 26, Postgres 16, Kafka 3.6/CP 7.6, OpenSSL 3.0–4.x, HTTP/1.1+h2/h2c), per-subsystem SPI status mirroring `stability-matrix.md`, Community-tier limits, Enterprise-only out-of-scope items, and deferred capabilities (incl. the streaming shift to v0.10/v0.11). Bidirectionally cross-linked with `stability-matrix.md` + `operations/reference-deployment.md`.

---

### Upgrade / Restart / Recovery Validation

**Gap:** 1.0 requires confidence in operational continuity, not just fresh boot behavior.

**Owner:** Cross-cutting / Runtime.

**Resolution:** Validate upgrade behavior, restart behavior, recovery semantics, degraded-mode transitions, and readiness/liveness correctness across lifecycle changes.

**Merge Gate:** Operational continuity suite is green on release-candidate branch.

**Status (v0.9):** **DELIVERED** in Sprint 7 (#203) — reversible **`DEGRADED`** subsystem-health state in `KernelHealthMonitor` (Core-internal; `HealthProbe` untouched, The Wall held) + Community `CommunitySubsystemHealthWatcher` driving it from live subsystem health. A required-`DEGRADED` subsystem drains readiness (`503` + `X-Exeris-Health: DEGRADED`) while liveness holds; reversible to `RUNNING`. `SubsystemHealthTransition` JFR. Degraded-mode (real Postgres stop) + restart-recovery (real engine restart → parked-saga checkpoint survives) Testcontainers ITs, gated by the new **`recovery-continuity-gate`** CI job. **Carried to v0.10:** vN→vN+1 two-version upgrade fixture + outbox exactly-once dedup across restart.

---

### Reference Deployment Preparation

**Gap:** 1.0 cannot ship as a purely theoretical runtime.

**Owner:** Runtime / Docs / Operations interface.

**Resolution:** Prepare a reference deployment path with documented topology, runtime profile, resource envelope, observability setup, and known operational limits.

**Merge Gate:** Reference deployment documentation and validation checklist completed.

**Status (v0.9):** **DELIVERED** in Sprint 8 (#205) — `docs/operations/reference-deployment.md`: single-node Community topology (kernel + Postgres + optional Kafka/JWKS), runtime profile (JDK 26 preview, `kernel.profile=PROD`, OpenSSL 3.0–4.x), reference resource envelope (explicitly *validate per workload*; defers measured throughput to the `exeris-benchmarks` harness), observability (health probes incl. the `DEGRADED` semantics, Prometheus pull, JFR), and the restart/degraded continuity procedure. Cross-linked with `support-matrix.md` + `bootstrap.md`.

---

### Security: JWKS Key Rotation with Overlap Window

**Gap:** The comprehensive technical document targets JWKS key rotation with an explicit overlap window and cutover deadline so a tenant's signing keys can be rotated without dropping in-flight validations, combined with the ADR-012 invariant that JWKS endpoint outage equals deterministic deny. The current `CommunityJwksValidator` resolves a `kid` against a static, immutable `kid -> RSA public key` map fixed at construction — there is no overlap window, staleness budget, or refresh path.

**Owner:** Security subsystem.

**Resolution:** Add a `JwksRotationPolicy` SPI carrying the overlap window length and cutover deadline; cache the previous key-set for the overlap duration so signatures produced under the old `kid` continue to verify until the deadline; emit a `JwksKeyRotationEvent` JFR record at fetch / rotation / cutover; deterministically deny on JWKS endpoint outage past the configured stale-window, consistent with the failure-mode plan for cached JWKS keys.

**Merge Gate:** Abstract TCK covers overlap-window behaviour, cutover deny, and stale-fetch deny; Community binding green; security-audit checklist signed for rotation correctness.

**Status (v0.9):** **DELIVERED** in Sprint 4 — Community-only per the Sprint 3 IdentityProvider RFC (no SPI surface this milestone; the rotation timing policy promotes to `eu.exeris.kernel.spi.security.identity` in v0.10 alongside `IdentityProvider`/ADR-040). Shipped: a format-blind `KeyRotationPolicy` (overlap window + stale-fetch budget) and `CommunityRotatingKeySet` (current + retiring key generation, `Clock`-driven overlap/cutover, deterministic deny on stale refresh past budget — ADR-012 fail-closed, never fail-open), composed into `CommunityJwksValidator` behind a `JwksKeyResolver` seam so the static-map path is byte-for-byte unchanged. Deny reasons `kid-rotated-out` / `jwks-stale` map to `EX-SEC-2002` (secret-safe). `CommunityJwksKeyRotationEvent` JFR emits `ROTATION` (one event per actual generation rotation) / `CUTOVER_DENY` / `STALE_DENY` (per-request denies; opaque kid labels + counts only — no key material). `AbstractSecurityProviderTck` gains the overlap-fresh / cutover-deny / stale-fetch-deny merge-gate triplet (reason-string asserted), Community binding green, plus a JFR-emission test. Real OIDC/JWKS HTTP fetch remains the v0.10 `CommunityOidcIdentityProvider` deliverable that consumes this rotation seam.

---

### Security: `IdentityProvider` SPI Direction — RFC Track

**Gap:** Application-side authentication ("edge token validation") has no kernel SPI seam in v0.8. `PrincipalContext` is the canonical parsed-identity carrier (UUIDv7 `principalId` + `Optional<UUID> tenantId` + roles + scopes), but the path from "incoming HTTP request with `Authorization: Bearer ...`" to a populated `PrincipalContext` is entirely host-application territory. The choice of token validator (OIDC-aware JWT, PASETO, custom HMAC) and identity store (Keycloak, Auth0, federated, in-process) crosses driver and policy boundaries; committing to an SPI shape without enumerating the option space risks locking in the wrong contract. Auth/IDP is also the top blocker for the B2B IDP target shape downstream (BudgetHQ et al.) — without it, no application flow reaches `PrincipalContext`-aware code through a kernel-supported path.

**Owner:** Security / Bootstrap subsystem.

**Resolution:** Open an RFC in this repo's `docs/rfc/` — the owning repo holds the RFC for an SPI it will own (#230); `exeris-docs/` hosts only ecosystem-wide and business-shaped RFCs (`RFC-YYYY-MM-DD Identity Provider SPI Shape.md`, per `exeris-docs/templates/RFC-TEMPLATE.md` — RFC not ADR because this is a multi-option strategic question with no committed decision yet). Scope enumerates: option space (OIDC-first vs PASETO-first vs federation-first vs custom-claim-first), interaction with the existing v0.9 JWKS rotation item, claims-to-`PrincipalContext` mapping contract, multi-IDP composition (per-tenant IDP selection driven by `StorageContext.isolationKey`), failure-mode classification (signature invalid / claims malformed / token expired / IDP unreachable), and TCK strategy. RFC accepted → ADR number reserved when the implementing change reaches its build gate, **not** at RFC acceptance (deferring the reservation keeps the global namespace free of numbers that may never be written) → ADR drafted → SPI implementation lands in v0.10.

**Outbound / WebClient touchpoint (MUST be in RFC scope — added 2026-06-02).** The IDP SPI is not inbound-only. `PrincipalContext` is the convergence point for *both* directions: IDP **writes** it inbound (token → `PrincipalContext` via `ScopedValue`), and the outbound `HttpClientRequestEnricher` SPI (ADR-032, consumed by `KernelWebClient`) **reads** it to propagate identity downstream. The two never couple directly — they meet only at `PrincipalContext` (no `KernelWebClient`→IDP compile edge; The Wall preserved). The RFC MUST resolve the service-to-service auth question, because today the enricher seam carries only parsed identity (`X-Tenant-Id` / `X-Principal-Id`), **not** the raw `Bearer` — the kernel holds the parsed `PrincipalContext`, not the raw token. Enumerate the propagation options: (a) parsed-identity headers only, downstream re-validates via its own IDP; (b) pass-through bearer — requires the IDP SPI to retain/expose the raw credential, which the enricher forwards; (c) token exchange / on-behalf-of / client-credentials — IDP exposes an *outbound credential / token-source seam* the enricher consumes. The decision determines whether `HttpClientRequestEnricher` needs a companion `OutboundCredentialProvider` seam (or an IDP method `outboundCredential(PrincipalContext) → Optional<Credential>`). Decide one contract in the same RFC → the reserved ADR covers both inbound validation and outbound propagation. See the deferred WebClient entries (Symmetric Body Codec, Retry/Backoff) for the adjacent client-side SPI surface that lands alongside.

**Merge Gate:** RFC accepted with one preferred option called out and dissenting positions documented; no kernel code changes in this gate (research / decision track only). Implementation gate deferred to v0.10.

**Status (v0.9):** **DELIVERED** in Sprint 3 — `docs/rfc/RFC-2026-06-08-identity-provider-spi-shape.md` (ACCEPTED). Three axes decided: **structural** = dedicated `IdentityProvider` SPI (`eu.exeris.kernel.spi.security.identity`) with `SecurityProvider` as a thin dispatcher (mirrors the ADR-034/036 registry/driver shape); **first driver** = OIDC+JWKS (`CommunityOidcIdentityProvider`, mostly a refactor of today's `CommunityJwksValidator`); **outbound** = parsed-identity headers (ADR-032 status quo) for v0.10, outbound-credential seam reserved. Dissenting positions (PASETO-first / federation-first / custom-claim-first; structural extend-in-place; outbound pass-through / token-exchange) recorded. Claims→`PrincipalContext` mapping, multi-IDP issuer-dispatch + `StorageContext.isolationKey` routing, failure-mode → `EX-SEC-2002` (fail-closed, terminal-deny, no fall-through), and TCK strategy (`AbstractIdentityProviderTck` + extended `AbstractSecurityProviderTck`) all scoped. **ADR-040 reserved** in `exeris-docs/adr-index.md` (PROPOSED — content + SPI implementation in v0.10). v0.9 Sprint 4 JWKS rotation is a load-bearing dependency. Zero kernel code this sprint.

---

### Config: `@Immutable` Annotation Enforcement for Config Keys

**Gap:** The comprehensive technical document targets `@Immutable` annotation enforcement for config keys that must never be hot-reloaded under any circumstance (security trust anchors, isolation boundaries, native library paths). The annotation type does not exist in the SPI; there is no compile-time or runtime enforcement that prevents a security-critical key from being accidentally tagged `@Dynamic` (see v0.8 §"Config: `@Dynamic` Hot-Reload via `WatchService`" for the inverse capability).

**Owner:** Config / Security subsystem.

**Resolution:** Add the `@Immutable` annotation to `exeris-kernel-spi`; extend the `WatchService` driver from v0.8 to refuse re-read of `@Immutable`-flagged keys with a structured error; add a compile-time check (APT processor in `exeris-kernel-build-config`) that rejects keys carrying both `@Immutable` and `@Dynamic`; publish the security-relevant key catalog that must carry `@Immutable` at GA.

**Merge Gate:** APT processor catches the mutually-exclusive annotation combo; runtime watcher refuses `@Immutable` re-read with a structured event; documented `@Immutable` key catalog reviewed and signed off by Security.

**Status (v0.9):** **DELIVERED** in Sprint 5 — `eu.exeris.kernel.spi.config.Immutable` (RUNTIME-retained, `@Target(FIELD)`, `file`/`key`/`reason` members) seals a `static final` config key against hot-reload, the deliberate inverse of `@Dynamic`. **Compile time:** `ImmutableConfigProcessor` in `exeris-kernel-build-config` (registered via `META-INF/services`, reads annotation FQNs — no SPI reactor edge, mirrors `RequiresRoleProcessor`) fails the build on the mutually-exclusive `@Immutable`+`@Dynamic` combo and on a non-`static-final` placement (`ImmutableConfigProcessorTest`, 3 cases green). **Runtime:** `KernelConfigRegistry` gained sealed-key guards (`registerImmutable` / `isImmutable` / `immutableRegistrations`, same `VarHandle`-sealed discipline) exposed through the new symmetric SPI seam `ConfigProvider.guardImmutable(file, key)` (Community no-op; `RegistryBackedConfigProvider` records the guard). `DynamicConfigFileWatcher` captures each sealed key's boot value on `start()` (before the watcher VT spawns — no seed/event race), and on a subsequent on-disk change **refuses** the reload, preserves the sealed value, and emits the secret-safe single-phase `ImmutableReloadRefusedEvent` (**EX-CFG-1004**, file + key only — never the value); a contradictory `@Dynamic` binding that ever reached runtime is defended against (sealed intent wins). `DynamicConfigFileWatcherTest.ImmutableKeyRefusal` proves a sealed key is refused while a sibling `@Dynamic` key still reloads, and asserts the JFR event. **Catalog:** `docs/subsystems/config.md` §"Security-Relevant Key Catalog" enumerates the trust-anchor classes (security/identity anchors, tenant isolation boundaries, native library paths) that must carry `@Immutable` at GA — no production key is wired to a watcher today, so each is already effectively sealed; adopting the annotation per key is GA hardening. No new ADR (additive realization of the contract already documented in `config.md`); stability **preview** until the `AbstractConfigProviderTck` binding lands.

---

### Transport: `TransportStream.reset(long errorCode)` SPI — Transport-Agnostic Stream Abort

**Gap:** `eu.exeris.kernel.spi.transport.TransportStream` exposes `read`/`write`/`queueWrite`/`close` but has **no transport-agnostic stream-abort method**. A downstream consumer that needs to forcibly abort a single stream (e.g. an HTTP/3 handler issuing `RESET_STREAM` on an uncaught-exception cleanup path) is therefore forced into an `instanceof` reach-through to a concrete transport type to reach its reset/abort primitive. This works while exactly one transport implements a given protocol, but it bypasses the SPI and makes adding a second carrier for the same protocol (e.g. a non-`io_uring` fallback or a memory-loop test transport) risky — the reach-through silently fails to dispatch to the new carrier. Tracked from the H3 failure-isolation work (downstream issue #23).

**Owner:** Transport subsystem.

**Resolution:** Add `void reset(long errorCode)` to `TransportStream` — *"forcibly abort the stream with the given protocol error code, then close it; implementations map the code to the underlying transport's stream-reset mechanism (RFC 9000 §20.1 QUIC `RESET_STREAM` where each protocol stream IS a transport stream; abortive close for raw TCP); idempotent."* Bind it in the Community transport stream implementations (raw TCP stream → abortive close, error code advisory). **Layer note — do not conflate with HTTP/2 `RST_STREAM`:** an HTTP/2 `RST_STREAM` is an *application-codec frame* multiplexed over a single TCP `TransportStream` (see `CommunityHttp2ControlFrames.sendRstStream*`), **not** a transport-stream reset; it is emitted by the HTTP/2 codec and never routes through `TransportStream.reset()`. This SPI addresses the *transport-stream* abort axis (QUIC stream reset / TCP abortive close), where the H3 `instanceof` reach-through lives — it is orthogonal to the HTTP/2 codec's existing per-stream `RST_STREAM` machinery and to inbound rapid-reset (CVE-2023-44487) flood defense. Add an `Abstract*Tck` reset contract (idempotency, post-reset `close()` is a no-op, post-reset I/O rejected). The error code is a caller-supplied `long` — The Wall (ADR-008) holds: the contract exposes no `io_uring`/QUIC/native detail. **Scope is the abort capability only**; promoting other transport-specific reach-throughs (`concludeSendSide`, `releaseDispatch`, etc.) is explicitly out of scope — each needs its own SPI surface review and should be split if pursued. Landing this unblocks a downstream Enterprise cleanup that removes the temporary `instanceof` reach-through introduced for H3 failure isolation.

**Merge Gate:** `reset(long)` on the SPI with Javadoc'd protocol-mapping contract; Community binding(s) green; `Abstract*Tck` covers idempotency + post-reset semantics; ArchUnit/boundary check confirms no native/QUIC vocabulary entered the SPI.

**Status (v0.9):** **DELIVERED.** `TransportStream.reset(long errorCode)` added as a Wall-safe **`default` method** (best-effort graceful `close()`) so the ~5 in-repo test-double implementers keep compiling and a true abort is opt-in by override. Community `NativeTcpStream.reset` overrides it with an abortive close — SO_LINGER 0 so the terminal channel close emits a RST (not a FIN), abandons queued writes (`hasPendingData()` clears immediately, no drain wait), unparks blocked reader/writer, and rejects post-reset I/O via the existing `closeRequested`/`closed` guards. Idempotent and composes with `close()`. `AbstractTransportStreamTck.ResetContract` (4 cases: abandons-pending, idempotent+compose, post-reset write/queueWrite rejected) is green against the real loopback `NativeTcpStream` pair (Community binding). The reset machinery reuses the proven single-consumer/`finishCloseIfDrained` discipline (the MPSC outbound queue is only ever drained by the carrier reactor). **Bundled robustness fixes** (the recurring 2-vCPU CI flake's root cause): **(1)** an unrecoverable outbound-write `IOException` now abandons the queued writes (`abortOnUnrecoverableWriteFailure`, gate-safe) before propagating — previously the pending entry stayed forever, hanging `close()`/teardown; **(2)** `JfrAllocationMonitor` now scopes allocation accounting to the workload thread id, so a leaked transport reactor thread from a prior test can no longer contaminate a zero-allocation contract (the `CitadelGuard AllocationContract` false-failure). Open follow-up: a secret-safe single-phase JFR event at reset (deferred with the broader security/transport validation-stage JFR pass, see Phase 4 N1).

---

### HTTP Client: Symmetric Body Codec SPI (Multi-Binding) — deferred from v0.8

**Gap:** `CommunityWebClient` hardcodes Jackson 3 as the JSON binder per ADR-026's deliberate scoping decision. There is no SPI seam for alternative binders — Jackson 2 (legacy applications stuck on the older line), Gson / Moshi (different ecosystems), or binary protocols (CBOR / Protobuf for service-to-service paths that want zero-allocation encoding). The server-side codec pair `HttpResponseBodyEncoder` + `HttpResponseBodyEncoderRegistry` (since 0.5.0) exists for inbound traffic but has no client-side counterpart. v0.8 Sprint 6 (HTTP-130..136) deliberately deferred this gap on YAGNI grounds — designing the codec contract without a second binding to validate against would lock in the wrong shape.

**Owner:** HTTP / Transport subsystem.

**Resolution:** Introduce `HttpRequestBodyEncoder<T>` (T → `LoanedBuffer` + content-type headers) and `HttpResponseBodyDecoder<T>` (`LoanedBuffer` + `Class<T>` → T) as a symmetric pair to the existing server-side `HttpResponseBodyEncoder` in a new `eu.exeris.kernel.spi.http.codec` subpackage. Both interfaces must remain implementation-blind — no Jackson types leak across the SPI boundary. `CommunityWebClient` gains a codec-injection seam (additional constructor variant accepting the encoder + decoder pair, or a small `CodecRegistry` wrapper); the existing constructors retain the Jackson 3 default for ergonomics. Provide an `AbstractHttpBodyCodecTck` covering round-trip, error-on-mismatch, and content-type negotiation across the two TCK-bound bindings.

**Merge Gate:** SPI contract validated against at least two bindings (Jackson 3 as the canonical default + one alternative — Gson, Moshi, or native Panama binary — chosen at sprint scoping based on the first external consumer's request) so the abstract TCK reflects real contract pressure, not single-implementation guesswork. Sprint scheduling gated on either (a) a concrete external consumer requesting non-Jackson binding, or (b) a benchmark demonstrating measurable zero-allocation win for a native binary codec on the request hot path.

**Status (v0.9):** **DEFERRED to v0.10** (covers this + the two sibling HTTP-client entries below — Generic-Element Decode and Retry/Backoff Policy). Per the 2026-05-18 "Path B" decision, Sprint 6 was **design-only**: the codec/retry surface shape is locked by the ADR-034 family, with **zero kernel SPI commits in v0.9**. Implementation lands when a concrete external consumer or a measured zero-alloc win materialises (the merge-gate trigger above).

**Status (v0.13): PARTIALLY DELIVERED — one binding, not the two the Merge Gate asks for.** The
pair is `HttpRequestBodyEncoder` / `HttpResponseBodyDecoder` with their registries, in
`eu.exeris.kernel.spi.http` rather than a `codec` subpackage (ADR-034, v0.8.0), covered by
`AbstractHttpRequestBodyEncoderTck` and `AbstractHttpResponseBodyDecoderTck`. Each is bound once, by
the Jackson binding (`CommunityJsonRequestBodyEncoder`, `CommunityJsonResponseBodyDecoder`).
`CommunityTextResponseBodyDecoder` is a second decoder with unit tests and no TCK binding; no second
encoder exists.

---

### HTTP Client: Generic-Element Decode (`TypeReference`-style facade overload) — deferred from v0.8

**Gap:** The body-codec decode SPIs take a raw `Class<?> targetType` (`HttpResponseBodyDecoder.decode(LoanedBuffer, Class<?>, …)` client-read; `HttpRequestBodyDecoder` server-read). A raw `Class` cannot carry a parameterized element type: decoding a `findAll` → `List<Widget>` response by passing `List.class` loses `Widget` to type erasure, so the Jackson driver yields `List<LinkedHashMap>` rather than `List<Widget>`. Any `KernelWebClient` call — and any generated client operation — returning a generic container (`List<T>`, `Map<K, V>`, nested generics) cannot recover the element type through the `Class<?>` seam. The single-object path (`findById → Widget.class`) is unaffected; this is a real limitation only on collection/parameterized returns.

**Owner:** HTTP / Transport subsystem (kernel facade — `KernelWebClient`).

**Resolution:** Add a generics-carrying **overload on the kernel facade** decode path — a kernel-neutral type token (analogous to Jackson `TypeReference<T>`, but implementation-blind so no Jackson type crosses the SPI boundary) that preserves the full parameterized type to the resolved decoder. This is a **facade-side overload on `KernelWebClient`, NOT a codec change in `exeris-tooling`**: the generator keeps emitting the decode call and only switches collection-returning operations to the token overload; the kernel owns the type-carrying seam and the driver's Jackson binding consumes the resolved generic type. The existing `Class<?>` path stays as the default for non-generic returns. Decide whether the token threads through the decode SPI (a parallel `decode(LoanedBuffer, <type-token>, …)`) or is resolved to a parameterized `java.lang.reflect.Type` at the facade and handed to the driver — keep it implementation-blind either way.

**Merge Gate:** A `List<Widget>` round-trip (plus one `Map` / nested-generic case) decodes to the correct element type via the facade token overload; the `Class<?>` path is unchanged for non-generic types; no Jackson `TypeReference` (or any driver type) appears in an SPI signature (The Wall). Naturally rides alongside the Symmetric Body Codec multi-binding work above — same decode surface, same facade seam.

**Status (v0.13): NOT STARTED.** The decode path still takes `Class<?>`
(`HttpResponseBodyDecoder.decode(LoanedBuffer, Class<?>, …)`), and `KernelWebClient` has no
type-token overload.

---

### HTTP Client: Retry / Backoff Policy SPI — deferred from v0.8

**Gap:** `CommunityWebClient` performs no implicit retry per ADR-026's explicit scoping decision ("retry policy is the caller's concern; failures map to `WebClientException` exactly once with full diagnostic context"). Application code wanting "5xx retry with exponential backoff + jitter + max attempts" must hand-write the loop on every call site. The TypeScript side of the ecosystem ships a structured `RetryConfig` (`retryableStatuses`, `backoffMultiplier`, `maxAttempts`) that the kernel deliberately did not mirror at 0.8.0 because the semantic decisions are non-trivial.

**Owner:** HTTP / Transport subsystem.

**Resolution:** Define an `HttpClientRetryPolicy` SPI in `eu.exeris.kernel.spi.http` with a single decision method `RetryDecision decide(HttpRequest, HttpResponse | Throwable, int attemptIndex)` returning either `RETRY(long delayMs)` or `GIVE_UP`. Composed by `CommunityWebClient` as an opt-in constructor parameter (paralleling the `HttpClientRequestEnricher` opt-in pattern from HTTP-133). Requires a companion ADR resolving:

- Which 5xx codes are retryable by default (502 / 503 / 504 vs 500 / 501).
- Idempotency-key generation and propagation (no implicit retry on `POST` without idempotency-key; `GET` / `PUT` / `DELETE` safely retryable).
- Request body re-buffering — when retry is decided, the original `LoanedBuffer` body has already been consumed by `engine.send`; the policy needs a body-snapshot abstraction or must require the caller to provide a `Supplier<LoanedBuffer>`.
- Circuit-breaker integration — does the policy block the calling virtual thread on backoff (acceptable on Loom), or yield to a scheduler? Interaction with the existing `WatermarkManager` SHED_LOAD decisions.
- Jitter strategy and failure-mode classification (transient vs permanent — DNS resolution failure, connection reset, TLS handshake failure, application-level 5xx).

**Merge Gate:** Companion ADR accepted with the above decisions documented; abstract retry TCK exercises an in-process server that fails N-1 times then succeeds, asserting the policy reaches success within budget and respects `GIVE_UP` boundaries; Community binding green; zero-leak assertion on `LoanedBuffer` lifecycle across retried requests.

**Status (v0.13): DELIVERED** in v0.10.0 (ADR-045, #220) as `HttpRetryPolicy` + `RetryDecision`
in `eu.exeris.kernel.spi.http`, the `KernelWebClient` retry loop and `CommunityHttpRetryPolicy`.
`AbstractHttpRetryPolicyTck` is bound by `CommunityHttpRetryPolicyTckTest`;
`KernelWebClientRetryTest` covers retry-then-success, giving up at the cap and re-encoding the body
per attempt over a programmed engine, and `KernelWebClientRequestBodyReleaseTest` the buffer
release across attempts.

---

### Cryptography: OpenSSL 4 Migration and Provider-Aware Bindings

**Gap:** Current Community/Core off-heap TLS bindings (`CoreOpenSslLoader`, `CoreSslHandles`) target OpenSSL 3.x only and use the legacy `SSL_CTX_new(method)` constructor. OpenSSL 4.0 final shipped 2026-04-14; the provider-aware `SSL_CTX_new_ex(libctx, propq, method)` is the canonical constructor going forward and is a prerequisite for any future provider-controlled crypto path (FIPS, post-quantum providers, custom property-query chains). Distribution baselines will transition over the 1.0 lifetime; pinning to `libssl.so.3` only is not durable.

**Owner:** Runtime / Crypto.

**Resolution:** Extend library candidate lists to include `libssl.so.4` / `libcrypto.so.4` (and Windows equivalents) with OpenSSL 3.5 LTS retained as supported fallback; migrate the SSL context constructor to `SSL_CTX_new_ex`; introduce a JFR `OpenSslLoadEvent` carrying detected major/minor/patch, library path, and loaded provider list; refresh ADR-008 to declare OpenSSL 4 as the new baseline with `.so.3` marked transitional; add a CI smoke matrix that builds and runs the integration tier against both OpenSSL 3.5 LTS and OpenSSL 4.0.

**Merge Gate:** Build green on both OpenSSL 3.5 LTS and OpenSSL 4.0 in CI; ADR-008 reflects the new baseline; no behavioral regression in existing TLS TCK suites; `OpenSslLoadEvent` observable in JFR recordings of a normal startup.

**Status (v0.9):** **DELIVERED** in Sprint 4b — `CoreOpenSslLoader` migrated the CTX constructor from `SSL_CTX_new` to the provider-aware `SSL_CTX_new_ex` (FIPS-ready `libctx` / `propq` seam, NULL for now); library candidate lists gained `.so.4` SONAMEs resolved newest-major-first (explicit env override still wins); the version gate was hardened to `OPENSSL_version_major` / `OPENSSL_version_minor` with an accepted band of `3 <= major <= 4` plus a per-library `ssl` / `crypto` major-match guard. The supported floor is **retained at 3.0.0** to keep the FIPS-validated 3.1.2 build loadable. `OpenSslLoadEvent` (version + resolved paths) lands in JFR; the CI smoke matrix builds OpenSSL 3.5.6 and 4.0.0 from source, both required. ADR-008 §1 was descriptively refreshed within the same boundary (no new ADR). The FIPS provider, a dedicated 3.1.2 CI job, and the libctx-injection overload are **deferred to Workstream F** (which will carry its own reserved ADR). Rationale for not adding a 3.1.2 binary CI job in 4b: gate acceptance of 3.1.2 is already pinned by the pure version-band unit test (`CoreOpenSslVersionGateTest#acceptsSupportedBand`), and in non-FIPS mode a 3.1.2 binary is ABI-redundant with the 3.5.6 job (same major 3, same `.so.3` SONAME, same `SSL_CTX_new_ex` handshake path). The 3.1.2 job earns distinct signal only in **FIPS mode** (`libctx` + validated fips provider + `propq="fips=yes"`), which is exactly Workstream F's machinery — so 3.1.2 lands there as a FIPS-mode job, testing the property that is actually unique to it.

---

### Cryptography: Off-Heap Key Material Zeroization

**Gap:** Sensitive cryptographic material (TLS handshake secrets, derived session keys, JWT signing material, password buffers) lives in off-heap `Arena`-managed memory. JVM GC and a plain `Arena.close()` do not zero buffer contents — bytes remain readable in process memory until reused. Without explicit zeroization, post-mortem inspection, heap dumps, and memory snapshots can leak key material. This is a correctness baseline independent of regulated-environment deployment.

**Owner:** Runtime / Crypto / Memory.

**Resolution:** Bind `OPENSSL_cleanse` from `libcrypto` and expose it via the OpenSSL runtime facade; audit existing call-sites that hold key material (`OffHeapTlsEngine` handshake state, native cipher contexts, JWT signing material) and route their disposal through cleanse before arena release. Promote to a `SensitiveBuffer` SPI marker if additional call-sites accumulate, with `close()` contractually guaranteeing cleanse before underlying arena release.

**Merge Gate:** `OPENSSL_cleanse` binding present and exposed through `CoreOpenSslRuntime#cleanse`; the audit records zero identified secret-holding Java-owned segments, so zero disposal sites invoke it; the probe test `CoreOpenSslCleanseTest` proves zeroed segment contents against the real routine, including sub-slice isolation.

**Status (v0.13):** **BINDING DELIVERED — AUDIT RECORDED.** `OPENSSL_cleanse` is bound against `libcrypto` and exposed as `CoreOpenSslRuntime#cleanse`. The audit of Java-owned segments that hold key material found none. OpenSSL owns the TLS secrets (key schedule, master and session secrets) and frees them with `OPENSSL_clear_free` inside `SSL_free`/`SSL_CTX_free`. The private key is loaded by OpenSSL from a path, so Java never holds it. The session slab in `NativeCipherContext` is a budget placeholder that OpenSSL never writes to. The SNI and address staging in `OffHeapTlsEngine` is not secret. `CommunityJwksFetcher` handles public keys. The S3 signing secret and the Argon2 buffers are heap values, where `OPENSSL_cleanse` does not apply. The TLS plaintext slab holds application data, not key material. With zero identified paths, no call site is routed through cleanse. The `SensitiveBuffer` SPI stays deferred with the FIPS workstream below.

---

### Cryptography: FIPS Readiness (Optional Workstream)

**Gap:** Some downstream deployments (regulated industry, government, payments) require operation under FIPS 140-3 mode. OpenSSL 3+ delivers FIPS as a separate provider module (`fips.so` / `fips.dll`) loaded via `OSSL_PROVIDER_load(libctx, "fips")`; running under FIPS additionally requires (a) refusing the default provider, (b) rejecting non-allowlisted cipher suites at handshake, (c) statically disabling any JSSE/Java-side fallback (the cryptographic boundary is the compiled OpenSSL module — the JVM sits outside it), and (d) verifying behavior on an OS-level FIPS-enabled host. The kernel currently has no FIPS-aware path; the Community TLS provider retains a JSSE fallback incompatible with FIPS-enforce.

**Owner:** Crypto / Security. Workstream is opt-in — its activation is a product-scope decision taken before v0.9 closes.

**Resolution:** Three layers executed only if FIPS scope is confirmed; each layer composes with the OpenSSL 4 migration above:

1. **Provider initialization.** Introduce `FipsModePolicy { OFF, ALLOW, ENFORCE }` on `CryptoProviderConfig`; bind `OSSL_PROVIDER_load`, `OSSL_PROVIDER_unload`, `OSSL_PROVIDER_available`; under ENFORCE, load the `fips` provider, refuse the default provider, fail-fast on absence; emit a structured bootstrap JFR event with reason code; new ADR for kernel FIPS mode policy.
2. **Boundary preservation.** Under ENFORCE, `CommunityKernelCryptoProvider` refuses any JSSE-fallback engine selection; an algorithm allowlist rejects non-FIPS cipher suites at handshake with a structured `TlsException`; ArchTest rule forbids `javax.net.ssl.*` imports in FIPS-scoped packages outside test fixtures.
3. **CI lane.** Dockerfile based on AlmaLinux 9 / UBI 9 with FIPS enabled at boot; new workflow runs the TCK and integration tier inside the FIPS container; `@FipsExempt` annotation auto-skips known non-FIPS test fixtures; operator-facing `docs/operations/fips-mode.md` describes activation, supported algorithms, and failure modes.

This workstream pairs with the §"Off-Heap Key Material Zeroization" item above: the `OPENSSL_cleanse` binding is the baseline that lands regardless; the full `SensitiveBuffer` SPI plus read-back TCK lands together with FIPS scope.

**Merge Gate:** Only enforced if FIPS scope is confirmed for 1.0 — otherwise this section documents the pre-rolled plan for post-1.0 activation when a concrete regulated engagement materializes. Confirmed scope is estimated at approximately 17-20 additional working days within the v0.9 cycle.

---

### Quality: Test Coverage & TCK Hardening

**Gap:** A 2026-06-09 re-measure put aggregate coverage at **68.4% line / 55.3% branch**, with the JaCoCo gate enforcing **LINE only** (branch entirely unguarded), and **8 `Abstract*Tck` contract bases unbound** (defined with real `@Test` methods but no concrete binding → running nowhere). Adversarial cases (`alg=none`, HS/RS confusion, request smuggling, Rapid Reset) exist as one-off unit tests but are not codified as portable, provider-binding contracts. For a runtime of this maturity the edge-case levers are branch coverage and bound contracts, not raw line %.

**Owner:** Quality / TCK. Sequenced TCK-breadth-first (founder decision 2026-06-09): correctness contracts before raw %.

**Resolution (phased):**

1. **Phase 1 — bind the bindable unbound contracts.** Add concrete binding subclasses for the `Abstract*Tck` bases whose production implementation already exists, so their dormant `@Test` methods run in CI against shipping code.
2. **Phase 2 — codify adversarial cases as portable contracts.** Promote one-off security/HTTP negative tests into `Abstract*Tck` requirements: `alg=none` / HS-RS confusion / embedded `jwk`/`jku`/`x5u` rejection in `AbstractSecurityProviderTck`; request smuggling / Rapid Reset (CVE-2023-44487) / pseudo-header duplication in the HTTP server TCKs; TLS-floor / `SSL_VERIFY_PEER` in the crypto TCK.
3. **Phase 3 — coverage mechanics.** Add a BRANCH minimum to the JaCoCo gate at the current measured level then ratchet; merge IT-gated `jacoco.exec` (persistence-rls / kafka-integration gates) into the aggregate report (accounting fix — lifts artificially-depressed flow/kafka numbers without new tests); add cheap SPI carrier/exception unit tests.
4. **Phase 4 (separate) — `IsolationStrategyContract` fail-OPEN → fail-closed** (requires TCK + impl + ADR-012 amendment).

**Pending-feature (deliberately unbound, NOT a test gap):** `AbstractEventStreamReaderTck` / `AbstractEventStreamAppenderTck` (blocked on a durability driver) and `AbstractHttpClientRequestEnricherTck` (blocked on a concrete ADR-032 enricher impl — the SPI + `noop()` exist, no driver landed). These bind when their feature ships.

**Merge Gate:** Each bound TCK passes against the shipping implementation (a red bound TCK is a contract-violation finding, not a reason to weaken the test); branch gate added and ratcheted; aggregate trends toward 85% line / branch.

**Status (v0.9):** Phase 1 **DELIVERED** — bound 3 of 5 bindable contracts (**28 dormant `@Test` now running in CI, all green, zero contract violations surfaced**): `AbstractBootstrapOrchestratorTck` (against the real `SubsystemTopologicalSorter`), `AbstractProviderBindingLifecycleTck`, and `AbstractRowCursorTck` (against `CommunityPersistenceEngine` over H2 — note the contract's native-segment-release clause is vacuous for the JDBC binding, which allocates no `MemoryAllocator` segments; that clause is exercised only by a future native/Enterprise `RowCursor` binding). `AbstractGracefulShutdownTck` and the generic `AbstractCarrierPinningTck` are **deferred to a follow-up**: both require a fully-started multi-engine kernel over the native TCP transport (100k-VT drain / 10k-VT pinning spike) — heavy end-to-end fixtures that would be flaky or vacuous if forced; per-subsystem carrier-pinning is already covered transitively by the bound `AbstractSubsystemCarrierPinningTck` hierarchy.

Phase 2 **DELIVERED (partial — security portable, HTTP codec-local)**: the JWT algorithm vectors became a true portable contract — `AbstractSecurityProviderTck.AlgorithmConfusionContract` asserts `alg=none` (signature-stripping downgrade) and RS256→HS256 confusion (HMAC keyed on the published RSA public key) are denied with `EX-SEC-2002`, with `TestJwt.algNone()` / `hmacConfusion()` minting the adversarial tokens; the Community binding overrides both factories (3 new `@Test`, green — `CommunityJwksValidator`'s kid→alg→signature order already pins RS256, so these lock the posture against a future `IdentityProvider` SPI regression). The HTTP/2 vectors are **codec-local, not portable TCK** — HTTP/2 frame decode has no SPI seam (The Wall holds; an HTTP/2 logical stream is multiplexed over one TCP `TransportStream`, the codec internals are Community runtime), so they land as Community tests: **pseudo-header duplication is now fixed** in `PendingRequestHeaders` (RFC 7540 §8.1.2.3 — a repeated `:path`/`:method`/`:authority` fails closed instead of last-wins overwrite, closing a request-smuggling vector) with `PendingRequestHeadersTest` covering duplicate/ordering/unknown cases. **Deferred within Phase 2:** embedded `jwk`/`jku`/`x5u` header rejection (already structurally safe — the validator resolves keys only via its own kid keyset, never honoring token-supplied keys — a confirming contract is a cheap follow-up); HTTP/1.1 CL-vs-`Transfer-Encoding` smuggling (Community ingress is HTTP/2-first; no HTTP/1.1 body-framing surface to attack); TLS-floor / `SSL_VERIFY_PEER` (needs a live-OpenSSL crypto IT, Workstream-F-adjacent). Rapid Reset (CVE-2023-44487) is a real missing mitigation, carved out as its own hardening entry (below) with an `@Disabled` executable-spec (`Http2RapidResetSpecTest`) committing the contract ahead of the fix.

Phase 3 **DELIVERED (branch gate + SPI tests; IT-exec accounting deferred)**: the JaCoCo gate now enforces a **BRANCH** floor alongside LINE — a second `COVEREDRATIO` limit on the `BRANCH` counter in the root coverage profile, with per-module `${jacoco.branch.minimum}` overrides ratcheted ~6-8 pp below the 2026-06-10 unit-path baseline (spi 0.22, core 0.55, community 0.50, community-kafka 0.10, build-config 0.70; diagnostics-cli ungated like its LINE floor — only 12 branches, too volatile). Branch was the v0.8 audit's blind spot (line could hold while branch rotted); it is now gated with `haltOnFailure=true`. Three cheap, contract-meaningful SPI test classes lifted the weakest module (spi branch **22.1% → 30.0%**, +61 covered branches): `HttpStatusTest` (code-band validation + 1xx-5xx class predicates), `HttpMethodTest` (RFC 9110 safe/idempotent/typical-body semantics), `PrincipalContextDefaultsTest` (role/scope `hasAny*` short-circuit defaults via a minimal SPI-only impl). **Deferred — IT-exec accounting:** merging the persistence-rls / kafka-integration gate `jacoco.exec` into a combined report is genuine cross-job CI plumbing (artifact upload from each gate job + a `report-aggregate` step) and is carved out as its own follow-up rather than bundled into the branch-gate change; until then the community/kafka branch floors stay at the unit-only baseline (their `IT`-covered branches are real but uncounted, noted in each module pom).

Phase 4 **DELIVERED — `IsolationStrategyContract` fail-OPEN → fail-closed (S-P0-07, ADR-012 §4a amended)**: the v0.8 security audit's P0 finding was that a declared `SEPARATED_SCHEMA`/`DEDICATED` strategy with a missing/blank/wrong-typed required sub-claim — or an unrecognized strategy value — was silently **downgraded to SHARED** (the weakest isolation tier). ADR-012 §4a literally codified this as the "deterministic-deny analog", but a downgrade is **fail-OPEN**, not deny. Inverted across all three layers: `CommunityJwksValidator.resolveStorageContext` now **terminal-denies** (`SecurityAuthenticationException` → `EX-SEC-2002`, secret-safe reason codes `isolation-incomplete` / `isolation-unknown-strategy` / `isolation-malformed`) for every declared-but-unhonourable strategy; the **only** permissive fall-through is a genuinely absent/blank claim → SHARED keyed on the subject. `AbstractSecurityProviderTck.IsolationStrategyContract` and the Community `CommunityIsolationStrategyResolutionTest` are inverted to assert deny (was: assert SHARED); a new explicit-`SHARED` case and a wrong-typed-claim case were added (`TestJwt.claimRaw` mints the non-string claim). ADR-012 §4a + §9 amended (2026-06-10) and superseded the old conflated rule; SECURITY.md §Storage Isolation already listed the downgrade as reportable (now consistent). This closes the v0.9 Sprint 4c coverage/TCK-hardening arc; the remaining backlog (IT-exec accounting, Rapid Reset impl, `TransportStream.reset` #23) is tracked in its own entries. **Follow-up (PR #176 review N1) — validation-stage deny JFR:** the new deny reason codes (like the pre-existing `signature-invalid` / `unknown-kid` / `expired` codes) throw `SecurityAuthenticationException` without a dedicated *validation-stage* JFR event — they are surfaced today by `SecurityInterceptor`'s catch-and-emit at the authn boundary, not at the `CommunityJwksValidator` stage. ADR-012 §8 envisions typed per-stage deny telemetry; emitting a secret-safe (reason-code-only, single-phase) JFR event at each validator deny site is a tracked follow-up covering all reason codes uniformly (not just the new isolation ones), to be done alongside the broader security-JFR pass rather than piecemeal.

---

## Known Gaps / Future Work planned for v0.10

### Security: `IdentityProvider` SPI + First Driver

**Gap:** The v0.9 RFC track (§"Security: `IdentityProvider` SPI Direction — RFC Track") selected the IDP SPI shape and committed an ADR number; the SPI itself plus at least one Community driver remain to land. Without this, the B2B IDP target shape (BudgetHQ and downstream applications) cannot reach `PrincipalContext`-aware code from incoming HTTP requests through a kernel-supported path. This is the single largest "ship a B2B SaaS" blocker for the ecosystem.

**Owner:** Security / Bootstrap subsystem.

**Resolution:** Implement the SPI per the accepted RFC and reserved ADR — minimally `IdentityProvider`, `TokenValidator`, `ClaimsMapper` in `eu.exeris.kernel.spi.security.identity` — and ship the first Community driver (the default selected by RFC, expected to be OIDC + JWKS). Wire validator into the HTTP request lifecycle so a request bearing a valid token populates `PrincipalContext` via `ScopedValue` before reaching dispatcher handlers. The v0.9 JWKS rotation with overlap window becomes a load-bearing dependency. Provide `AbstractIdentityProviderTck` covering: valid token → `PrincipalContext` populated, malformed token → request rejected with structured `EX-SEC-*` error code, expired token → rejected with distinct code, IDP unreachable → fail-fast vs fail-open per RFC decision, multi-IDP composition driven by `StorageContext.isolationKey`.

**Merge Gate:** ADR accepted; SPI green on TCK; first Community driver bound; integration test against an OIDC container (Keycloak or RFC-selected default) in CI; no Spring or framework DI types leak into SPI / Core packages (Wall preserved); `PrincipalContext` carrier shape unchanged (additive only — no breaking-change framing per pre-1.0 / TRL-3 stance); JFR `IdentityValidationEvent` / `IdentityRejectionEvent` carried for observability.

**Status (v0.10):** **DELIVERED** in Sprint 1 (ADR-040, RFC-2026-06-08 Option S-A). New SPI package `eu.exeris.kernel.spi.security.identity` — `IdentityProvider` + `IdentityProviderRegistry` (priority single-select, fail-closed, **no** fallback-on-failure = anti-token-confusion; `canAttempt` = routing-not-trust), `TokenValidator` → format-blind `VerifiedClaims`, `ClaimsMapper` (claims → `PrincipalContext`, identity only), `IdentityStorageMapping.fromClaims` (the single kernel-owned fail-closed `KernelIsolationClaims` → `StorageContext` mapping per S-P0-07), and `KeyRotationPolicy` promoted from Community. `CommunitySecurityProvider` rewritten as a thin dispatcher over the registry. First driver `CommunityOidcIdentityProvider` (OIDC+JWKS) composes `CommunityOidcTokenValidator` (RS256 pipeline byte-for-byte from the former `CommunityJwksValidator`) + `CommunityClaimsMapper` + the v0.9 `CommunityRotatingKeySet` via the `overJwksEndpoint` factory. **HTTP lifecycle wiring needed zero edge changes** — the dispatcher remains the `SecurityProvider` entry point, so `SecurityInterceptor` keeps populating `PrincipalContext` / `StorageContext` via `ScopedValue` before dispatch (the S-A architectural payoff). `AbstractIdentityProviderTck` (+ Community OIDC binding, 7/7) enforces trust-free routing, fully-populated result, and terminal `EX-SEC-2002` deny on every validation failure; JFR `IdentityValidation` / `IdentityRejection` (single-phase commit, secret-safe). A **live Keycloak Testcontainers IT** proves a real RS256 token → JWKS-over-HTTP fetch → populated `PrincipalContext` end-to-end, plus foreign-issuer fail-closed deny. The IT surfaced and fixed two latent live-path defects no unit test could reach: the JWKS fetch needed a raw-text response decoder (`CommunityTextResponseBodyDecoder` — a JSON decoder cannot coerce a JWKS object into a `String`), and an empty initial key generation in `CommunityRotatingKeySet` read as fresh and never refreshed (now stamped at the epoch so the first resolve triggers the lazy fetch). **Deferred:** config-driven construction (jwks-uri/issuer/audience properties) + ServiceLoader / `META-INF/services` discovery — the `overJwksEndpoint` programmatic seam is the supported entry point this milestone. **Follow-up (perf, non-blocking):** `CommunityOidcIdentityProvider.canAttempt` currently does a full `SignedJWT.parse` for the unverified `iss` peek, then `authenticate` parses again — two full JWT parses per request in the common single-IDP path. A lightweight routing check (base64-decode only the body segment, scan `iss` without a second Nimbus parse) would make the peek genuinely O(1) over the buffer; worth doing once the router dispatches across multiple concurrent issuers (`canAttempt` called N× per request). The Wall intact (no Spring / host-runtime types in SPI/Core); `PrincipalContext` carrier additive-only.

---

### Events: Binding-Agnostic `topic` Concept on the Event Descriptor SPI

**Gap:** The Open-Core event descriptor carries no `topic` concept, so the event routing target is not portable across `EventEngine` bindings. The Community in-memory `EventBus` ignores any topic notion entirely, while the `exeris-kernel-community-kafka` driver invents its own topic mapping at the binding layer — there is no shared SPI seam that both implementations honour, so the routing target is not swappable between the in-memory and Kafka bindings. The SDK `@DomainEvent.topic` annotation (owned by `exeris-sdk`) already captures author intent at design time and is carried through codegen, but it has no sink on the kernel side: the descriptor SPI offers nowhere to land it. The deliberate tiering decision (why the open-core descriptor omits `topic`) is also undocumented. Surfaced during downstream dogfooding (a multi-service build, 2026-06; finding K1 + the `@DomainEvent.topic` twin).

**Owner:** Events subsystem (kernel SPI seam). The `@DomainEvent.topic` annotation itself stays owned by `exeris-sdk` — this entry covers only the kernel-side descriptor field that would consume it.

**Resolution:** Either (a) **document the deliberate tiering** — record in `docs/subsystems/events.md` why the open-core event descriptor has no `topic` and that broker routing is a binding-private concern — or (b) **promote `topic` to a binding-agnostic field on the event descriptor SPI** so it becomes the shared routing target, swappable between the Community `EventBus` (which may map it to a logical channel or treat it as advisory) and the Kafka driver (which maps it to a Kafka topic). If (b): keep the field optional/additive (no breaking-change framing per pre-1.0 / TRL-3 stance), define absent/empty semantics for in-memory bindings, and wire codegen so `@DomainEvent.topic` populates it. **Encoding constraint:** `EventDescriptor` is primitive-only by contract (`events.md` §1 — composed exclusively of `long` / `int` for Valhalla scalarization and O(1) zero-allocation dispatch), so `topic` must be carried as an ordinal `int` registered in `EventRegistry` (same pattern as event-type ordinals), **not** a bare `String` field — a mixed record would lose C2 scalarizability today and block value-record migration under JEP 401. Low priority — this is primarily a documentation-or-small-SPI decision, not a runtime feature.

**Merge Gate:** Decision recorded in `docs/subsystems/events.md`; if (b), the descriptor carrier change is additive and covered by an `AbstractEventEngineTck` assertion that `topic` round-trips through both the Community in-memory binding and the Kafka binding (Testcontainers), plus an end-to-end check that the SDK→codegen→SPI population path lands the captured `@DomainEvent.topic`.

**Status (v0.10):** **kernel slice DELIVERED** — resolved as **(b)**, with the carrier corrected from "field on the descriptor" to **`EventTypeSpec.topic`** (per-event-*type* registration, ADR-050): topic is a static per-type attribute, so it rides the type spec alongside the existing `name` `String` (off the hot dispatch path) and the primitive-only Valhalla `EventDescriptor` + both Kafka wire codecs stay byte-for-byte unchanged — the ROADMAP's "ordinal `int` registered in `EventRegistry`" encoding constraint (motivated only by the rejected descriptor placement) is thereby moot. `EventTypeSpec` gains optional `String topic` + `hasTopic()`; the Kafka binding honours the override on **both** publish and subscribe (`effectiveTopic`); the in-memory bus is topic-blind (advisory). Merge-gate coverage: `AbstractEventRegistryTck` topic round-trip + identity on the Community registry and `KafkaEventRegistryTest` on the Kafka registry (both bindings), `KafkaTopicResolutionTest` (override/fallback/prefix decision), `AbstractKafkaEventEngineTck` override round-trip (Testcontainers), `AbstractEventBusTck` topic-blind note. **Remaining lockstep (separate repos):** the `exeris-tooling` `KernelEventGenerator` populate (it reads `@DomainEvent.topic` today but drops it to a Javadoc-only reference for lack of a sink) + the SDK→codegen→SPI e2e; the `exeris-sdk` `@DomainEvent.topic` "Open-Core status" Javadoc stance update.

See also: [Events Subsystem](./subsystems/events.md); `docs/adr/ADR-050-events-binding-agnostic-topic.md` (Accepted); the sibling **Event-Payload Codec SPI** entry below (both touch the publish path + the SDK→codegen→kernel population chain, and are candidates to sequence together).

---

### Events: Event-Payload Codec SPI — Pluggable Domain-Event Payload Serialization (ADR-046, EV1 runtime half)

**Gap:** The event bus carries already-serialized bytes — `EventBus.publish(EventDescriptor, EventPayload)` takes an `EventPayload` wrapping a read-only `MemorySegment` (`CommunityHeapEventPayload` wraps a `byte[]`), and the outbox persists `byte[]`. Serialization must therefore happen **before** the bus, but the kernel exposes **no seam to do it**: there is a complete `{request,response}×{encode,decode}` HTTP body-codec matrix (`HttpRequestBodyDecoder` etc., ADR-009/034/036) but nothing for **event** payloads. So the generated `*EventPublisher` ships `EventPayload.empty()` (zero bytes) and generated domain events carry no data — the runtime half of the EV1 (`@DomainEvent` payload realization) lever. The design-time/metadata half (`DomainEventMetadata.payloadFields` / `sensitiveFields`, processor extraction, `-io` parity, typed-TS payload) lands independently in `exeris-sdk` / `exeris-tooling` and does **not** need this SPI. The founder intent is explicit: payload serialization must be client-selectable (JSON / gRPC / other), JSON by default — not baked into generated code. Surfaced during downstream dogfooding (EV1 payload exercise, 2026-06).

**Owner:** Events subsystem (kernel SPI seam) + `exeris-tooling` (the generated `KernelEventGenerator` publisher rewrite, lockstep).

**Resolution:** Introduce a tier-neutral `EventPayloadCodec` + `EventPayloadCodecRegistry` in `eu.exeris.kernel.spi.events.codec`, registry-selected by `(payloadType, contentType)` by descending `priority()` with the `of(...)` contract copied from `HttpRequestBodyDecoderRegistry` (default `application/json`). Ship a Community `CommunityJsonEventPayloadCodec` (reuses `JsonBodyCodecs`; Jackson stays a driver detail behind The Wall). **Resolve in the generated publisher (ADR-036 "site B"), not in the bus** — the `*EventPublisher` builds the redacted payload object from `DomainEventMetadata` (whitelist `payloadFields`, drop `sensitiveFields`), resolves a codec via a new optional `KernelProviders.EVENT_PAYLOAD_CODEC_REGISTRY` slot (mirrors `EVENT_STREAM_READER` / `EVENT_STREAM_APPENDER`; **not** `HttpKernelProviders`), encodes to an `EventPayload`, and calls the existing `bus.publish(...)`. This keeps `EventBus` / `EventEngine` / `EventPayload` **byte-for-byte unchanged** (strictly additive: SPI types + driver + slot + TCK). The `EventCodecContext` carrier is format-only (`contentType`, `eventTypeName`) — redaction stays in the publisher, not the codec. **Encoding constraint:** per-event content-type cannot ride `EventDescriptor` (primitive-only by contract — §1 "Valhalla-Ready Routing"); v0.10 default is kernel-wide `application/json`, overridable by config; per-event selection (if ever) must be ordinal-interned like `topic` — deferred. The decode half ships on the interface for symmetry but only encode (publish) is wired this milestone; handler-side decode (`@EventHandler` consumers) is deferred.

**Merge Gate:** `AbstractEventPayloadCodecTck` bound in Community against `CommunityJsonEventPayloadCodec` and registered in CI (no orphan `Abstract*Tck`) — round-trip per content-type, registry priority + tie-by-registration, unknown-type / unknown-content-type behaviour, RAII ownership of the returned `EventPayload`, and driver-exception opacity (`startsWith("java.")` / `doesNotStartWith("tools.jackson")`). The `exeris-tooling` e2e fixture asserts the generated publisher carries no `tools.jackson.*` symbol and resolves via `KernelProviders.eventPayloadCodecRegistry()` (build-time Wall check). Additive only (no breaking-change framing per pre-1.0 / TRL-3); The Wall preserved (SPI in `-spi`, JSON impl in `-community`, Core codec-agnostic).

**Status (v0.10):** **kernel SPI + bootstrap wiring DELIVERED** (ADR-046, Accepted). PR #222 (PR-A): `EventPayloadCodec` / `EventPayloadCodecRegistry` / `EventCodecContext` in `eu.exeris.kernel.spi.events.codec`, Community `CommunityJsonEventPayloadCodec`, `AbstractEventPayloadCodecTck` + Community binding, `KernelProviders.EVENT_PAYLOAD_CODEC_REGISTRY` slot + accessor. PR-A.1: `EventProvider.eventPayloadCodecRegistry()` (default + Community override), `CommunityEventsSubsystem` binds the slot at scope init, and `CommunityEventPayloadEncodeFailedEvent` JFR (secret-safe) + emission test. Strictly additive — `EventBus`/`EventEngine`/`EventPayload` unchanged. Sequenced with the sibling Events `topic` item. **Remaining lockstep:** the `exeris-tooling` `KernelEventGenerator` `*EventPublisher` rewrite (PR-B) + the codec-resolution-failure JFR (emitted by the publisher).

See also: [Events Subsystem](./subsystems/events.md); `docs/adr/ADR-046-event-payload-codec-spi.md` (Accepted); ADR-036 (the request-decode quadrant this mirrors, incl. site-B resolution); the sibling Events `topic` entry above.

---

### Events: Log-Ordering & Optimistic-Concurrency Boundary Not Owned by the Events SPI (sourcing/streaming fundament)

**Gap:** The "one log, four views" shape — *streaming* = log read forward as transport; *sourcing* = log as source of truth, state = fold over replay; *KV* = log compacted to last-value-per-key; *distributed* = the same log replicated across nodes — requires a single, explicit consistency boundary on the **Events** surface that all four derivations honour. Today that boundary is **not on the Events SPI**. Code audit (2026-06-22) found:
- The optimistic-concurrency CAS lives entirely on the **Persistence** side: `FlowSnapshot.schemaVersion` (`exeris-kernel-spi/.../spi/flow/model/FlowSnapshot.java:71`) enforced by `JdbcFlowSnapshotStore` `SQL_UPDATE_OCC` (`exeris-kernel-community/.../flow/JdbcFlowSnapshotStore.java:107`). `EventStreamAppender.append(...)` (`exeris-kernel-spi/.../spi/events/EventStreamAppender.java:62`) is **fire-and-forget** — no expected-version / sequence parameter — and `EventStore.append(OutboxEvent)` is likewise versionless. There is no append-with-expected-version contract anywhere on the Events surface.
- The in-memory `EventBus` provides **no ordering guarantee**: `InMemoryEventBus.publish()` (`.../core/events/InMemoryEventBus.java:136`) starts one virtual thread per handler — concurrent fan-out, fire-and-forget — so there is no per-key / per-aggregate / FIFO delivery order by construction, and `AbstractEventBusTck` asserts none.
- `EventStreamReader` / `EventStreamAppender` / `EventStream` remain **skeletons** (SPI interfaces + unbound `ScopedValue` slots in `KernelProviders`, zero main-source implementors; `KafkaEventEngine` javadoc states replay is "deferred"). There is no working replay path, so sourcing's "state = fold over replay" and KV's "rebuild from compacted replay" both have **no substrate** today.

Sourcing (per-aggregate strict ordering + optimistic-concurrency append + infinite retention) and streaming (fan-out throughput + consumer offset + time/size retention) want *different* guarantees from the *same* log. The kernel has not decided **where that guarantee lives or proven it on both bindings** — this is the load-bearing "completion" that gates KV and distributed: both must respect a contract that does not yet exist on the Events SPI.

**Owner:** Events subsystem (SPI seam) + Persistence (current CAS owner).

**Resolution:** Decide and record where per-stream ordering + optimistic-concurrency append live (Events SPI vs Persistence). Make it explicit in the contract: give `EventStreamAppender.append(...)` an expected-sequence / expected-version parameter (or a documented "no-ordering" stance for the in-memory binding), define per-`StreamId` ordering semantics, and **bind `AbstractEventStreamReaderTck` / `AbstractEventStreamAppenderTck`** (currently unbound — "blocked on durability driver") against at least the Community JDBC binding and the Kafka binding so the guarantee is proven on both. Add a per-key ordering assertion to `AbstractEventBusTck`, or document the in-memory bus as explicitly unordered. This is the SPI that KV (compacted projection) and distributed (replicated log) must respect — settle it first.

**Merge Gate:** Ordering/concurrency boundary recorded in `docs/subsystems/events.md`; `EventStreamAppender` contract states its sequencing semantics; `AbstractEventStreamReaderTck` / `AppenderTck` bound and green on ≥2 bindings; `AbstractEventBusTck` either asserts the documented ordering or documents its absence; additive only (no breaking-change framing per pre-1.0 / TRL-3 stance); The Wall preserved (no broker/JDBC types leak into the Events SPI).

**Status (v0.10):** **DECISION LANDED (ADR-049, Accepted 2026-07-01).** The ownership boundary is settled: per-`StreamId` total ordering + optimistic-concurrency **append-with-expected-version** are owned by the Events SPI durable-log surface (`EventStreamAppender`); the transient `EventBus` stays **unordered by design**; `FlowSnapshot.schemaVersion` CAS stays Persistence-owned (ADR-013) as a distinct mechanism. This decision-only slice ships ADR-049 + the `events.md` boundary record + the `EventStreamAppender` Javadoc; it also corrected a stale doc note that attributed event OCC to a non-existent `PersistenceEngine.append(streamId, expectedVersion)`. **SPI surface landed (implementation slice, v0.10):** the `EventStreamAppender` signature change (`AppendResult append(StreamId, long expectedVersion, EventDescriptor, EventPayload)` + `ANY_VERSION`), `EX-EVENT-6008` + `EventStreamAppendConflictException`, the `EventStreamReader` ordering contract, and the updated abstract TCKs (`AbstractEventStreamAppenderTck` ordering + OCC; `AbstractEventBusTck` no-ordering note). **Merge gate ≥2 durable bindings — CLOSED.** Community **Postgres event-log** binding — `JdbcEventStreamAppender` / `JdbcEventStreamReader` over `exeris_event_log` (`V0.10.0`), bound by `CommunityEventsSubsystem`. Community **Kafka event-log** binding — `KafkaEventStreamAppender` / `KafkaEventStreamReader` over a `streamId`-keyed log topic, **log-authoritative** (1-based `committedSequence` stamped in the frame; in-memory head + log-tail recovery; no compacted-head topic, no transactions). Both extend `AbstractEventStreamAppenderTck` / `AbstractEventStreamReaderTck` on Testcontainers (`CommunityJdbcEventStream{Appender,Reader}TckIT`, `CommunityKafkaEventStream{Appender,Reader}TckIT`) and prove the append→replay ordering round-trip. **ADR-049 fundament complete.** Kafka OCC is single-writer-per-stream best-effort (Kafka has no cross-instance CAS — documented Community limit; a scale/durability upgrade is deferred).

See also: [Events Subsystem](./subsystems/events.md); v0.7 EVENT-203 (skeleton delivery); ADR-013 (FlowSnapshot OCC); v0.12 §"Runtime: KV-as-Projection".

---

### Multi-Tenancy: Shared-World / `Universe` Scope Tier — RFC Track

**Gap:** The kernel models isolation through a single tenant-scoping primitive (`StorageContext.isolationKey`, per ADR-012). There is no scope tier above (or beside) the tenant for a *shared* world that multiple tenants observe and mutate together — e.g. a shared game universe, a common reference dataset, or a cross-tenant collaboration space. Today applications needing this force `isolationKey` to do double duty (one key meaning both "tenant" and "shared world"), which collapses the two concerns and either over-isolates (no sharing possible) or under-isolates (the tenant boundary leaks). Surfaced during downstream dogfooding (a multi-service build, 2026-06; finding K3, High).

**Owner:** Security / Persistence subsystem (isolation model) + SDK/Tooling (scope expression at design time).

**Status (v0.10): ✅ RFC ACCEPTED (2026-07-02).** `docs/rfc/RFC-2026-07-02-shared-scope-isolation-tier.md` (kernel repo, per the owning-repo-holds-the-SPI-RFC convention — *not* `exeris-docs/`; that repo takes only the eventual ADR-012-amendment row). The load-bearing hinge is **ruled orthogonal**: the shared tier is a row-visibility dimension that composes with the physical `IsolationStrategy`, not a fourth mutually-exclusive strategy. Kernel-neutral name **shared scope** (`sharedScopeKey` / `SHARED_WORLD`); "Universe" stays the SDK/game-facing name. Write model: **read-widen + owner-scoped write**. Fail-closed inheritance from ADR-012 §4a unchanged. Decision-only gate closed (no SPI commit); the SPI carrier + RLS mode land in a later milestone as an ADR-012 amendment.

**Resolution:** ~~Open an RFC in `exeris-docs/`~~ — RFC authored in `exeris-kernel/docs/rfc/` and ACCEPTED (see Status above; the `exeris-docs/` placement note was superseded by the owning-repo convention). Retained for scope reference — RFC not ADR because this is a multi-option model change touching the load-bearing ADR-012 isolation contract, with no committed decision. Scope enumerates: whether the shared-world tier is a new orthogonal dimension on `StorageContext` (e.g. `universeKey` independent of `isolationKey`) vs a reserved sentinel value of `isolationKey` vs a composite scope carrier; read/write semantics for shared vs tenant-private state; interaction with the `StorageContextBridge` derivation path and persistence isolation queries; how the security model authorizes cross-tenant access to shared scope (whether `CitadelGuard` / `PrincipalContext` need a shared-scope grant); blast-radius / fail-closed defaults so a misconfigured shared tier never silently widens tenant visibility; SDK/Tooling expression (how a domain author declares an entity shared-world vs tenant-scoped); and TCK strategy. **The load-bearing hinge this RFC owns** is whether the chosen carrier makes `universe` *mutually exclusive* with `tenant` (a flat three-way tier) or *orthogonal* to it (an entity could be both tenant-scoped and universe-keyed) — this is an isolation-model property, and it is the exact input the SDK's design-time surface is blocked on (see the coordination note below). RFC accepted → **either** amend ADR-012 (if scope stays bounded to the isolation model — reuses ADR-012's number, no reservation) **or** reserve a new ADR number in `~/exeris-systems/exeris-docs/adr-index.md` for a companion isolation-extension ADR (if the shared-world tier grows its own surface) → SPI/model change lands in a later milestone. Expected path: ADR-012 amendment.

**Coordination (SDK design-time half — two coordinated RFCs, not one):** the SDK owns the *scope-expression* half — `exeris-sdk/docs/rfc/RFC-2026-06-24-universe-data-scope-expression.md` (DRAFT) recommends an AST-owned `DataScope { GLOBAL, TENANT, UNIVERSE }` discriminator replacing the `tenantScoped` boolean's intent, shipped **reserved** (streaming-style honesty note, no enforcement claimed) and built only once this kernel RFC selects a carrier and the RLS mode lands. It is explicitly *downstream* of this entry (one-way dependency, the ADR-037/038 cross-repo coordinated-pair pattern — both registered in `exeris-docs/adr-index.md`, not this repo's `docs/adr/`), and its central open question (flat-enum vs orthogonal-facet) resolves on this RFC's mutually-exclusive-vs-orthogonal hinge above. Keep them separate: different owners, merge gates, and lifecycles (kernel = decision-only isolation model; SDK = design-only, build-on-trigger surface with a `tenantScoped` deprecation pipeline). Resulting ADRs are coordinated (kernel ADR-012 amendment + a thin SDK expression ADR with `.link.md` stubs), numbers reserved only after this RFC accepts.

**Merge Gate:** RFC accepted with one shape selected and dissenting positions recorded, including an explicit ruling on the mutually-exclusive-vs-orthogonal hinge; no kernel SPI commits in this gate (decision-only track). Any subsequent isolation-model change must preserve ADR-012 fail-closed guarantees, extend the relevant isolation TCK with a shared-vs-tenant access matrix, and remain additive on `StorageContext` (no breaking-change framing per pre-1.0 / TRL-3 stance).

See also: ADR-012 (isolation model); `exeris-sdk/docs/rfc/RFC-2026-06-24-universe-data-scope-expression.md` (SDK design-time half); ADR-037 / ADR-038 (cross-repo coordinated-pair precedent); [Security Subsystem](./subsystems/security.md).

---

### HTTP: Generated-App Boot-Path Reachability — Path-Parameter Routing + Request-Decoder Scope

**Gap:** Two distinct kernel-side gaps surface only when a generated Entity-First app is driven over a *real* kernel HTTP boot (not a handler unit test) — the exact thing a downstream generated-app HTTP boot test does, and which substring assertions on emitted `RuntimeLifecycle` text cannot see:
- **Path-parameter routing (finding T21, High).** `HttpRouter.resolve()` (`exeris-kernel-core/.../http/routing/HttpRouter.java`) matches by exact `path.equals` + opt-in prefix only — there is **no `{id}` placeholder capture**. The generated `RuntimeLifecycle` registers `GET/PUT/DELETE /x/{id}`, so `{id}` is matched *literally*: `/x/<uuid>` never equals `/x/{id}` and every by-id / update / delete route — plus every `@Action` route, which is also id-bearing (finding T1) — **404s on a real boot**; only collection routes serve. The generated handler is correct (`extractPathId` parses the trailing segment) — it just never gets called. Latent because the handler unit test invokes `handleGetById(exchange)` directly, bypassing the router. Confirmed still open on `0.10.0-SNAPSHOT` (the SSE work did not touch it; SSE routes are collection-level `{base}/stream` and sidestep it).
- **Request-decoder request-scope (write-over-HTTP, High).** The server-side request-body decoder quadrant shipped in v0.8 (ADR-036: `HttpRequestBodyDecoderRegistry` + the `HttpKernelProviders.HTTP_REQUEST_BODY_DECODER_REGISTRY` ScopedValue slot), and Community ships `CommunityJsonRequestBodyDecoder`. But the community testkit boot fixture `KernelBootstrapHttpEngineFixture` binds only `HttpKernelProviders.HTTP_SERVER_HANDLER` into request scope — **not** the decoder registry — so a `POST` with a JSON body through the testkit boot returns **500** (the decoder is never in the handler's request scope). Notably asymmetric: the *response* encoder is effective (reads serialize to JSON over the wire) and **SSE works** with the router itself bound to `HTTP_SERVER_HANDLER` (behind a forwarder no stream route resolved; see v0.12 §"HTTP: A Stream Route Behind a Wrapping Handler Is Unreachable"), but request decoding does not — so server-side validation-over-HTTP (finding T10) and action-`POST`-create cannot be exercised through the testkit boot. Whether this is a fixture gap (it does not bind the codec registries a real app boot would) or a scope-propagation issue is the open question to pin down.

**Owner:** HTTP / transport (path-parameter routing in `HttpRouter`); Community testkit + bootstrap request-scope wiring (decoder-registry binding on the `http` boot path).

**Resolution:** (1) Add `{id}` path-parameter matching to `HttpRouter` — capture the segment and expose it via the exchange's path params — so id-bearing routes resolve and the generated handlers' `extractPathId` is reachable. (The alternative — have the generator emit `prefixRoute(...)` for id-bearing routes and derive the id from the prefix tail — pushes the burden onto `exeris-tooling`; pick one and align both sides.) (2) Bind the request-body decoder registry (and confirm the encoder / response-decoder registries) into the handler's request scope on the `http` boot path — in `KernelBootstrapHttpEngineFixture` and any real-app boot wiring that mirrors it — so write-over-HTTP resolves a decoder instead of 500-ing. Guard both with a **real-boot** routing/codec e2e in the kernel test suite (a router driven over a socket), since the gaps are invisible to text assertions on generated source.

**Merge Gate:** a real-boot e2e drives a router over a socket and asserts a by-id `GET`/`PUT`/`DELETE` *resolves* (not 404) and a `POST` with a JSON body *decodes* (not 500) — with the decoder gap's root cause pinned (fixture missing the codec-registry binding vs a scope-propagation defect) and the fix applied at the correct layer; the `HttpRouter` test gains a path-parameter case; existing exact/prefix routing and SSE stream-route resolution unregressed.

**Status (v0.10):** **DELIVERED.** (1) `HttpRouter` gained `{name}` path-template routing (resolution precedence exact → template → prefix), capturing each placeholder into the new SPI default `HttpExchange.pathParams()` via a Core-side `PathParamHttpExchange` decorator (no concrete-exchange coupling); `HttpRouterRegisteredEvent` now also counts template routes. (2) Root cause of the `POST` 500 was pinned as a **scope-propagation defect, not a fixture gap**: `CommunityHttpSubsystem.providerBindings()` does bind `HTTP_REQUEST_BODY_DECODER_REGISTRY` into the kernel carrier scope (since v0.8 #160), but the native transport (`NativeTcpReactor`) runs the per-request handler on a bare reactor thread that does not inherit the carrier `ScopedValue` scope — so the slot is unbound at handler time (the same reason the encoder/security/persistence are captured at engine-construction time and threaded as fields, and `REQUEST_SESSION` is rebound per request). Fix applied at the Community dispatch seam (`CommunityHttpRequestDispatcher.handleWithinRequestSession`): the registry is captured at processor construction (inside the carrier scope) and rebound per request alongside `REQUEST_SESSION`. Guarded by `GeneratedAppBootPathReachabilityIntegrationTest` (real boot over a socket) plus 12 new `HttpRouter` path-parameter cases and an `AbstractHttpExchangeTck` default-`pathParams()` assertion. The testkit fixture (`KernelBootstrapHttpEngineFixture`) is unchanged — confirming the gap was scope propagation, not a missing fixture binding.

**Status (v0.12): re-measured, and the fixture is complete.** A later claim held that the fixture binds
`HTTP_SERVER_HANDLER` only, so `MEMORY_ALLOCATOR` is unbound at request time and every write over HTTP
answers `400`. The attribution to the fixture does not reproduce; the unbound allocator was real on
0.11.0 and is fixed in 0.12. Driven through the fixture over a socket, `POST`, `PUT`, `PATCH` and
`DELETE` each answer `200`, the body arrives whole, and both `KernelProviders.MEMORY_ALLOCATOR` and
`HttpKernelProviders.HTTP_REQUEST_BODY_DECODER_REGISTRY` report bound *inside the handler*. The v0.10
fix above rebinds the decoder registry per request; `MEMORY_ALLOCATOR` joined that per-request rebind
in 0.12, in `CommunityHttpRequestDispatcher`, which at 0.11.0 did not bind it at all. The remaining
gap was that nothing asserted it: the fixture's only integration test covered `start()`, `close()`
and the pre-start guards, so no test in the repository had ever sent a body through it.
`KernelBootstrapHttpEngineFixtureIntegrationTest` now parameterises the four write methods and pins
all four facts; mutation-checked by removing the dispatcher's per-request rebind, which reddens
every case.

**1.0 disposition:** **1.0-RECOMMENDED** — both are small, concrete kernel fixes that block the Entity-First "a generated app runs over a real boot" demonstration end-to-end (by-id CRUD + `@Action`s + writes). Path-parameter routing especially is load-bearing for the entire generated CRUD table. Targetable in v0.10 alongside the SSE boot-path work. Stream routes are not covered by this entry: they are v0.12 §"HTTP: A Stream Route Behind a Wrapping Handler Is Unreachable".

**Related (cross-repo / informational; neither is tracked by this entry):**
- **Generated SSE stream routes unreachable on a real boot (finding T23).** The root cause is in the kernel. The Community stream dispatcher (`CommunityHttpStreamDispatcher#resolveStreamHandler`) resolved a stream route only when the handler bound to `HTTP_SERVER_HANDLER` was an `HttpRouter` instance, and a generated application cannot bind one: its router is built inside the boot callback, after the HTTP subsystem has read the slot, so it binds a forwarder over the router. Every generated stream route was therefore served respond-once on a real boot — a `GET {base}/stream` by the by-id route, a per-action stream `POST` with `404` — and no generator-side change could reach it: setting the router instance into the forwarder's slot changes what the forwarder calls, not what the kernel sees. Fixed kernel-side in v0.12; a generated application streams once a tooling release built on kernel 0.12 binds a forwarder that implements the new contract and hands its event-stream handlers the event bus through their constructors. See v0.12 §"HTTP: A Stream Route Behind a Wrapping Handler Is Unreachable".
- **`--enable-preview` at runtime to boot the kernel (K-boot).** kernel-core bootstrap classes are preview-compiled (`SubsystemOrchestrator` class-file minor `0xFFFF`) while the persistence classes are not (`TransactionOrchestrator` minor `0`); embedding the persistence stack needs only JDK 26, but *booting* the kernel needs `--enable-preview`. Resolved by the Platform-Baseline preview-clean work (see below) for the default artifact; until then, generated-app run scripts / poms must set the flag, and this is a documentation point for downstream boot consumers.

All three were surfaced during downstream dogfooding (a closed-source downstream consumer multi-service build, re-verified against `origin/development/0.10.0` on 2026-06-24).

See also: ADR-036 (request-body decoder SPI quadrant); ADR-043 (SSE streaming); "Platform Baseline for 1.0 GA" (K-boot / `--enable-preview`); [HTTP Subsystem](./subsystems/http.md).

---

## Known Gaps / Future Work planned for v0.11

### Transport: PAQS Execution-Seam Port (M1) + Locality Re-Test Disposition

**Gap:** The `StreamExecutionBackend` seam — the PAQS injection point at which an admitted stream's root task is started — existed only on the parked `research/loom-continuation-locality` branch (v0.6). `PaqsScheduler` on the default line still spawned the root VT inline, so the seam (a **refactor-neutral M1 extraction, proven neutral at M2**) lived one `git branch -D` away from loss. Two forward consumers depend on this injection point: (1) the Enterprise/custom-scheduler **locality re-test**, and (2) the post-1.0 **DST `SimulationScheduler`** (see "Road to 1.0" §DST). Leaving M1 stranded meant "the architecturally risky part is done" was true only on paper.

**Owner:** Transport subsystem.

**Resolution:** Port M1 onto `development/0.11.0` as the milestone's **first move** — `StreamExecutionBackend` (Core-internal `core.transport.scheduler`, **not** SPI; no driver/native detail crosses The Wall) + an additive 6-arg `PaqsScheduler` constructor whose default backend is the exact prior inline `Thread.ofVirtual().name().start()` (behaviourally identical: no admission, load-shed, or JFR change). The `LocalityAwareExecutionBackend` impl, the reflective VT custom-scheduler dependency, io_uring, and the A/B benchmark harness (`CoreContinuationLocalityBaseline`) do **not** come — they are the *subsequent* research track, not a v0.11 default-reactor deliverable, and the benchmark belongs in `exeris-benchmarks`. Records the locality NO_GO as **config-scoped** (Community-only, stock scheduler with the custom-scheduler override reflectively absent, no `pullerMode=3`; Enterprise io_uring M4/M5 never ran) so the seam's continued existence is justified by the open re-test, not the closed Community result.

**Merge Gate:** `AbstractPaqsSchedulerTck` gains an execution-backend-seam contract case (custom backend preserves `ScopedValue` bindings) bound in `CorePaqsSchedulerTckTest`; `PaqsSchedulerTest` proves default-backend behaviour is unchanged (thread-name format, task runs) — all pre-existing PAQS tests stay green (refactor-neutral); no new `StructuredTaskScope` import; companion ADR reserved via `exeris-adr-register` recording the seam intent + config-scoped-NO_GO + named re-test regime. Distinct from the Platform-Baseline `fork`/`join`/`cancel` orchestration seam (Stream H) — different injection point (transport continuation-resume vs subsystem orchestration); do not conflate.

---

**Status (v0.12): DELIVERED.** All three clauses of the Merge Gate are met.
`StreamExecutionBackend` is in `core.transport.scheduler`, `PaqsScheduler` uses it, and
`AbstractPaqsSchedulerTck$ExecutionBackendSeamContract` carries the required case — a custom backend
preserves `ScopedValue` bindings — bound by `CorePaqsSchedulerTckTest`, not `@Disabled`, and measured
running green (`tests=1 skipped=0 failures=0`) in a full reactor build on 2026-09-03.
[ADR-051](adr/ADR-051-paqs-execution-seam.md) has recorded the same thing since its Accepted flip.

**How the first version of this disposition got it wrong, since the mechanism generalises.** It
searched `exeris-kernel-tck` for the class, found six unrelated transport suites, and concluded the
class did not exist. The seam is **Core-internal and not SPI** — ADR-051's own compliance note says
so — so its contract lives in Core's test sources, which is the right home and the one place the
search did not look. Searching where a TCK belongs *by convention* rather than where the owning ADR
says it lives answers a narrower question than the one being asked; that is the same instrument
failure this section records against the accept-fault entry, committed while writing the correction
for it.

**One genuine finding survives, and it is a different thing.**
`LocalityAwareExecutionBackendStrictContractTest` is 85 lines of which **zero are live** — the file is
commented out end to end, so `LocalityAwareExecutionBackend` has no executable coverage from any test
in the tree. That is the optional locality re-test, not the M1 merge gate, and it is carried as a
coverage obligation rather than as a re-opening of the locality question, which the research closed
NO_GO.

---

### Storage: `BlobStorageProvider` SPI (ADR-056)

**Gap:** File and media handling has no kernel SPI seam. Application generators that need to emit upload widgets, signed-URL flows, or download streams cannot rely on a kernel-side adapter — every host application hand-wires its own S3 / MinIO / GCS / local-FS code, with no zero-copy story and no isolation-key scoping. Blob I/O is a runtime hot path (large-payload streaming, native sendfile candidate) with ≥2 plausible drivers, qualifying as kernel SPI territory under the Wall test.

**Owner:** Storage / Runtime subsystem.

**Resolution:** Define `BlobStorageProvider`, `BlobRef`, `BlobUploadHandle`, `BlobDownloadHandle` in `eu.exeris.kernel.spi.storage.blob`. Streaming I/O backed by `LoanedBuffer` / `MemorySegment` (no `byte[]` round-trip on the hot path). Community drivers: local filesystem + a minimal S3-compatible HTTP driver reusing `HttpClientEngine`. Enterprise driver track (out-of-repo): zero-copy `io_uring sendfile` for local FS, native multipart upload for S3 (parallel uploads via `StructuredTaskScope`). `AbstractBlobStorageTck` covers: upload round-trip, download streaming, content-range read, signed-URL generation contract, isolation-key scoping (`StorageContext.isolationKey` honored for tenant-segregated buckets per ADR-012).

**Merge Gate:** SPI green on TCK with at least two bindings (local FS + S3-compatible HTTP); zero-leak assertion on `LoanedBuffer` lifecycle through upload + download paths; `StorageContext` isolation honored per ADR-012; ArchTest forbids `java.io.File` / `java.nio.file.Files` imports inside the SPI package (consistent with existing scoped bans in runtime hot paths).

**Status (v0.11): DELIVERED.** SPI + `AbstractBlobStorageTck` + filesystem driver (ADR-056), then the
S3-compatible driver against MinIO — the merge gate's two-binding requirement is closed. The S3 binding's
scope is recorded as an ADR-056 §10 amendment rather than left to folklore: header signing over
`host` / `x-amz-content-sha256` / `x-amz-date` plus query-signed presigned URLs, no multipart, no chunked
payload signing; an `https://` endpoint is **rejected at construction** because the Community HTTP client
engine takes no TLS from an endpoint scheme; and the single-object ceiling is a named knob (`s3.maxObjectBytes`, default
8 MiB) rather than an implicit one, refused loudly through `EX-BLOB-8005` before any allocation.

Two things this slice deliberately did **not** close, both tracked below: bootstrap wiring for the
subsystem (so two same-priority providers still need a configured selection rather than a discovery
order), and the client engine's fixed per-response buffer.

See also: `docs/adr/ADR-056-blob-storage-provider-spi.md` (Accepted 2026-07-30) — rules package placement, the `LoanedBuffer` ownership rule across both transfer directions, tenant-relative `BlobRef` addressing, the absent-`isolationKey` deny, and the signed-URL capability contract. One deviation from the Resolution text above is recorded there: the operational type is **`BlobStore`**, with `BlobStorageProvider` kept as the ServiceLoader discovery handle, matching the `*Provider` + `createEngine` convention every sibling package already follows.

---

### Runtime: `JobScheduler` SPI (ADR-057)

**Gap:** Background-job execution (cron triggers, queued retries, scheduled emissions) has no kernel SPI. Applications wanting "run this every 5 minutes" or "schedule this to fire in 24h" hand-roll a scheduler or pull in Quartz, losing `PrincipalContext` / `StorageContext` propagation and missing JFR observability. Job dispatch is a runtime concern that composes with the existing event publisher and Flow engine, and has plausible alternative drivers (in-process Loom-based scheduler vs DB-backed durable queue vs external orchestrator hook).

**Owner:** Runtime / Scheduling subsystem.

**Resolution:** Define `JobScheduler`, `JobDescriptor`, `JobHandle`, `JobTrigger` (cron / interval / one-shot / event-driven) in `eu.exeris.kernel.spi.scheduling`. Context propagation: `PrincipalContext` and `StorageContext` captured at submission time, restored via `ScopedValue` on dispatch (mirrors the Flow engine context-capture pattern). Community driver: in-process Loom scheduler using `StructuredTaskScope` plus `ScheduledExecutorService` (one of the few approved scoped-ban exceptions, justified because the scheduling primitive itself is the boundary — orchestrated job code remains on Loom). Enterprise driver track (out-of-repo): DB-backed durable queue with at-least-once semantics + leader election. `AbstractJobSchedulerTck` covers: cron trigger fires on schedule, interval trigger respects delay, context propagation across job boundary, cancel via `JobHandle`, leader-election semantics for durable backend.

**Merge Gate:** SPI green on TCK with Community in-process driver bound; context propagation TCK verifies `PrincipalContext` + `StorageContext` round-trip across submit → dispatch; ArchTest confirms no `ThreadLocal` use for context propagation (`ScopedValue` only); JFR `JobDispatchEvent` / `JobCompletionEvent` / `JobFailureEvent` carried for observability; companion ADR documents the `ScheduledExecutorService` scoped-ban exception with explicit scope.

See also: `docs/adr/ADR-057-job-scheduler-spi.md` (Accepted 2026-07-30). It deviates from the Resolution text above on both concurrency primitives, and the second deviation also retires the Merge-Gate clause immediately above. (a) **Dispatch is virtual threads + explicit `ScopedValue` rebind, not `StructuredTaskScope`** — a new subsystem on STS would have been a fifth preview-taint site on the default line, against the "Platform Baseline for 1.0 GA" mandate below. **The other four are gone as of v0.11 / ADR-066** — `OutboxOrchestrator` and `CommunityEventLoop` on `StructuredScope`, `InMemoryEventBus.publishAndAwait` and `SubsystemOrchestrator` phase start now in-thread — so this ruling reads today as the one that kept the count from ever reaching five, and the scheduler needs no follow-up. (b) **There is no `ScheduledExecutorService` and therefore no scoped-ban exception to document** — this entry asks for an injectable time source in the same breath, and `ScheduledThreadPoolExecutor` times off `System.nanoTime()` internally with no seam to displace, so the deterministic trigger TCK this gate requires is unreachable through it; the driver owns its timing loop instead. (c) A third, smaller departure: **`JobTrigger` carries three kinds, not four** — the event-driven kind listed in the Resolution text above is excluded on coupling direction (an event handler calling `submit` already expresses it, whereas a trigger kind would put an `spi.events` dependency inside the scheduling contract).

**Status (v0.11): DELIVERED.** SPI + Community driver + `AbstractJobSchedulerTck` (20 cases across 4 groups — this line read 18 until the v0.12 cut re-counted it); contract doc at `docs/subsystems/scheduling.md`. **The bootstrap wiring this entry called "the remaining slice" has since landed and the line was left stale** — corrected 2026-08-08 during the pre-cut audit. `CommunitySchedulingSubsystem` carries the full lifecycle (`initialize` / `start` / `stop` / `providerBindings`), resolves `scheduling.schedulerName` through `ConfigProvider` with `JobSchedulerConfig.DEFAULT_NAME` as the fallback, binds both `KernelProviders.JOB_SCHEDULER_PROVIDER` and `KernelProviders.JOB_SCHEDULER`, and is discovered at boot through `CommunitySubsystemProvider` — the single `SubsystemProvider` service entry, where it sits alongside the other nine subsystems.

Two findings from the implementation, both recorded rather than papered over:

1. **The ArchTest clause of this Merge Gate could not be met where it was written.** `ExerisArchitectureTest` runs in `exeris-kernel-tck`, whose only production dependency is the SPI — so no Core or Community class is ever on its analysis classpath, and a rule there naming a Community package can never fire. The driver-side guards (no `StructuredTaskScope`, no `ThreadLocal`, no `ScheduledExecutorService`) therefore live in `CommunitySchedulingArchitectureTest`, in the module that can see them, and assert a non-empty analysis set before asserting anything else. **This generalises beyond scheduling:** every `eu.exeris.kernel..`-scoped rule in `ExerisArchitectureTest` — including `noThreadLocal`, `noExecutorsAnywhere`, `noCompletableFuture`, `noUnsafe` — currently covers only SPI and TCK classes, which is narrower than both the rule text and `.agents/policies/scoped-bans.md` imply. Closing that gap repo-wide is its own slice: it needs ArchUnit wired into Core and Community and will surface pre-existing violations. **RESOLVED 2026-08-18 (v0.12 S9), and it surfaced nothing.** `KernelTierBanArchitectureTest` in `exeris-kernel-community` carries the four bans across SPI, Core and Community, with the same non-empty-analysis assertion its sibling uses; the `ExerisArchitectureTest` rules are renamed `*InSpi` so no rule text claims a reach its module cannot have. Core and Community turned out to carry no banned dependency — the prediction of "pre-existing violations" was wrong, and the only near-match is `CommunityHttpRetryPolicy`'s `ThreadLocalRandom`, a distinct type. **Residue, stated rather than left implicit:** `exeris-kernel-community-kafka` and `exeris-kernel-diagnostics-cli` are leaf modules nothing depends on, so no suite in the reactor sees them either. Covering them needs a suite per leaf or a shared rules holder on a classpath all of them have; not scheduled.
2. **`noExecutorsAnywhere`'s stated reason is stale — RESOLVED 2026-08-08.** It read "All concurrency must use `StructuredTaskScope` (JEP 525)", which contradicted the Platform Baseline directly above it. Both that rule and `noCompletableFuture` — which carried the same defect and was not part of the original finding — now state the actual invariant: concurrency must run inside a structured scope that owns the task's lifetime, which is `StructuredScope` on the default line and `StructuredTaskScope` on the `preview` branch. What the rules ban is the unstructured escape hatch, not either sanctioned mechanism. Rule predicates unchanged, so the guard's coverage is exactly what it was. Finding 1 above is **still open** and is the substantive half: correcting a rule's stated reason does not widen the classpath it can see.

---

### Runtime: Cross-Node Coordination (Leader Election / Distributed Lock) — RFC Track

**Gap:** The "5 instances = the same app" deployment shape is standard scale-out, and the kernel already provides most of the substrate: stateless per-request handling (`ScopedValue` context, Flow/HTTP per request — any instance serves any request), shared durable state via Postgres (ADR-013 + ADR-022), and cross-node fan-out via the Kafka Events driver. What has **no** first-class kernel seam is cross-node *coordination*: distributed lock, leader election, and singleton execution ("only one instance runs this cron / drain / migration"). Today this can be hand-rolled over Kafka consumer groups or Postgres advisory locks, but with no SPI every application reinvents it and the correctness burden (fencing tokens, lease expiry, split-brain) lands on application code. **Corrected 2026-08-07 by [`RFC-2026-08-07`](rfc/RFC-2026-08-07-cross-node-coordination-seam.md): this paragraph had the dependency backwards.** It previously read that the `JobScheduler` SPI "already anticipates a subset — its durable backend carries leader-election semantics for singleton job dispatch". There is no durable backend and no singleton dispatch: [`scheduling.md`](subsystems/scheduling.md) lists durable job stores, leader election and distributed coordination under what is excluded **by contract, not merely unimplemented**, and `JobSchedulerProvider` states that a distributed binding "would select a leader through the coordination seam rather than inventing a parallel mechanism". The scheduler is a *future consumer* of this seam, not a partial implementation of it. Surfaced during downstream dogfooding (a multi-node framing, 2026-06).

**Owner:** Runtime / Coordination subsystem.

**Resolution:** Open an RFC in this repo's `docs/rfc/` — the owning repo holds the RFC for an SPI it will own (#230); `exeris-docs/` hosts only ecosystem-wide and business-shaped RFCs (`RFC-YYYY-MM-DD Cross-Node Coordination Seam.md`, per `exeris-docs/templates/RFC-TEMPLATE.md` — RFC not ADR because the option space is open and no decision is committed). **Design constraint, load-bearing — and REFUTED on its own premise, 2026-08-07.** The constraint as written was "keep this a thin seam over substrate the kernel already owns (Kafka consumer groups, Postgres advisory locks)". The kernel owns neither in usable form. **Postgres advisory locks:** zero occurrences in tracked source or migrations, and structurally inexpressible — a session-scoped lock needs a pinned connection, but `PersistenceEngine` exposes only pooled `openConnection()` (`openPhysical()` is Community-internal), so outside a request scope `tryLock` and `release` land on different sessions; `close()` performs no `DISCARD ALL`, so a leaked lock rides the recycled connection into the next checkout — the same pooled-session hazard `RlsConnectionInterceptor` already calls a fail-open bug — and Hikari's `maxLifetime` drops it on a timer with no error path. The transaction-scoped variant cannot outlive a transaction, so it can express a critical section but never `tryLock(key, lease)` + `renew`. **Kafka consumer groups:** the group exists, but the observation surface does not — zero `ConsumerRebalanceListener`, zero `ConsumerGroupMetadata.generationId()` (Kafka's own free fencing token) anywhere in the repo — and the single required `events.kafka.group-id` is used raw, so a coordination driver reusing it would entangle leadership with event delivery. The "not a cluster subsystem" half of the constraint stands and is unaffected: no membership protocol, no gossip, no embedded consensus. What changes is the cost estimate — the seam is **new substrate** (a lease table), not a thin wrapper. Scope enumerated: the minimal contract (`tryLock(key, lease)` / `renew` / `release` with a fencing token, and a `leadership(group)` observer); the backend strategy; lease-expiry / fencing-token semantics so a paused leader cannot act after losing leadership; the relationship to `JobScheduler` leader election; failure-mode classification on an unreachable backend; and TCK strategy including an adversarial split-brain probe. **Three of those six were stated here in terms the RFC refuted, and are corrected rather than left standing.** *Backend strategy:* this line originally named two drivers — Postgres advisory-lock for the no-Kafka deployment, Kafka-consumer-group for the eventing one — which are exactly the two options the RFC rejects, for the reasons given above; the selected strategy is a single Postgres lease-table driver, usable in both deployments because Postgres is already required. *JobScheduler:* this line originally read that coordination becomes "the shared primitive the scheduler's durable backend consumes"; there is no durable backend, and the dependency runs the other way — see the corrected paragraph above. *Split-brain probe:* the RFC found it unbuildable with today's test infrastructure (no partition tooling, no way to pause a holder past lease expiry), so the implementation gate below splits it into a contract-level and a container-level half rather than asking for one test that cannot exist. *Failure-mode classification* is settled by the RFC in favour of the fail-closed doctrine's existing reading — deny **and** drain, as `CommunityDegradedModeIntegrationTest` already does for Postgres loss — not "grant the lock anyway". RFC accepted → ADR number reserved when the implementing change reaches its build gate, **not** at RFC acceptance (deferring the reservation keeps the global namespace free of numbers that may never be written) → ADR → SPI/driver in a later milestone.

**Status (v0.11): RFC DELIVERED — shape selected, implementation post-1.0.** [`RFC-2026-08-07: What substrate can a cross-node coordination seam actually stand on?`](rfc/RFC-2026-08-07-cross-node-coordination-seam.md) selects a **Postgres lease table with a fencing epoch**, using the conditional-UPDATE CAS idiom `JdbcFlowSnapshotStore` already runs, and labels it new substrate rather than a thin wrapper. Dissent recorded: no-seam remains defensible now that the cost estimate is corrected.

**Merge Gate (as satisfied):** RFC accepted with one shape selected and dissenting positions recorded; no kernel SPI commits in this gate (decision-only track). **Implementation gate, restated** — the original text asked for a Postgres *advisory-lock* driver and for "`JobScheduler` singleton dispatch refactored to consume it"; the first is inexpressible (above) and the second is vacuous, since there is no singleton dispatch to refactor. It requires instead: `AbstractCoordinationTck` (lock acquire/release, lease expiry, fencing-token monotonicity, leadership handoff, and a split-brain probe **split explicitly into a contract-level half with a controllable clock and backend and a container-level half** — today's test infrastructure can express neither an asymmetric partition nor a holder paused past lease expiry); one Community driver over the lease table; at least one resource that actually **validates** the fencing token, without which the token is decorative; a module-local ArchUnit guard, since `ExerisArchitectureTest` sees only SPI and TCK; a `docs/stability-matrix.md` row plus a `stability-surfaces.conf` entry in the same commit (ADR-065 fails the build on an unclassified SPI class), entering at `preview`; and a decision on node identity, which does not exist today — `exeris.node.id` defaults to the literal `local` on every instance.

See also: v0.11 §"Runtime: `JobScheduler` SPI" (leader-election subset); ADR-013 / ADR-022 (Postgres-durable distributed state).

---

### Events: Multi-Node Delivery Boundary — Default Driver Is Single-Node (Documentation Clarity)

**Gap:** The multi-node operational contract of the Events subsystem is undocumented, and the default Community Events driver is easy to mistake for cross-node. The default driver (Postgres Outbox + JVM-heap pub/sub) is **single-node**: the in-heap event bus does not cross the node boundary. The Outbox gives durable *emission* (an event survives crash and is retried), but **cross-node delivery requires the Kafka driver** (`exeris-kernel-community-kafka`) — a multi-node deployment that fans events out to peers must run on the Kafka driver, not the default. This is a real distinction operators need stated explicitly, not a code gap. Surfaced during downstream dogfooding (a multi-node framing, 2026-06).

**Owner:** Events subsystem (documentation) / Docs.

**Resolution:** Document the delivery boundary in `docs/subsystems/events.md` and the operator-facing docs: default driver = single-node in-heap bus + durable Outbox emission; cross-node delivery = Kafka driver; the in-heap bus never crosses the node boundary. State it alongside the multi-node substrate inventory (stateless per-request via `ScopedValue`; shared durable state via Postgres per ADR-013 / ADR-022; cross-node fan-out via Kafka) so the "what do I get out of the box for 5 instances" question has a single authoritative answer. Documentation-only; no code change.

**Merge Gate:** `docs/subsystems/events.md` states the single-node-default vs Kafka-cross-node delivery boundary; the multi-node substrate inventory is recorded in one authoritative place (events.md or the operator deployment doc). No TCK / SPI change.

**Status (v0.11): DELIVERED.** `events.md` §"Delivery Boundary: Single-Node Default vs Cross-Node (Kafka)" states the boundary and hosts the substrate inventory; `support-matrix.md` and `operations/reference-deployment.md` link there instead of restating it.

One finding from writing it, recorded because it is sharper than the gap this entry described: **the durable-emission and cross-node-delivery paths are not composable today.** The Gap text above reads as though an operator picks the Kafka driver and keeps the Outbox. They do not — `KafkaEventEngine` runs no outbox orchestrator (its `EventQueue` slot is a `NoOpQueue`, and `KafkaEventBrokerPort` is a built adapter wired into no runtime path), while `CommunityEventEngine` constructs its local broker port directly with no seam to substitute. So the choice today is durable emission on one node *or* cross-node fan-out, not both. Documented as a current limit; tracked separately as §"Events: Durable Emission And Cross-Node Delivery Cannot Be Had Together" below, because the operator-visible cost (adopting Kafka silently drops the transactional outbox) is a gap in its own right, not a documentation shortfall.

---

### HTTP Client: Service Discovery & Logical Addressing for `KernelWebClient` — RFC Track

**Gap (written 2026-06; its single-host premise closed in v0.12 by ADR-074 — see Status (v0.12) below, and read that part as history; the logical-name half stays open):** `KernelWebClient` (ADR-034 — the tier-neutral Core facade in `eu.exeris.kernel.core.http.client`, superseding ADR-026's `CommunityWebClient`; on the `HttpClientEngine` SPI) targets a single, statically-configured host: the caller supplies a concrete base URL and the generated typed client emits own-app / relative-host paths only. There is no seam to resolve a *logical* service name (e.g. `billing-service`) to a concrete address at call time — no static service-map config, no DNS/SRV strategy, no registry lookup, no sidecar/mesh hook. The moment an ecosystem splits into N generated applications that must call each other, every caller hard-codes peer hostnames. This is the kernel-side half of the tooling "mesh" gap (T12, owned by `exeris-tooling`): even once the generator can import a cross-app contract, the client has nowhere to resolve the target's address. Surfaced during downstream dogfooding (a multi-service split, 2026-06; finding K4, Medium; kernel touchpoint of T12).

**Owner:** HTTP subsystem (client addressing). The cross-app contract import / generated-client side is owned by `exeris-tooling` (T12) and tracked there.

**Resolution:** Open an RFC in this repo's `docs/rfc/` — the owning repo holds the RFC for an SPI it will own (#230); `exeris-docs/` hosts only ecosystem-wide and business-shaped RFCs (`RFC-YYYY-MM-DD WebClient Service Addressing.md`, per `exeris-docs/templates/RFC-TEMPLATE.md` — RFC not ADR because the option space is wide and no decision is committed). Scope enumerates the resolution strategies and their boundary cost: (a) static logical-name → endpoint map in config (zero new runtime dependency, no liveness); (b) DNS / DNS-SRV resolution (standard, env-provided, no kernel registry); (c) a `ServiceResolver` SPI seam that `KernelWebClient` consults to turn a logical name into an endpoint (Community static/DNS driver; Enterprise/registry drivers out-of-repo); (d) delegate entirely to a service-mesh sidecar (kernel stays single-host; addressing is an ops concern). Cross-cutting questions: interaction with the existing `HttpClientRequestEnricher` (ADR-032) and the v0.9 IDP outbound-credential decision (identity must survive re-addressing); failure-mode classification (name unresolved / no healthy endpoint / resolution timeout); whether resolution is per-call or cached with TTL; and Wall integrity (no DI container, no `ThreadLocal`, resolution must not couple the client to a concrete registry type). RFC accepted → ADR number reserved when the implementing change reaches its build gate, **not** at RFC acceptance (deferring the reservation keeps the global namespace free of numbers that may never be written) → ADR → SPI/driver lands in a later milestone.

**Status (v0.11): RFC ACCEPTED — shape selected; disposition SPLIT, multi-peer addressing is 1.0 scope and the resolver seam is post-1.0.** [`RFC-2026-06-29`](rfc/RFC-2026-06-29-webclient-service-addressing.md) selects **option (c), a `ServiceResolver` SPI seam**, with (a) static map and (b) DNS-SRV as its two first-party Community drivers and (d) the mesh case reframed as a pass-through driver rather than a kernel non-feature. Its premises were re-verified at acceptance six weeks after drafting and still hold — `KernelWebClient` is still single-host and no resolver surface exists. **The disposition is split, and the split is the correction.** `HttpClientEngine`'s SPI surface never mentions a host and `HttpRequest` carries no authority, so single-host is not a contract decision — it falls out of the carrier having nowhere to put an addressee, forcing the driver to be handed one at construction (`CommunityHttpClientEngine.targetHost`, removed in v0.12). **Multi-peer addressing is therefore the shape of an existing subsystem, not a new one, and belongs in 1.0**: the narrow-core ruling holds out *new SPIs that are each a real subsystem*, and 1.0 claims to be unbreakable on `http` — a client that structurally cannot address a second peer is incomplete on `http`, and would force every generated application in the composable-unit direction to hard-code its peers. The **`ServiceResolver` seam itself stays post-1.0**, which is what the ruling actually holds out. **The split fixes *when*, not *how*.** It decides a milestone disposition — an interpretation of the narrow-core ruling — and decides nothing about the addressing shape. Whether the addressee rides on `HttpRequest`, whether the client keeps a per-host engine pool, or whether it holds a resolver plus an engine factory is the RFC's own Open Question 1, still open and still gating the pre-ADR spike; that question is **owed its own option table, costs and recorded dissent** before the spike treats it as settled, because none of the RFC's options A–E evaluates addressing-without-a-resolver. What can be said without choosing a shape: the cost is bounded, since `HttpRequest` and `HttpClientEngine` are both in the compatibility gate's `stable` bucket and the mitigations for that bucket already exist in-repo — the retained-canonical-constructor bridge `FlowSnapshot` used three times this milestone, and the refusing `default` `registerMigration` used. That is evidence the disposition is affordable, not that any shape is chosen. Dissent recorded, and narrowed by the split: option (e) do-nothing stays live for the resolver half if T12 does not materialise, since C's justification there rests on its two in-repo drivers supplying the contract pressure a single external consumer would otherwise have to. It does not apply to the 1.0 half, which has a consumer today — any application talking to more than one peer.

**Status (v0.12): multi-peer half DELIVERED by [ADR-074](adr/ADR-074-http-client-peer-addressing.md); the resolver half stays post-1.0.** ADR-074 settles the RFC's Open Question 1 with its Option 1 — the addressee rides on the request, not on a per-host engine: `HttpRequest.authority` (with `HttpRequest.withAuthority`), a configured default peer on `HttpConfig.defaultAuthority` (read from `http.client.defaultAuthority`) with the `HttpClientEngine.defaultAuthority` accessor on the SPI, and `KernelWebClient.withAuthority` on the typed surface. An unaddressed request with no default peer is refused rather than sent to the listener's address. Pinned by `AbstractHttpProviderLoopbackTck#requestAuthorityOverridesTheConfiguredDefaultPeer` — two servers, and only a client that reads the request's authority reaches the second — and by `AbstractHttpClientEngineTck$PeerAddressing` (an unaddressed request with no default, and an authority without a port, are both refused). The `ServiceResolver` seam is unchanged by this: post-1.0, RFC-gated on the tooling mesh gap T12, and no resolver type or key exists in the tree.

**Merge Gate (as satisfied):** RFC accepted with one shape selected and dissenting positions recorded; no kernel SPI commits in this gate (decision-only track). **Implementation gate, with two requirements that post-date the RFC:** `AbstractServiceResolverTck` (logical-name resolve, unresolved-name failure, endpoint-health/timeout behavior); a Community binding; identity propagation preserved across resolution (ADR-032 enricher composes after resolution, so a re-addressed request carries the right audience); The Wall preserved (no framework DI / registry type leak into SPI / Core); **plus** a `docs/stability-matrix.md` row and a `stability-surfaces.conf` entry in the same commit, since ADR-065's gate fails the build on an unclassified SPI class and `…spi.http` is `mixed` — the resolver takes its own row rather than inheriting the package tier; **and** the `HttpClientEngine` per-host-vs-per-request binding question settled by the pre-ADR spike, which the RFC names as the ADR-shape blocker rather than a detail — **satisfied by ADR-074** (per request: the authority rides on `HttpRequest`).

See also: ADR-034 (`KernelWebClient` facade, superseding ADR-026), ADR-032 (`HttpClientRequestEnricher`); v0.9 §"Security: `IdentityProvider` SPI Direction — RFC Track" (outbound-credential touchpoint).

---

### HTTP: Stream-Route Table Is Exact-Path Only — Generated Per-Action Stream Routes Unreachable

**Gap:** The router's streaming table is exact-match only: `streamRoutes` is a `Map<StreamRouteKey, HttpStreamHandler>` and `resolveStream` / `isStreamRoute` are plain map lookups (`HttpRouter#resolveStream`, `HttpRouter#isStreamRoute`); the `streamRoute(...)` Javadoc pins "exact request path". The W7 `{id}` path-template machinery (`PathTemplateRoute`) applies only to respond-once `route(...)` registrations (`HttpRouter.Builder#route`). The `exeris-tooling` generator emits `streamRoute(POST, "<base>/{id}/actions/<kebab>")` for per-action streams (ADR-044 Slice 2; `KernelApplicationGenerator#buildRunMethod` in `exeris-tooling`), so the literal `{id}` map key never matches a concrete id and every generated per-action stream 404s on a real boot — the same dead-route class as T23 (registered, never matched). Aggravating detail: `Builder.streamRoute` silently accepts `{` in a path today, so the dead registration is invisible at build time. Not yet user-visible only because the per-action driver is still a keep-alive scaffold. Surfaced during downstream dogfooding (EV1-stream, 2026-07).

**Owner:** HTTP subsystem (router); shape decision shared with `exeris-tooling` (ADR-044 EV1-stream slice).

**Status (v0.11): DELIVERED — kernel-side template matching.** The streaming table now compiles `{name}`
paths through the same `PathTemplate` the respond-once table uses, with the same exact-before-template
precedence, and captured values reach the handler through the new `HttpStreamExchange.pathParams()` (a
`PathParamStreamExchange` decorator, mirroring `PathParamHttpExchange`). One compiled template type
serves both tables, so they cannot drift into disagreeing about what `/x/{id}` means. The fail-fast half
landed with it: a malformed brace throws at `Builder.streamRoute`, so a silently-dead stream registration
is unrepresentable. This is the default direction below, chosen without waiting on the tooling ruling —
it subsumes the fail-fast property and stays correct under either tooling outcome, exactly as the
alternative anticipated.

**Resolution:** Rule the shape inside the tooling EV1-stream slice, then land the kernel side in v0.11. Default direction — kernel-side template matching: extend the streaming table with the same template semantics the unary table already has (reuse `PathTemplateRoute` compile/match for `streamRoute` paths containing `{name}`; exact stream routes take precedence over template stream routes, mirroring unary precedence; captured params exposed on the streaming path). Alternative — ADR-044 amendment (tooling repo) redesigns per-action stream paths onto exact routes, and the kernel change collapses to a Javadoc clarification plus a build-time guard. **Either way, fail-fast becomes mandatory:** a `{` in a stream path must either resolve via templates or be rejected in `Builder.streamRoute` — a silently-dead registered route must become impossible.

**Merge Gate:** Fail-fast property enforced (template resolution or `IllegalArgumentException` at registration — no third state). If template matching lands: router unit coverage for stream-template resolve + exact-over-template precedence, plus a streaming TCK (or router-level) case proving a `{id}` stream route opens an `HttpStreamExchange` for a concrete id; ADR-043 obligation 7 stays true (streaming resolves only via `resolveStream`, never through `handle`). Tooling lockstep (ADR-044 Slice 2 per-action driver impl) tracked in `exeris-tooling`, non-gating for the kernel merge.

See also: ADR-043 (streaming SPI, obligation 7); ADR-044 (`exeris-tooling` SSE emitter shape — Slice 2 ratified, impl pending); v0.10 §"HTTP: generated-app boot-path reachability" (W7 template routing, T23 cross-repo note); v0.12 §"HTTP: A Stream Route Behind a Wrapping Handler Is Unreachable" (T23's kernel root cause).

---

### Transport: Accept-Loop `RuntimeException` Is Swallowed Whole (surfaced 2026-07-31)

**Gap:** `NativeTcpCarrier`'s accept loop binds the exception and never uses it:

```java
} catch (RuntimeException exception) {
    if (connection != null) {
        connection.close();
    } else {
        closeQuietly(currentChannel);
    }
}
```

Anything thrown while setting up an accepted connection — `configureAcceptedChannel`, TLS engine construction, `buildAcceptedStream`, `registerConnection` — is discarded. No log line, no JFR event, no counter. The loop proceeds to the next accept and the client sees a dropped connection.

This is a different kind of silence from the `maxConnections` refusal recorded under §"Road to 1.0". That one hid a **policy** decision at a known limit; this hides **defects**. An allocator exhaustion, a TLS init failure, or a registry inconsistency during accept produces exactly the same externally-visible symptom as a healthy server under no load — and a *repeating* fault here is indistinguishable from an intermittent network problem, which is the failure mode that costs the most triage time.

The asymmetry is local and visible: the sibling paths in the same file close the same resources and then **rethrow**. Only the accept loop swallows.

**Owner:** Transport subsystem.

**Resolution:** Emit a JFR event carrying the exception class (class only — no message, matching `CommunityReactorDispatchFaultEvent`'s secret-safe shape) and count the failure. Do **not** change the recovery behaviour: continuing the accept loop after a per-connection setup failure is correct, and conflating "make it visible" with "make it fatal" would trade a silent drop for an availability regression.

**Merge Gate:** Driver-local JFR test that forces a setup failure on an accepted connection and asserts the event; the fault count exposed alongside the refusal count; `docs/subsystems/transport.md` records both accept-path failure modes together, since an operator sees the same symptom from either.

**Status (v0.11): implemented, merge gate 2 of 3 — superseded, see the correction below. (v0.12: 3 of 3, all clauses met.)** Added 2026-08-08 — this section carried no disposition at all while the work it describes merged in #265 on 2026-07-31, which is how it stayed invisible. The silence is gone: `NativeTcpCarrier.recordAcceptFault` emits `CommunityAcceptFaultEvent` carrying the exception's **class name only** (secret-safe, as the Resolution required — no message) plus a running fault total, and recovery is deliberately unchanged, so a per-connection setup failure still continues the loop rather than becoming fatal.

**Correction (v0.12): the JFR-test clause was met before this text was written, and stayed listed as open for a milestone.** `CommunityAcceptFaultTest` forces a setup failure through a throwing crypto provider and asserts the event — its class, its running total, its bind address, and that no payload carries the provider's secret message; `CommunityConnectionRefusalTest` drives the cap to its ceiling and asserts the refusal event plus its arrival in `TransportStats.totalRejected`. Both have existed since the v0.11.0 integration. The audit that wrote the paragraph below searched for the event *class names* in test sources; the tests reference the events by their JFR **name string**, so the search returned nothing and the nothing was read as absence. An instrument that can only find one of two spellings answers a narrower question than the one being asked.

Both clauses below were listed as open and are now met; the strikethroughs record what each said, because the reason one of them was wrong is worth keeping:
- ~~**No driver-local JFR test.**~~ *Met — see the correction above. The original wording, kept for the record: nothing forces a setup failure and asserts the event, in the Community suite or the TCK. Same gap as the refusal event under §"Road to 1.0".*
- ~~**The fault count is not exposed alongside the refusal count.**~~ **Met (v0.12, ADR-081 §5).** `TransportStats` gains `acceptFaults`, appended rather than grouped beside `totalRejected` so no positional call changes meaning, and deliberately still *excluded* from `totalRejected` because a setup fault is not declined work. The TCK asserts the separation from the side an operator reads — a ceiling refusal must leave the fault count at zero — and the Community driver test asserts the positive half after forcing a fault. **The gate is now 3 of 3.**

`docs/subsystems/transport.md` §"Accept-path failure modes" does record both together, with a per-event comparison table — that clause is met.

---

### Transport: File-Descriptor Exhaustion Stops The Listener Permanently (surfaced 2026-08-30)

**Gap:** `NativeTcpCarrier.runAcceptorLoop` catches `IOException` from `acceptPendingConnections()`, calls `handleAsyncFailure("acceptor", e)` and **returns**. `handleAsyncFailure` clears `running` and closes the server channel. So an `IOException` from `accept()` — which is how `EMFILE`/`ENFILE` surface when the process runs out of file descriptors — takes the listener down for the lifetime of the JVM. The condition is transient and recoverable: descriptors are freed as connections close, and the standard response is to retry the accept after a brief pause. The kernel instead treats it as terminal, and the only signal is the async-failure log line.

**Why it surfaced now:** [ADR-081](adr/ADR-081-accept-time-connection-cap.md) unified the connection cap at 4096, which is **above** the common `ulimit -n` of 1024. The cap is the mechanism that is supposed to refuse first, cleanly and observably; where the descriptor limit is lower, the OS wins the race and the failure mode is this one instead. The hazard is not created by the default change — at 1000 the two ceilings were already close enough to race — but the band in which the OS wins is now wider, which is why `reference-deployment.md` carries the descriptor requirement explicitly.

**Not fixed in ADR-081's change, deliberately.** Distinguishing transient accept errors (`EMFILE`, `ENFILE`, `ECONNABORTED`) from genuinely fatal ones is a behaviour change that needs its own tests — including a guard against hot-spinning on a condition that does not clear — and this stream's own rule is not to change behaviour and observability in the same commit.

**Resolution:** classify accept-loop `IOException`s. Transient causes retry after a bounded backoff and emit a JFR event carrying the cause and the retry count; anything else keeps today's fatal path. A test must drive the transient path to recovery rather than asserting the classification in isolation — the defect is that the loop *ends*, so the assertion has to be that it does not.

**Merge Gate:** an accept loop that has hit the descriptor limit resumes accepting once descriptors are available, asserted end-to-end; the retry path is bounded and emits an event; `docs/subsystems/transport.md` §"Accept-path failure modes" records the third mode as recoverable.

**1.0 disposition:** 1.0-recommended. Transport is in the 1.0 core, and a listener that dies permanently from a recoverable condition is an availability defect rather than a diagnosability one.

**Status (v0.12): DELIVERED.** `acceptorLoop` retries a failed accept with a bounded backoff
(`25ms × streak`, capped at 1s) and emits `CommunityAcceptRetry` carrying the streak and the pause;
64 consecutive failures are retried and the 65th takes the fatal path.

**One deviation from the Resolution above, and it inverts its mechanism.** That text says to
*classify* accept-loop `IOException`s and retry the transient ones. Java offers no typed signal —
`EMFILE` is a plain `IOException` — so classifying means matching on a message, and a message that
does not match on some JDK, OS or locale reinstates exactly the defect being fixed. The two mistakes
are not symmetric: retrying a fatal condition costs a bounded delay before the same outcome, while
declining to retry a transient one loses the listener for the life of the process. So everything is
retried and the **bound** does the work classification would have done.

The test drives the loop rather than asserting the classification, as the Resolution required, and
the seam is the accept pass itself — which also reports whether it accepted anything, because that
is what ends a streak. Mutation-checked: restoring the pre-0.12 fatal path reddens all four cases,
and removing the streak reset reddens exactly the one that asserts it. Worth recording that the
fatal-path case was expected to survive the first mutation and did not — it asserts the pass count,
so it discriminates on the same axis rather than only on the outcome.

**Review found a hole in the mechanism itself, and it was the shape the fix exists to survive.** The
first cut read progress from what the accept pass *returned*. A pass that accepts a connection and
then throws while probing for the next leaves by the throw, so nothing it could return reaches the
loop — and descriptors freeing one at a time is exactly that shape. Sixty-five such passes, each
having served a connection, would have tripped the ceiling the fix exists to avoid. Progress is now
read from a counter incremented at each accept, so it survives the throw; the case that pins it
reddens under a streak blind to progress and nothing else.

---

### HTTP Client: Every Response Buffer Is Sized For The Largest Possible One (surfaced 2026-08-01)

**Gap:** `CommunityHttpClientEngine.readResponse` allocates its aggregate buffer from
`resolveAggregateCapacity()`, which is derived once from `HttpConfig.maxRequestBodyBytes` and does not
vary per request. Every response — a `HEAD` with no body, a `204` from a `DELETE`, a small JSON reply —
pays the allocation sized for the largest body the engine is configured to accept.

Two separate problems sit in that one line:

1. **Waste.** An engine configured for an 8 MiB ceiling allocates 8 MiB to read a 200-byte `HEAD`
   response. Surfaced by the S3 blob driver, where the object ceiling *is* the engine ceiling, so raising
   the largest storable object also raises the cost of every `stat` — the knob does two unrelated things
   at once. Directly against No Waste Compute, on a path that runs per request.
2. **A misnamed knob.** `maxRequestBodyBytes` is a *server-side request* limit by name and Javadoc; the
   client reuses it as a *response* ceiling. A deployment tuning ingress limits silently retunes its
   outbound client, and neither name says so.

Not a correctness bug: an oversized response is refused loudly (`decodeResponse` throws
`Truncated HTTP response body: expected N bytes but received M`), which is why the blob driver can size
the engine deliberately and rely on the refusal. The cost is memory and clarity, not silence.

**Owner:** HTTP subsystem.

**Resolution:** Size the aggregate from what the response actually declares — read the status line and
headers into a small buffer, then allocate the body from `Content-Length` (bounded by the ceiling), which
is the shape the decoder already computes in `resolveExpectedTotal`. Give the client its own
`maxResponseBodyBytes` rather than borrowing the request limit, and keep the loud refusal on overrun.

**1.0 disposition:** the separate client-side knob is 1.0 (configuration surface — a limit that cannot be
set independently is a limit an operator cannot reason about); the per-response sizing is a No Waste
Compute improvement that can follow.

**Merge Gate:** a `HEAD` and a small `GET` allocate proportional to what arrived, not to the ceiling
(assert on allocator stats, not on timing); the overrun refusal still fires at the configured limit; the
S3 driver's ceiling stops being the engine's ceiling.

**Status (v0.12): superseded — see the second status below, which closes both halves.** *(As first written, and kept because the sequence is the record: "the knob is DELIVERED; the per-response sizing is not". The sizing landed later in the same milestone.)* Problem 2 of the two above
is closed — `http.maxResponseBodyBytes` is a separate key on `HttpConfig`, resolved independently of
`http.maxRequestBodyBytes`, and `CommunityHttpClientEngine.resolveAggregateCapacity` reads it. Both
default to 10 MiB, so an untuned deployment sees no change, and the pre-0.12 constructor shape keeps
delegating its single ceiling into both so a programmatic caller is not silently lowered. Recorded
under the [ADR-071](adr/ADR-071-operational-limit-configuration-path.md) amendment rather than a new
ADR, because the ruling it needed was that ADR's own: **a key can be present, typed, defaulted and
still be a configuration defect, when what it governs is not what its name says** — which is a class
no missing-key inventory can find.

**Status (v0.12): DELIVERED, both halves.** Problem 1 is closed too. The read moved into
`CommunityHttpClientResponseReader`: the buffer starts at 8 KiB and grows to what
`Content-Length` declares, so the ceiling bounds growth instead of sizing every allocation.
Measured on `MemoryStats.peakAllocatedBytes()`, one exchange on a fresh allocator, 10 MiB ceiling:

| response | before | after |
|---|---|---|
| `HEAD`, declaring a 10 MiB body | 10 493 952 | **8 192** |
| 200-byte `GET` | 10 494 152 | **8 392** |
| 100 KiB `GET` | 10 596 352 | **204 843** |
| 30 KiB, no `Content-Length` | 10 524 672 | **63 488** |

The `HEAD` is the case that names the defect: it declares 10 MiB and carries nothing, and it used to
allocate the 10 MiB anyway. The overrun refusal is unchanged, mutation-checked in both directions —
restoring the up-front allocation reddens all four sizing cases and leaves the refusal green.

Two things surfaced while measuring, both recorded rather than folded in. A ceiling near the int
range wrapped negative and the allocator refused it, so a deployment that set a large limit failed
on its first response; that one is fixed here, because clamping is free once the value is only a
bound. The other is `-1`, below.

**What is left on this path, and it is now the larger item.** After right-sizing, the dominant
allocation is the decoder's: `decodeResponse` copies the body out of the aggregate into its own
buffer, so a 100 KiB response peaks at ~200 KiB — two live copies of the same bytes. Handing the
caller a slice of the aggregate instead would remove it, at the cost of the response owning a buffer
that also holds the headers. That is an ownership decision, not a sizing one.

---

### HTTP Client: `-1` on the Response Ceiling Is the Smallest Setting, Not the Absence of One (surfaced 2026-08-31)

**Gap:** `HttpConfig.maxResponseBodyBytes` documented `-1` as unlimited and
`CommunityHttpClientEngine.resolveAggregateCapacity` resolves it to **64 KiB** — below the 10 MiB
default, and the smallest value the whole range can produce. An operator asking for no limit gets
the tightest one there is, and a response past it is refused as truncated. The docs now say what
actually happens, which is a stopgap: a key whose documented meaning is the opposite of its
behaviour was corrected by changing the documentation.

**Why it was defensible and no longer is.** The 64 KiB was a consequence of eager allocation — when
the ceiling was allocated up front for every response, `-1` could not mean `Integer.MAX_VALUE`
without allocating 2 GiB per request, so it was clamped to something survivable. The per-response
sizing above removed that constraint: nothing allocates the ceiling any more, so an unreached
ceiling costs nothing and the value could honestly be unbounded.

**Owner:** HTTP subsystem.

**Resolution:** a ruling, not a patch, which is why it is not folded into the sizing change. Making
`-1` mean `Integer.MAX_VALUE` is one line and hands an untrusted peer the ability to drive a 2 GiB
off-heap allocation by streaming without ever sending `Content-Length` — the 64 KiB is silently
protecting against that today. The alternatives are to keep a bound and refuse `-1` at validation
(saying so honestly), or to make unlimited mean unbounded and require the operator to accept what
they asked for. Either is defensible; the current state, where the documentation and the code
disagreed, was not.

**1.0 disposition:** 1.0. A configuration value that does the opposite of what it says is a
correctness problem in the operator's model, and this key is on the 1.0 surface.

**Merge Gate:** whichever semantics wins, a test asserts it against a peer that sends more than the
resolved ceiling, and the SPI javadoc, the operator guide and the validator message agree on one
sentence.

**Status (v0.12): DELIVERED — `-1` is refused.** The ruling went to the option that keeps a bound:
`validateResponseLimits` requires `(0, Integer.MAX_VALUE]`, and the refusal message says why this
key is not the request key. Unbounded was the alternative and was rejected on what the ceiling is
*for* — it bounds how much a remote peer can make this client allocate, so "no limit" asks for the
absence of the protection the key exists to provide. The asymmetry with `maxRequestBodyBytes` is
the point rather than an oversight: a server may accept unbounded requests because it controls its
own callers, a client is exposed to someone else's behaviour.

The upper bound closes the quiet half of the same defect. A ceiling past `Integer.MAX_VALUE` used
to be clamped silently, leaving an operator under a limit they never set; it is now refused with a
message naming the reason — a response is assembled into one buffer, and `allocateNetwork` takes an
`int`. The engine's unlimited branch went with it: `resolveAggregateCapacity` no longer has a case
for a value validation does not admit.

**One compatibility consequence, and it is the discriminating test.** The pre-0.12 constructor
feeds its single body limit into both ceilings, and `-1` is still legal for the server half — so
without a mapping a previously valid config would now throw. The bridge sends `-1` to the response
default instead: the server stays unlimited, the client takes 10 MiB. Mutation-checked — removing
the mapping reddens exactly that case, and reverting the validator reddens the other three.

---

### HTTP/2: The Peer's Advertised Header Limit Is Parsed And Never Read (surfaced 2026-08-27)

**Gap:** `Http2Settings` parses `SETTINGS_MAX_HEADER_LIST_SIZE` out of a peer's SETTINGS frame into
`maxHeaderListSize`, and `maxHeaderListSize()` has **zero call sites** in Core or Community main
sources. The server therefore encodes response headers to whatever size it likes regardless of what
the client said it would accept.

RFC 9113 §6.5.2 makes the setting advisory — a sender *may* exceed it and risk rejection — so this
is not a protocol violation, and it is deliberately filed as a gap rather than a defect. What it
costs is diagnosis: a client that advertises 8 KiB and then resets our stream is doing exactly what
it said it would, and from this side the rejection is unattributable. The symmetric half now works
(0.12 advertises the bound the decoder enforces), which is what makes the missing half visible.

**Owner:** HTTP / Core.

**Resolution:** Honour the parsed value on the encode path, or refuse to and say so: if a response's
field section would exceed the peer's advertised bound, fail it locally with a named error rather
than emitting a frame the peer is expected to reject. Either is defensible; silently keeping a value
nobody reads is not.

**Merge Gate:** a test where the peer advertises a small bound and an oversized response header set
produces the chosen behaviour deterministically, rather than depending on what the peer does with it.

---

**Status (v0.12): OPEN, unchanged — and now located precisely.** `Http2Settings.maxHeaderListSize`
still has no reader outside the record that carries it. The three `maxHeaderListSize()` call sites in
Core and Community all read `HttpConfig`'s own value — the bound we advertise and enforce, which is
the symmetric half this entry describes as already working. Nothing reads the peer's parsed value.
Measured 2026-09-03.

---

### Storage: Two Blob Providers, No Way To Choose Between Them (surfaced 2026-08-01)

**Gap:** `CommunityFilesystemBlobStorageProvider` and `CommunityS3BlobStorageProvider` are both
registered in `META-INF/services` at the same Community priority, and nothing in this repository loads
`BlobStorageProvider` through `ServiceLoader` yet. Today that is inert — a deployment gets the store whose
provider it constructs — but the moment a storage subsystem bootstraps the SPI, discovery order decides
which backend a tenant's objects land in. Ordering is not a contract, and the two stores are not
interchangeable: one needs credentials and a reachable endpoint, the other needs a writable directory.

The scheduling subsystem already shows the shape this needs (`SchedulingBootstrap` +
`SchedulingBootstrapSelected` JFR event), with one addition: scheduling had a single provider, so
recording the winner was enough. Storage has two at equal priority, so the choice must be *stated* by
configuration, not merely *recorded*.

**Owner:** Storage / Bootstrap.

**Resolution:** A `StorageBootstrap` in Core plus a Community subsystem binding the selected store into
`KernelProviders`, selecting by an explicit config key rather than by priority or discovery order. An
unset key with more than one provider present is a startup failure, not a default — picking silently is
the failure this entry exists to prevent. Emit the selection as a JFR event, as scheduling does.

**Merge Gate:** binding test proving the configured provider wins with both on the classpath; a test
proving an ambiguous configuration fails at startup rather than choosing; the slot is named `BLOB_*`
and not `STORAGE_*`, so it cannot be confused with ADR-012's isolation carrier; the startup failure
names the key an operator has to set, since a refusal that does not say what to write is a refusal
they cannot act on; `docs/subsystems/storage.md` loses its "provider selection is an open gap"
paragraph.

**Status (v0.12): DELIVERED**, with one correction to this entry's own wording. `StorageBootstrap`
in Core selects by `storage.blob.provider` and never ranks; `CommunityStorageSubsystem` binds the
result into `KernelProviders.BLOB_STORAGE_PROVIDER` / `BLOB_STORE`, and the choice is recorded on
`eu.exeris.kernel.storage.StorageBootstrapSelected`.

**The correction: "an unset key with more than one provider present is a startup failure" cannot be
implemented as written.** Both Community drivers are on every Community classpath, so a literal
reading fails *every existing deployment* at boot — including the ones that have never touched blob
storage — which is not the defect this entry exists to prevent. The key is therefore the **opt-in**
as well as the selector: unset means storage is off and nothing binds; set means the choice has been
stated and an id matching no driver fails at boot. Silently picking remains impossible, which was
the point. That inversion is pinned by its own test, because it is the rule a later reader following
this entry's original wording would "fix" back.

Three error codes rather than one: `EX-BLOB-8008` when the configured id resolves to nothing
(carrying the key, the value and the available ids), `EX-BLOB-8007` when the classpath holds no
driver at all, and `EX-BLOB-8009` when a key blob storage needs is unset. The last one exists
because Glass-Box tooling reads `rawArgs` positionally: 8008's final slot is the list of available
provider ids, and a free-text hint in that position would be parsed as ids.

**Review caught the half this entry is actually about.** The first cut wired the filesystem driver
end to end and left the S3 one unbootable: the subsystem passed an empty property map, and
`CommunityS3Settings` requires `s3.bucket`, `s3.accessKey` and `s3.secretKey` out of it, so naming
the S3 driver failed at boot every time. The tests did not see it because both suites used the S3 id
only in refusal cases and never bound it — selection was tested in both directions, *binding* in one.
The subsystem also declared no dependencies while the S3 driver refuses to be created without
`MEMORY_ALLOCATOR` bound; it now declares `memory`, because a subsystem declares what the drivers it
*may* select need, not what the one it happened to select does.

**One limitation is structural and worth naming.** `storage.blob.s3.*` keys are forwarded under an
enumerated list rather than swept from the prefix, because `ConfigProvider` exposes `getString(key)`
and no way to enumerate. A driver growing a property gets it read only once that list grows; the
driver's own refusal of a missing required property is what keeps that from being silent. The fix
one level up — a `BlobStorageProvider` declaring the keys it reads — is SPI surface with a TCK
obligation behind it, and belongs to whoever next opens that interface.

Mutation-checked per case: selecting by list order reddens the second-id and order-independence
cases while leaving the first-id case green; the unset-key rule, the missing-location refusal and
the property forwarding each redden exactly one case, the last being the defect review found.

The generated-application half is deliberately **not** in this gate — it is a code-generation
concern and belongs to whichever slice teaches the emitter about the key. It is stated in the
amendment below so that slice inherits a requirement rather than rediscovering it.

**Two things the Resolution above assumes and does not state** (added 2026-08-27, from the
`exeris-tooling` side of the same gap — its ROADMAP tracks this as the kernel ask that keeps `@Blob`
out of emitted output):

- **There is no `KernelProviders` slot to bind into, and the obvious name is already taken.** The
  registry carries `JOB_SCHEDULER_PROVIDER` + `JOB_SCHEDULER` for scheduling and nothing for blobs;
  `STORAGE_CONTEXT` is ADR-012's isolation-key carrier, not a store. Whatever this slice adds must
  say `BLOB_*` and not `STORAGE_*`, or every reader after it has to check which of the two a given
  `STORAGE_` name means.
- **A generated application cannot be made to boot by naming the subsystem alone.** `Application.main()`
  declares subsystems by name, and a code generator can emit a name. It cannot invent the config key
  this entry makes mandatory — and an unset key with both providers present is, correctly, a startup
  failure rather than a default. So the emitted output has to carry the name *and* the key, or refuse
  at build time and say which key the author owes. This is the asymmetry with scheduling, which a
  generator handles today precisely because `CommunitySchedulingSubsystem` has one provider and a
  fallback (`JobSchedulerConfig.DEFAULT_NAME`). Storage has two at equal priority and can have no
  fallback, so the difference is not a detail of this entry — it is the whole of it.

---

### Events: Durable Emission And Cross-Node Delivery Cannot Be Had Together (surfaced 2026-08-02)

**Gap:** The Outbox and the Kafka driver are described throughout the docs as complementary — durable
emission plus cross-node fan-out — but no deployment can run both. `KafkaEventEngine` starts no outbox
orchestrator: its `EventQueue` slot is a `NoOpQueue`, and `KafkaEventBrokerPort` exists as a built,
Wall-clean adapter that nothing wires into a runtime path. `CommunityEventEngine` constructs
`CommunityEventBusOutboxBrokerPort` inline, so its relay target is the local bus with no seam to
substitute. Provider selection then picks exactly one engine.

The consequence is not a lost event but a lost *guarantee*, and it lands on the deployment that needs
both most: a multi-node operator who adopts Kafka for fan-out silently gives up the transactional
outbox — the crash-survival property that made the event atomic with the entity that caused it. Nothing
warns them; the SPI surface is identical either way. Surfaced while writing the delivery-boundary
section that this milestone's documentation slice required.

**Owner:** Events subsystem.

**Resolution:** Make the broker port a selection, not a construction detail. The two adapters already
implement the same Core port, so the work is a seam plus config, not a new mechanism: let the engine
take its `OutboxBrokerPort` from configuration, and let the Kafka module run the orchestrator with
`KafkaEventBrokerPort` bound. The publish-path duplication needs settling in the same change — with a
Kafka broker port the outbox relay and `KafkaPublishBus` are two routes to the same topic, so one of
them has to become the only one. That the port is unwired is already on record — [ADR-050](adr/ADR-050-events-binding-agnostic-topic.md)
§Consequences notes it, and the module's `package-info` lists it as deferred — so no ADR is contradicted
here; this entry is where the operator-visible *cost* of the deferral is recorded, which neither of
those does.

**Merge Gate:** an integration test proving an event committed in a transaction reaches a *second*
kernel instance after a crash of the first — the property neither engine can demonstrate today; the
delivery-boundary section in `docs/subsystems/events.md` loses its "not composable today" paragraph.

**1.0 disposition:** post-1.0, accepted in [ADR-101](adr/ADR-101-events-spi-contract-anchor.md)
Ruling 3 (2026-10-08). At 1.0 the two paths are a documented limit, not composable, and `events.md`
"Delivery Boundary" is where that is stated. Making the `OutboxBrokerPort` a configured selection
changes no SPI signature, so it is additive after 1.0; the publish-path duplication and an
acknowledging relay send are part of that work, not of 1.0.

---

**Status (v0.12): OPEN, unchanged.** No selection seam landed. `KafkaEventEngine` still constructs a
`NoOpQueue` and starts no outbox orchestrator, and no configuration path chooses an
`OutboxBrokerPort` — so the operator-visible cost this entry exists to record is still paid by the
same deployment. Measured 2026-09-03.

---

### Testkit: No Real-Runtime Fixtures Outside HTTP — Downstream Verifies Against Its Own Stubs (surfaced 2026-08-02)

**Gap:** `exeris-kernel-community-testkit` ships four classes: three HTTP fixtures and `TestJwt`. There
is nothing for persistence, transactions, events, flow, graph, scheduling, storage, or telemetry. A
downstream host runtime binding those SPIs has no way to test against the real engine, so it writes
stubs — and a stub encodes how its author *read* the contract, not how the runtime *behaves*. Ordering,
lifecycle, and threading are exactly the properties a stub cannot get wrong loudly.

This is not speculative. The kernel's own graceful-drain defect (§"Transport: drain in-flight streams"
above, fixed in v0.11) is this class: the drain machinery existed, the SPI documented it, and every
in-repo test passed because the TCK asserted the state machine rather than the semantics. Downstream
reports the same shape repeatedly — compat datasource under load, JWT decoding when the servlet stack
is absent, provider scope inside a filter and inside flow steps, routing with a query string — each
found by a consuming application rather than by any test suite on either side.

The sharpest exposure is transactions: propagation matrix, rollback, the second connection under
`REQUIRES_NEW`, `ScopedValue` resolution inside `doBegin`. That is data-integrity behaviour currently
proven only against hand-written doubles.

**Owner:** Testkit / Community.

**Resolution:** Extend the testkit with fixtures that stand up the *real* Community providers in a
consumer's test scope, following the shape `KernelBootstrapHttpEngineFixture` already establishes —
`ServiceLoader` discovery through a real bootstrap, engine pulled from the bound `KernelProviders` slot.
Priority order by exposure: persistence/transactions first, then events + flow (which compose with it),
then the rest.

**Feasibility is established, not assumed.** `CommunityPersistenceProvider.createEngine(...)` against
`jdbc:h2:mem:…;MODE=PostgreSQL;DB_CLOSE_DELAY=-1` yields a working engine in-process with no
Testcontainers and no external schema step: the engine carries its own DDL
(`db/migration/V0.5.0__create_outbox.sql`, `V0.7.0__create_saga_state.sql`,
`V0.10.0__create_event_log.sql`) and applies it when `run.migrations=true` is set in
`PersistenceConfig.properties()` — it defaults to `false`, which is the only non-obvious step. The
in-repo persistence TCK bindings already do exactly this.

One packaging decision to settle in the implementing PR: H2 is `test`-scoped in
`exeris-kernel-community`, so a fixture defaulting to it must declare the driver `provided`/optional
rather than drag a database into every consumer's classpath.

**Merge Gate:** a downstream-shaped test — outside `exeris-kernel-community`, depending only on the
testkit — that drives a transaction through the real engine and observes a rollback; the fixture
surface documented in `docs/modules/` alongside the HTTP one. No new SPI: the fixtures compose
existing contracts, so nothing here widens the kernel's public surface.

**Status (v0.12): PARTIAL — persistence, events and flow delivered; graph, scheduling, storage and
telemetry open.** `EmbeddedKernelFixture` boots `events`, `flow` or both out of **one** kernel, with
`persistence` arriving through dependency closure so saga state and the outbox are readable through the
same engine the test asserts on. One fixture over a subsystem set rather than one per subsystem, for a
mechanical reason: each holds a whole `KernelBootstrap` open on its own thread and `FixtureBootLock`
serialises boots, so three fixtures for one saga test would be three kernels sharing nothing. The merge
gate is met by `EmbeddedKernelFixtureConsumerTest`, which imports the testkit and the SPI and nothing
from `eu.exeris.kernel.community.*`, and is mutation-checked in both directions — publishing an
unsubscribed ordinal fails the delivery assertion, and naming a table the schema does not carry fails
the composition one. Surface documented in `docs/modules/06-testkit.md`.

**Graph is next and is a different shape, established by measurement rather than assumed.** Its
Community driver is swappable and only the SQL/PGQ backend needs persistence; the Cypher one needs a
Neo4j container and therefore cannot be a fixture a consumer runs without Docker. The PGQ path is also
not H2-clean today: of the DDL the dialect generates, `UUID`, `JSONB` and `WITH RECURSIVE` all apply on
H2 in PostgreSQL mode, and `TIMESTAMPTZ` in the edge table does not — where the standard
`TIMESTAMP WITH TIME ZONE` spelling, which PostgreSQL accepts as the same type, applies with every
default intact. That is a production change to `CommunityGraphDialect`, not a fixture, which is why it
is sequenced after the release cut rather than folded in before it.

**Status (v0.11): PARTIAL — persistence delivered, the rest open.**

`EmbeddedPersistenceEngineFixture` boots the real `persistence` subsystem (transitively `memory`)
through `KernelBootstrap` + `ServiceLoader`, with `inMemoryH2()` applying the engine's own DDL and
`forJdbcUrl(url, runMigrations)` for a container-backed or pre-migrated database. `runInKernelScope`
carries consumer work to the thread holding the boot, since a `ScopedValue` binding cannot be handed
out — that is what makes the fixture usable by a host runtime's transaction manager, which resolves the
engine from the slot rather than from a reference. Surface documented in `docs/modules/06-testkit.md`,
which also covers the previously undocumented HTTP fixture.

The merge gate is met with one stated compromise: the consumer-shaped test imports only the testkit and
SPI — nothing from `eu.exeris.kernel.community.*` — but it *lives* in that module's test scope, because
the testkit builds before Community in the reactor and cannot depend on a provider. A genuinely
external consumer module would be stronger, and is worth creating if this pattern grows past one or two
subsystems.

**Still open:** events, flow, graph, scheduling, storage, telemetry. Persistence was taken first
because transactions are the sharpest exposure; events + flow are the natural next pair, since they
compose with the engine this slice now makes reachable.

---

### Security: Route Authorization Is a Hardcoded `/secure` Prefix, Not Something an Application Can Declare (surfaced 2026-08-05, ADR-061)

**Gap:** the HTTP admission gate is fail-closed but unaddressable. `CommunityHttpRequestDispatcher`
hardcodes `SECURE_PATH_PREFIX = "/secure"`, `ADMIN_PATH_PREFIX = "/secure/admin"` and the literal scope
names `security:read` / `security:write` (`:50-53`); `requiresAdmission()` is `startsWith("/secure")`
(`:207-209`). Every other path takes the `else` branch of `dispatch()` (`:96`) straight to the handler
— no admission, no `PrincipalContext` bound. An application whose routes live under `/api/**` has no
edge authorization and no supported way to ask for it.

Three findings from the same audit:

- **The gate is unreachable in a default boot.** `CommunityHttpRequestProcessor:83-86` builds the
  `SecurityInterceptor` only when `KernelProviders.SECURITY_PROVIDER.isBound()`, and nothing in
  production binds that slot. `CommunitySecurityProvider` exists and is `ServiceLoader`-registered, but
  Community ships **no security `Subsystem`** — while `bootstrap.md` already places Security in the L1
  parallel-init DAG (`:39`, `:323`, `:552`). So `/secure/*` answers `401` unconditionally and the whole
  Citadel path (interceptor, role mask, `StorageContextBridge`) never executes.
- **`isPublicPath` is unreachable code** (`:211-220`). It is consulted only behind
  `startsWith("/secure")`, so no path can satisfy both conditions. A leftover from when the health
  routes lived in the dispatcher; they now live in `CommunityHttpHealthRoutes`.
- **Half the RBAC machinery is already live.** Contrary to the stale note at `security.md:6`,
  `GeneratedRoleRegistryLoader.load()` *is* wired in production (`CommunityHttpRequestProcessor:86`) and
  `SecurityInterceptor.enrichWithRoleMask` binds a precomputed `roleMask()`. Only the enforcement call
  site is missing — and it cannot be the `methodId` one (see below).

**Owner:** Security / HTTP subsystems; SPI + Core + Community.

**Resolution:** ADR-061. A route-authorization contract in `eu.exeris.kernel.spi.http` behind an
`Optional` slot on `HttpKernelProviders` (the ADR-036 shape), a driver-agnostic decision helper in
`eu.exeris.kernel.core.security` beside `RoleCheckEnforcer` so every transport inherits one decision
layer, rules **declared in code** (ADR-014 §3 rejected a configuration-file rule surface), a Community
security `Subsystem` binding `SECURITY_PROVIDER`, and removal of the prefix constants plus the dead
allowlist. Default is "no policy declared" — behaviour unchanged for an application that declares
nothing.

**Explicitly not a revision of the Sprint-4 descoping.** URL→`methodId` enforcement stays out: `methodId`
is assigned at compile time from alphabetical ordering under `@Retention(SOURCE)`, so the kernel cannot
reconstruct that map at runtime *at all*. The path-based mechanism is the only one the kernel executes
unaided — it does not depend on `exeris-tooling`, which is a helper layer, not a prerequisite. An
application written directly against the kernel, with no annotation processing anywhere in its build,
gets edge authorization. `@RequiresRole` remains the method-level layer above it.

**Merge Gate:** `AbstractHttpRoutePolicyTck` + a Community binding, with the deny paths and the
unmatched-route path as mandatory cases — a suite that only proves admission would pass against an
implementation that admits everything. `ExerisArchitectureTest` green. `security.md`, `http.md` and
`bootstrap.md` updated in the implementing slice — not before it, since they describe what the kernel
does. (The stale `security.md:6` note is a separate matter: it stated something false about the past,
so it was corrected with ADR-061 itself.) Release notes record the default-boot behaviour change:
`/secure/*` stops answering `401` unconditionally once a provider is bound.

**Status (v0.11): DELIVERED.**

`HttpRoutePolicy` + `RouteRequirement` in `eu.exeris.kernel.spi.http` behind
`HttpKernelProviders.HTTP_ROUTE_POLICY`, `RouteAuthorizationEnforcer` in `eu.exeris.kernel.core.security`
beside `RoleCheckEnforcer`, `CommunitySecuritySubsystem` binding `KernelProviders.SECURITY_PROVIDER`,
and `CommunityHttpRequestDispatcher` resolving the route through the policy instead of
`SECURE_PATH_PREFIX`. The unreachable `isPublicPath` allowlist is gone with the prefix constants.

Two defects were caught by the gates rather than by review. `AbstractHttpRoutePolicyTck`'s
`nullAnswerDenies` case failed the first enforcer, which substituted `HttpRoutePolicy.unmatched()` —
that is `authenticated()` — for a `null` policy answer, so a broken policy would have admitted any
logged-in caller to a route that may have demanded an admin scope. And placing new Core code that
Community calls surfaced that **nothing guarded the tier direction at all**: `ExerisArchitectureTest`
lives in `exeris-kernel-tck`, which has only the SPI on its analysis classpath, so a
Core-must-not-depend-on-Community rule written there would have matched zero classes and passed
forever. `KernelTierDirectionArchitectureTest` now holds that line from `exeris-kernel-community`,
mutation-proven non-vacuous.

**Behaviour change:** `/secure/*` no longer answers `401` unconditionally, because a provider is now
bound. An application that declares no policy gets permit-all everywhere, which is what the kernel did
before — and which means **declaring nothing means no edge authorization**. The subsystem docs say so
rather than implying that installing the kernel confers protection.

**Additive follow-on (v0.11): the claims mapping is substitutable.** `ClaimsMapper` has been
documented since 0.10 as the only application-customisable point in the identity pipeline, but
`CommunityOidcIdentityProvider` constructed the Community default inline, so nothing could supply
one — an application needing a different subject or scope shape had to reimplement `IdentityProvider`
outright, and a host-runtime binding had no seam to translate the same token into its own authority
shape. `withClaimsMapper(ClaimsMapper)` mirrors `enforcingSharedScope()`: a new provider rather than a
mutation, because the mapping takes part in a security decision on every request and must be fixed at
construction. Not an issue and not a defect report — the contract was right, the producer just had no
entry point; scoped as additive because the default is unchanged for every existing caller.

Isolation is deliberately **not** part of what a mapper can influence: it produces a
`PrincipalContext` only, and tenant routing stays with `IdentityStorageMapping` on the path every
provider crosses (ADR-012 §4a). Pinned by a Community test whose composition case is mutation-proven —
an `enforcingSharedScope()` that failed to carry the mapper would silently revert it to the default in
one call order and nothing else in the suite would notice.

**Claim-driven scopes and roles: DELIVERED.** `CommunityClaimsMapper` now reads `scope` / `scp` /
`roles` from the verified token, with no fallback — a token declaring nothing grants nothing. This
was the iteration ADR-040 §"Implementation" already specified ("sub → principalId, roles/scopes
claims → PrincipalContext") and the 0.10 refactor deliberately deferred to avoid changing
observable behaviour, so it needed no new ADR. It also makes `security:write` grantable for the
first time: the admission integration suite gains a case where an admin-scoped token reaches
`/api/admin`, which was unwritable while nothing could grant that scope — meaning the existing 403
case would have passed even against a route no caller could ever reach.

**Behaviour change:** every principal used to receive `security:read` unconditionally. Fixtures and
TCK token builders now declare their scopes explicitly, which is what makes them honest about what
they grant.

---

### CI: The Persistence Gate Ran None of the Tests It Is Named After (surfaced 2026-08-05) — DELIVERED

**Gap:** `exeris-kernel-community` held 11 `@Tag("integration")` classes, every one named `*IT`, and the
CI job that exists to run them selected **none**.

`.github/workflows/maven.yml:194-201` runs
`mvn -pl exeris-kernel-community -DincludedGroups=integration -DexcludedGroups= test`. That is Surefire,
whose 3.2.5 defaults are `Test*` / `*Test` / `*Tests` / `*TestCase` — and the module declared no
`<includes>`. So the job named **"persistence RLS integration gate" ran no persistence RLS test**. What
kept it green were three unrelated `*Test` classes that happen to carry the tag (crypto TLS loopback,
transport ingress, carrier pinning).

Dead alongside them: the JDBC event-stream TCK bindings, the graph parity and churn ITs, the S3 blob
TCK, and the Keycloak OIDC conformance test. Several are the only executable evidence behind contracts
ADR-012 and ADR-056 rest on.

**The fix already existed one module away.** `exeris-kernel-community-kafka` added exactly this
`<includes>` block in v0.8 Sprint 6 (Coverage C-P0-02), with a comment describing the same failure —
"the three IT files end in IT and were silently dead before this include addition". It was never
applied to `exeris-kernel-community`, and the Kafka gate has been genuinely running its ITs ever since
while the persistence gate has not.

**Resolution:** the same `<includes>` block, in `exeris-kernel-community/pom.xml`.

**Evidence, by the two commands that matter:**

- `mvn -pl exeris-kernel-community test` selects **zero** `*IT` classes — every one is
  `@Tag("integration")`, so no Testcontainers start in a default build.
- `mvn -pl exeris-kernel-community -DincludedGroups=integration -DexcludedGroups= test` — the gate's
  own command — now runs all 11: **74 tests, 0 failures**. They were never broken. They had simply
  never run.

**Lesson this repeats.** Same shape as the "verify skips PMD" myth (PR #238) and the JaCoCo floor that
only began applying once a module gained its first test: a gate believed because it was green, when
green meant it had nothing to check. A gate's name is not evidence; the `Running …` lines in its log
are.

---


### Diagnostics: The Provider Inventory Reports Nine Of Fifteen Provider SPIs (surfaced 2026-08-27)

**Gap:** `CommunityProviderInventory.discover` makes nine `discover(...)` calls — memory, crypto,
telemetry, persistence, events, flow, transport, graph, security. Community registers **sixteen**
provider SPIs in `META-INF/services` — fifteen when this entry was written, plus `WebSocketProvider`
since ADR-084 landed in the same milestone, which is the hand-maintained list falling behind exactly
as the paragraph below predicts, once, in one milestone, in the direction predicted. Diffing the two
mechanically:

| Registered but never swept | Kind |
|---|---|
| `HttpProvider` | ordinary driver, and one of the ten bootable subsystems |
| `WebSocketProvider` | ordinary driver (v0.12, ADR-084); embeddable, and bootstrapped when `websocket.enabled` is set |
| `JobSchedulerProvider` | ordinary driver (v0.11, ADR-057) |
| `BlobStorageProvider` | ordinary driver (v0.11, ADR-056) |
| `SubsystemProvider`, `ConfigProvider`, `KernelDiagnosticsProvider` | bootstrap/meta — plausibly deliberate, but nothing says so |

The consequence is not cosmetic, because `listProviders` is a published contract (ADR-033) and the
out-of-process surface an agent or a code generator reads to decide what the kernel it is talking to
can do. A consumer asking "is a blob backend present?" gets an answer that means "no provider of a
kind this inventory happens to enumerate", and cannot tell that from "no provider". Absence and
unawareness are indistinguishable through the SPI — which is the one property a diagnostics surface
exists to prevent.

`HttpProvider` is the entry that shows this is not a v0.11 oversight to sweep up alongside the two new
drivers. It predates both, it backs the subsystem consumers ask about first, and it has been missing
the whole time. The inventory is a hand-maintained list of `discover(...)` calls with nothing tying it
to the set of SPIs that exist, so it falls behind once per new provider SPI, silently, by
construction. Three of the six may well belong outside a *driver* inventory; the defect is that the
list cannot distinguish "excluded on purpose" from "never added", and neither can a reader.

**Owner:** Diagnostics / Community.

**Resolution:** Add the sweeps that belong, and record the exclusions that do not as named exclusions
rather than as absences. Then close the class instead of the instance: a gate that fails when a
provider SPI has neither a `discover(...)` call nor an entry in an explicit exclusion list.

Enumerate the SPIs for that gate **from their declaration site** — the `*Provider` interfaces in
`exeris-kernel-spi` — and diff against registration, not the other way round. A census taken from
`META-INF/services` cannot see a provider SPI that is dispatched some other way, and there is one:
`IdentityProvider` (ADR-040) is selected through `IdentityProviderRegistry` by priority and
`canAttempt`, and has no services entry at all. A services-file census reports it as not existing
rather than as not enumerable — an error the gate would inherit and then certify.

**Merge Gate:** `listProviders` reports an HTTP provider, a scheduler and a blob store on a default
Community classpath; a gate test that fails when a provider SPI is neither swept nor explicitly
excluded, proven non-vacuous by deleting one sweep and watching it fail.

---

**Status (v0.12): OPEN, and the entry's own forecast came true inside one milestone.** The sweep is
still **nine** `discover(...)` calls, against **sixteen** distinct provider SPIs registered across
Community and the Kafka module — so the heading's "Fifteen" is now one milestone behind this entry's
own body. `WebSocketProvider` landed with ADR-084 in this milestone and was not added, which is
precisely the failure mode the paragraph above predicted: a hand-maintained list falls behind once
per new provider SPI, silently, by construction. Never swept, now seven: `HttpProvider`,
`WebSocketProvider`, `JobSchedulerProvider`, `BlobStorageProvider`, `SubsystemProvider`,
`ConfigProvider`, `KernelDiagnosticsProvider`. Measured 2026-09-03.

---

### Graph: The Churn-to-Data SLO Was A Coin Flip, And The Path Has Two Regimes (surfaced 2026-08-27)

**Gap:** `GraphChurnRatioTck` is the executable half of graph.md's "Zero-BS Performance Metric" — the
`< 20x` Community / `< 1x` Enterprise churn-to-data contract. It failed intermittently in local runs
and never in CI. Neither observation was evidence about the graph path: the number it compared
against the threshold was not a byte measurement of anything.

Three defects composed, and the third is why the first two stayed invisible:

1. **The numerator was a Poisson count, not a byte count.** It summed `allocationSize` where JFR
   provides it and `weight` where it does not. `jdk.ObjectAllocationSample` — which dominates the
   recording — provides only `weight`, the sampler's extrapolation, and it arrives in a
   near-constant ~261 KB quantum. Across repetitions the count of sampled `eu.exeris.*` events was
   0, 2, 4, 5, 6 and 10, so the reported ratio could take only the values 0.00, 4.09, 8.17, 10.22,
   12.26 … 20.44.
2. **The denominator spanned different work from the numerator.** `measurementIterations()` (1 000)
   fed the denominator while the workload ran `Config.ofDefaults().hotPathIterations()` (10 000).
   That factor of ten is exactly what scaled one sampler hit to 2.04 ratio units, and so put the
   20.0 threshold between the ninth hit and the tenth. **The test failed when the sampler drew ten.**
   At a mean of ~4.6 that is a few percent per run — which is what "flakes locally, never in CI"
   actually was: a low-rate draw, not a property of either machine.
3. **A numerator filtered to `eu.exeris.*` cannot observe the documented quantity.** graph.md
   attributes the ~15x to the driver — "standard Bolt/JDBC drivers exhibit a ~15x
   allocation-to-data ratio" — and the filter excludes the driver by construction. On the Community
   Bolt path the kernel's own share is ~1% of the total. On a realistic result set the filtered
   signal is **empty**: three consecutive measurements of a 500-id traversal sampled zero
   `eu.exeris.*` events, which the shipped arithmetic reports as a perfect `0.00x`.

**A fourth defect sat in the workload, not the instrument.** The ratio is defined per byte of data
transferred, and the traversal returned one id — 16 bytes of payload for ~11.7 KB of allocation.
Measured honestly that workload reports ~730x, and what it measures is session and protocol setup
rather than churn per data byte.

**Owner:** Graph subsystem, TCK.

**Resolution (this change):** the numerator is the exact per-thread allocated-bytes delta, driver
included; the denominator derives from the iteration count actually run and the result-set size
actually returned; the traversal carries a 500-id fan-out so the fixed per-round-trip cost
amortises.

**What the corrected instrument found immediately — the substantive item.** The Community Bolt
traversal path has **two allocation regimes**, and the choice is made once per JVM and then holds:

| Regime | Bytes / traversal | Ratio | Against graph.md's 20x |
|---|---|---|---|
| fast | ~142 000 | 17.4 – 18.0x | inside |
| slow | ~166 000 | 20.5 – 20.8x | **breached** |

They are separated by a flat 17%, and nothing mixes them: three JVMs ran six windows of 300
traversals each — 4 200 traversals per process, warm-up included — and every window in a process
landed in the same regime. Roughly two runs in seven take the slow one (4 of 14 observed
processes). So the documented `< 20x` is
met in one regime and breached in the other, and **that is a property of the driver path, not of the
change under review** — which is why the TCK's Community bound is set at 23x as a *regression*
bound, with graph.md's 20x kept as the contract it reports against. Deciding which number is the
honest one to publish, or removing the slow regime, is open work.

**What is also still open:**

- **Cold traversals exceed the contract, and graph.md does not say it is a steady-state figure.** On
  a fresh JVM, allocation is 18.0–18.3x over the first hundred traversals and **19.9–20.6x over the
  second** — a C2 recompilation transient above the 20x bound — before settling from traversal ~200
  onward (fifty consecutive windows across five JVMs, none above 18.0). The TCK warms past the knee,
  which is right for measuring the contract and silent about the fact that a cold process does not
  meet it.
- **`EX-GRPH-5005` has no emission site.** `ExcessiveAllocationException` is declared in the SPI and
  its `rawArgs` layout is tested, but nothing throws it. graph.md claimed the TCK emitted it under
  `LeakDetectionMode.PARANOID`; the TCK never did, and the doc has been corrected. Either a driver
  self-reports a breach through it, or the code is dead.
- **Only the Bolt path is measured.** graph.md documents ~15x for PGQ/JDBC too, and there is no
  churn binding for the SQL path — it needs a `ScopedValue`-bound persistence engine, which is why
  the Cypher backend was chosen for the one binding that exists.
- **The denominator counts semantic bytes (16 per UUID), not transferred bytes** — the wire encodes
  each id as a 36-character string. The conservative choice, stated in the TCK Javadoc, and a
  different quantity from graph.md's literal wording.

**Merge Gate:** the churn TCK passes across repeated **fresh JVMs**, not repeated windows inside one
— the distinction that hid both the regime split and the warm-up transient through a first round of
verification; proven non-vacuous by a mutation adding per-row allocation to the traversal and
watching the ratio cross the bound from either regime. Then: a decision on the regime split (fix,
or publish the slow figure), and a binding for the PGQ path or a recorded decision that the SQL
path's churn stays unmeasured.

**1.0 disposition:** the instrument fix is not 1.0-blocking. The regime split is **1.0-blocking as a
claims matter**: graph.md's churn figures are a public performance claim, nothing in the repository
measured them until now, and what the measurement says is that the published number holds about five
times in seven.

**Status (v0.12): the instrument is DELIVERED; the claims question it exposed is OPEN.** The corrected `GraphChurnRatioTck` shipped in v0.12 — an exact per-thread allocated-bytes delta for the numerator, a denominator derived from the iterations actually run and the result set actually returned, and a 500-id fan-out so the fixed per-round-trip cost amortises. Everything between the third defect and this line is the finding rather than the plan.

At v0.12, what remained was not instrument work: the regime split (the slow regime breaches the published `< 20x` in 4 of 14 observed processes), the cold-traversal transient the published figure does not scope itself against, `EX-GRPH-5005` still having no emission site, and the PGQ/JDBC path having no churn binding at all. The TCK's 23x Community bound was then a **regression** bound and not the published contract; deciding which number was honest to publish was the open work, closed by the Status (v0.13) below.

**Status (v0.13): DECIDED and DELIVERED — the Community contract is the two-regime bound, `< 23x`, and the SQL/PGQ path is deliberately unmeasured.** The slow regime is published, not fixed. `graph.md` §2, `GraphChurnRatioTck` (`churnBound()` and `documentedContract()` both 23.0 for Community) and this section state one figure: `< 23x` in steady state, in either regime, with the observed range 17.5–20.8x as its description. On `development/0.13.0`, `CommunityGraphChurnRatioTckIT` passed in 16 fresh JVMs, 1 of them in the slow regime (20.8x, ~166 500 bytes per traversal; the other 15 at 17.5–17.9x), none above the bound, and the 128-bytes-per-row mutation breaches the bound from both regimes (25.6–25.8x in the fast regime, 28.7x in the slow one). The cold-traversal transient (19.9–20.6x at worst) falls inside the bound, so the figure needs no exclusion beyond saying it is steady state. The SQL/PGQ path has no binding and no published figure: a PGQ binding must run its traversals inside a caller-supplied persistence scope, `GraphChurnRatioTck` offers no such hook, and Exeris publishes no churn figure for a path a binding does not measure. `EX-GRPH-5005` stays declared and reserved: `ExcessiveAllocationException` is in the stable `spi.exceptions` surface, and its Javadoc states that nothing throws it. The cause of the slow regime is not established; with the published figure covering it, finding it is no longer 1.0-blocking, and it is post-1.0 work together with the PGQ binding.

---

## Known Gaps / Future Work planned for v0.12

### Persistence + Flow: Request-Session Scope Collision, Lost Choreography Wake, Silent Snapshot Refusal

**Gap:** Three independent defects, surfaced by one investigation into why the saga benchmark exhausted a 128-connection pool while the Quarkus and Spring arms peaked at 21 and 47.

1. **The engine keyed the per-request session from two sources.** `openConnection()` always keyed it `"shared"`; `openConnection(StorageContext)` keyed it by tenant. A request touching both mismatched by construction, and a Saga touches both: the flow snapshot store, the outbox adapter and the event log call the no-arg overload while repositories arrive through the context one. Measured on a v0.11 benchmark: 548,683 `BYPASS_SCOPE_MISMATCH`, 2.0 per request session, i.e. double the connection demand.

2. **The bypass was not a neutral fallback.** It reached `openPhysicalConnection()`, which runs no `ConnectionInterceptor`, and `RlsConnectionInterceptor` publishes its session keys with `set_config(..., false)` - session scope, surviving pool checkin. The connection therefore arrived carrying the previous borrower tenant: under RLS a cross-tenant read, and a write judged by the wrong `WITH CHECK`. That is the failure the interceptor was hardened against; the bypass routed around it.

3. **A choreographed wake arriving before the park it answers was destroyed.** `FlowChoreographyBridge` read an absent `lookupParked` as a stale or duplicate event. A third case was unnamed: the instance is live and still inside the step about to `PARK`. `lookupParked` filters on `state() == PARKED`, so it reported that instance absent, `wake()` was never called, and `wakePending` was never armed. One event per business trigger means nothing re-sends it.

4. **A refused durable checkpoint was silent.** `FlowSnapshotSaveFailedEvent` (JFR-091) is emitted from inside the `JdbcFlowSnapshotStore.save` try-with-resources body, so a failure raised by the resource expression itself (`engine.openConnection()`) escapes every catch there. Pool exhaustion is precisely the failure that event cannot see; the only trace was an uncaught exception on the flow virtual thread.

**Owner:** Persistence + Flow subsystems.

**Resolution (v0.12, PR #346):** `openConnection()` resolves `KernelProviders.storageContextOrSystem()` and delegates to the context overload, so both keys come from one source and the un-intercepted acquire disappears with the mismatch. `CommunityGraphSession` routes through the engine rather than asking the session box directly. `FlowChoreographyBridge` delivers the wake on the empty branch as a `wake()` carrying `PARKED` intent, which `resolveParkedInstance` already admits and `beginScheduleAfterWake` defers through `wakePending`. `FlowSnapshotPersistFailedEvent` sits at the call site in `FlowSnapshotWriter`, so a refused checkpoint is recorded whatever the binding, with behaviour unchanged.

**Merge Gate:** full-reactor `mvn clean install` with no skip flags (so Checkstyle and PMD are active), `ExerisArchitectureTest` and the `KernelTierBan` / `KernelTierDirection` suites green, and the tagged `integration` gate green for persistence RLS, the flow snapshot TCK and graph. Each new test verified to have teeth by reverting its own fix and confirming it fails.

**Status: DELIVERED (v0.12).** Three commits, three tests. `CommunityRequestScopeBypassIsolationIT` pins the isolation rule against PostgreSQL with `FORCE ROW LEVEL SECURITY`; `FlowWakeBeforeParkTest` drives the bridge rather than a copy of its logic; `FlowSnapshotPersistFailedEventTest` asserts the event through a `RecordingStream`.

**Carried forward, all three closed in the follow-up (v0.12):**

- The `openConnection()` obligation is now pinned by `AbstractPersistenceEngineTck.openConnectionHonoursAmbientContext`, and it needed **no new SPI**. The obligation is observable through surface that already exists: register a `ConnectionInterceptor` and assert `onConnectionAcquired` is invoked with the ambient `StorageContext`. The earlier note here proposed adding a way to interrogate a connection - that was the wrong shape, and adding it would have put a method on every driver to test something the interceptor seam already reports.
- The park-checkpoint ordering is resolved as retry-and-mark rather than reorder; see the flow subsystem doc. Reordering was measured against and rejected: it converts a transient store outage into a saga lost even without a restart.
- The doubled store read is gone with `FlowScheduler.wake(long, long)`, an additive `default` whose body is the old two-call form, so no implementation changes behaviour without overriding it.

**Superseded, kept for the record:**

- **No `Abstract*Tck` for the new `openConnection()` obligation.** It is only observable against a live RLS database, and the SPI offers no way to ask a connection about its isolation state, so expressing it in the TCK needs new SPI surface - a design decision, not a mechanical addition. Held today by the Community binding IT.
- **The obligation binds implementations outside this repository.** An engine treating the no-arg overload as "no context" carries the same defect.
- **A choreographed wake for a genuinely unknown key costs a second snapshot-store read.** `lookupParked` probes the store and records the miss; `wake()` clears that negative entry on entry, so `loadSnapshot`'s suppression does not catch the second probe. Not clearing it would let a stale negative outlive a park that happened on another engine and refuse a legitimate cross-engine wake, and skipping the delivery is the original bug - so the cost is deliberate. `terminalStateCatalog` short-circuits known terminal keys before either read, confining it to unknown or evicted keys. Threading the probe result through needs SPI surface.
- **`applyParkOutcome` ordering is unchanged.** It sets `PARKED` and registers the instance before persisting, so a refused save leaves memory and the store disagreeing and the exception escapes `runInstance` uncaught. Reversing that alters the durability contract and wants its own TCK coverage; v0.12 only makes the failure observable.

---

### Persistence + HTTP: Connection Lifetime Is Bound to the Request, With No Opt-Out (surfaced by saga-benchmark triage, 2026-08-21)

**Gap:** `CommunityHttpRequestDispatcher.handleWithinRequestSession` binds a `PersistenceSessionBox` around every non-streaming request. The first persistence call takes a pooled connection, `close()` on the handle it hands out is a no-op (`NonOwningPersistenceConnection`), and the pool gets the connection back only from `box.release()` in the handler's `finally`. Connection lifetime is therefore **request** lifetime, not transaction lifetime. The binding is unconditional: no configuration key anywhere in SPI or Community disables it, and no ADR governs it — it is described in `docs/subsystems/persistence.md` §Request Session and nowhere else.

That is a sound design for a handler that returns promptly. For one that blocks it is hold-and-wait on a single pool, because the work that must finish before the handler can return draws from that same pool: flow steps run on bare `Thread.ofVirtual()` (`CoreFlowRuntime.launch`), inherit no `ScopedValue`, and acquire independently — including the park checkpoint write (`applyParkOutcome` → `persistSnapshot`), which every parked saga performs.

**Measured** (cross-runtime saga benchmark; park 1000 ms, pool 32, ~38 sagas in flight, ~165 s, identical for all arms):

| arm | exit | orders | conn-exhaustion |
|---|---|---|---|
| quarkus-lra-jdbc | 0 | 6273 | 0 |
| spring-axon-jdbc | 0 | 6275 | 0 |
| spring-axon-embedded | 0 | 6273 | 0 |
| restate | 0 | 6275 | 0 |
| **exeris-community** | **5** | **286** | **386** |

- **Attribution is the request thread, not the flow engine.** `RequestSessionLifecycle` split by thread kind on a healthy run (park 250 ms, 6273 orders): 37,626 `ACQUIRE` / 37,626 `RELEASE` / 81,523 `REUSE`, **all** on HTTP request-carrier threads and **not one** on a flow virtual thread. p50 3 ms, p90 273 ms, and **6,271 sessions ≥200 ms against 6,273 orders** — of the 6.00 request-sessions each order costs, exactly one spans the park. One pinned connection per saga in flight, counted rather than modelled. **Corrected 2026-08-26 — the "not one on a flow virtual thread" half of this is circular and is withdrawn.** `RequestSessionLifecycleEvent.emit` appears in exactly one class, `PersistenceSessionBox`, and a flow thread never binds `REQUEST_SESSION`, so it reaches `openPhysicalConnection` and emits nothing by construction. Zero flow-thread events is what the instrument produces, not a finding, and "the park itself pins nothing" does not follow. What survives on its own evidence is the request side: a p90 of 273 ms against a 250 ms park, with one long session per order, shows request-thread sessions spanning the park. How much flow threads hold is **unmeasured**.
- **A pool-bound ceiling does not explain the magnitude.** 32 concurrent × 1 s over ~165 s predicts ~5,280 orders; measured 286, an 18× over-prediction. Raising the pool 32 → 128 returns 6,275 orders and zero exhaustions — *offered-load parity*, not the 4× a ceiling would give. A non-linear jump straight to parity is the signature of a released deadlock, not a raised ceiling. The collapsed run's `RELEASE_NO_SESSION` = 15,434 (zero on the healthy run) was read here as "requests whose very first acquire timed out"; **that reading is withdrawn (2026-08-26)**. The event fires in `release()` whenever `session == null`, which covers a request that never touched persistence as well as one whose acquire threw, and the ~40× gap against 386 conn-exhaustions is unexplained rather than corroborating. Reported, and relied on for nothing.
- **Admission control is not the lever, in either direction.** `AdmissionDecision.queueDepth` peaked at **71** against an allowance of `ceil(32 × 8.0)` = 256, so widening the allowance cannot bite — `queueDepthAllowanceRatio=32.0` was cancelled on that evidence rather than run. Tightening to `0.0` (STRICT) did reach the controller — rejections went from ~zero to **23.87 %** (1,490 of 6,240) — and returned **268** orders against 286. **Mechanism corrected 2026-08-26:** `evaluateAdmissionReason` has five arms, and `idle <= 0 && queued > 0` is not one of them. The three that matter are each gated on `queued > queueDepthAllowance(max)` — never true at a measured peak of 71 against 256, so no reject arm could fire on this run. That is the stronger argument. Two things it fixes: `GUARD_BAND_FAIRNESS` **can** fire with idle connections still in the pool (`shouldRejectEarlyInGuardBand` requires `remainingHeadroom > 0`), so "cannot prevent the deadlock forming" was wrong; and the widening direction was **reasoned** closed on the 71-against-256 evidence, not run, so "in either direction" overstates one half — only the tightening arm was measured. and a shed request is a lost order rather than a deferred one, so the shed rate is a straight throughput tax. This closes ADR-035 tunability as a remedy for this failure, measured from both ends.
- **`BYPASS_SCOPE_MISMATCH` = 0.** The v0.11 scope-key collision fixed above does not fire here, and only because the benchmark's security provider returns `ImmutableStorageContext.GLOBAL` — deliberately, so exeris is not credited with tenant isolation the Quarkus and Spring arms do not carry. An exeris arm declaring a tenant on v0.11 takes a second, independent hold-and-wait on top of this one.

**The kernel already names this hazard — for streams only.** `dispatchStream` deliberately omits `REQUEST_SESSION` because "one read inside a live feed would pin a connection for as long as the client stays connected … a design, not a binding copied across". A handler that blocks across a park is the same hazard two orders of magnitude down, and gets the binding anyway. The failure mode is recognised in-tree; the recognition is scoped to the case where the hold time is unbounded and therefore obvious.

**Why the handler was blocking in the first place.** `FlowScheduler` exposes no completion surface (a separate gap, tracked under "Flow: No Way to Await a Flow" below), so an application wanting request/response over a saga resolves it inline in the handler — which is how the benchmark arrived at this hazard. That is the route in, not the defect: the subject here is the connection binding, and it punishes *any* handler that blocks long enough, saga or not. An application returning `202` and polling would never hold the connection. The two are fixed independently and neither substitutes for the other.

**Owner:** Persistence + HTTP subsystems.

**Resolution:** ADR, not a patch — number reserved in the global index before authoring. The question is what connection lifetime the kernel promises. **The costs sketched here were repriced by [RFC-2026-08-26](rfc/RFC-2026-08-26-request-connection-lifetime.md) and three of them were wrong:** the detach seam is **Community-tier, not an SPI obligation** (`PersistenceSessionBox` lives in `community.persistence`); per-route opt-out needs no new mechanism because `HttpRoutePolicy.requirementFor` is **already resolved on every request** and `RouteRequirement` is on the preview surface; and transaction-scoped lifetime costs **no** interceptor consistency, because `RlsConnectionInterceptor.onConnectionAcquired` republishes the session keys on every acquire — so the RLS reasoning is not why "just unbind it" fails. What it actually costs is three things this entry did not name: it retracts the documented "One HTTP request is one connection" (`persistence.md:129`), it inverts `CommunityRequestScopeBypassIsolationIT`'s same-backend-PID assertion, and — because `NonOwningPersistenceConnection.close()` is a no-op — it turns every missed close into a pool leak unless release ownership moves off the handle. **Do not narrow the binding and change admission defaults in the same commit**: the measurements above close admission as a lever, and re-opening it here would confound the fix.

**Merge Gate:** ADR accepted with one shape and dissent recorded. If a surface lands: `docs/subsystems/persistence.md` §Request Session updated to state the chosen lifetime and its opt-out; TCK coverage for the lifetime contract plus a Community binding test; and a test with teeth for the mechanism itself — a handler that blocks while holding a session must not be able to starve the pool its own continuation draws from. Verified by reverting the fix and confirming it fails.

**1.0 disposition:** 1.0-critical. Persistence and HTTP are both in the 1.0 core; the failure is an availability collapse rather than a slowdown; and it is reachable from an ordinary application shape with nothing unusual configured. It is also the first cross-runtime benchmark result where the kernel loses categorically, which makes it a product claim and not only an engineering one.

**Status: DELIVERED (v0.12); the default deliberately not moved.** The option comparison is closed — [RFC-2026-08-26](rfc/RFC-2026-08-26-request-connection-lifetime.md) is **ACCEPTED**, and [ADR-077](adr/ADR-077-route-declared-connection-lifetime.md) takes its recommendation as written: **build the per-route seam, leave the default alone.** The seam is an execution facet on `RouteRequirement` — `PROMPT` (today's behaviour, the default) or `LONG_RUNNING` — with `spi.http` deliberately not naming a connection at all; the Community dispatcher draws the persistence consequence, because an HTTP SPI that names a pool concept is a Wall breach. Two things the RFC handed the ADR by name are settled there: release ownership never moves to the handle (a `LONG_RUNNING` route simply lands on the ownership rule every non-request path already runs), and the default flip is gated on **three named artefacts** rather than "a measurement" — the acquire-rate multiplier inside `[1.0×, 3.17×]` measured as reuses crossing a transaction boundary, the interceptor's session-key cost at that rate, and a benchmark re-run with `ConnectionHold` enabled so the request-side and flow-side holds are apportioned rather than assumed. The deadlock finding and the pool 32→128 parity result stand; the **attribution does not** — see the correction in the first bullet above — so this entry still does not claim the request session is the whole hold. All four of the items this line previously listed as open have landed (exeris-systems/exeris-kernel#368): the carrier facet, the dispatcher arm, the `LONG_RUNNING` backend-PID counterpart against a live pool, and the staleness JFR signal — which is now run rather than assumed, since the ADR records the mitigation as unproven and `RouteExecutionEventTest` proves it fires and that a `PROMPT` route emits nothing. **What remains open is only the default**, and it is gated on the three measurements above, none of which exists yet. Two smaller follow-ons the slice surfaced rather than closed: `dispatchStream` still binds no session at all, and its own comment's "short-lived session per emit" stops being a description now that a per-route execution shape is expressible; and the dispatcher's `Authorization`-parsing cluster is now a named extraction candidate, deliberately left for a PR that is not about connection lifetime.

---

### HTTP: `WebSocketProvider` SPI (or SSE-Only Commitment)

**Gap:** The `realTimeApi` flag on `DomainMetadata` (SDK) exists in v0.8 but no generator emits real-time wire code, and the kernel has no WebSocket primitive. Real-time delivery splits into two distinct wire shapes: **Server-Sent Events** (pure HTTP/1.1 chunked streaming, runs on existing `HttpServerEngine` with no new SPI), and **WebSocket** (RFC 6455 handshake + frame codec, wire-protocol territory equivalent to HTTP/2 — requires kernel SPI). Without a decision, the `realTimeApi` flag remains aspirational and downstream applications hand-roll incompatible solutions.

**Owner:** HTTP / Transport subsystem.

**Resolution:** Open a short RFC (single option-comparison page) deciding between (a) **SSE-first, WebSocket as a separately-justified follow-up (not pinned to a release milestone)** — minimum scope, zero new SPI, ship an SSE response-writer pattern in Community plus generator emission, or (b) **`WebSocketProvider` SPI lands in v0.12** — full `WebSocketSession`, `WebSocketFrame`, `WebSocketHandler` family in `eu.exeris.kernel.spi.http.websocket`, Community NIO driver, Enterprise `io_uring` driver track. If (b), TCK covers RFC 6455 handshake compliance, frame fragmentation, ping/pong, close-code semantics, masking, and adversarial cases (oversized frame, malformed payload, partial-message split, post-close traffic). Either way, generator emission for the `realTimeApi` flag lands in `exeris-tooling/` in the same window.

**Merge Gate:** RFC accepted with one shape selected and dissenting position recorded; if (b), SPI green on TCK + Community binding green + isolation-key scoping verified (per-tenant WS rooms via `StorageContext.isolationKey`); if (a), SSE pattern documented in operator-facing docs with an explicit "WebSocket = deferred / separately-justified (not milestone-pinned)" note in the Support Matrix (per v0.9 §"Support Matrix Finalization").

**Status (RFC opened 2026-06-18 — shifted earlier than v0.12):** the RFC is `docs/rfc/RFC-2026-06-18-http-streaming-spi.md`. Preferred direction = a variant of option (a): **SSE-first** over a **sibling `HttpStreamExchange`** (not a streaming mode on `HttpExchange`; respond-once invariant preserved), with WebSocket deferred to a later, separately-justified decision. **ADR-043 reserved.** Implementation **brought earlier to v0.10/v0.11** (not v0.12) to unblock the SDK `realTimeApi` / `@Action(streaming)` chain. The eight load-bearing design questions for ADR-043 (exchange surface + disconnect-as-throw, park-the-VT `emit()`, `LoanedBuffer` transfer ownership, streaming-lifecycle JFR, `EX-HTTP-*` taxonomy, router extension, PAQS accounting, JWT-expiry-mid-stream fail-closed) are enumerated in the RFC.

**1.0 disposition — REVISED 2026-09-02: 1.0-BLOCKING.** In 1.0, with the full package —
ADR, SPI, TCK and a Community binding — landing in v0.12 and shipping `preview`. Ruled by
[ADR-084](adr/ADR-084-websocket-provider-spi.md). The
deferral above rested on a premise that has stopped holding. RFC-2026-06-18 chose SSE-only
explicitly because "the dominant use case is unidirectional server push", listing full duplex as
"a larger surface for a use case that doesn't need it yet", and recorded WebSocket as "a later,
separately-justified addition". **Platform LSP is that separate justification, and it differs
structurally rather than by preference:** the Language Server Protocol is bidirectional
request/response, and SSE is one-directional by construction, so LSP cannot ride it. Studio sits on
the same connection. Those are first-party consumers, which is what moves this from "nice to have
at some point" into the release they depend on.

**Requirements are the consumer's, not inferred** (Platform, 2026-09-02): an embeddable duplex
engine in the same shape as `HttpProvider.createServerEngine(HttpConfig)` — `setHandler` + `start()`
— so an endpoint costs no kernel boot; text frames only, since LSP is JSON as text; session identity
per connection, which the one-server-instance-per-session model keys on; a configurable maximum
message size, because the 8 KB default measured on Jetty is orders of magnitude too small for an
`exeris/applyMutation` carrying a serialised `DomainMetadata` baseline; backpressure per ADR-043
obligation 4, parking the virtual thread and never queueing on the heap; and close codes, so an exit
without a shutdown is reportable as a protocol error the way stdio does it with exit code 1.

**Two shape questions settled with the consumer (2026-09-02), because Studio needs more than LSP
does.** LSP is a local process, one client, dying with its session; Studio is a browser — many tabs,
a network in between, and a client that cannot set request headers. (1) **Session identity stays per
connection and resumption is the consumer's**, because a kernel-owned resumable session concentrates
its cost in buffering the disconnect window, which is the on-heap queue obligation 4 forbids, and
without that buffer it resumes identity rather than the stream. (2) **The handshake is visible,
refusable, and refuses by default** — a WebSocket handshake is not subject to CORS, so a server that
ignores `Origin` is open to cross-site hijacking, and a browser cannot set headers, leaving `Origin`,
cookies, the subprotocol and the query as the only channels a consumer has. The two resolve together:
consumer-side resumption is possible only because the handshake is visible. TLS, keepalive and
`permessage-deflate` are configuration rather than contract and can move later.

**Ships `preview` at v0.12, deliberately, and that is not a hedge.** The merge gate below is a TCK
and a binding, and a contract test proves the shape is *honoured*, not that it *survives* — a
duplex, long-lived, per-connection protocol is exactly where a shape looks right under a TCK and
wrong under load. Promotion to `stable` is gated on benchmark evidence in `exeris-benchmarks`
(concurrent connection count, frame throughput, backpressure behaviour under a slow reader,
teardown of a dead peer), not on the TCK going green. Until that exists the label stays `preview`
and the stability matrix says so, so a consumer building on it in 1.0 knows what it is building on.

**Consequence recorded rather than discovered later:** LSP and Studio are therefore first-party
consumers of a `preview` surface for at least one release. That is the situation
[RFC-2026-09-02](rfc/RFC-2026-09-02-preview-spi-promotion.md) catalogues for seven Tier 2
capabilities, and it is worse here only in that the consumers are ours — which also makes the
migration ours to absorb rather than a customer's.

**Status (v0.12): DELIVERED — the full package, and it shipped `preview`.** [ADR-084](adr/ADR-084-websocket-provider-spi.md) ACCEPTED; `eu.exeris.kernel.spi.websocket` with `AbstractWebSocketExchangeTck`; the RFC 6455 frame codec (parser, writer, message assembler) in Core; and a Community binding — provider, embeddable server engine, HTTP/1.1 Upgrade handshake with an origin pre-filter, and a per-connection exchange running one virtual thread per connection with no queue in either direction. `docs/stability-matrix.md` carries the `…spi.websocket` row at `preview` since 0.12.0.

**Three limits the delivery does not hide**, all named in ADR-084 and now in `docs/support-matrix.md` and `docs/subsystems/transport.md` so an operator meets them before deploying: the engine is **embeddable, not bootstrapped** — `KernelBootstrap` starts no WebSocket subsystem *(superseded in the same milestone: ADR-084 Amendment A2 adds an opt-in `websocket` subsystem, default off)*; `keepAliveIntervalMillis` is validated by `WebSocketConfig` and read by nothing, and the read path parks without a timeout, so a server-originated ping has nothing to ride; and the handshake is **HTTP/1.1 Upgrade only** — Extended CONNECT (RFC 8441) appears nowhere in main sources, so an h2-to-kernel proxy has no upgrade path.

**What the milestone still owes it:** ADR-084 §10 gates promotion out of `preview` on benchmark evidence that lives in `exeris-benchmarks` and does not exist yet, and the provider is registered in `META-INF/services` while `CommunityProviderInventory` does not sweep it — so `listProviders` reports the kernel as having no WebSocket capability (see *Diagnostics: The Provider Inventory* above, whose denominator this delivery moved).

---

### Runtime: `CacheProvider` SPI — RFC Track Only

**Gap:** `DomainMetadata.cacheable` + `cacheRegion` + `cacheTtl` flags exist in v0.8 SDK but no generator wires application services to a cache layer, and the kernel has no cache primitive. Caching is a runtime hot path with plausible alternative drivers (in-process Caffeine vs Redis vs off-heap slab), qualifying as SPI candidate territory; but committing to an SPI contract without a real second-backend pull risks designing the wrong shape — Caffeine-only deployments would carry contract weight they never exercise.

**Owner:** Runtime / Performance subsystem.

**Resolution:** Open an RFC enumerating contract questions: read-through vs read-aside semantics, invalidation strategy (TTL-only vs key-level invalidate vs region-flush), `PrincipalContext` / `StorageContext` scoping (per-tenant cache regions), serialization shape for distributed backends, async vs sync `get` semantics on Loom (blocking-on-Loom is acceptable but the contract must be explicit), interaction with the existing `WatermarkManager` SHED_LOAD decisions. RFC stops at "RFC accepted with preferred shape called out"; SPI lands only when a concrete second-backend pull materializes (downstream consumer requesting Redis, or benchmark demonstrating off-heap slab win). Until then, generator emission for `cacheable` flag remains a tooling-only Caffeine wiring.

**Scope clarification — the cache seam is NOT KV-as-projection.** This `CacheProvider` entry is the **commodity cache seam**: a swappable, *backend-defined* store (Caffeine-class in-process vs Redis vs Hazelcast) with a coherence contract. It is a **different primitive** from the off-heap, log-*derived* last-value view tracked under v0.12 §"Runtime: KV-as-Projection" — that one is a *view on the Events log* (rebuilt from compacted replay), this one is an *independent cache the application reads and writes directly*. The two were previously conflated in this section; they must be designed as distinct contracts. The Community in-process backend here is an ordinary cache (heap or off-heap slab as an impl detail), **not** the Events-log projection.

**Binding-agnostic shape (same open-core pattern as Events `topic`, transport NIO/`io_uring`).** Specify a single `CacheProvider` SPI that is swappable across bindings exactly as K1 proposes for the Events `topic` seam: Community ships an in-process cache behind the SPI; enterprise / adapter bindings provide Redis / Hazelcast. Application code is written against the contract, not the backend. **Distributed invalidation rides the Events bus, not a separate channel:** a region flush / key invalidate is published as an event, so the cache seam reuses the multi-node substrate already in place rather than introducing a second coordination mechanism. For single-node deployments the in-heap `CommunityEventBus` is itself the channel — coherent invalidation with no Kafka dependency; Kafka is the multi-node path only (the Community binding must not require Kafka for correctness). K1 (`topic`) + `CacheProvider` + invalidation-over-events = one coherent multi-node story with zero new data-plane in the kernel.

**Coherence is a `[CONTRACT]` landmine.** Local (in-process) and distributed cache backends have *different* coherence semantics; if the SPI hides this, business code written against the contract is subtly wrong after a backend swap (a stale read that never happens on Caffeine surfaces under Redis). The RFC must resolve this one of two ways: make coherence an explicit part of the contract (stated staleness / read-after-write / invalidation guarantees the caller can rely on regardless of backend), or bind invalidation to the Events bus so coherence is delivered by the same mechanism on every backend. **The invalidation-over-events choice above does NOT discharge this** — corrected 2026-08-07 by [`RFC-2026-08-07`](rfc/RFC-2026-08-07-cache-provider-spi.md). The substrate cannot carry the guarantee: `InMemoryEventBus.publish` starts one virtual thread per handler and returns *before any handler runs*; the bus contract promises no ordering at all (`AbstractEventBusTck`: "No-Ordering by Design (ADR-049) … callers needing ordering use the durable log"); the in-heap bus cannot cross a node boundary; and the Kafka *bus* binding polls with `enable.auto.commit=true`, so a dropped invalidation leaves a permanently stale entry with no error anywhere. The ordered, manually-committed channel does exist — `KafkaEventLog` sets `enable.auto.commit=false` and ADR-049 gives the durable log per-stream total ordering — but that is a different channel from the bus, and conflating the two is what made the discharge look automatic. The RFC resolves this in favour of the first option: an **explicit declared staleness contract**, with the durable log rather than the bus as the channel if one is needed.

**Audit note (2026-06-22), CORRECTED 2026-08-07 by [`RFC-2026-08-07`](rfc/RFC-2026-08-07-cache-provider-spi.md).** The 2026-06-22 note speculated that the second-backend pull "may already be met" and named downstream dogfooding as the puller. Checked against source, it is **NOT met**, and the note is refuted on its checkable half. BudgetHQ — the active consumer, twelve backend poms declaring `exeris-kernel-community` / `exeris-spring-runtime-web` — has zero cache dependency in any pom, zero Spring Cache annotation, and zero Redis client code; it provisions a `redis:8-alpine` container that nothing connects to. Every place it touches caching it recorded a decision *against* a distributed cache, each with an explicit **drop trigger** (widget catalog: "p95 > 100ms OR > 1000 req/min per pod"; sync-service token cache: "when sync-service scales beyond single-replica"; gateway rate limiter: "in-memory is correct and does not require Redis"). A drop trigger is the opposite of a pull — it is the consumer stating in writing that the condition has not arrived, and those triggers are now the observable re-evaluation condition for this gate. The benchmark alternative is also unmet: `exeris-benchmarks` contains no cache or slab-cache benchmark, and its compose README advertises a redis fixture no compose file defines. One further downstream consumer is closed-source and not inspectable from the open tree, so no claim is made about it here — note only that the dogfooding gaps this ROADMAP records from that source contain no cache item.

**What survives of the note:** the kernel cache primitive is confirmed **ABSENT**, and the SDK flags are dead — in fact deader than recorded. Only `@ExerisDomain` reaches the source model; `@Graph`'s cache attributes are read and then discarded (`extractGraphMetadata` returns a `GraphMetadata` with no cache component to receive them) and `@Projection` is never extracted at all. The real surface is five annotations with three boolean names (`cacheable`, `cacheQueries`, `cacheReadModel`, `cached`, `cacheAggregates`) and two incompatible TTL encodings. The line citation `ExerisDomain.java:258,266,274` is two releases stale — current coordinates are `:370,378,386`.

**Status (v0.11): RFC DELIVERED — gate resolved, SPI gate stays CLOSED.** [`RFC-2026-08-07: Should the kernel own a CacheProvider SPI, and what coherence does it promise?`](rfc/RFC-2026-08-07-cache-provider-spi.md) recommends staying RFC-only because the second-backend pull is not met (see the corrected audit note above), and resolves the coherence-semantics requirement in favour of an **explicit declared staleness contract** — the "invalidation bound to the Events bus" alternative the original gate offered turned out not to be available.

**Merge Gate (as satisfied):** RFC accepted with the coherence-semantics contract resolved so a backend swap cannot silently change correctness; no kernel SPI commits in this gate (decision-only track). SPI implementation gate deferred to a future version, conditional on a real second-backend pull — **re-evaluate when one of BudgetHQ's own drop triggers trips**, not on a calendar and not on a recollection: widget-catalog p95 > 100ms or > 1000 req/min per pod, or sync-service scaling beyond a single replica. When it lands, distributed invalidation rides the ordered durable log, not the bus.

---

### Runtime: KV-as-Projection (Off-Heap, Log-Derived Last-Value View) — distinct from the `CacheProvider` cache seam

**Gap:** "KV as a view on the log" — last-value-per-key projection of a compacted stream — is the unification play and is **NOT** the `CacheProvider` cache seam above. The cache seam is a swappable commodity backend; KV-as-projection is an off-heap, deterministic, log-*derived* view that inherits the off-heap / zero-alloc thesis **only if** built on existing machinery rather than a heap map. Code audit (2026-06-22) found the substrate is **further from ready than it looks**:
- `ProjectionEngine` (`exeris-kernel-core/.../events/projection/ProjectionEngine.java`) is REAL but is a **single-aggregate fold over the live bus**: one `AtomicReference<S>` per projection (`Projection.java:55,127`), **heap-resident**, **no keyed / last-value-per-key state**, and **not driven by any `EventStreamReader` replay** (it folds the live subscription, so durable cross-restart rebuild is not wired).
- There is **no off-heap keyed store**: the `MemoryAllocator` slab layer (`exeris-kernel-spi/.../memory/MemoryAllocator.java`) provides buffer/slab primitives only and even names "projection-cache slabs" as a future use (`:114`), but nothing keyed is built on it.
- **Compaction is ABSENT everywhere** (audit): the Postgres outbox is append-only drained by forward polling with per-event delete; Kafka has no `cleanup.policy=compact` and the driver provisions no topic config at all.

So KV-as-projection needs **three net-new mechanisms, not one**: (1) **keyed projection state** (ideally off-heap on the slab layer — else it degrades to a heap `ConcurrentHashMap`, the commodity version that betrays the off-heap thesis); (2) **replay-driven rebuild** (a concrete `EventStreamReader` — today a skeleton, gated on the v0.10 Events ordering/concurrency fundament); (3) **store-side compaction** (keep-latest-per-key — the one genuinely new store mechanism). With these, `get` = O(1) read of current keyed projection state, `watch` = bus subscription, durability = replay of the compacted stream.

**Owner:** Events / Memory subsystem.

**Resolution:** RFC-track (paired with the `CacheProvider` RFC so the two seams are designed as **distinct** contracts, not collapsed). Specify a keyed projection variant (`ProjectionHandler` keyed by an ordinal / `StreamId` → off-heap slab-backed state), a compaction policy on the durable binding (Postgres keep-latest-per-key + Kafka `cleanup.policy=compact`), and the rebuild path over `EventStreamReader`. **Depends on the v0.10 Events ordering/concurrency boundary landing first.**

**Merge Gate:** RFC accepted distinguishing KV-as-projection from the cache seam; if implemented, `AbstractKeyedProjectionTck` covers keyed fold + compacted-replay rebuild + O(1) get; off-heap state asserted (no heap map on the hot path); compaction proven on ≥1 durable binding. Decision-only until the fundament lands.

See also: v0.10 §"Events: Log-Ordering & Optimistic-Concurrency Boundary" (the fundament); v0.12 §"Runtime: `CacheProvider` SPI" (the distinct cache seam).

---

**Status (v0.12): NOT STARTED.** The Merge Gate asks for an RFC that *distinguishes* KV-as-projection
from the cache seam, and no such RFC exists. `RFC-2026-08-07-cache-provider-spi.md` is the only
candidate and does not do it: both of its two occurrences of "projection" are about the SDK's
`@Projection` **annotation** and the metadata the processor never extracts, not about a keyed
last-value view over a compacted log. Checked rather than assumed, because the pairing in the
Resolution makes the cache RFC look like it discharges this one. Measured 2026-09-03.

---

### Persistence: `RowCursor` Has a Ruling and No Executable Half (ADR-080, surfaced 2026-08-28)

**Gap:** ADR-080 states what every `RowCursor` accessor returns, what it does with SQL NULL and an out-of-range index, and, for the converting accessors, the type domain it accepts. None of it is asserted. `AbstractRowCursorTck` checks three values and calls `getString` on **one** column whose SQL type each binding chooses for itself, which is precisely the hole the two implementations diverged into.

The fixture is a second obstacle, and it is the one that shapes the work. The only binding of that TCK, `CommunityRowCursorTckTest`, runs against **H2 in PostgreSQL compatibility mode** — an in-memory engine chosen so the suite runs in the default build. The measured type set is PostgreSQL 17 server behaviour: `bool` rendering as `t`, `bpchar` retaining its padding, `enum_send` as a text passthrough, `tsvector` and `pg_lsn` arriving as structured binary. H2 answers for a handful of those and has no opinion on the rest. **The type-set half of this contract is not reachable from the fixture that exists.**

**Owner:** TCK + Community persistence.

**Resolution:** split the widening by what each fixture can actually witness. The type-agnostic clauses — NULL per accessor, out-of-range uniformity, the undescribed-column path, flyweight identity — stay on the H2 binding and in the default build, because they hold for any engine. The type-set clauses (ADR-080 §5 items 1–3) need a PostgreSQL binding over Testcontainers, `@Tag("integration")`, in the persistence gate. Register `EX-PERS-5008` in `KernelErrorCodes` with its `rawArgs` layout for the refusal; add the accessor contracts to `docs/subsystems/persistence.md` and the behavioural note to `docs/stability-matrix.md`, since `spi.persistence` is `stable` and the API-diff gate compares signatures — a total function narrowed to partial has the same one.

**Merge Gate:** every Tier A row asserted through `getString` and its matching typed accessor; a mismatched typed accessor proven to widen where lossless and throw where not — `getInt` on `int2` must not return `809500672`; **at least one Tier C type proven to refuse rather than return**, which is the clause the whole decision rests on and the one that needs no implementation to test. Each assertion mutation-checked: an implementation that decodes unknown bytes as UTF-8 must redden the Tier C case, not just fail to be exercised by it.

**1.0 disposition:** 1.0-blocking. `spi.persistence` is declared stable, and this is the contract whose silence let two implementations answer differently without either being wrong.

**Status (v0.12): DELIVERED.** ADR-080 accepted in #379; the engine-independent half — NULL and column-index contracts across all thirteen accessors, in the javadoc and in `AbstractRowCursorTck` — in #381; the type set, the refusal and `EX-PERS-5008` in #382. **The fixture obstacle above turned out to be the smaller of two.** Probing pgjdbc before writing the refusal killed the intended design: `bool` (rendered) and `bit` (refused) are both reported as `Types.BIT`, so a JDBC type code cannot separate them, and a native `enum` arrives as `Types.VARCHAR` under the application's own type name, so no code and no OID range catches it — only a name set does, which is what ADR-080 had already ruled and what the measurement then justified. The larger finding was that the guarantee is not engine-portable at all: H2 renders `bool` as `TRUE` where PostgreSQL renders `t`, so §2 is scoped to the server the set was measured on, detected per result set, and stated in `persistence.md` rather than implied. Recorded because the entry above predicted a fixture problem and the real constraint was a contract-portability one.

---

### Security: A Route Policy Cannot Say "Not Mine" — the Missing Abstention and Combinator (ADR-061 follow-up, surfaced 2026-08-28)

**Gap:** `HttpRoutePolicy` occupies one provider slot, and `requirementFor` is contractually **total** — every `(method, path)` pair gets a non-null answer, with `null` treated as a policy defect that denies. That totality is right for a single policy and it is exactly what prevents two from coexisting. Whichever policy is bound must answer for the entire URL space, including the routes it knows nothing about, and there is no combinator to fold two answers.

The consumer this blocks is `exeris-tooling`. A generated policy derived from route and authorization annotations can describe the generated routes and nothing else; to be bindable at all it would have to take ownership of every hand-written route in the application and guess a stance for each. The available guesses are the same fail-open/fail-closed pair `unmatched()` already forces the application to choose — so the generated policy would answer a question the application had already answered, and silently overrule it.

**Owner:** SPI http + Core security. Consumer: `exeris-tooling`.

**Resolution:** an abstention — a `Kind` variant or a distinct sentinel requirement meaning *"this policy does not describe this route"* — plus a documented fold over an ordered list of policies. The fold's rules are the substance, not the sentinel: first non-abstaining answer wins, and **an all-abstain fold resolves to the application's declared `unmatched()` stance rather than to any default of its own**, so the choice stays made in one place. Requires an ADR-061 amendment, because it changes what "total" means in a contract whose totality is currently load-bearing.

**Merge Gate:** TCK case per fold outcome, including all-abstain proven equivalent to the declared unmatched stance and *not* to permit-all; a policy that abstains everywhere provably changes nothing about admission; the allocation-free property preserved across the fold.

**1.0 disposition:** 1.0-blocking for the generated-application story — the tooling half of ADR-061 cannot ship without it.

**Status (v0.12): DELIVERED.** `RouteRequirement.abstain()` is the sentinel and `HttpRoutePolicy.firstDeclared(policies, whenNoneDeclares)` is the fold; [ADR-061](adr/ADR-061-declarable-http-route-authorization-policy.md) amendment A2 records the change to what "total" means, and `docs/subsystems/http.md` and `security.md` carry the contract. `AbstractHttpRoutePolicyTck` covers the fold outcomes, all-abstain included, resolving to the application's declared unmatched stance.

**Two mutation findings kept, because both are about the test rather than the code.** A fold that never consults its policies reddened three cases only after the ordering case's fallback was changed from `authenticated()` to `permitAll()` — with `authenticated()` there, skipping every policy produced the same denial the winning policy would have, so the suite passed without the fold resolving anything. And removing the enforcer's abstention guard on its own reddens nothing: the switch arm returns the same outcome, so the two sites are redundant by design and the defect has to be mutated at both.

---

### Security: Every 401 Looks the Same, Including the One That Means "You Forgot to Bind a Provider" (surfaced 2026-08-28)

**Gap:** `RouteAuthorizationEnforcer` returns `RouteDecision.UNAUTHENTICATED` whenever the principal is absent. Three unrelated situations reach that branch and are indistinguishable afterwards:

- **no identity provider bound at all** — a deployment misconfiguration, in which *every* request to *every* authenticated route is denied;
- **the request carried no credential** — an ordinary client error;
- **a credential was presented and rejected** — expired, malformed, wrong issuer, or a JWKS endpoint that could not be reached.

The first is the one that matters, and it is the one the shared shape hides. A deployment that never bound a `TokenValidator` denies its whole authenticated surface, and on the wire and in the logs that is identical to a fleet of clients that all forgot their tokens — so it gets diagnosed against the clients. The third hides a different failure with the same trick: an unreachable JWKS endpoint degrades to "all tokens rejected", which reads as a credential problem rather than an outbound-connectivity one.

**Owner:** Core security.

**Resolution:** carry the reason on the decision — provider absent / credential absent / credential rejected — and keep it strictly kernel-side. The wire response must stay one 401 with one body, because telling an unauthenticated caller *why* they failed is a probe oracle. The reason belongs in JFR and in the diagnostics surface, where an operator can see it and a client cannot.

**Merge Gate:** a case per reason; the HTTP response proven byte-identical across all three; the emitted event proven different across all three. The second assertion is not optional — a fix that distinguishes the reasons by leaking them to the caller is worse than the collapse it replaces.

**1.0 disposition:** 1.0-recommended (operability).

**Status (v0.12): DELIVERED.** **The premise above was wrong in a way worth keeping.** The reasons did not merely go unrecorded — the JFR event's own `@Description` named `NO_PROVIDER` and `TOKEN_MISSING`, and nothing in the kernel emitted either, while the two it did emit (`PROVIDER_ERROR`, `PRE_AUTH_BRIDGE_ERROR`) were undocumented. `SecurityInterceptor`'s javadoc advertised a third pairing again, with a different error code than the one emitted. So this was not a missing distinction but an **advertised and undelivered** one, the same shape as the carried-and-unenforced `idleTimeoutMillis` earlier in this milestone: a name treated as evidence of a consumer. `SecurityDenialReason` now binds each reason to its error code (`EX-SEC-2001` = nothing to validate, `EX-SEC-2002` = validation attempted and failed), and the two dark sites emit. One of them was dark for a specific reason worth recording: the call site read `securityInterceptor != null && interceptRequest(...)`, so the method that knows why the denial happened never ran in the `NO_PROVIDER` case — an emit added inside it would have stayed dead.

---

### Test Coverage: Fourteen Skip Gates That Report Green (residue of #375, surfaced 2026-08-28)

**Gap:** eleven Community test files carry fourteen `assumeTrue` gates that skip on OpenSSL absence or a missing certificate/key pair. #375 closed the sharpest instance — four TLS carrier tests gated on a certificate directory that existed in no commit, no `.gitignore`, no script and no workflow, so the assumption never held and the tests had never executed anywhere, while reporting as passing in every build since they were written. The remaining gates are the same mechanism with a more defensible trigger: on a host without `libssl`, the test is genuinely unrunnable.

Defensible or not, the reporting is the defect. `assumeTrue` turns an environment gap into a passing summary line, so the build says the same thing whether the coverage ran or not — and TLS is a published capability, which makes "we do not know whether it was verified" the wrong answer.

**Owner:** Community crypto/transport tests + CI.

**Resolution:** two kinds, two treatments. Where the fixture can produce what it needs, produce it — `TlsTestCertificate` (#375) generates a self-signed RSA-2048 cert with an `IP:127.0.0.1` SAN into a `@TempDir` and removes the gate entirely. Where the gate is genuinely environmental, the test belongs behind a tag and a CI gate that **fails** when the environment is missing, rather than a skip that passes on a developer laptop and in CI alike.

**Merge Gate:** no Community test reports success on an assumption that silently failed; the TLS matrix asserts a **minimum count of executed tests** rather than a green summary, so a gate that starts skipping is a build failure and not a quieter build.

**1.0 disposition:** 1.0-blocking for the TLS claim. A skipped test is not evidence, and the OpenSSL/FFM path is a headline capability.

**Status (v0.12): PARTIALLY DELIVERED — three more gates removed, and removing them found the point of the exercise.**

#375 recovered four carrier tests. The same dead path — `../native-libs/certs`, in no commit, no `.gitignore`, no script and no workflow — gated **three further classes**: `CommunityTlsEngineBindTest`, `CommunityTlsFdOwnerContractTckTest` and `CommunityHttpBootstrapIntegrationTest`. On this machine the directory exists and is **empty**, which is how the gate can look plausible locally and still never hold anywhere. Reactor skips 21 → 18.

Two are recovered and green: five assertions that had never executed anywhere. **The third failed the moment it could run, and that is what a recovered test is for.** It had slept through two contract changes it could not be told about — ADR-074 made request authority mandatory, and it does not successfully speak TLS to its own server. Reverted out of this slice rather than disabled: a `@Disabled` would have converted a silent skip into a quieter one.

**What the follow-up starts from, so it does not start from scratch.** `CommunityHttpClientEngine` carries no TLS code of its own; TLS reaches it through `CommunityHttpTransportFactory`, which does read `transport.certPath` / `transport.keyPath` — the properties this test sets. `NativeTcpCarrier.createTlsEngineIfEnabled()` returns `null` unless the carrier holds both a `cryptoProvider` and a `cryptoConfig`, and that binding is a different path from the properties. So the premise is reachable and the gap is in crypto-to-carrier wiring on the client side, which may be a product gap rather than a test defect. That is its own PR.

**Still open:** the remaining gates are the genuinely environmental ones (OpenSSL probes, and socket file-descriptor access). The null-harness opt-out in `AbstractSecurityProviderTck$JwksKeyRotationContract` is its own entry, [Test Coverage: A TCK Contract A Binding Can Decline By Returning A Null Harness](#test-coverage-a-tck-contract-a-binding-can-decline-by-returning-a-null-harness-residue-of-the-fourteen-skip-gates).

**Status (v0.13): DELIVERED for the OpenSSL and file-descriptor gates — the matrix asserts an executed-test floor per class, and the Merge Gate holds as worded.** The floors are the counts measured on OpenSSL 3; the matrix holds the 4.0.0 leg to the same floors, so a leg that executes fewer tests fails. `.github/tls-matrix-floors.txt` names every class the `tls-openssl-matrix` job selects with the fewest tests it must have executed (tests minus skipped), a zero-skip marker where a skip is a gap, and a total; `.github/scripts/tls-matrix-floor.sh` reads the Surefire and Failsafe reports and fails a class that is below its floor, skipped when it must not, or has no report. A Core or Community TCK binding that skips by design (`CoreOffHeapTlsEngineTckTest`, `CommunityKernelCryptoProviderTckTest`: the cases that need an active file-descriptor-bound session, which name `OffHeapTlsEngineLoopbackIT`) has a floor instead of an exemption. The audit of every `assume*` gate in the Community tests found 23 distinct sites in 13 files: 14 are OpenSSL probes, and every class holding one is now selected and floored (six were not selected by any matrix step: `CommunityTlsEngineBindTest`, `CommunityTlsEngineLifecycleTest`, `CommunityTlsFdOwnerContractTckTest`, `CommunityKernelCryptoProviderTest`, `CommunityKernelCryptoProviderTckTest`, `NativeTcpTlsEstablishedOnceIntegrationTest`, and so were four more with the same probe: `CommunityHttpBootstrapIntegrationTest` and the three `NativeTcpClientServerE2e*IntegrationTest`s). Eight gate on whether the JVM exposes a `SocketChannel`'s descriptor to the test harness, which is an environmental property of the JVM flags, not of OpenSSL; each sits in a class that is floored, so a skip there is a build failure in the matrix. One (`NativeTcpCarrierBackendSelectionTest`) skips by selection, when the Core syscall seam is armed and the fallback-only path is therefore not under test; it needs no OpenSSL and is not part of the matrix.

**Worth recording as correct rather than fixed:** the three skips in `CoreOffHeapTlsEngineTckTest` name `OffHeapTlsEngineLoopbackIT` as where they are covered, and that test really runs — 5 tests, 0 skipped, in the default build, plus a dedicated failsafe step in CI. A skip that names its replacement is only as good as the replacement running; this one checks out and is the pattern to copy.

---

### Test Coverage: A TCK Contract A Binding Can Decline By Returning A Null Harness (residue of the Fourteen Skip Gates)

**Gap:** `AbstractSecurityProviderTck.JwksKeyRotationContract` asserts the key-rotation overlap window and the stale-fetch budget (ADR-012), but each case opens `createRotationHarness()` and calls `assumeTrue(harness != null, ...)`. A binding that does not override the method returns `null`, and the whole contract reports as skipped, which a build counts as green. The Community binding overrides it, so nothing is skipped today; the gap is that a binding can opt out of the contract without anyone choosing to. It is the same shape as the gates in [Test Coverage: Fourteen Skip Gates That Report Green](#test-coverage-fourteen-skip-gates-that-report-green-residue-of-375-surfaced-2026-08-28), one level up: the skip is in the contract rather than in the binding's environment.

**Owner:** TCK / Security.

**Resolution:** make the opt-out explicit and visible rather than silent: a binding declares that it does not support rotation (a method the contract reads), the declared opt-out is a named, reasoned abort, and a binding that neither supplies a harness nor declares the opt-out fails the contract. The alternative is to drop the null return and require every binding to supply a harness.

**Merge Gate:** no binding reports success on `JwksKeyRotationContract` by returning a null harness without having declared that it does not support rotation.

**1.0 disposition:** 1.0-recommended. The Community binding runs the contract, so the 1.0 claim does not rest on the gap; it matters to a third-party binding, which is exactly who the TCK exists for.

**Status (v0.13): NOT STARTED** — split from the Fourteen Skip Gates entry so that entry could close on what it covers.

---

### Quality: Thirty CodeQL Alerts, None Triaged (T1-16 residue, surfaced 2026-08-28)

**Gap:** thirty open alerts on the default branch — twenty-six `note`, four `warning`, none carrying a security severity. By rule: `java/unused-parameter` ×9, `java/uncaught-number-format-exception` ×8, `java/local-variable-is-never-read` ×5, `java/constant-comparison` ×3, `java/ignored-error-status-of-call` ×3, `java/dereferenced-value-may-be-null` ×1, `java/internal-representation-exposure` ×1.

The count is the smaller problem. None of the thirty has been triaged to *fix* or *dismiss with a reason*, so the number carries no information — an alert nobody has read and an alert deliberately accepted are the same row, and the next genuinely interesting finding arrives into a list already at thirty.

Read first, and not because of severity: the eight `uncaught-number-format-exception` are **cron-expression parsing** in `CommunityCronSchedule` (4) and **migration-version parsing** in `CommunityPersistenceMigrationRunner` (3), plus one test. Both parse externally supplied text — an application's schedule string, a migration filename — and both would surface a raw `NumberFormatException` where this kernel's exception policy says a coded `ExerisKernelException` with a `rawArgs` layout belongs. That is a contract question wearing a lint finding's clothes.

**Owner:** cross-cutting; the parsing pair is Community scheduling + persistence.

**Resolution:** triage all thirty to fix-or-dismiss-with-written-reason. One dismissal is already known and recorded in this document (v0.7 §"Cross-Cutting: v0.6.0 PR Review Follow-ups", PERF-063: `CLQ.offer` is always-true by contract, and the ignored return is deliberate) — it should be dismissed in the tool with that reason rather than re-derived by the next reader.

**Merge Gate:** zero untriaged alerts; every dismissal carries a reason a reader can check; the parsing findings resolved as a contract decision (typed exception or documented pass-through), not silenced.

**1.0 disposition:** 1.0-recommended.

**Status (v0.12): DELIVERED — thirty triaged, thirty dismissed with a written reason, zero code changes.**

**The entry's own reading of the parsing alerts was wrong, and that is the useful part.** It called the eight `uncaught-number-format-exception` findings "a contract question wearing a lint finding's clothes". Read at the sites, they are not one group and none is a contract gap. The four in `CommunityCronSchedule` are enforced where it cannot be bypassed: `JobTrigger.Cron`'s **canonical constructor** calls `CronSyntax.requireValid`, which reaches `CronFieldBounds.parseNumber` for every numeric position `fillTerm` later re-parses, and `parseNumber` rejects empty, over-two-digit and non-digit input *before* its own `Integer.parseInt` — so the value `fillTerm` sees is one or two digits and can neither fail to parse nor overflow. The three in `CommunityPersistenceMigrationRunner` take their groups from `V(\d+)\.(\d+)\.(\d+)__`, so only overflow could throw and a filename would need a nineteen-digit version component. The eighth is a test parsing its own fixture.

**Seven of the thirty had a single cause, and it is about the analyser rather than the code:** CodeQL does not model **unnamed variables** (JEP 456). Five are record deconstruction patterns (`case JobTrigger.FixedInterval(Duration _, Duration interval)`) and two are lambda parameters (`(_, throwable) ->`); `_` is the language's way of saying *deliberately unused*, so acting on them would mean naming a variable in order not to use it. Expect the count to regrow as the codebase uses the feature more.

**Two more groups were correct code the analysis cannot see through.** The three `constant-comparison` findings are the canonical `Condition` wait loop — `signals` is guarded by the class's `ReentrantLock`, which `await()` releases and reacquires, so another thread mutates it between the comparison and the re-check; the comparison is constant only to an analysis that does not model that release. Seven `unused-parameter` findings sit on declarations with no body — interface methods, an abstract TCK hook, a no-op default, a test stub — where a parameter is contract surface precisely because nothing reads it.

**Method note worth keeping.** Alerts are computed on `refs/heads/main`, so their line numbers belong to that commit and not to the development line. Reading `CommunityPathFinder` on `development/0.12.0` pointed at unrelated lines and would have produced a confident wrong verdict; the same trap the Dependabot sweep recorded. Read the flagged file at the alert's own `commit_sha`.

**The whole thirty, by rule, because this entry is the record.** The GitHub dismissal comment is capped
at 280 characters, so a reason that does not appear here does not appear anywhere a reader can check.

| Rule | Count | Why it was dismissed |
|---|---:|---|
| `java/unused-parameter` | 9 | Two are unnamed lambda parameters (`(_, throwable) ->`); seven sit on declarations with no body — interface methods, an abstract TCK hook, a no-op default, a test stub — where a parameter is contract surface precisely because nothing reads it |
| `java/uncaught-number-format-exception` | 8 | Four gated by `JobTrigger.Cron`'s canonical constructor; three bounded by a digits-only regex; one a test parsing its own fixture (above) |
| `java/local-variable-is-never-read` | 5 | Record deconstruction patterns with unnamed components (`case JobTrigger.FixedInterval(Duration _, Duration interval)`) — JEP 456 again |
| `java/constant-comparison` | 3 | The `Condition` wait loop (above) |
| `java/ignored-error-status-of-call` | 3 | `frontier.offer(...)` ×2 and `candidates.offer(...)` in `CommunityPathFinder`, all on **unbounded** queues, where `offer` never returns `false` — the boolean exists for the bounded contract. Same disposition PERF-063 recorded for `CLQ.offer`, now stated for these three sites rather than inherited from a cross-reference to a different one |
| `java/dereferenced-value-may-be-null` | 1 | `CommunityS3DownloadHandle`: `remaining` is `0` when `body` is null and the method returns `-1` on `remaining <= 0` before the dereference. The correlation runs through a local, which is what the analysis does not carry — and a future guard loosened to `< 0` would make the path live, which is the one thing worth remembering about it |
| `java/internal-representation-exposure` | 1 | `FlowSnapshot` defends both directions — the compact constructor copies all three array components in, and all three accessors copy out |

**One withdrawn finding, kept because the method failure is the lesson.** I first read that last row as a
real defect: `opaqueState` not defensively copied, immutability guaranteed on the way out and not on the
way in. It came from a `grep … | head -12` that cut the output one line before the third
`Arrays.copyOf`, and I read the truncation as absence. The duplicate line my "fix" produced is what
exposed it. Three instances of that shape landed in one milestone — a `git checkout` restoring an
unstaged file, a field-extraction pattern silently matching nothing, and this — and the common defence
is the same: check the side effect, not the exit code.

**Zero code changes, and that is the outcome rather than an omission.** The triage's product is that the count now carries information: an alert nobody has read and an alert deliberately accepted are no longer the same row. The GitHub dismissal comment is capped at 280 characters, so the reasoning lives here and the comment points at it.

---

### Repo Hygiene: Fifty-Six Remote Branches (Stream A residue, surfaced 2026-08-28)

**Gap:** fifty-six branches on the remote, the large majority merged feature branches from v0.9 through v0.12 that were never deleted after their PR landed. The cost is not storage — it is that `git branch -r` no longer answers "what is in flight", and the repository's own rule that a merged branch is never reused is enforced by nothing but the reader's memory of which ones are merged.

**Owner:** repo maintenance.

**Resolution:** delete every remote branch whose tip is an ancestor of `main`, `development/0.12.0` or `preview`; enumerate the remainder with a one-line disposition each, since a branch that is neither merged nor explained is the case worth finding. Note that several long-lived local worktrees track branches in this set — prune those in the same pass so the working tree and the remote agree.

**Merge Gate:** every remaining remote branch has an open PR or a written reason.

**1.0 disposition:** 1.0-recommended; hygiene, not a release blocker.

**Status (v0.12): PARTIALLY DELIVERED — and the Resolution above would not have done it.** Re-counted rather than re-quoted: `git ls-remote --heads origin` returns **20**, of which six are permanent (`main`, `preview`, `gh-pages`, `development/0.12.0`, plus `development/0.11.0` and `development/0.7.1`) and three are research branches kept deliberately. The heading keeps its number because 56 was the count on the day it was surfaced.

**The Resolution's rule is unexecutable in this repository, which is worth more than the count.** It says to delete every remote branch whose tip is an ancestor of `main`, `development/0.12.0` or `preview` — and every PR here squash-merges, so a merged branch's tip is **never** an ancestor of its target. `git branch -r --merged origin/development/0.12.0` returns **one** branch out of twenty. Applied literally the rule deletes almost nothing and reports the repository clean, which is the same trap this document already records one section over for counting commits ahead: compare by content or read PR state, never by ancestry.

**The half the entry did anticipate has drifted the other way.** It asks to prune the long-lived local worktrees in the same pass. There are now **49 of them against 20 remote branches**, nearly all clean and sitting on branches whose PRs have merged — so the disagreement between the working tree and the remote is now larger than the remote-side mess the entry was opened about.

---

### HTTP: The Kernel's Client Has Never Reached the Kernel's Server Across a Process Boundary (surfaced 2026-08-29)

**Gap:** every HTTP test in this repository runs in one JVM. Three use `ProcessBuilder`: two spawn `openssl req` to *generate a certificate*, and the third — `DiagnosticsCliShadedJarIT` — spawns a **child JVM** and talks NDJSON to it over stdio, to prove the shaded CLI artefact runs. None stands up an HTTP peer, so the combination an operator actually deploys, two kernels on a socket, is asserted nowhere here. That third one is worth knowing rather than dismissing: the mechanics of launching a kernel in a child process and driving it from the test already exist in this tree, so the missing test needs a fixture pattern that is present, not one that has to be invented.

The coverage is asymmetric in a way that explains how this survived. A kernel **server** against an external driver is well covered — the benchmark harness drives it with `wrk`/`h2load` and has published TLS cost figures, which is what makes the server path credible. A kernel **client** against a kernel **server** is covered too, but only *in-process*, by `AbstractHttpProviderLoopbackTck`. The diagonal — kernel client, kernel server, separate processes — has no coverage of any kind, and it is the one where a defect could hide behind shared JVM state: one allocator, one reactor pool, one `ScopedValue` scope, no real socket teardown between peers.

**Owner:** Community http + testkit.

**Resolution:** an integration test that boots a server in a child JVM and drives it from the kernel's own client in the parent, over plaintext and TLS. Multi-peer belongs in the same test rather than a separate one: ADR-074 made one client dial several peers, and *that* case is already asserted in-process (`AbstractHttpProviderLoopbackTck` runs a default and an addressed server and dials the second by authority), so the cross-process version is about the socket and lifecycle, not about the addressing contract.

**Merge Gate:** the child process is a real kernel boot, not a stub server; the test fails rather than skips when the child cannot start; plaintext and TLS both asserted, since the in-process control shows they fail differently.

**1.0 disposition:** 1.0-recommended. The server path's credibility rests on the benchmark harness, which is outside this repository and does not gate merges.

**Status (v0.12): NOT STARTED.**

---

### HTTP: A Client Built Through `KernelBootstrap` Is Not Covered, and One Test Found It (surfaced 2026-08-29)

**Gap:** `CommunityHttpBootstrapIntegrationTest.httpSubsystemServesHealthEndpointOverTls` fails, and it fails for a reason no other test can reach. It had been dark since it was written — gated on `../native-libs/certs`, a path in no commit — and #387 removed that gate for its two siblings while leaving this one out, because recovering it exposed a live failure rather than a stale assertion.

What is ruled out, empirically rather than by reading:

- **Not TLS.** The same test with plaintext on both sides also fails, with `Transport receive timeout` instead of `empty HTTP response`.
- **Not the path.** `/health` is served by `CommunityHttpHealthRoutes`, and a sibling test in the same file fetches it from the same server with a raw socket and gets `200`.
- **Not addressing.** ADR-074's `defaultAuthority` was missing and is a real defect in the test — `AbstractHttpProviderLoopbackTck` carries a comment describing exactly this trap — but supplying it does not fix the failure.
- **Not the client in general.** `AbstractHttpProviderLoopbackTck` drives the same client against the same server successfully, including the multi-peer case.

What is left is the one structural difference: the loopback TCK builds engines directly through `provider.createServerEngine` / `createClientEngine`, while this test builds the client **inside `KernelBootstrap.boot(...)`**. That path differs concretely — with the kernel booted, `KernelProviders.MEMORY_ALLOCATOR` is bound, so `resolveDeps` hands the client the kernel's allocator and sets `closeAllocatorOnClose = false`; outside a boot the client creates its own. So the untested combination is *client-through-bootstrap*, not *client against server*.

**Owner:** Community http.

**Calibration — and the reassuring half of it does not hold.** The natural read was "the loopback TCK passes, so a client defect is unlikely". Measured: `CommunityHttpProviderLoopbackTckTest` never touches crypto, so `KernelProviders.CRYPTO_PROVIDER` is unbound there and the client it exercises is **plaintext**. The TCK has never run a TLS client at all, so its passing says nothing about the path that fails here. A client defect is therefore *more* plausible than the TCK's green suggested, not less.

**And the client cannot be asked for plaintext.** `NativeTcpTransportProvider.resolveCryptoConfig` returns `CryptoProviderConfig.tcpClient()` for **every** `CLIENT`-mode transport, unconditionally, and `createTlsEngineIfEnabled()` arms whenever a crypto provider is bound. So a kernel that booted the crypto subsystem makes every outbound HTTP call TLS, whatever the peer speaks — there is no knob and no per-request choice. That is a finding in its own right, and it also invalidated this entry's first control experiment: removing the server's cert did not produce a plaintext pair, it produced a TLS client against a plaintext server, which is why that run timed out instead of failing the way the TLS run does.

Two subordinate hypotheses were tested and excluded: the client running inside the boot `ScopedValue` scope (it fails identically on a detached thread), and the client sharing the kernel's bound `MemoryAllocator` (same).

**Merge Gate:** the recovered test passes over TLS and plaintext without a skip gate, or the client defect it exposes is fixed with its own TCK case for the bound-allocator path.

**Status (v0.12): NOT STARTED** — the cert gate in that one file is still live, and is the last of the four #375 identified.

### HTTP: Outbound TLS Was a Consequence of Another Subsystem Starting (surfaced 2026-08-29)

**Gap:** the server decides TLS from material it was given — certificate and key present means TLS. The client decided it from its surroundings: `NativeTcpTransportProvider.resolveCryptoConfig` handed **every** `CLIENT`-mode transport a `CryptoProviderConfig.tcpClient()`, unconditionally, and the carrier armed whenever a crypto provider happened to be bound. So a kernel that booted the crypto subsystem to serve HTTPS **could not make a plaintext outbound call at all**, and nothing reported it — the request simply never completed.

Two things kept it invisible. Nothing in the tree makes an outbound call from a crypto-booted kernel, and `AbstractHttpProviderLoopbackTck` — the suite that would seem to cover the client — never touches crypto, so the client it exercises is plaintext and its green says nothing about this path.

**Owner:** Community transport.

**Resolution:** `exeris.transport.tls` as an opt-out for every mode, and **each side keeps the signal it actually has**. Keying both on crypto material was tried first and the tree refused it: the TLS end-to-end tests build the server with a certificate and the client with `null, null`, and both speak TLS. A client holding no server material is the normal shape, not a gap — so material gates a server and cannot gate a client, and the attempt broke three previously-green suites, which is a clearer statement of the rule than any argument. TLS therefore stays on wherever the transport can do it, and what changes is that the client's answer is a stated default with a way out instead of a consequence of another subsystem starting that nothing could override. `-D`-only, with the reason at the site: the provider is handed a `TransportConfig` and no `ConfigProvider`, and adding a component to that SPI record for a boolean costs more than the knob is worth mid-milestone — the category ADR-071 already named for its siblings.

**Merge Gate:** both directions in one test, because either alone proves nothing — the opt-out reaches a plaintext peer and returns `200`, **and** the default still arms TLS so the same peer yields nothing. The second assertion also pins the default the TLS end-to-end tests depend on. Half-configured material stays a boot failure whatever the override says.

**Follow-on, and it is a decision rather than a patch.** The better mechanism is a **scheme on the dial address** (`https://host:port`), opt-in, giving per-request choice and letting one engine call an HTTPS peer and a plaintext one — covering the server too, and plausibly per-route rather than per-transport, which is where it would meet the route-policy surface (ADR-061). It stays out of this fix because it changes the authority format on `HttpRequest`, which is `stable`, and touches `Host` derivation, SNI and ADR-074 §4. Keeping it opt-in is what lets the default path above stay as it is.

**Status (v0.12): DELIVERED.**

### TCK: The HTTP Limit Family Is Enforced by Community Tests Only (surfaced 2026-08-31)

**Gap:** seven of `HttpConfig`'s limit components — `maxRequestBodyBytes`, `maxResponseBodyBytes`,
`maxRequestHeaderCount`, `maxRequestHeaderSize`, `maxHeaderBlockSize`, `maxHeaderListSize`,
`maxStringLiteralSize` — are SPI surface asserted **nowhere in `exeris-kernel-tck`**.
`AbstractHttpClientEngineTck` and `AbstractHttpServerEngineTck` both already take an `HttpConfig`,
and both cover only engine identity, lifecycle and (client-side) peer addressing. Nothing obligates a
second implementation of either engine to honour a ceiling an operator set. The Community engines do
honour them and are tested for it, so the behaviour is correct today and unowned tomorrow.

This is not the settled pattern it resembles. The eighth limit, `maxConnections`, got exactly this
coverage one PR earlier — `AbstractTransportEngineTck.createEngineWithConnectionCeiling`, T1-7 —
at the transport layer where ADR-081 put its enforcement. The repo's most recent precedent is
therefore the opposite of this gap, which makes the HTTP family the deviation rather than the norm.

**Why T1-8 did not close it:** the assertion needs a peer that serves an oversize response, and
neither engine TCK has a server fixture — `AbstractHttpProviderLoopbackTck` is where one lives.
Adding one for a single key would leave the other six behind it, so the unit of work is the family.

**Owner:** TCK.

**Merge Gate:** a limit case in each engine TCK, mutation-checked against an implementation that
reads its ceiling and never applies it — that is the shape a green suite must be able to redden.
Per direction, not per key: request-side truncation and response-side truncation are different code
in every implementation, and a case proving one says nothing about the other.

---

---

**Status (v0.12): NOT STARTED.** The limit family is still enforced by Community tests only: the 13
files of `exeris-kernel-tck`'s `contract/http` package contain **no** reference to
`maxRequestBodyBytes`, `maxResponseBodyBytes` or `maxRequestHeaderSize`, so a second engine could
ignore every one of them and pass the shared suite. Measured 2026-09-03.

**Status (v0.13): PARTIAL.** The three HTTP/2 header keys — `maxHeaderBlockSize`,
`maxHeaderListSize`, `maxStringLiteralSize` — are asserted on the wire by
`AbstractHttp2HeaderLimitTck`, bound for Community by `CommunityHttp2HeaderLimitTckTest`, with a case
at and over each limit. The other four — `maxRequestBodyBytes`, `maxResponseBodyBytes`,
`maxRequestHeaderCount`, `maxRequestHeaderSize` — remain unasserted: `AbstractHttpClientEngineTck`
copies them into the configuration it builds and no case observes them.

---

### Build: The SPI Gate's Baseline Is Hardened On One Line And Not The Other (surfaced 2026-09-01)

**Gap:** the GA line picks its `spi-api-diff` baseline with a strict
`^v[0-9]+\.[0-9]+\.[0-9]+$` filter and `sort -V`, and carries a long comment saying why: the bare
`v*` glob it replaced sorts `v0.11.0-preview` **above** `v0.11.0` under `--sort=-v:refname`
(measured), so one suffixed tag would have made this line diff its SPI against a tree that is not its
ancestor. The `preview` branch still runs the unhardened form — `git tag --sort=-v:refname --list
'v*' | head -1`.

**It is not failing today, and that is the whole hazard.** Both forms currently select `v0.11.0`,
because the preview line tags `preview/vX.Y.Z`, which `--list 'v*'` does not match. The GA line's own
comment names that convention and then says the quiet part: *"a naming convention nobody can enforce
is not a guard — this is."* The preview line has the convention and not the guard.

**A second question the port does not answer.** Preview's gate compares preview's SPI against the
**GA** tag, not against `preview/v0.11.1`. A preview PR is therefore gated on the convergence delta
rather than on whether it broke the preview line's own published surface — which is the question
`--fail-on-stable` is being asked to decide on that branch. It reports `stable-breaks=0` today only
because JEP 401 makes adding `value` binary-compatible, so the sweep that most distinguishes the two
lines happens not to move any signature. That is working by a property of the feature, not by design.

**Owner:** build/CI.

**Resolution:** port the strict filter to `preview` (mechanical, and the same class of drift as the
churn instrument and the action pins — a fix made on one line and not carried). Then decide,
separately, which baseline that line's gate should use; both readings are defensible and the gate can
only fail on one.

**Merge Gate:** the two branches' baseline selection is either identical or differs for a reason
stated at the call site.

---

**Status (v0.12): DELIVERED.** The Merge Gate asked that the two branches' baseline selection be
either identical or differ for a stated reason. It is now **byte-identical** — both `main` and
`preview` run `git tag --list 'v*' | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -1`, so the
preview line diffs against the GA tag by the same strict filter and a `preview/`-prefixed tag cannot
be selected as a baseline on either. Verified by diffing the two workflow files at the cut,
2026-09-03.

---

### Documentation + Standards: binding rules that nothing ran, and prose nothing checked

**Gap:** ADR-085 made a set of documentation standards binding, and no gate ran any of them. A pull
request could contradict a standard and nothing would say so. Separately, the published Javadoc is
part of the artifact and had never been audited against the code: SPI sentences had drifted into
reporting what one binding happens to do, which reads as accurate, passes every other gate, and
ships to Maven Central as the contract. Two subsystems that shipped in this milestone — websocket
and diagnostics — had no page in `docs/subsystems/` at all.

**Owner:** documentation, with the SPI and Community module owners for the Javadoc halves.

**Resolution (v0.12):** `guardrails.yml` calls five reusable workflows from `exeris-systems/.github`
— frontmatter and registry, commit format, pull-request body, the ADR-085 §J.33 documentation
review, and the §F.21 Javadoc gate (#452). Every measured module reached 0 doclint errors and 0
warnings (#456, #464, #465, #469) with all 374 `javap` dumps byte-identical, and
`spi-contract-blindness-check.sh` fails a build on a contract sentence that describes a binding.
The prose was audited against the source rather than proofread — 156 corrections across 24 living
documents, then adversarial re-reading (#474). The agent layer became vendor-neutral with an L0
runtime layer beneath it (#449, #478). `docs/subsystems/` gained the websocket and diagnostics pages
(#481, closing #477).

**Merge Gate:** the five workflows run on every pull request, and the release notes state what each
gate does and does not cover.

---

**Status (v0.12): DELIVERED, and three limits are recorded rather than left to be discovered.**

1. **Two of the five guardrails are required nowhere.** The `development/0.12.0` ruleset requires
   `docs / docs-lint`, `javadoc / javadoc-gate` and `docs-review / publish / verdict`, and `main`'s
   requires the verdict; the commit-format and pull-request-body checks annotate a pull request and
   still permit a green merge. Making either required is a ruleset change.
2. **Two of seven modules are gated.** The `javadoc-gate` profile exists in `exeris-kernel-spi` and
   `exeris-kernel-tck` only. Core, Community, the testkit, the Kafka driver and the diagnostics CLI
   are at 0/0 and held there by nothing, and the release jar still builds with `doclint none` so that
   publishing never depends on the state of ungated prose.
3. **The backfill is half done.** Of the 120 files the gate reads, 54 carry no frontmatter — warnings
   in `ramp`, errors in `strict`, which is why CI runs `ramp`. Of seventeen `subsystem` pages, the
   two added for websocket and diagnostics carry the four required sections and the other fifteen do
   not, which is why CI passes `--no-section-check`.

---

### HTTP: A Stream Route Behind a Wrapping Handler Is Unreachable (root cause of finding T23, surfaced 2026-09-26)

**Gap:** `CommunityHttpStreamDispatcher#resolveStreamHandler` resolved a stream route only when the
handler bound to `HttpKernelProviders.HTTP_SERVER_HANDLER` was an `HttpRouter` instance, and served
every other handler respond-once. A generated application binds a forwarder over its router, and has
to: the router is built inside the boot callback, after the HTTP subsystem has read the slot. So on
a real boot none of its stream routes resolved, whatever `RuntimeComponents.decorate` returned — a
`GET {base}/stream` reached the by-id route with the id `stream`, and a per-action stream `POST`
answered `404`. A wrapper that adds bindings of its own, such as a tenant or a storage context, lost
the router's stream routes the same way. Nothing showed it: every kernel stream test handed the
dispatcher a real `HttpRouter`, and the generated boot guard checked the forwarder's slot rather
than the handler the kernel sees. Reported by a downstream Entity-First consumer as finding T23 (see
v0.10 §"HTTP: Generated-App Boot-Path Reachability").

**Owner:** HTTP subsystem (the SPI stream-resolution contract, the Core router and the Community
dispatcher). The generated
forwarder, its boot guard, the EV1 stream scaffold and the kernel pin are `exeris-tooling`'s.

**Resolution:** an SPI contract, `eu.exeris.kernel.spi.http.StreamRouteResolver` (`preview`), that
`HttpRouter` implements and a wrapper implements by delegating; a driver resolves stream routes
through it on the bound handler ([ADR-043](adr/ADR-043-kernel-http-streaming-spi.md) Amendment A1).
`StreamMatch` becomes a top-level SPI record so that a handler which is not a router can return one.
Both are SPI because drivers consume the interface and applications and generated code implement
it; `AbstractStreamRouteResolverTck` holds the contract. A wrapper extends its
own bindings to a stream by wrapping the handler it gets back and forwarding the parameters; no kernel
hook is needed, because `ScopedValue` bindings are lexical. The tooling half: the generated
forwarder implements the interface; the boot guard probes `resolveStream` for every generated
stream route instead of testing the slot's class; an EV1 stream handler receives the event bus
through its constructor, because a stream's thread carries no boot binding; and the kernel pin
moves to 0.12.

**Merge Gate:** the dispatcher resolves through the interface for a handler that is not an
`HttpRouter`, with a mutation back to the concrete-class test turning the cases red; a real-boot SSE
test binds a forwarder, never the router; the SPI change is additive and classified `preview`, with
an `Abstract*Tck` bound by Core and Community and red against a mutation of each binding; ADR-043 is
amended.

**Status (v0.12): DELIVERED kernel-side.** `CommunityHttpStreamDispatcher#resolveStreamHandler`
resolves through `StreamRouteResolver`, pinned by `CommunityStreamResolutionDelegationTest` and, over
a real boot with a forwarder of the generated application's shape bound, by
`GeneratedAppStreamRouteReachabilityIntegrationTest`, which runs untagged in the default build; a miss
through a forwarder allocates nothing unless its method has a stream route and its path carries a
query string (`StreamResolutionMissAllocationTest`); `spi-api-diff` against the `development/0.12.0`
base reports two added `preview` types and no break (`stable-breaks=0`, `preview-breaks=0`).
Generated applications stream once a tooling release built on kernel 0.12 or later ships the
resolving forwarder and the constructor-injected event bus. HTTP/2 serves no stream route (next
entry). The Enterprise HTTP engine serves none either: its streaming binding, which resolves
through the same interface when it is built, is an `exeris-kernel-enterprise` obligation (ADR-043
Amendment A1, Scope).

---

### HTTP Client: `KernelWebClient` Cannot Send `PUT` (#579, surfaced 2026-09-26)

**Gap:** `KernelWebClient` declared `get`, `getList`, `post`, `patch` and `delete`, while
`HttpMethod.PUT` exists in the SPI and the kernel router matches methods exactly. A generated
application serves update on `PUT` and publishes it in its OpenAPI document; its generated Java client
wraps `KernelWebClient` and so sent `PATCH`, which the router answers with not-found. Reported by
`exeris-tooling` (tooling ROADMAP T58), whose route-parity test pins that mismatch as its one
exemption.

**Owner:** HTTP subsystem (the Core client facade). Switching the generated client to `put` is
`exeris-tooling`'s.

**Resolution:** `put(String, Object, Class)` with `post`'s and `patch`'s contract.

**Merge Gate:** a round trip over a real server engine, a round trip through an `HttpRouter` route
registered on `PUT` that `PATCH` does not reach, and the null-body rejection; a mutation sending
`PATCH` from `put` turns the round-trip cases red.

**Status (v0.12): DELIVERED.** `KernelWebClientIntegrationTest` covers all three; with `put` sending
`PATCH`, exactly `putRoundTrip` and `putReachesARouteRegisteredOnPut` fail.

---

### HTTP: Stream Routes Are HTTP/1.1-Only (h2 via ALPN, h2c) (surfaced 2026-09-26)

**Gap:** ADR-043 decided that SSE "rides the existing HTTP/1.1 + h2 server"; Community resolves
stream routes on its HTTP/1.1 path only. `CommunityHttp2SessionProcessor` has no stream resolution,
so a request for a stream route that arrives over HTTP/2 goes to `handle` and is answered by
whichever respond-once route matches its path, or `404`. A connection reaches HTTP/2 with or without
TLS. With TLS terminated by the kernel, `CommunityAlpnSelector#selectCallback` selects `h2` whenever
the client offers it and `http.maxVersion` permits HTTP/2, so a browser `EventSource` over
kernel-terminated TLS is on HTTP/2 unless the listener is capped at HTTP/1.1. On a connection
without TLS, an `h2c` upgrade or a prior-knowledge HTTP/2 preface
is handed to the HTTP/2 session before stream resolution runs. Workarounds today: terminate TLS
upstream and speak HTTP/1.1 to the kernel, or set `http.maxVersion=HTTP_1_1`, which disables both
of those paths to HTTP/2 and keeps a TLS listener from selecting `h2`.

**Owner:** HTTP subsystem (the Community HTTP/2 session and the Core SSE engine).

**Resolution:** resolve stream routes in `CommunityHttp2SessionProcessor` through the same
`StreamRouteResolver`, and give the stream engine an HTTP/2 path: a response `HEADERS` frame, then
`DATA` frames per event, with the stream's flow-control window as the credit `emit` parks on.
ALPN selection honours `http.maxVersion` as of 0.13 (#533), so a deployment keeps its TLS clients
on HTTP/1.1 by setting it.

**Merge Gate:** a client that negotiates `h2` over TLS receives a `text/event-stream` response and
one event per `emit`; the backpressure park is exercised against the HTTP/2 flow-control window; a
request over `h2c` resolves the same route.

**Status (v0.12): OPEN.** Recorded by ADR-043 Amendment A1 as an unmet part of the Decision's
"HTTP/1.1 + h2", not a narrowing of it.

**Status (v0.13): DELIVERED.** A listener's ALPN answer follows `http.maxVersion` (#533), outbound
HTTP/2 flow control is delivered, and Community resolves and serves stream routes over HTTP/2. The
merge gate is held by `CommunityHttp2StreamRouteIntegrationTest`, which reads a stream route over TLS
with ALPN `h2` and over prior knowledge, and by `Http2StreamRouteTest` and
`Http2ConnectionWriterTest`, which exercise the park on the HTTP/2 flow-control window and every
interleaving of a window change with a parking emitter. `CommunityHttp2cStreamExchangeTckTest` binds
`AbstractHttpStreamExchangeTck` over HTTP/2 and runs on demand with the `stream-loopback` group.

---

### Persistence: The Reference Shared-Scope RLS Policy Admits Cross-Tenant Delete and Re-Own (#580, surfaced 2026-09-26)

**Gap:** the conforming policy `RlsConnectionInterceptor`'s Javadoc publishes for the shared-scope
tier was one policy with no `FOR` clause: `USING (tenant OR shared_scope) WITH CHECK (tenant)`. In
PostgreSQL that `USING` also decides which rows `UPDATE` and `DELETE` reach, so a tenant deleted a
partition-mate's shared row and re-owned one with `UPDATE … SET tenant_id = <self>`, which the pinned
`WITH CHECK` accepts. ADR-012 §4b.4 forbids both. `AbstractSharedScopeAccessMatrixTck` had one write
cell, a forged insert, so the suite and its Community binding, which installed the same policy, could
not see it. Reported by `exeris-tooling`, which emits the per-command shape and needed the kernel
reference and TCK to match it (tooling ROADMAP T29 slice B).

**Owner:** Persistence (the reference policy, the Community binding) and TCK.

**Resolution:** the reference becomes two policies — the tenant-private policy for every command, and
an additive `FOR SELECT` policy that widens reads only. The matrix gains update, re-own and delete
denials plus a positive control for the owner's own writes, three store operations a binding
implements, and overridable owner and scope keys so a `uuid`-keyed schema can bind it. Whether
`WITH CHECK` must also pin the shared-scope tag is a separate ADR-012 §4b.4 ruling, carried to v0.13.

**Merge Gate:** the Community binding passes the widened matrix on the new shape; the earlier single
policy fails the re-own and delete cells, and a policy that refuses every update and delete fails
the positive control.

**Status (v0.12): DELIVERED.** `CommunityPersistenceSharedScopeIT` passes 8 of 8 on the two-policy
shape; with the earlier policy re-installed, exactly the re-own and delete cells fail; with update and
delete refused outright, exactly the positive control fails. MIGRATION step 14 tells a deployment that
copied the earlier policy to replace it.

---

### HTTP: A Repeated Stream Route Replaces the First, and a Router Cannot Say It Serves Streams (#589, surfaced 2026-10-01)

**Gap:** `HttpRouter.Builder` documents that within one kind of route the first registration wins.
For exact stream routes the second won: `StreamRouteTable` stored them in a map, and a repeated
`streamRoute(GET, "/x/stream", …)` replaced the earlier handler without a trace; template stream
routes, kept in a list, did follow the rule. Separately, a built `HttpRouter` answered stream questions
only per path (`resolveStream`, `isStreamRoute`), so a composition root that did not register the
routes could not tell whether a wrapper it was about to install would hide any. Reported by
`exeris-tooling`, which guarantees that a consumer's `configureRoutes` cannot replace a generated
route and refuses a non-resolver `decorate` wrapper in front of stream routes.

**Owner:** HTTP subsystem (the Core router). Dropping tooling's post-build duplicate check and
extending its wrapper refusal are `exeris-tooling`'s.

**Resolution:** `streamRoute` refuses a registration whose method and path, character for character,
are already registered, exact or templated; `HttpRouter.servesStreams()` answers whether any stream
route is registered.

**Merge Gate:** the refusal for an exact and a template repeat, acceptance for the same path under
another method and for templates differing only in placeholder names, and `servesStreams()` for none,
exact-only and template-only; each case red against a mutation that removes what it checks.

**Status (v0.12): DELIVERED.** `HttpRouterTest.StreamRouteRegistration` holds the seven cases.
Without the refusal both repeat cases fail; with `servesStreams()` fixed to `true` the none case
fails, and fixed to `false` both positive cases fail.

---

## Known Gaps / Future Work planned for v0.13

### License Manifest & Capability Entitlement Runtime Contract (ADR-088, ADR-089)

**Scope:** Core & SPI (`bootstrap`, `crypto`, `contract`).

**Gap:** Kernel v0.12 does not possess an offline cryptographic verification mechanism for license manifests (`license-manifest.json`) or a formal typed execution contract (`ExecutionContract`) in Phase 0 of the bootstrap sequence.

**Owner:** Core / Bootstrap, Crypto, Contract subsystems.

**Status (v0.13): PARTIALLY DELIVERED.** The verification and enforcement of the contract are delivered: Phase 0 of `KernelBootstrap.boot()` through `ContractBootstrapStep` (exeris-systems/exeris-kernel#608), with scoped issuer keys, the entitlement classes and the developer-licence envelope enforced by `DeveloperWorkloadAdmission`, covered by `AbstractExecutionContractTck`, `AbstractLicenseManifestCryptoTck` and `AbstractEntitlementRequirementTck`. Metering beyond the developer licence, offline revocation, the `-Pproduction` capability check and the measurement of the gate's cost are not delivered; they are the items under "Open within this item".

**Resolution:**
- Define `ExecutionContract`, `WorkloadEnvelope`, `EnforcementLevel`, `ExecutionEnvironment` and the `EntitlementRequirement` SPI in `exeris-kernel-spi` (`eu.exeris.kernel.spi.contract`).
- Define `ContractBreachException` in `exeris-kernel-spi` (`eu.exeris.kernel.spi.exceptions.contract`) with registered error codes `EX-LIC-0001` through `EX-LIC-0013` (catalogued in `docs/subsystems/exceptions.md`).
- Expose the `ContractKernelProviders.EXECUTION_CONTRACT` slot.
- Implement zero-dependency RFC 8785 JSON canonicalization (`JsonCanonicalizer`), Ed25519 signature verification (`LicenseManifestVerifier`), and an immutable embedded `TrustedIssuerKeyStore` in `exeris-kernel-core` that pins one scoped key per family, `exeris-prod-2026-k1`, `exeris-dev-2026-k1` and `exeris-ent-2026-k1`; `exeris-root-2026-k1` is retired.
- Integrate license verification in Phase 0 of `KernelBootstrap.boot()`, before the orchestrator, through `ContractBootstrapStep` (`inspect()` does not run it): with no manifest and no `EntitlementRequirement` the kernel boots under the Community fallback in every environment, and with a requirement it fails fast (`EX-LIC-0005`) in every environment, development included.
- Verify the manifest against the strict v1 schema of ADR-088 §1 and canonicalize it per RFC 8785, including ECMAScript number serialization; read it from `license.manifest.path` with no fallback when that key is set, and refuse one above 64 KiB.
- Load every `EntitlementRequirement` defensively (`EX-LIC-0008` for one that breaks its contract, its `EntitlementClass` included), and record each gate decision as `ContractResolvedEvent`.
- Hold a manifest to the scope of the key that signed it, at `HARD` and whatever `enforcementRules` say: environments (`EX-LIC-0009`, the declared environment included), validity (`EX-LIC-0010`), workload ceiling (`EX-LIC-0011`), the class of every declared requirement (`EX-LIC-0012`), and for the developer key the `capability` and `environment` rules (`EX-LIC-0013`). The scope types and `LicenseManifestVerifier.verifyScoped` are public so a tool that signs licences runs the same checks.
- Run a kernel under a developer licence at 50 requests per second and 10 connections: the gate binds a `DeveloperWorkloadAdmission` when a developer key signed the manifest and a requirement is declared, and the Community drivers enforce it (`WorkloadAdmission`).
- Report `SOFT` and `AUDIT` violations through `ContractViolationReporter`, once per distinct violation: `SOFT` logs a `WARNING` through `System.Logger` and emits `ContractEnforcementEvent`, `AUDIT` emits the event only; `assertCapability` / `assertEnvironment` return the violation below `HARD`, and Phase 0 and the grace period report through it.
- Implement `AbstractExecutionContractTck`, `AbstractLicenseManifestCryptoTck` and `AbstractEntitlementRequirementTck` in `exeris-kernel-tck` and bind concrete tests in `exeris-kernel-community`; the crypto suite verifies a golden manifest canonicalized and signed by an independent RFC 8785 implementation, holds a manifest to its key's scope and checks the gate in every environment.

**Open within this item:**
- `authorizedInstances` is carried in the contract but not metered, and the workload envelope is enforced only under the developer licence: metering for the other keys stays open.
- `BlockedManifestRegistry` (ADR-088 §4 item 3, offline revocation) is not implemented.
- The signing CLI lives in the private issuance repository. Only the `-Pproduction` capability check, which compares each declared class with the licence registry, stays in `exeris-tooling` and is not started.
- The gate's cost is not measured against ADR-089's reversal threshold (5 ms); the measurement that settles it — marginal cost to `KernelBootReady` with and without a manifest, read from `ContractResolved.gateDuration` — is exeris-systems/exeris-kernel#605.

**Merge Gate:** Complete TCK coverage with passing Community bindings, zero-dependency canonicalization in Core, ArchUnit/The Wall compliance. A startup-cost claim waits for the measurement listed above.

---

### Telemetry: a contract for events the kernel did not define

**Gap:** Two telemetry paths exist in this kernel and only one of them is sink-agnostic, which is
not a defect in either but is a gap between them.

1. **The typed path.** 128 `jdk.jfr.Event` subclasses are constructed and committed at their emit
   sites (`StreamLifecycleEvent.emit`, `RouteExecutionEvent.emit`, …). They carry the rich,
   Glass-Box field sets the telemetry contract advertises, and they reach **JFR and nothing else**:
   no `TelemetrySink` sees them, so no Prometheus, SLF4J, file or wire consumer does either.
2. **The sink path.** `TelemetrySink` fans out to every sink the winning `TelemetryProvider` built
   (`KernelProviders.TELEMETRY_SINKS` is a list, so fan-out already works), but what it can carry is
   `KernelEvent(code, level, timestamp, exception, component)` plus `increment` / `gauge` /
   `latency`. That shape is a kernel *diagnostic* record. An application or a capability cannot
   express a typed domain event through it, and the three metric primitives take **a name and a
   number with no dimension set** — `PrometheusMetricsSink` keys its maps on the metric name alone.

Three consequences follow, and each is already load-bearing somewhere:

- **An application cannot add its own telemetry and have it land where the kernel's does.** Writing a
  `jdk.jfr.Event` subclass works and reaches JFR only; going through a sink means flattening a domain
  event into an error-code-shaped `KernelEvent`. There is no third option.
- **A capability cannot add a sink.** One `TelemetryProvider` wins on priority and builds the whole
  list; `TelemetryConfig` is a fixed four-knob record (console / JFR / file path / queue depth).
  `exeris-caps-observability-bridge` — which every SKU in the HLA composes, and which is declared as
  `@Provides JfrEventSink` `@Requires` kernel Telemetry SPI — would have to *replace* the active
  provider to install itself, and `JfrEventSink` is a type the kernel SPI does not define.
- **Dimensioned counting has nowhere to go.** `exeris-caps-usage-metering` is specified as recording
  "counted events against a dimension set", and OTLP labels are the same requirement. Today a
  dimension can only be baked into the metric name string, which is how cardinality becomes
  unbounded and unreviewable.

The existing entry *Telemetry: OTLP Metrics Export and Distributed Tracing* assumes both a sink that
can be added and metrics that carry labels, so it rests on this gap rather than standing beside it.

**Owner:** Telemetry subsystem (kernel), with `exeris-telemetry-spec` (ADR-018 Repo C) as the wire
contract for anything that leaves the process.

**Resolution:** **An RFC before any implementation** — this is a multi-option design question about a
contract surface, which is the shape `RFC-TEMPLATE.md` exists for, not a decision already taken. The
options the RFC must weigh, at minimum:

- **(A) Widen the sink contract.** A typed, user-definable event plus dimensioned metrics on
  `TelemetrySink`, and route the kernel's own 128 event classes through the fan-out instead of
  committing to JFR inline. Most uniform; touches every emit site and puts a sink call on paths that
  are currently a single `commit()`.
- **(B) Make JFR the one ingestion point.** Sinks become consumers of a JFR `RecordingStream` rather
  than emit targets, which is what "forwards JFR → ADR-018 wire" already implies and leaves all 128
  emit sites untouched. Shifts cost and failure modes to a consumer thread, and makes every sink
  depend on JFR being enabled.
- **(C) Two surfaces, one mapping.** JFR stays the kernel's own path; a new application- and
  capability-facing event/metric SPI is defined, with a documented mapping into JFR and into the
  wire. Smallest blast radius on the kernel's hot paths; the most surface to keep honest.

Whichever wins must answer the same four questions: what it costs on a zero-allocation hot path, how
the SPI stays implementation-blind (the Wall), who owns cardinality control for dimensions, and
whether OTLP belongs in the kernel or in a capability above it.

**Carried with it — the warm-up seam for the sink stack.** `CoreJfrEventCatalogue` files
`AsyncTelemetryDropEvent` and the six `TelemetryJfrEvents` classes as deliberately cold, and the
reason is this gap rather than a judgement about those events: they are per-metric-call in shape,
`CommunityTelemetryProvider.createSinks` does build the `JfrTelemetrySink` that emits six of them,
and nothing in this kernel calls `createSinks`, binds `KernelProviders.TELEMETRY_SINKS`, or reports
a `Subsystem` named `telemetry`. So there is no start to hang a warm-up off. Whatever stands the
sink stack up here is the seam, and those seven entries move out of `deliberatelyCold()` in the same
change. Until then a host that binds sinks itself initialises them where it builds them.

**Merge Gate:** RFC merged with a decision and its rejected alternatives; a TCK for whatever contract
lands; and one executable proof that the gap is closed — an event type declared **outside** the
kernel reaching two different sinks, one of them not JFR. Whatever bootstraps the sink stack warms
those seven event classes at that seam, and `CoreJfrEventCatalogue` no longer lists them as cold.

**Status (v0.12):** **NOT STARTED — decision-only slice.** Surfaced 2026-09-17 while classifying every
JFR event class in the kernel for the warm-up catalogues; the inventory is what made the split between
the two paths visible as a contract question rather than an implementation detail. No RFC exists in
`docs/rfc/`.

**Status (v0.13): NOT STARTED — deferred.** `docs/rfc/` still carries no telemetry-contract document, and
`TelemetrySink` is unchanged, so the RFC and everything it gates move past 0.13.

**Status (v1.0): DECIDED — not implemented.** [RFC-2026-12-23](rfc/RFC-2026-12-23-telemetry-contract-and-tracing.md) chose option (C): JFR stays the event path, dimensioned metrics get a separate preview SPI, and every discovered exporter is started. The SPI shape lands before the 1.0.0-RC1 freeze.

**1.0 disposition:** **1.0-blocking**

---

### Tooling Asks Carried to v0.13 — Persistence Role Check, Flow Routing, Choreography Start, Security Rulings (surfaced 2026-09-26)

**Gap:** `exeris-tooling`'s kernel asks from its 0.9.0 train (tooling ROADMAP "Kernel asks from this
train"). Two of them, `KernelWebClient.put` (#579) and the shared-scope reference policy (#580), are
in v0.12. The rest need a kernel contract or a ruling first and are carried here, each with its own
issue holding the measurement:

- **#581 — the persistence role can bypass row-level security unnoticed.** A role with `SUPERUSER` or
  `BYPASSRLS` skips every policy, forced ones included, and nothing in the kernel reads
  `pg_roles` for the connected role.
- **#582 — a flow step's next step cannot depend on its result.** `CoreFlowPlanFactory` precomputes
  one next index per step, and no `FlowOutcome` selects among a step's outgoing transitions, so a
  failure, timeout or guarded edge is not expressible.
- **#583 — a second choreography `Start` for a running correlation is unpinned.**
  `FlowChoreographyBridge` schedules a new instance without checking the id, and neither the
  `ChoreographyDecision.Start` Javadoc nor `AbstractFlowChoreographyTck` states the outcome.
- **#585 — two security rulings the SDK annotations wait on:** a contracted principal session key for
  principal-scoped RLS across the Wall, and field-level encryption at rest with a key registry. A
  refusal is an answer.
- **#580 item 4 — whether the shared-scope `WITH CHECK` also pins the published scope tag.** The v0.12
  change makes every write owner-pinned; whether an owner may also move its row between scopes is
  a new ADR-012 §4b.4 ruling.

**Owner:** Persistence (#581, #580 item 4), Flow (#582, #583), Security (#585). The tooling halves
of each are `exeris-tooling`'s and are listed in each issue.

**Resolution:** #581 and #583 are implementation plus TCK once the default is chosen; #585 and #580
item 4 are ADR rulings (ADR-012, ADR-006). #582 needs an RFC, written in 0.13, that fixes a shape adding
to the stable flow surface; the implementation follows 1.0, which ships with the next step fixed at
plan compilation, as `flow.md` §"A step's next step is fixed when the plan is compiled" states.

**Merge Gate:** each issue's acceptance criteria.

**Status (v0.13): PARTIALLY DELIVERED.** ADR-012's amendment of 2026-10-07 (accepted 2026-10-08)
rules #585, #611 (item 4 of #580) and #581.
- **#581 DELIVERED.** `RlsConnectionInterceptor` registration probes the role and throws `EX-PERS-5009`
  (`PersistenceProviderException.rlsBypassRole`, `RlsRoleCheck`); `persistence.rlsAllowBypassRole=true` is the
  consent; `AbstractRlsBypassRoleCheckTck` is the suite.
- **#611 (item 4 of #580) DELIVERED.** The reference policy pins the shared-scope tag on write;
  `AbstractSharedScopeAccessMatrixTck` gains `retagScope` and the tag cells, bound by
  `CommunityPersistenceSharedScopeIT` and `CommunityPersistenceSharedScopeUuidIT`.
- **#583 DELIVERED.** A choreography `Start` for an instance the engine already holds is a no-op pinned by
  `AbstractFlowChoreographyTck`, and each absorbed delivery emits `ChoreographyStartIgnoredEvent`.
- **#585 RULED, NOT IMPLEMENTED.** The ruling is in ADR-012's amendment; no principal session key and no
  field-level encryption ship.
- **#582 NOT STARTED.** `docs/rfc/` carries no flow-routing RFC; the step graph is still fixed at plan
  compilation.

The measurements are in #581–#585.

---

### Native-Image: Opt-In Build With Metadata In The Jars (ADR-103)

**Scope:** `exeris-kernel-spi`, `exeris-kernel-core`, `exeris-kernel-community` (graph on PostgreSQL and Neo4j included), `exeris-kernel-community-kafka`; `RequiresRoleProcessor` in `exeris-kernel-build-config`.

**Gap:** No kernel artifact ships GraalVM native-image configuration — no `META-INF/native-image/` in any module. An image built from the 0.12 artifacts fails at run time on unregistered FFM downcalls and missing classpath resources, crashes on shutdown when closing a shared arena, loads the empty role registry instead of the generated one, and loses JFR event classes resolved by name. Tracing-agent output from one run does not close the gap: it misses every path the run did not take.

**Owner:** Core / Community (metadata), Build (`RequiresRoleProcessor`, CI).

**Resolution:** per [ADR-103](adr/ADR-103-native-image-opt-in-build.md) — an opt-in build with HotSpot/C2 the default and the only runtime with asserted SLOs; per-module `META-INF/native-image/eu.exeris/<artifactId>/reachability-metadata.json` and `native-image.properties`, generated or checked from the declaration sites; `RequiresRoleProcessor` emits metadata for the class it generates; the fd resolver's JDK members registered and the two `--add-opens` shipped as build arguments; `NativeTcpSocketBackend` off `Arena.ofShared()`; GraalVM 25 or newer. Prerequisite: #619.

**Merge Gate:** a per-module test fails on a declaration site with no metadata entry; a `native-smoke` job outside the default PR gate (label, nightly, release PR) builds a sample image with no application-side configuration and asserts boot, TLS over HTTP/1.1 and HTTP/2, persistence, JFR, the role registry, graph on both backends and a Kafka broker round trip — made red first by deleting one module's metadata file.

**1.0 disposition:** **1.0-BLOCKING** — delivered in 0.13; the support matrix and the performance contract already state the HotSpot/C2 pin, and this item makes the native-image half of that stance something a consumer can build.

**Status (v0.13): DELIVERED.** [ADR-103](adr/ADR-103-native-image-opt-in-build.md) is accepted (2026-10-08), including that the kernel may ship an experimental GraalVM option inside its jars when the shared-arena pool still needs it. An `Error` from a subsystem goes through the failure policy (#619); `RequiresRoleProcessor` emits metadata for the registry it generates; the socket backend no longer uses a shared arena; Core, Community and Kafka ship reachability metadata (the SPI's file is empty) checked against their declaration sites by a per-module test, and Community ships the image build arguments (#659). The `native-smoke` job builds the sample images with no application-side configuration and passes every step, and it was made red first: with the Kafka module's metadata deleted it fails on the Kafka path at run time, on a class kafka-clients resolves by name from its `ConfigDef`, while every Community step stays green. With Community's metadata deleted the image does not build: GraalVM 25.0.2 stops on an internal compiler error in H2's `MathUtils.generateAlternativeSeed`, so that module's path could not be shown failing at run time.

---

## Road to 1.0 — Differentiator & Table-Stakes Gaps (surfaced 2026-06-22)

> This section captures gaps that make the two load-bearing product claims — **"deterministic runtime"** and **"replaces application + orchestration layer"** — *demonstrable* rather than merely asserted, plus cross-cutting table-stakes that had no owner in this document. Each entry carries an explicit **1.0 disposition** (1.0-blocking / 1.0-recommended / post-1.0). All claims code-verified 2026-06-22.

### Differentiator: Flow/Saga Definition Versioning + In-Flight Migration (the Camunda-wedge enabler)

**Gap:** Replacing an orchestration layer (Camunda/Temporal) is not credible without the one thing those engines all handle: a long-running saga outliving a deploy that changed its definition. Today the kernel has **no versioned flow definition and no in-flight migration**, and the documented safety net does not exist:
- `FlowDefinition` is keyed solely by `String name` (`exeris-kernel-spi/.../flow/model/FlowDefinition.java:34`) — no version field. `FlowSnapshot.schemaVersion` is a CAS optimistic-lock counter, *not* a definition version.
- Resume is **position-bound**: `CoreFlowRuntime.resolvePlanForSnapshot` (`:468`) rebinds a parked saga to whatever plan is currently registered under that name, then replays the persisted `currentStep` `int` into it. Since v0.10 a **bounds/arity** guard rejects an out-of-range index, so the removed-step case fails closed. The **same-arity reorder** is still open and is the data-corruption case: the index stays in range and the saga resumes on a different step. **ADR-062 closes it** by recording the parked step's identity in the snapshot and validating it on wake — the first slice of this epic, and the prerequisite for FlowJournal, since a history recorded in positions becomes false at the next deploy.
- **~~Doc-vs-code drift (correctness landmine)~~ — CORRECTED 2026-08-05.** This bullet claimed `docs/subsystems/flow.md:36`'s `EX-FLOW-7002 / phase="SCHEMA_MISMATCH"` guard was aspirational and that "no such phase or step-bounds validation exists anywhere in code". It shipped in **v0.10**: `CoreFlowRuntime.validateSnapshotStepBounds` (`:504`, called from `:474` and `:484`) rejects a snapshot whose step no longer indexes the plan, emitting `FlowSchemaMismatchEvent` first. The audit that wrote this bullet ran 2026-06-22, before v0.10 (2026-07-02), and nobody revisited it — so the note itself became the drift, accusing the code of a gap the code had closed. Verified by reading `CoreFlowRuntime`, not by re-reading the doc that made the claim.
- `loadByDefinition()` is explicitly deferred to "the definition-versioning epic" (FLOW-101) — an epic never written into this roadmap until now.

**Owner:** Flow subsystem.

**Resolution (two-stage):**
1. **Correctness guard — DONE.** The arity half shipped in **v0.10**: `CoreFlowRuntime.validateSnapshotStepBounds` (`:504`) throws `EX-FLOW-7002 phase=SCHEMA_MISMATCH` when the persisted `currentStep` no longer indexes the plan, so a removed step fails closed and `flow.md:36` is accurate. The **identity** half — a same-arity reorder, where the index stays in range and the saga resumes on a different step — shipped in **v0.11** under **ADR-062**: the snapshot records the parked step's identity and the wake validates it. `AbstractSagaRecoveryTck` covers both reasons, the reorder (`STEP_IDENTITY_MISMATCH`) and the pre-0.11 row that carries no identity (`STEP_IDENTITY_ABSENT`). This item previously read "implement the guard the docs already promise", which stopped being true when v0.10 shipped. A 1.0 that silently mis-replays sagas across deploys is not shippable.
2. **Definition-versioning epic (v0.11) — decided by ADR-064.** Add a version to `FlowDefinition` (name+version key), carry it in `FlowSnapshot`, make resume resolve the *exact* definition version the saga was parked under, and define an in-flight migration contract (migrate a parked saga vN→vN+1 via an explicit testable transform). The concrete blocker is that `planCatalog` is a `ConcurrentMap<String, CoreFlowExecutionPlan>` (`CoreFlowRuntime:52`) keyed by name alone, so two versions cannot coexist — registering a changed definition evicts the one every in-flight saga parked under. `loadByDefinition()` waits on the version key; it does not exist in code today and ADR-064 does not add it.

   Two points ADR-064 rules that this entry previously left open. **No-migration-path is a rejection that does not mutate the row** — the saga stays `PARKED` and stays recoverable, so deploying the missing version or registering the missing transform gets it back; a quarantine `FlowState` is deliberately not introduced, because marking it terminal would be irreversible and would run compensation for a definition the runtime cannot bind. And **a migration's output is validated rather than trusted**, so application code on the resume path is not a new trust boundary — the accepted text named ADR-062's identity check as the whole of that validation, which covered the cursor and not the compensation stack — corrected by A4 and completed by A5 below.

**Merge Gate:** stage 1 — `AbstractSagaRecoveryTck` gains a "definition changed under a parked saga" case asserting fail-closed `SCHEMA_MISMATCH` on a same-arity reorder; `flow.md`'s compatibility matrix updated so the reorder row stops being a warning and becomes a guard (that row is accurate today — it describes an open gap, not drift). Stage 2 — `AbstractFlowDefinitionVersioningTck` covers version-keyed resume, vN→vN+1 in-flight migration, no-migration-path rejection; Community JDBC + Kafka bindings green; additive only.

**1.0 disposition:** stage 1 **1.0-BLOCKING** (correctness); stage 2 **v0.11 differentiator** — the go-to-market wedge; pull earlier if downstream consumers need it. *This is the most urgent item in this section* — it strikes the strongest concrete claim (the Camunda wedge).

**Status (v0.11): stage 1 DELIVERED (ADR-062); stage 2 DELIVERED (ADR-064, both halves, incl. amendments A4 and A5).**

Coexistence: `FlowDefinition` carries a version, the plan catalog is keyed by `(name, version)` so versions coexist, `FlowSnapshot` records the version a saga parked under, and both resume entry points — `wake()` and `schedule()` — bind to that exact version or refuse fail-closed.

In-flight migration: `FlowDefinitionMigration` is registered per `(definitionName, fromVersion)` through `FlowExecutionPlanFactory.registerMigration`; on wake the runtime walks adjacent hops until it reaches a hosted version and stops at the first one, persisting the result before the resumed step runs. A gap in the chain is the no-path rejection that leaves the row intact. `AbstractFlowDefinitionVersioningTck` is the gate for both halves.

Points settled during implementation and recorded as ADR-064 amendments rather than left as silent divergence: migration is scoped to the **resume-restore** path — `wake()` and `lookupParked()`'s durable-store fallback, which is a restore rather than a read and is how choreography wakes a cross-engine saga — while `schedule()` keeps refusing (the resubmit path fixes the target version at the caller's plan, which makes the chain's terminating condition path-dependent); a successful migration is **persisted**, so the chain does not re-run on every wake and transform purity stays an implementation detail rather than an unstated obligation; and `FlowMigrationState` carries the step the saga **parked at**, not the step it would resume into.

**A4 was found while auditing those two carried items and is the reason this entry now names three amendments rather than two.** Obligation 9 claimed a transform's output is validated by ADR-062's identity check; that check reads the cursor only, so two of `FlowMigrationState`'s five components were covered and the compensation stack — the component that drives rollback — was not. The failure mode is not a bad resume but an aborted rollback: `runCompensationStep` resolves entries with `plan.stepAt(entry)` outside its own catch, so a stale entry skips the remaining unwind *and* `finalizeFailedInstance`, leaving the saga mid-compensation with its guard held. The bounds half is enforced on every resume (`COMPENSATION_STACK_OUT_OF_RANGE`), and the identity half by A5 (`COMPENSATION_STACK_IDENTITY_MISMATCH` / `..._ABSENT`).

Carried, not closed:

- **Compensation-stack step identity — DELIVERED (ADR-064 amendment A5).** The stack now carries `compensationStepNames` beside its positions, and resume refuses when the two disagree with the plan it is binding to. Taken inside v0.11 as planned: the record's component list had already changed this milestone, so the third component added nothing to the stability ledger, whereas deferring to v0.12 would have been a fresh change to a surface declared stable since 0.5.0. **A5 also corrected A4's failure-mode sentence.** A4 described a stale entry as producing an aborted rollback; that is what an *out-of-range* entry does — the half A4 closed. An in-range entry addressing a different step throws nothing at all: the unwind silently skips a compensation that was owed, or runs a different step's. So the half carried was the quieter and the less recoverable of the two, and the record did not say so — a compensation is a side effect that has already happened by the time anyone can look, whereas an aborted unwind leaves the parked row intact. Verified by mutation rather than by a green suite: disabling the guard reddens three TCK cases, disabling the pre-transform refusal reddens a fourth with the exact bare exception its assertion predicts, and disabling the *recording* side reddened nothing until a seventh case was added that runs a real saga through park and resume.
- **Miss-suppression on a rejected migration** — previously listed here as a defect; it is not. `loadSnapshot` consults the miss cache *before* reading the store, so suppressing a version refusal would make the documented remedy ("register the missing transform and wake again") silently do nothing. The mechanism to make suppression safe already half-exists: `compile()` clears the tracking via `clearLookupSuppressionAfterPlanCompile`, `registerMigration` does not. Until suppression is wanted, the residual cost is one snapshot-store read per wake of an unmigratable saga.

**FlowJournal follows this, it does not precede it** — and now has an entry of its own rather than living as this paragraph; see ["Flow: FlowJournal — durable saga history"](#flow-flowjournal--durable-saga-history-rfc-track) below. The ordering was wrong in planning for the same reason ADR-062 gave about positions: an entry recording *which step completed* is durable history only if it also records *which version produced it*, or it ages out at the next deploy exactly as a position does. Both prerequisites landed this milestone, so the ordering objection is discharged.

---

### Flow: FlowJournal — durable saga history (RFC track)

**Gap:** the kernel keeps no history of what a saga did. `FlowSnapshotStore` is a **last-value row store, not a log** — `save` upserts one row per instance and `complete()` calls `deleteSnapshot`, so a saga that finishes successfully leaves **no trace at all**. The nearest thing to a transition vocabulary is nine flow JFR event classes — seven driver-agnostic in `core/flow`, two Community/JDBC diagnostics emitted by `JdbcFlowSnapshotStore` — which are diagnostic and ephemeral: they answer "what is this process doing", never "what did this saga do last Tuesday". For an orchestration engine that is a product-level gap, not only an operational one — audit, replay and after-the-fact dispute resolution all need history the runtime does not keep.

**Owner:** Flow subsystem.

**Resolution:** Open an RFC in this repo's `docs/rfc/`. Its prerequisites are met: ADR-062 gives an entry a step identity that survives a deploy, and ADR-064 gives it the definition version that makes the identity meaningful. What is open is the shape — entry contents, SPI-vs-Community placement, durability substrate, retention, and write cost on the checkpoint path — which is an RFC's question, not a decision already made. Two of those the repo can already argue: the substrate has a working candidate in `EventStreamAppender` (append-only, per-stream monotonic head, OCC via `expectedVersion`, TCK-bound on **two** bindings), and placement is hard-constrained by `spi.flow` being `stable` under the ADR-065 gate. One it cannot: **write cost**, and that is the decisive one.

**Why write cost decides it.** `persistSnapshot` has exactly four call sites — `PARKED` (×2), `COMPENSATING`, `FAILED_ROLLEDBACK` — all state-transition-scoped, with **no write on step completion**. So a ten-step saga that never parks writes **zero** durable rows today. A per-step journal makes that ten. That is a change of write-frequency *class*, not an increment, on a runtime whose first rule is No Waste Compute — and there is nothing in the repo to measure it against: `docs/performance-contract.md` carries no flow or saga SLO, and no benchmark touches a durable write at all.

**Status (v0.11): RFC ACCEPTED — shape selected, implementation gated on a measurement.** [`RFC-2026-08-07: What should a durable saga journal record, where should it live, and what may it cost?`](rfc/RFC-2026-08-07-flow-journal.md) selects a **per-step journal on `EventStreamAppender`, opt-in per definition**. Substrate is settled by elimination — `FlowSnapshotStore` is last-value and deletes on success, so it cannot host history. Dissent recorded: the state-boundary-only variant is the cheap answer and is where this should land if the measurement rules the per-step one out.

**Merge Gate (as satisfied):** RFC accepted with one shape selected and dissent recorded; **no kernel SPI commits in this gate** (decision-only track). Implementation gate deferred and conditional on a checkpoint-write measurement that does not exist yet — building that benchmark closes a standing gap in the flow subsystem's performance contract regardless of whether the journal is ever built. When it lands: additive placement only (a new package or reuse of the events log — **not** a component on `FlowSnapshot`, whose component list already moved three times this milestone, and **not** an abstract method on `FlowSnapshotStore` without a `default`, since the compatibility gate is silent about both while neither is free), with the `docs/stability-matrix.md` row and `stability-surfaces.conf` entry in the same commit — an unclassified SPI class fails `--verify-surfaces`.

---

### Differentiator: Deterministic Simulation Testing (DST) Harness — the long-term moat

**Gap:** "Deterministic runtime" today means *local* predictable mechanisms (deterministic deny, net-counter admission without wall-clock, LIFO unwind) — it does **not** mean "run the whole runtime under a controlled scheduler, inject a fault, replay bit-for-bit." That second meaning is what TigerBeetle (VOPR) and FoundationDB (Flow simulation) built their reputations on, and **no JVM runtime has it** — Lincheck/JPF model-check *structures*, not a whole runtime with native IO. Retrofitting determinism onto a mature runtime normally breaks on the absence of a clean scheduler injection point without rewriting the world. **The kernel now has both hard seams already in place and validated:**
- **IO swap — via The Wall:** all IO sits behind SPI, so real transport/persistence/events swap for an in-memory simulation via one binding. Under simulated (deterministic) IO, unmount/park points become deterministic for free.
- **Execution swap — via the PAQS/stream execution seam:** the `research/loom-continuation-locality` branch (v0.6) produced, as its byproduct, an extracted execution backend (M1) **proven refactor-neutral on PAQS/stream** (M2). The M1 seam (`StreamExecutionBackend` + default VT-per-stream backend) is **ported onto the default line in v0.11** (see v0.11 §"Transport: PAQS Execution-Seam Port (M1)") — the injection point now lives in-tree, not only on a prunable research branch. The branch closed **NO_GO on the locality hypothesis**, but that verdict is **config-scoped, not a refutation**: it ran Community-only, on the stock VT scheduler (the affine backend's carrier pinning rode a *reflective* VT custom-scheduler override, absent unless running a Loom custom-scheduler JDK — so the "locality-aware" arm could not actually pin carriers), and without `pullerMode=3`. The Enterprise io_uring track (M4/M5: native reaper + affine + multishot + drain) **never ran**, and io_uring is the regime where continuation-locality effects should be strongest (the split between kernel I/O completion reaping and user-space continuation execution is most pronounced there) — that (io_uring + Loom custom scheduler + `pullerMode=3`) is the materially-different hypothesis the research's own conclusion demanded, now the live locality re-test on the ported seam. The Community null result is separately **orthogonal to DST**: locality asked "does affine scheduling raise RPS?"; DST asks "does deterministic single-stepping give reproducibility?" — not an RPS question, so it is untouched either way. DST's value is *reproducibility, not throughput*.

So the seams — the architecturally risky part — are done. What remains is **work, not architectural risk**: deterministic implementations behind the two seams + an injectable clock (see "Unified Clock" — being unified anyway) + a seeded RNG + a sim-driver steering all of it with fault injection and replay.

**The one load-bearing open question (first RFC decision):** the execution seam gives an injection point at resume continuation. DST needs full **ordering control** — which VT resumes before which, when a timer fires, when a completion is delivered. Part is free under simulated IO; the rest depends on whether the PAQS-seam controls **next-runnable selection (total order)** or only **placement**. **Total-order vs. placement is the question the RFC must resolve first** — it sets how deep into the semi-internal Loom carrier surface the harness must reach.

**Owner:** Runtime / Testing infrastructure (cross-subsystem).

**Resolution:** RFC-track first (`docs/rfc/RFC-2026-06-22-deterministic-simulation-testing.md`) — resolve total-order-vs-placement and pin the Loom custom-scheduler approach before committing. Then: (1) a `SimulationScheduler` behind the existing execution seam driving virtual-thread execution deterministically; (2) the unified injectable `Clock` as time source; (3) a seeded RNG threaded through any nondeterministic choice; (4) in-memory simulation bindings for `TransportProvider` / `PersistenceEngine` / `EventEngine` (The Wall makes these swap-in); (5) a sim-driver with fault injection (drop/delay/partition/crash) and seed-replay. Lean on the already-deterministic primitives (admission net-counter, LIFO unwind) as invariants the sim asserts.

**Merge Gate:** a seeded run reproduces an identical event/transition trace across two executions of the same seed; a fault-injection scenario (e.g. persistence partition mid-saga) is replayable from its seed; the in-memory SPI bindings pass the same Abstract*Tck suites as the real bindings.

**Status (v0.12): NOT STARTED — one prerequisite landed.** The RFC stays DRAFT and the harness is untouched; the total-order-versus-placement question was deliberately left closed. What v0.12 contributed is the first item on this entry's own prerequisite list: the injectable time seam shipped under [ADR-082](adr/ADR-082-injectable-time-seam.md) (`TimeSource` in `spi.time`, bootstrap-constructed and `ScopedValue`-threaded), so a simulation has a seam to displace. It is not a completed migration — the Clock-seam entry below names what still reads the platform clock directly.

**1.0 disposition:** **POST-1.0** — the largest long-term moat, but not a GA gate. Cost/benefit has tilted sharply *toward* it now that the seam removed the most expensive leg. Land the **prerequisites** (unified Clock, seeded-RNG discipline, in-memory SPI bindings) opportunistically so the harness is a small later step, not a rewrite.

See also: v0.11 §"Transport: PAQS Execution-Seam Port (M1)" (seam landed on the default line); research `research/loom-continuation-locality` (locality NO_GO is **config-scoped** — Enterprise io_uring + custom-scheduler re-test still open); "Road to 1.0" §"Cross-Cutting: Unified Injectable Clock Seam".

---

### Cross-Cutting: Unified Injectable Clock Seam (consistency fix + DST backbone)

**Gap:** Time is read **ad hoc** — audit found 95 `System.nanoTime`, 21 `Instant.now`, including **in the SPI itself** (`KernelEvent`, `ExerisKernelException`, `FlowExecutionPlan` deadline). No `Clock`/`TimeSource` abstraction; the only two injectable seams are local one-offs (`FairnessTracker`'s `LongSupplier`, `CommunityRotatingKeySet`'s `java.time.Clock`) using *different* types. Saga TTL, retry backoff, JFR timestamps are all non-injectable. Both a consistency gap (two idioms, no policy) and the missing backbone for DST — you cannot virtualize time you read ad hoc.

**Owner:** Core (cross-subsystem) + SPI.

**Resolution:** one kernel time-source seam (`NanoClock`/`TimeSource` — `long nanos()` + an `Instant` view), constructed at bootstrap, threaded via `ScopedValue` (not `ThreadLocal`), default-bound to the platform clock. Migrate *behavior-affecting* wall-clock paths (saga TTL, retry/backoff, telemetry timestamps); keep admission net-counter clock-free; leave hot-path `nanoTime` micro-measurements out of scope where a seam adds overhead.

**Merge Gate:** behavior-affecting time reads go through the seam; a test binds a virtual clock and drives saga TTL expiry deterministically; no `ThreadLocal` introduced (ArchTest); SPI deadline contract documents the seam.

**1.0 disposition:** **1.0-RECOMMENDED** — cheap, fixes a real consistency gap, de-risks the DST moat. High value-per-effort, not a hard GA gate.

**Status (v0.12): superseded — see the second status below, which records the migration as complete.** *(As first written: "the seam ships and the saga TTL is drivable; the rest of the migration is not". The rest landed later in the same milestone.)*
[ADR-082](adr/ADR-082-injectable-time-seam.md) rules `TimeSource` (`nanoTime()` + `wallTime()`) in
`spi.time`, bound through `TimeKernelProviders.TIME_SOURCE` and read through `TimeKernelProviders.timeSource()`,
which falls back to the platform clock. The names are taken from `CommunitySchedulerClock` rather than
invented, so the scheduler's clock becomes the seam plus waiting instead of a second definition.

**The migration rule is decide-versus-measure, and it is what keeps this finite.** Re-measured here:
148 sites (122 `System.nanoTime`, 20 `Instant.now`, 3 `currentTimeMillis`, 3 `Clock.system`) — but
only **five** `nanoTime` reads sit in a comparison. The rest are instrumentation, where a seam would
make JFR durations lie and add an indirection on a hot path for no determinism.

**A `ScopedValue` slot alone is not a seam, and the gate's test is what proved it.** A flow runs on a
bare `Thread.ofVirtual()`, which inherits no binding — so a slot read on the flow thread always finds
the system clock. `CoreFlowRuntime` therefore *captures* the source in `start()`, where the carrier
scope is still bound and where `snapshotStore` and `guard` are captured for the same reason, and the
flow thread reads the field. Mutation-checked: reading the slot at use instead reddens **both** cases,
and the standing-clock one is the sharper signal — a deadline built on the virtual clock compared
against a `SYSTEM` reading expires instantly, which is mixed-clock corruption rather than a missed
binding.

`CoreFlowTimeSourceTest` runs in **0.79s against a 30-second timeout**. Before the seam that test
could not be written: it would have had to sleep for the real deadline.

**Status (v0.12): DELIVERED.** The second half converged the competing seams. `TimeSource` gained a
live `asClock()` view — two kernel consumers are shaped around `java.time.Clock`, so the adapter
belongs on the seam; `Clock.fixed(...)` freezes at construction and would have made the seam
compile, type-check and do nothing. The token validator's no-clock constructors now default to the
bound source rather than `Clock.systemUTC()`.

**Two of the survey's sites were not candidates, and a grep could not have told you.**
`CitadelGuard` matched inside a comment saying it deliberately reads no clock. `FairnessTracker`
measures — it buckets by time and computes a ratio — so the decide/measure rule leaves it, and its
`LongSupplier` is a local test seam rather than a competing idiom. The consistency complaint that
motivated this entry is answered by the policy, not by converging every seam.

**Still open, named rather than implied:** `FlowChoreographyBridge`'s deadline construction stays on
`System.nanoTime()` — its thread's binding state is not established, and a slot read there is the
"looks migrated, is not drivable" failure the ADR names. It needs a captured source threaded through
the choreography path, which is its own change.

---

### Cross-Cutting: Systemic Flow-Control Contract (subsystems are islands)

**Gap:** Each subsystem has its **own** backpressure — Transport `ResourceArbiter`/`WatermarkManager` + `AdmissionController` net-counter, Persistence admission (`FairnessTracker`, ADR-035), Events `EventQueue` — all confirmed independent. There is **no systemic flow-control contract**: when persistence sheds load, HTTP admission never hears about it, so backpressure does not propagate to where upstream load enters. The only cross-subsystem edge is a transport-local memory→admission wire built inside `NativeTcpCarrier`, never shared. Tellingly, `ResourceArbiter.Context` already enumerates `TRANSPORT_IO` **and** `KERNEL_LOGIC` — a **latent seam for exactly this**. (This sentence used to end "but `KERNEL_LOGIC` is wired to nothing", and that was false: see Status.) Under "bounded resource by design + deterministic," end-to-end load propagation + a per-subsystem/per-tenant memory budget is both a consistency fix and a differentiator. (Per-tenant memory budget is also absent — only a per-provider `totalOffHeapBytes` watermark exists.)

**Owner:** Memory / Runtime (cross-subsystem).

**Resolution:** RFC-track. Define a minimal shared load-signal contract (a kernel-level pressure observer the existing per-subsystem shedders both *publish* to and *consult*), reusing the latent `ResourceArbiter.Context.KERNEL_LOGIC` rather than a new bus where possible. Scope: persistence-saturation → HTTP-admission pushback; an optional per-tenant memory/throughput budget layered on existing watermarks; fail-closed defaults (misread signal sheds, never over-admits). Explicitly *not* a new subsystem — a thin contract over the three existing shedders.

**Merge Gate:** RFC accepted with one shape; if implemented, an integration test shows persistence shed → HTTP admission pushback under sustained load; `AbstractAdmissionTck` extended with a cross-subsystem propagation case; constrained-benchmark guard unregressed.

**1.0 disposition:** **POST-1.0** (RFC may open pre-1.0) — the per-subsystem mechanisms already hold; systemic propagation is a differentiator, not a GA blocker.

**Status (v0.12): NOT STARTED, and one clause of the Gap is corrected in place.** `KERNEL_LOGIC` was described here as "wired to nothing". It is wired: `ResourceArbiterPolicy` gives it a **stricter** shed threshold than `TRANSPORT_IO` — it sheds at `CRITICAL` — and `ResourceArbiter`'s own javadoc documents the asymmetry. What is actually absent is any production caller using it as the *cross-subsystem* pressure channel, which is a narrower claim than the entry made and a narrower thing for the work to close. No v0.12 slice was cut; the RFC is unwritten.

---

### Table-Stakes: JPMS Module Naming (`Automatic-Module-Name`)

**Gap:** the reactor published jars with no `Automatic-Module-Name`. A jar without one is still
usable on the module path — the JDK derives a name from the **file name** — and that derived name
becomes a de-facto contract from the first release a consumer compiles against, so changing it
afterwards breaks every `requires` clause that used it. The omission is silent at build time and
irreversible at the far end, and Maven Central is the point after which it stops being fixable.

Recorded here because its absence from this file *was* the defect it now documents: JPMS naming was
called a P0 GA blocker in the v0.8 readiness audit, appeared in no roadmap section afterwards, and
resurfaced only because somebody remembered it. An item with a disposition and no section is an item
that can vanish without trace.

**Owner:** build/CI.

**Resolution:** `Automatic-Module-Name` per jar module, wired once beside the root POM's jar-plugin
version pin so it cannot drift from it, with `exeris.module.name` set per module. Verified by
`tools/module-name-check/`, which discovers every jar the reactor produces rather than consulting a
list — measured: an unset property does **not** fail the build, it silently omits the manifest entry,
so the gate is the guarantee rather than a second opinion.

**1.0 disposition:** **1.0-BLOCKING** — a name that becomes permanent at the first Central release
is not something a later milestone can revisit.

**Merge Gate:** every jar the reactor publishes carries a legal `Automatic-Module-Name`, including
`exeris-kernel-tck`'s classifier-`tests` jar, which is the TCK artifact other modules actually
consume.

**Status (v0.12):** **DELIVERED** — eight modules named across nine published jars; the gate runs in
CI against the built artifacts.

### Table-Stakes: Supply-Chain Integrity (SBOM, signed releases, provenance)

**Gap:** Zero supply-chain integrity in the build — audit found no CycloneDX SBOM, no cosign/Sigstore signing, no SLSA provenance, no reproducible-build config, no GPG. The only release step is an unsigned, unattested `mvn deploy` (the `Publish to GitHub Packages` step in `.github/workflows/maven.yml`). PR-time dependency-review + CodeQL exist, but those are vulnerability scanning, not artifact integrity; Sonar/PMD/JaCoCo are code quality. This is the gap most aligned with the EU/FENG digital-sovereignty narrative — an *argument*, not just hygiene — and it is low-cost.

**Owner:** Build / Release (seam in open-core; richer attestation can be enterprise).

**Resolution:** add to the release pipeline: CycloneDX SBOM per artifact, artifact signing (cosign/Sigstore keyless or GPG for Maven Central), SLSA provenance attestation, a reproducible-build baseline (pinned plugin versions, stripped timestamps). Publish the SBOM alongside the artifact.

**Merge Gate:** every published 1.0 artifact carries a CycloneDX SBOM + verifiable signature + provenance attestation; a CI job verifies the signature on a fresh pull.

**1.0 disposition:** **1.0-BLOCKING** — a credible "1.0 GA" on Maven Central cannot ship unsigned and SBOM-less; also the cheapest strategic win in this list.

**Status (v0.12, first slice): SBOM and reproducible builds, delivered on `development/0.12.0`.** *(This heading read "signing and provenance are not" until the cut; the second slice below built and gated both, so the clause was retired rather than left contradicting the paragraph beneath it.)* Two of the four items the Resolution names are done and gated on every pull request by the `Supply-Chain Gate`: a CycloneDX SBOM per artifact, attached under classifier `cyclonedx` so `mvn deploy` publishes it beside the jar, and a reproducible-build baseline (`project.build.outputTimestamp` plus version pins on the default-lifecycle plugins). The Gap paragraph's "no reproducible-build config" was understated on one point worth keeping: `maven-jar-plugin` carried no version anywhere in the reactor and resolved through Maven's super-POM to 3.1.2, which predates reproducible archive support — so the pins are not hygiene accompanying the timestamp property, they are what makes it do anything. Measured rather than assumed: on the preceding commit two consecutive builds differed in all 9 jars; they are now byte-identical, as are the 11 SBOMs.

**Status (v0.12, second slice): the signing and provenance pipeline is built and gated; nothing has been published through it.** GPG signing covers every file a release carries — jar, sources, javadoc, pom and SBOM — and SLSA provenance is attested through Sigstore keyless signing on the release workflow's OIDC identity, which is the question a GPG signature does not answer (which workflow, at which commit, on which runner). The Merge Gate's "a CI job verifies the signature" is met by `tools/release-readiness`, which verifies each signature against the key *before* upload rather than after; verifying "on a fresh pull" is not yet possible because nothing signed has been published to pull.

**Status (v0.13, third slice): the consumer-side verification is built; the Merge Gate is met when it has run green from `main`.** `eu.exeris:*:0.12.0` is on Maven Central, so a fresh pull can now be verified, and `tools/central-verify/central-verify.sh` does it: for every coordinate the release tag declares it fetches the files from Central into an empty directory and checks each `.asc` against the project key pinned by fingerprint, every published checksum, and that each coordinate's CycloneDX SBOM is signed and names its own group, artifact and version. Its `--self-test` negative controls (a flipped byte in a jar, an SBOM naming another version, a pin that does not match the key, a different valid key) run on every invocation. Run locally against 0.12.0 it verified 11 coordinates and 46 files, and every control failed as intended. **Not yet met:** the `central-verify` workflow has not run in CI, and a scheduled or dispatched workflow only registers once the file is on the default branch, so the clause stays open until it has run green from `main`. Provenance (`gh attestation verify`) is not part of this check.

**What remains is operational, not engineering** — and that sentence was wrong in a way worth keeping, because it is the same class of claim this milestone kept finding. The four secrets (`GPG_PRIVATE_KEY`, `GPG_PASSPHRASE`, `CENTRAL_TOKEN_USERNAME`, `CENTRAL_TOKEN_PASSWORD`) are in place as organization secrets visible to this repository, with names matching what the workflow references. The `eu.exeris` namespace is verified in the Central Portal. **What was left was not "one manual run": nothing could run at all.** `workflow_dispatch` registers only a workflow present on the **default branch**, `release.yml` has never reached `main`, and so GitHub had no record of it — `GET /actions/workflows` listed six workflows and not this one. The dry run the workflow itself offers as "touching nothing remote" and explicitly allows from any branch **was runnable from no branch**, so the signing key had never been imported, `-P release` had never been built, and the readiness, SBOM and provenance steps had never executed on any ref, once. The first opportunity would have been the release integration PR that carries the file to `main` — the moment they are first depended on, which is the failure shape `tools/release-readiness` exists to prevent one level down.

**The trigger changed with it, and the old reasoning did not survive re-reading.** The workflow's header argued that a tag trigger was wrong until one release had gone through by hand, because a `push: tags` trigger "turns a mistyped tag into a permanent artifact" — and then said, in the next sentence, that `autoPublish=false` means the upload is a **deployment a human still has to Publish and can Drop**. Both cannot be true. A tag now triggers the release (`v*`, with the strict `vMAJOR.MINOR.PATCH` check as a step rather than as a glob — the SPI gate's baseline filter is the precedent for not trusting the pattern), a push to a branch triggers nothing, and the dispatch is retained as the dry run. What is guarded is what actually needed guarding: that the tagged commit is **on `main`** (compared through the API, since a tag ref names no branch) and that the tag's version **agrees with the pom it points at** — a disagreement means the tag is on the wrong commit, and the old unconditional `versions:set` would have overwritten exactly that evidence.

**The coordinate that was held back is no longer held back.** `exeris-kernel-tck` had only `src/test` and no `src/main`, so its published main jar was 7 files of META-INF while all 492 real classes shipped under the `tests` classifier — and Central requires a sources jar and a javadoc jar per artefact, neither of which can be produced from empty compile roots. The `Abstract*Tck` classes are that module's published API and now live in `src/main`, so it produces an ordinary jar with sources and javadoc beside it and the exclusion is gone.

**What that move actually cost, measured, because this entry's own estimate was wrong on the dimension that mattered.** It was described as "a milestone-scale slice with a downstream lockstep", on the size of the coordinate change. Counted: 135 files, of which 5 stay in `src/test`, plus a dependency-shape change in four poms — and it compiled on the first attempt after one scope correction. The real cost was somewhere else entirely: the classes moved into a lint and coverage regime written for production runtime code, and **2284 findings appeared at once — 1782 PMD and 502 Checkstyle across 93 files** — while the JaCoCo floor failed outright at 0.00 line coverage against a 0.20 minimum, because a TCK's classes are exercised by the providers that subclass them in *other* modules.

Resolved with rules rather than with skips: `pmd-ruleset-tck.xml` and `checkstyle-tck.xml` are the kernel rulesets minus a named, justified list. PMD's ruleset gets that from the format — it references the kernel's and excludes from it, so a rule added upstream still applies here unless somebody excludes it on purpose. Checkstyle has no config inheritance, so its TCK config is a copy, and `tools/checkstyle-parity-check` is what stops a module added to `checkstyle.xml` from silently skipping these classes: it compares the two configs against a delta the TCK config declares about itself and fails on any difference that is undeclared, or declared and no longer real. Ten PMD rules were deliberately kept live — eight with their findings fixed in the code, and two (`CompareObjectsWithEquals`, `EmptyControlStatement`) answered at eleven individual sites, because excluding either for the module would have covered every future `==` mistake in the other 126 classes too. The L0 ban regexes — ThreadLocal, unstructured concurrency, `Unsafe`, direct `Arena` allocation, DI, `java.util.Date` — are all retained, and the six sites where a TCK message *names* a banned type carry a local suppression rather than the rule being weakened. Coverage is the one structural exemption, alongside the diagnostics CLI's existing one.

The sequencing constraint that put this stream early is now discharged: signing precedes the first artifact intended to carry a signature.

---

### Table-Stakes: SPI Binary-Compatibility Gate (revapi / japicmp in CI)

**Gap (written 2026-06-22; closed in v0.11 — see Status below, and read the Gap as history):** API stability is asserted only in the manual `docs/stability-matrix.md`; there is **no automated API-diff** (no revapi, japicmp, animal-sniffer, bnd-baseline). With out-of-repo Enterprise bindings depending on the SPI, an accidental binary-incompatible change ships undetected. Low-cost, high-value once 1.0 declares SPI stability.

**Owner:** Build / SPI.

**Resolution:** add japicmp or revapi to CI, baselined at the 1.0 SPI surface, failing the build on a binary-incompatible change to `exeris-kernel-spi` (and other published-API modules). Honour the additive-only / pre-1.0 stance until 1.0, then tighten to strict after GA.

**Merge Gate:** CI fails on an unannotated binary-incompatible SPI change; the gate's baseline is the published 1.0 SPI; the stability matrix is cross-checked against tool output.

**1.0 disposition:** **1.0-BLOCKING** — declaring SPI stability without automated enforcement is a promise you can't keep.

**Status (v0.12): DELIVERED in v0.11 — and this entry has read as an open 1.0 blocker ever since.** `tools/spi-api-diff/spi-api-diff.sh` runs japicmp against the previous release tag and fails on a binary-incompatible change to any surface `docs/stability-matrix.md` declares `stable`; it runs as the `SPI Compatibility Gate` job in `.github/workflows/maven.yml`, `--verify-surfaces` refuses an SPI class carrying no maturity row, and `docs/release/spi-api-history.md` is its generated per-release record. Anchored by [ADR-065](adr/ADR-065-spi-compatibility-gate.md).

**Why the false reading survived, stated because the next such entry will hide the same way.** The gate is a shell tool invoked from the workflow, not a Maven plugin, so the natural check — grepping the reactor's poms for japicmp or revapi — returns nothing and reads as confirmation that the Gap is current. The [1.0 scope register](release/1.0-scope.md) reached the opposite verdict (`delivered`, evidence named) from the same tree in the same week, which is the whole argument for keeping a second index over these dispositions.

---

### Table-Stakes: Kernel-Owned Table Schema Evolution

**Gap:** Auto-DDL creates `exeris_saga_state` / `exeris_outbox` / `exeris_outbox_dlq` via hand-rolled `CREATE TABLE IF NOT EXISTS` (opt-in, default off), with a hardcoded 2-file list and **no versioned evolution path** — no schema-version ledger, no ALTER ordering, no Flyway/Liquibase. If a kernel release changes the `saga_state` schema while old-schema in-flight sagas exist, `IF NOT EXISTS` is a silent no-op: the change never applies, and version-blind resume (see Flow versioning above) reads old-shape rows through new code. **Correctness, not convenience** — a schema change breaks in-flight sagas on upgrade.

**Owner:** Persistence subsystem.

**Resolution:** a minimal versioned migration runner for kernel-owned tables — a `schema_version` ledger tracking applied migrations, ordered apply-once `V*.sql` application (not re-run-all), and a documented upgrade contract for in-flight rows. Scoped to kernel-owned tables; operators still bring Flyway/Liquibase for their own schema (existing "initContainer" guidance stays). Pair with the Flow definition-versioning epic so in-flight sagas survive both code and schema change.

**Merge Gate:** an upgrade test creates rows under schema vN, applies the vN+1 migration, resumes the in-flight sagas correctly; double-application is a no-op via the ledger; `AbstractSagaRecoveryTck` gains a cross-version-upgrade case.

**1.0 disposition:** **1.0-BLOCKING** (correctness) — minimally a schema-version ledger + apply-once ordering; full in-flight row transforms can ride the Flow versioning epic.

**Status (v0.12): the ledger shipped with [ADR-073](adr/ADR-073-schema-history-ledger.md); the merge
gate's first clause is now met too.** Double-application-is-a-no-op was already covered
(`CommunitySchemaHistoryLedgerTest`, against a deliberately non-idempotent fixture migration, because
an `IF NOT EXISTS` migration cannot fail an apply-once test and therefore cannot prove one).

What was missing is the clause the entry is actually about. **Every migration test in the repository
started from an empty database** — the one case that cannot break an in-flight saga, because there is
no row to break. `CommunitySchemaUpgradeTest` writes a `PARKED` saga under the `V0.7.0` shape, runs
the **shipped** `MIGRATION_RESOURCES` over it, and reads the row back: it survives intact,
`definition_version` backfills to `VERSION_ABSENT` and `compensation_step_names` to `NULL` — the two
migrations' *opposite* choices, each asserted, because "both columns backfill" would pass against
either. A second upgrade changes nothing.

Mutation-checked: changing `V0.11.1`'s `DEFAULT 0` to `DEFAULT 1` — the wrong choice that migration's
own comment warns against — reddens the two cases that assert the sentinel and nothing else. Removing
an `IF NOT EXISTS` guard reddens all five, which is the suite saying what it is: every case starts
from schema that already exists.

**The pre-ledger upgrade path is the one that makes the guards load-bearing, and it is now covered.**
A database migrated before ADR-073 carries no history rows, so the first boot on the new runner
replays every resource over schema that is already there. Nothing had tested that against the real
files.

**A consequence of ADR-073 nobody had stated, found while trying to fix a stale comment.** The
checksum is SHA-256 over the whole resource with only CRLF normalised — comments included, by
explicit decision ("an edit is an edit whether or not it changed the parse"). The corollary is that
**a shipped migration's comments are immutable**: correcting one refuses the boot of every database
that recorded it. `V0.11.1` and `V0.11.2` both still describe a runner that "replays every resource
on every boot with no applied-migration ledger", which the ledger made false while leaving their
conclusion — the DDL must stay idempotent — true for the pre-ledger path above. Those comments were
left stale deliberately rather than corrected quietly, because correcting them is a boot-refusing
change and that is a decision, not a cleanup. Whoever takes it should decide whether the checksum
ought to cover comments at all.

**The third clause is closed too, and it was not the duplication it looked like.** The previous note
called it a placement question, on the grounds that `AbstractFlowDefinitionVersioningTck` already
covers version-bound resume. Measured: that suite **never rebuilds an engine** — every one of its
forty-odd cases runs inside a single runtime, so the version is read back from a store the same
process wrote. `AbstractSagaRecoveryTck` rebuilds in five places and was version-blind. **The two
axes had never been crossed**, which is exactly what an upgrade is: the process that parked the saga
is gone, and the one that finds the row is running different code.

`CrossVersionUpgrade` adds both directions. A saga parked under v1 resumes on v1 after a rebuild that
hosts v1 *and* v2 — the newest being what an application would naturally have compiled last. An
upgrade that drops v1 refuses with `DEFINITION_VERSION_UNRESOLVED` and **leaves the row recoverable**,
because an operator redeploying v1 has to be able to finish the saga: a refusal that consumed it
would turn an upgrade mistake into data loss.

This is also the path the schema-column backfills reach production by. A row written before
`V0.11.1` carries `definition_version = 0`, and what makes that safe is a refusal on resume — which
only a rebuilt engine reading a row it did not write can actually exercise.

---

### Table-Stakes: `SecretProvider` SPI

**Gap:** Secrets (JWKS signing keys, DB password, TLS key material) enter **purely as plain config** — `PersistenceConfig.password` is a plaintext `String` protected only by toString-redaction; JWKS is a config URI or a static in-memory map. No secret-resolution seam; "Vault" appears only in Javadoc prose. Production needs a Vault/ASM/env-backed seam.

**Owner:** Security / Config (seam in open-core; Vault/ASM drivers can be enterprise / community-add-on).

**Resolution:** define a `SecretProvider` SPI (`resolve(SecretRef) → secret`, env + static drivers in Community; Vault/AWS-SM as additional drivers). Route DB password, JWKS key source, TLS key material through it instead of raw config. Fail-closed on unresolved required secrets.

**Merge Gate:** `AbstractSecretProviderTck` covers resolve/missing/rotation; DB + JWKS + TLS read through the seam; no plaintext secret retained in a config record beyond the resolved-handle boundary; Wall preserved.

**1.0 disposition:** post-1.0. At 1.0 secrets reach the kernel through configuration and external injection, and the security surface 1.0 publishes does not include the seam, as [ADR-100](adr/ADR-100-spi-surfaces-stable-at-1-0.md) states in its Context, answer 2. Adding `SecretProvider` afterwards is an addition to a stable surface, not a change to one.

**Status (v0.12): NOT STARTED — and the disposition above can no longer be satisfied as written.** No `SecretProvider` type exists in SPI, Core or Community; the name appears only in this document and in [RFC-2026-09-02](rfc/RFC-2026-09-02-preview-spi-promotion.md)'s inventory of what 1.0 owes. That is the point rather than the finding: the disposition makes staging conditional on **both** halves — the 1.0 docs declaring the config-plus-external-injection posture **and** the SPI landing in v0.11. The SPI did not land in v0.11 and has not landed in v0.12, so no future work can make that sentence true; only rewriting it can. One of the two has to move — schedule the SPI, or rest the staging on the documented posture alone and say so. Recorded rather than quietly read as satisfied, which is what a conditional nobody re-checks becomes.

---

### Table-Stakes: Per-Tenant Rate Limiting / Quota

**Gap:** `isolationKey` isolates tenant *data*, not tenant *throughput*. Audit found only global admission/throttle + connection-level Rapid-Reset defense — **no per-tenant request quota or rate limit** (no token bucket, no per-tenant counter). A B2B SaaS substrate (BudgetHQ) needs per-tenant throughput limiting so one tenant cannot starve others.

**Owner:** Security / Transport.

**Resolution:** a per-tenant rate/quota contract keyed on `PrincipalContext` / `isolationKey` (token-bucket or net-counter per tenant), integrated with admission, emitting a structured `EX-*` on limit. Keep the limiter pluggable (in-process default; distributed counter later, riding the cache/coordination seams).

**Merge Gate:** `AbstractTenantQuotaTck` covers per-tenant limit enforcement + fairness across tenants under contention; integration test shows one tenant's burst does not shed another's traffic.

**1.0 disposition:** **POST-1.0** — important for the B2B story, not a kernel-correctness GA gate; document the absence explicitly in the 1.0 support matrix. *(This line read "**POST-1.0** (v0.11)" through two milestones in which nothing was scheduled; a version that has passed is not a disposition, so the tag is dropped.)*

**Status (v0.12): NOT STARTED; the cheap half the Resolution asks for is now done.** There is still no token bucket and no per-tenant counter — admission is global, and one tenant's burst sheds against the same counters as every other tenant's. What the disposition itself instructed and nobody had carried out — "document the absence explicitly in the 1.0 support matrix" — is now in `docs/support-matrix.md`, both as a Community-tier limit and as a `post-1.0` row.

---

### Scope Discipline & Declared Stances

**1.0 = narrow, deep, defensible core.** v0.11/v0.12 stack a row of new SPIs — `BlobStorageProvider`, `JobScheduler`, `CacheProvider`, `WebSocketProvider`, `ServiceResolver`, cross-node coordination — each a real subsystem. For a solo founder, bundling these into 1.0 is scope-explosion risk. **Decision: explicitly mark all of these as post-1.0.** *Clarified 2026-08-07 (see [`RFC-2026-06-29`](rfc/RFC-2026-06-29-webclient-service-addressing.md)):* this holds out each named item **as a new SPI/subsystem**. It does not hold out fixing the shape of a subsystem 1.0 already commits to — so `ServiceResolver` stays post-1.0 while multi-peer addressing on the existing `spi.http` client surface is 1.0 scope. Reading the two as one item would let the ruling quietly narrow `http` rather than narrow the SPI count, which is not what it decides. 1.0 is the narrow, deep, *unfalsifiable* core — `transport / http / security / persistence / flow / events` (+ `memory` foundation) — plus the cross-cutting 1.0-blocking items above (preview-clean baseline, supply-chain integrity, SPI binary-compat gate, schema evolution, flow-resume correctness). Better 1.0 unbreakable on six things than shallow on fifteen. RFC-gating already applies to most of these — this makes the post-1.0 tag explicit rather than implied.

**Graph in 1.0 — DECIDED: stays in 1.0.** The earlier keep-or-split question is closed. Graph is substantially complete well before 1.0 and its claims are TCK-backed like the rest of the core: GRAPH-111 (v0.8 Sprint 7) delivered `ExecutionGraphZeroAllocTck` + `GraphChurnRatioTck` with Community bindings (`CommunityExecutionGraphZeroAllocTckTest`, `CommunityGraphChurnRatioTckIT`). No dilution-of-focus concern — Graph is a finished in-scope subsystem, not an open scope risk.

**STS two-branch tax — CI discipline.** The GA-clean-substitution-on-`main` + `preview`-branch plan (Platform Baseline below) is sound, but every change to the four STS sites is now done twice, and the `preview` branch rots without CI. **Mandate:** keep the `main`↔`preview` delta mechanically minimal (substitution confined to the concurrency-policy method boundary), and run the `preview` branch in CI **every commit** so "the intended future `main`" never silently stops compiling.

**Native-image / GraalVM — declare a performance contract, not just a yes/no.** The mechanism is concrete: Panama performs better on HotSpot because FFM downcall stubs and `MemorySegment`/`VarHandle` access are intrinsified and C2-runtime-optimized; the FFM path under native-image is younger and, without PGO, more conservative. The same logic extends to the **zero-alloc / No-Waste-Compute contract**: scalarization via Escape Analysis is peak-tier C2, profile-driven — under AOT without profiles the decisions are more conservative. PGO closes part of the gap but is operationally heavy (instrumented build → profile → optimized build). This is not "native-image is worse"; it is **"native-image is a different performance contract."** Edge/lightweight (startup without warmup, small footprint, small image) is where native-image *wins* and is part of the thesis; the throughput tier stays HotSpot/C2. The decision is *which contract*, not *whether it builds* — a build was already confirmed to compile.

**Actions:** (1) **Pin the zero-alloc / No-Waste-Compute contract explicitly to HotSpot-C2** in `docs/performance-contract.md` — otherwise someone benchmarks the claim under native-image, sees it not hold, and concludes it is *false*; scoping the contract defends the claim. (2) Declare the 1.0 stance in the support matrix: **edge/lightweight = native-image target (enablement planned for 0.13 as an opt-in build, [ADR-103](adr/ADR-103-native-image-opt-in-build.md)); throughput tier = HotSpot/C2** — explicitly stated, not silently absent. (3) Track native-image *enablement* as a separate item — now [its own v0.13 entry](#native-image-opt-in-build-with-metadata-in-the-jars-adr-103), planned as an opt-in build: reachability metadata for FFM downcalls, reflection config for reflective loaders (`GeneratedRoleRegistryLoader` resolves FQNs via reflection), `ServiceLoader` registration, and JFR feature-parity (JFR-first telemetry + `RecordingStream` in TCK — *not* zero-risk; verify custom events and streaming under SubstrateVM).

**1.0 disposition:** declare the **contract** in 1.0 (cheap, defends the claim — the `performance-contract.md` pin is near-term); native-image **enablement** is delivered in **0.13** as an opt-in build under [ADR-103](adr/ADR-103-native-image-opt-in-build.md), with the HotSpot/C2 pin unchanged, and is tracked as [its own item](#native-image-opt-in-build-with-metadata-in-the-jars-adr-103).

**Status (v0.12): both Actions are discharged; one example in the section is overtaken.** Action 1 — pinning the zero-allocation and per-core throughput SLOs to HotSpot/C2 — is `performance-contract.md` §2.2.1. Action 2 — declaring the 1.0 native-image stance — was outstanding until v0.12 and is now a row in `docs/support-matrix.md`, which is where this document's own 1.0 requirements list asks for it and where silence had been reading as "unknown".

**Overtaken, and stated so the ruling is not read as broken:** the opening paragraph lists `WebSocketProvider` among the new SPIs whose bundling into 1.0 is scope-explosion risk. That one was revised into 1.0 on 2026-09-02 and shipped in the same milestone under [ADR-084](adr/ADR-084-websocket-provider-spi.md) — as a **`preview`** surface, which is the form that leaves the ruling intact: 1.0 is unbreakable on the narrow core, and a `preview` SPI makes no semver promise to be unbreakable about. The stance stands; the example no longer illustrates it.

### Transport: Connection Cap Refuses Silently (surfaced by load-test triage, 2026-07-31)

**Gap:** `NativeTcpCarrier`'s accept loop reserves a slot against `TransportConfig.maxConnections()` (default `HttpConfig.DEFAULT_MAX_CONNECTIONS` = 1000, `http.maxConnections`). When the cap is reached it calls `closeQuietly(currentChannel)` and continues: the connection is **accepted at TCP level and then closed with no log line and no JFR event**. From the client the socket opens and dies; from the server nothing happened.

Sharper than "no counter", which is how this was first written: `TransportStats` already carries `totalRejected` — *"cumulative number of connections/streams rejected (load shedding)"* — and the carrier fed it from the PAQS load-shedder alone. The one field an operator consults when asking whether the server is turning work away therefore read **zero while every connection was being refused**. That is worse than absent telemetry, because a zero is read as evidence the fault lies elsewhere.

This is the only refusal path in the kernel with no telemetry at all, which makes it the hardest failure to diagnose and the easiest to misattribute. A load test that trips it sees connection-level errors with a clean server log and will reasonably conclude the fault is elsewhere — a shape that has already cost triage time (see below). It also breaks the Glass-Box premise: every other shed or deny in the kernel emits an event, and admission decisions in persistence emit `AdmissionDecisionEvent` specifically so operators can attribute them.

Two properties make this cap easy to hit unexpectedly: it counts **concurrent connections, not rate**, so a transient overlap of two client phases can cross it at a request rate that is otherwise comfortable; and 1000 is low enough that a keep-alive client pool plus a draining previous pool can exceed it without either alone coming close.

**Owner:** Transport subsystem.

**Resolution:** Emit a JFR event on refusal (`schedulerName`-style shape: bind address, active count, configured cap) and expose the refusal count in transport stats; the event must be single-phase and must not carry peer identity beyond what the transport already records. Independently, review whether a default of 1000 is right for the reference deployment, and whether an accept-time cap is the correct mechanism at all versus admitting and shedding at request level where the response can carry a status. **Do not change the cap's behaviour and its observability in the same commit** — the silence is the defect being fixed; the policy is a separate decision.

**Merge Gate:** Refusal event registered in `docs/subsystems/telemetry.md` §Required Events and asserted by a driver-local JFR test that drives the cap to its limit; transport stats expose a monotonic refusal counter; `docs/subsystems/transport.md` documents the cap, its default, and what a client observes when it trips.

**1.0 disposition:** 1.0-recommended. Transport *is* in the 1.0 core, and an undiagnosable refusal path is the kind of thing that turns a support conversation into an accusation.

**Status (v0.11): observability half DELIVERED; policy half open.** The previous text read "implemented in a separate change and **not yet on the development branch**" and was **true when written and stale by the next morning**: #265 merged 2026-07-31. Corrected 2026-08-08 during the pre-cut audit, and worth keeping as the cautionary example — the sentence was carefully hedged against an unverifiable claim and still ended up asserting something false, because a status pinned to a moment needs re-reading at the cut, not just honest phrasing at the time.

What is on `development/*`: `CommunityConnectionRefusedEvent` and `CommunityAcceptFaultEvent`, both emitted from `NativeTcpCarrier`, and `TransportStats.totalRejected` now summing the accept-time refusals (`refusedConnections`) together with PAQS load-sheds instead of counting only the latter. One deliberate asymmetry is recorded in the event's own javadoc: an accept **fault** is excluded from `totalRejected`, because that field means work the engine *declined*, and a setup failure is not a decision. **Covered by `CommunityConnectionRefusalTest` and `CommunityAcceptFaultTest`**, both driver-local JFR tests present since the v0.11.0 integration — the refusal one over a live `RecordingStream`, the fault one over a `Recording` dumped to a file and read back with `RecordingFile`. This sentence previously read "Not covered by any test", which was wrong when written — see the correction under §"Transport: a connection refused at the cap is invisible" for how a search for the event *class names* missed tests that name the events by their JFR **name string**.

**Status (v0.12): policy half CLOSED under [ADR-081](adr/ADR-081-accept-time-connection-cap.md), and the question it was posed as could not have been answered as posed.** The comparison was "an accept-time cap versus admitting and shedding at request level, *where the response can carry a status*". Measured rather than assumed: `StreamLoadShedder` **closes** the stream (FIN/RST on TCP, `STOP_SENDING` on QUIC) and no server path in any `*/src/main` produces a 503 — the only two occurrences in the tree are the `HttpStatus` constant and the client-side retry policy treating a *peer's* 503 as retryable. So the alternative did not exist, and the property being compared on was held by neither option.

What the ADR rules instead: the two mechanisms are **layers** — the cap bounds connection slots before any bytes, shedding bounds concurrent stream work after the stream exists — so neither substitutes for the other, and a status-bearing refusal would be a *third* mechanism above the connection layer rather than a replacement for either. On the default: `TransportConfig.maxConnections` is one field with one enforcement point that had **two** defaults, 1000 via `http.maxConnections` and 4096 via `transport.maxConnections`, with nothing stating the difference. Unified at **4096** on the only operational evidence available — the project's own benchmark runs had to raise the HTTP value. Which key governs which carrier is now documented, because the standalone carrier is `DISABLED` unless `transport.mode` is set, and setting the transport key on an HTTP deployment therefore changes nothing and reports nothing.

---

### Config: The Operational Knobs `ConfigProvider` Cannot See (T1-4 residue, 2026-08-28)

**Gap:** six operational settings were read straight from system properties, bypassing `ConfigProvider` entirely — so each was reachable by `-D` and by nothing else: not a config file, not the environment, and not `docs/subsystems/config.md`. Two of the six (`http.stream.creditWindowBytes`, `transport.acceptedSendBufferBytes`) were already documented as deliberate direct-`-D` knobs; four were not documented anywhere.

**Owner:** Community transport + memory.

**Resolution, per knob, because they are not one kind of thing.** `transport.socket.backend` and `memory.jfr.sampleEvery` are resolved at construction inside the boot scope, so they now read `ConfigProvider` first and fall back to the published property ladder. `transport.maxTlsRecordsPerRead` and `transport.queueBackpressureEnabled` are **not promoted**: they are `static final` and resolved at class load, before any provider exists and once per JVM for whatever touches the class first. Reading a provider at class initialisation would freeze whatever was bound at that instant — configurable-looking and not configurable, which is worse than an honest `-D`. Promoting them properly means moving them to instance state on the ingress path, a hot-path change owing a measurement; until then they join the documented direct-`-D` category with the reason written down.

**Merge Gate:** the two promoted keys resolve from a bound `ConfigProvider`, outrank the legacy property, and fall through to it when absent — each arm mutation-checked; `config.md` carries a row for all four and states why two of them are `-D`-only.

**1.0 disposition:** part of the 1.0-blocking operational-limit configuration path (ADR-071).

**Status (v0.12): DELIVERED.** Also recorded while cataloguing: with `transport.queueBackpressureEnabled` at its default `false`, the TLS ingress queue is **count-unbounded** rather than merely large. Defensible — entries are off-heap loans the watermark arbiter accounts for, so PAQS sheds under memory pressure — but stated rather than left to be discovered.
### Config: The Four Hardcoded Constants, and Why Only One Became a Key (T1-4 close, 2026-08-28)

**Gap:** four constants were catalogued as "hardcoded operational limits needing a configuration path". Read at their call sites, three of them are not that, and promoting all four would have published knobs an operator cannot use or a driver refuses.

**Owner:** Community persistence + memory, Core flow.

**Resolution, per constant.**

- `TRANSLATION_CACHE_MAX_ENTRIES` (1024, `JdbcPersistenceConnection`) — **promoted** to `persistence.sqlTranslationCacheMaxEntries`. It is a genuine operational limit and worse than it looks: the cache it bounds **never evicts**, so an application with more distinct statements than the bound retains the earliest ones it happened to see rather than the hottest, and re-translates everything else on every call. Raising it was the only lever and there was none. `0` disables; negatives are refused rather than corrected.
- `DEFAULT_NETWORK_OFF_HEAP_THRESHOLD` (32 KB, `CommunityMemoryAllocator`) — **not a key, because the key already exists**. `MemoryProviderConfig.networkOffHeapThreshold` is an SPI record component, validated and bootstrapped; the Community allocator *refuses* any other value with an explicit message, and reads it nowhere at runtime. A new key would publish a setting the driver declines. The constant is the value the driver insists on, and the refusal is the contract.
- `FLOW_PROGRESS_ORDINAL_PROBE_LIMIT` (32, `FlowProgressPublisher`) — **not a key.** It bounds a collision-probe window for an event ordinal; an operator has no basis for choosing a value. What it *did* have is a silent failure: exhausting the window disables `FlowProgress` publication for the life of the process, after which `publishProgress` returns on a cached sentinel and a subscriber never hears anything — indistinguishable from a system in which no flow terminated. Now emits `eu.exeris.kernel.flow.ProgressDisabled`, once, at the transition.
- `MAX_RECLAIM_CADENCE_MS` (5 s, `CommunityTenantPoolRegistry`) — **not a key.** It clamps a *derived* quantity (`tenantIdleTtl / 4`) whose input the operator already controls; a second knob on the output would let the two disagree.

**Merge Gate:** the promoted key resolves from configuration, honours `0`, refuses negatives and defaults when unbound — each arm tested; the give-up event is registered in `telemetry.md`; the two refusals carry their reason at the constant.

**1.0 disposition:** closes the constants half of the 1.0-blocking operational-limit configuration path (ADR-071).

**Status (v0.12): DELIVERED.** With this and the property-read slice, T1-4 is complete: the eight constants, the property reads, the HTTP/1÷HTTP/2 header asymmetry (#342, #362), the PAQS ceiling (#372), the disable-semantics ADR (ADR-071) and the carried-but-unenforced idle timeout (#374). **Three of the twelve catalogued items turned out not to be what the catalogue said** — `SPIN_THRESHOLD`, the off-heap threshold and the reclaim cadence — which is worth carrying forward into how the next sweep is read.

---

### Transport: `idleTimeoutMillis` Was Carried and Enforced By Nothing (surfaced by T1-4 sweep, 2026-08-28)

**Gap:** `http.idleTimeoutMillis` / `transport.idleTimeoutMillis` was read by both config resolvers, validated by `HttpConfigValidation.validateConnectionLimits` against `>= 0`, carried into `HttpConfig`, copied into `TransportConfig`, and rendered by `toString()`. It was **never compared to anything**: outside construction and that `toString()`, no code in SPI, Core or Community read `TransportConfig.idleTimeoutMillis()`. No connection was ever closed for idleness, at any setting.

This is a sharper defect than an unimplemented feature, and the sharpness is in the feedback. The operator who sets the key gets no error, sees the value echoed in diagnostics, and reasonably concludes it took effect — so a connection leak from abandoned keep-alives presents as a capacity problem and gets diagnosed against `maxConnections`, which *is* enforced. A missing knob is discoverable on the first grep; a carried one is not. `HttpConfig`'s own javadoc had been documenting the semantics of a limit that did not exist since the field was introduced — *"connection idle timeout in ms (0 = no timeout)"* — which is the strongest form of the trap, because the contract is stated precisely and is precisely false.

It is the same shape #342 named for the header limits and #372 for the PAQS ceiling: **a name treated as evidence of a consumer.** Three instances in one milestone makes it the cycle's characteristic defect rather than three accidents, and it is worth stating why the shape survives review — every artefact that would reveal it (the key, the validation, the record component, the `toString()`) is present and correct. Only the absence of a *reader* is the defect, and absence is what a diff does not show.

**Owner:** Community transport.

**Resolution:** Enforce it where the reactor already wakes. `NativeTcpIdleReaper`, one instance per reactor, sweeps that reactor's selector keys after dispatch and closes streams whose last read or queued write is older than the configured span, gated to `idleTimeout / 4` clamped to [250 ms, 5 s] so an O(keys) walk never lands on the hot path. Reclamation reuses `NativeTcpCarrier.closeKeyStream` rather than inventing a second lifecycle, and is abortive for the reason that method's contract already gives: a graceful close waits on queued egress, and a peer quiet enough to be reclaimed may never drain it.

**Merge Gate:** `transport.idleTimeoutMillis` closes an idle connection and emits `eu.exeris.kernel.transport.CommunityConnectionIdleTimeout` carrying both the observed idle span and the configured limit; `0` provably reclaims nothing; **a connection that keeps reading is provably not reclaimed** — the last is not optional, since a carrier that reclaimed every connection on a timer satisfies the first two.

**1.0 disposition:** 1.0-blocking as part of the operational-limit configuration path (ADR-071).

**Status (v0.12): DELIVERED.** Enforcement, the JFR event, and `docs/subsystems/{transport,config}.md` landed together; the config table now carries a `transport.idleTimeoutMillis` row and marks `network.idleTimeoutMillis` as the legacy name nothing reads. Recorded here rather than only in the milestone plan because the ROADMAP had **no entry for this gap at all** — the sweep that found it was looking for hardcoded constants, and this was the opposite failure: a limit that was configurable all along and enforced nowhere.

---

### Graph: Heterogeneous Multi-Hop Traversal (surfaced by dogfooding, 2026-07-31)

**Gap:** `GraphTraversal` (`exeris-kernel-spi/.../graph/model/GraphTraversal.java:28`) carries exactly **one** `GraphEdgeDescriptor`, and every `GraphSession` entry point that consumes a traversal takes that single-edge shape: `traverseBreadthFirst(GraphTraversal)`, `streamBfsJson(GraphTraversal)`, and `findShortestPath(GraphEdgeDescriptor, source, target)`. There is no method accepting a heterogeneous path. A two-hop query over different relationship types — `User -[PURCHASED]-> Product -[SIMILAR_TO]-> Product` — is therefore not expressible as one request; a caller must issue hop one, materialise the intermediate node set, and issue hop two per node.

That is not merely inconvenient. It moves the join into application code, which (a) costs one round trip per hop and an N+1 fan-out on the second, (b) puts the intermediate result set on the heap, against the No-Waste-Compute contract the graph subsystem otherwise honours through `streamBfsJson`'s `LoanedBuffer`, and (c) leaves the second hop's tenant scoping to the caller rather than to the engine. Recommendation traversal is the canonical graph use case, so this is closer to a missing primitive than to a missing convenience.

**Owner:** Graph subsystem.

**Resolution:** RFC before ADR — the option space is open and the choice is a contract shape, not a defect fix. Options to compare: (a) a `GraphPathSpec` carrying an ordered `List<GraphEdgeDescriptor>` with a per-hop depth, consumed by a new `traversePath(...)`; (b) generalising `GraphTraversal.edgeDescriptor` to a set with a per-hop predicate; (c) declining the primitive and documenting the client-side composition as the supported pattern, on the grounds that arbitrary path expressions are a query-language problem the kernel deliberately does not own. Any option that lands must state how depth interacts with hop count (a five-hop path with `maxDepth=3` needs a defined meaning), and must keep `StorageContext` scoping engine-side on every hop.

**Merge Gate:** RFC accepted with one shape and dissent recorded. If a primitive lands: `AbstractGraphSessionContractTck` covers a heterogeneous two-hop path, a hop that matches nothing (empty result, not error), depth interaction, and a cross-tenant probe proving the second hop cannot escape the caller's isolation key; both bindings green; the zero-copy streaming variant covered, not only the `List<UUID>` one.

**Decision (2026-10-08).** [RFC-2026-10-07](rfc/RFC-2026-10-07-graph-multi-hop.md) accepted Option A, an ordered `GraphPathSpec` run by `traversePath` and `streamPathJson`; [ADR-102](adr/ADR-102-graph-spi-anchor-and-multi-hop-traversal.md) records it with its verification cases. Implementation is planned for 0.13; graph stays `preview` at 1.0.

**Status (v0.13): DELIVERED.** Verified by `AbstractGraphSessionLiveContractTck` (`CommunityGraphSessionPostgresContractTckIT` and `CommunityGraphSessionNeo4jContractTckIT` in `persistence-rls-gate`), `AbstractGraphDialectTck`, `AbstractGraphSessionContractTck`, and `CommunityGraphSessionGuardTest`. No allocation factor is published until ADR-102's measurement has run.

**Corroborated from the cost side (2026-08-27).** The gap above was written from expressiveness: a two-hop heterogeneous query is not sayable in one request. The benchmark track reached the same wall from the other direction. The graph arm originally ran inside the saga scenario; splitting the two left a standalone graph scenario that is **not ready to run**, because client-side hop composition is what it would be measuring. It is blocked pending the cost work this entry describes, which means the missing primitive is now holding up a measurement rather than only an API.

**The round-trip cost is no longer an estimate.** This entry argued "one round trip per hop and an N+1 fan-out on the second" qualitatively. The corrected churn TCK puts a number on the unit: a 1-hop traversal returning **one** id costs **~11.7 KB of allocation for 16 bytes of payload** — the shape of every second-hop call in an N+1 fan-out. Against ~142 KB for a single 500-id traversal, composing the same query client-side over 500 intermediate nodes costs ~5.8 MB where the engine-side path would cost ~142 KB: roughly **forty times the allocation for the same answer**.

**1.0 disposition — REVISED 2026-08-27: in 1.0, not in 0.12.** The previous reading was *post-1.0*, on the narrow ground that graph the subsystem is in 1.0 while *this contract widening* is new surface the scope ruling never assessed, and that adding it inside the 1.0 window would re-open a deliberately closed question. That reasoning is superseded, for two reasons that both post-date it:

- **The cost evidence above**, which converts the gap from a convenience argument into a No-Waste-Compute one — a fortyfold allocation penalty for expressing the canonical graph use case is not a scope question.
- **Half the evidence the original ruling leaned on was not evidence.** That ruling was taken "on the strength of GRAPH-111's zero-alloc and churn-ratio TCKs". The churn-ratio TCK is the one shown in the entry above to have reported a JFR sampler draw rather than a byte count; it certified nothing about this path until 2026-08-27. The zero-alloc TCK is untouched by that finding and stands.

**Sequencing: not v0.12.** The RFC this entry requires has not been written, and v0.12 is committed elsewhere. The 1.0 commitment is to the primitive landing before the GA cut, not to the release that carries it.

---

### Flow: Parallel Steps Cannot Be Expressed, and Four SDK Attributes Are Waiting On It (surfaced 2026-09-01)

**Tracked as #584** (requested by `exeris-tooling`). The RFC the issue asks for is v0.13 work; the
runtime capability keeps the 1.0 disposition below.

**Gap:** `@SagaStep` in the SDK declares `parallel`, `waitForAll` and `failFast`, and `@Saga` declares
`compensationStrategy` and `compensationOrder`. The kernel has no model for any of the first three:
`FlowDefinition` is an ordered `List<FlowStepDescriptor>` with distinct names, and
`FlowStepDescriptor` is `(stepId, name, action, compensation)` — no grouping, no fan-out, no join.

**The constraint is the checkpoint, not the definition.** Two things make this bigger than adding a
field:

- `FlowSnapshot.currentStep` is **one integer**, advanced by one. A parallel group has no single
  position — resuming one needs the *set* of steps already done, which is a different checkpoint
  rather than a wider one.
- `compensationStack` is **plan positions unwound in reverse**. Compensating a fan-out is not a
  reverse-order pop: branches have no order relative to each other, and a partial failure inside a
  group has no defined unwind.

Both are load-bearing for ADR-062/ADR-064's fail-closed resume, which is the correctness property
this milestone spent three PRs on.

**Why this entry exists rather than a generator ticket.** A downstream report attributed the unread
attributes to the annotation processor. Emitting a linear chain is the *correct* compilation of
`parallel = true` while the runtime offers nothing else — a generator that emitted anything else
would be inventing a contract. Filing them as generator omissions would record the absence of a
kernel contract as someone else's negligence. Two of the six attributes in that report do belong to
tooling (`compensationStrategy`, `compensationOrder` — the kernel already has compensation
semantics), and one is not a gap at all (`order` is read by both producers).

**Owner:** Flow subsystem.

**Resolution:** an RFC, not an ADR — the shape is genuinely unsettled and the options differ in their
durability contract, which is the expensive part. It has to answer at least: what a checkpoint for a
partially-complete group is; what compensation means when a branch fails and its siblings are still
running; whether `failFast` cancellation is expressible at all given that a step action is an opaque
`FlowStepAction`; and whether a group is a step-list nesting or a first-class node type. Until that
exists, `docs/subsystems/flow.md` states the linear constraint so the SDK attributes have something
authoritative to point at.

**1.0 disposition:** post-1.0 as a runtime capability. The *statement* of the constraint is 1.0 — an
SDK annotation whose declared semantics the runtime silently ignores is a documentation defect on the
1.0 surface, and that half is delivered here.

**Status (v0.12): the constraint is recorded; the capability is not.** Verified rather than assumed:
`FlowDefinition`, `FlowStepDescriptor`, `RuntimeFlowInstance.currentStep` and `FlowSnapshot` were all
read before this entry was written, and nothing in SPI or Core names parallelism.

**Status (v0.13): NOT STARTED — RFC deferred.** `docs/rfc/` carries no parallel-steps document, and
`FlowDefinition` and `FlowStepDescriptor` still model an ordered linear list.

---

### Flow: No Way to Await a Flow (surfaced by dogfooding, 2026-07-31)

**Gap:** `FlowScheduler` exposes `schedule(FlowExecutionPlan, FlowContext)` returning `void`, plus `park`, `wake`, and `lookupParked`. Neither it nor `FlowEngine` offers any completion surface — no handle, no join, no completion callback, no terminal-state future. A caller that starts a flow has no supported way to learn that it finished, short of polling a snapshot store or subscribing to an event the flow itself must be written to emit.

This is a genuine product-SPI gap rather than a stylistic one. Request/response over a flow — "run this saga, answer the HTTP call when it settles" — is a shape downstream applications reach for immediately, and today it has no kernel answer at all. Every consumer invents its own correlation and waiting mechanism, which is the duplicated-unaudited-code failure the kernel exists to remove.

**Owner:** Flow subsystem.

**Resolution:** RFC. The design question is not "add a future" — it is what completion *means* for a durable, parkable, cross-restart flow, and that is exactly where a naive API would mislead. Points the RFC must settle: whether awaiting is even coherent for a flow that may park across a restart (the awaiting caller does not survive it); whether the surface is a terminal-state observer rather than a join; the relationship to the existing terminal-state catalog and to `FlowSnapshotStore`; the timeout contract and what a caller observes when a flow outlives its awaiter; and whether this composes with, or duplicates, the choreography wake path. **Must not acquire a `CompletableFuture`** — banned on orchestration paths — nor a new `StructuredTaskScope` site, per the Platform Baseline below.

**Merge Gate:** RFC accepted with one shape and dissent recorded. If a surface lands: `AbstractFlowSchedulerTck` covers completion after a normal terminal state, after a compensating/failed terminal state, a timeout, an awaiter racing a park, and an awaiter that gives up before the flow settles (no leak, no orphaned registration); Community binding green.

**1.0 disposition:** post-1.0. 1.0 ships without a completion surface; the RFC above decides its shape afterwards, and that shape has to add to the stable flow surface rather than change it.

**Status (v0.12): NOT STARTED — and no longer blocked.** The sequencing condition above is discharged: the flow-versioning and continuity work it waited on shipped in v0.11 (ADR-062, ADR-064 with amendments A4/A5), so this is ripe rather than deferred. What has not happened is the decision — `docs/rfc/` carries no flow-await document, and `FlowScheduler.schedule` still returns `void`, so there is no completion surface for anything to await on. Carried to v0.13 as a decision-only slice: the RFC is one PR and it gates every shape an implementation could take.

**Status (v0.13): NOT STARTED — deferred.** `docs/rfc/` still carries no flow-await document, and
`FlowScheduler.schedule` still returns `void`.

---

### Flow: A Durable Saga Does Not Survive a Restart Intact (surfaced 2026-12-22)

**Gap:** Snapshots persist a flow's position, but an instance that parks and is restored after a restart does not finish as it would have without one. Seven defects make up the gap:
- Startup never enumerates parked instances, although ADR-013 §6 says it does, so nothing restores them (#867).
- Two engines over one snapshot store can both resume one instance (#671).
- A park carries no wake-at time, and the flow timeout counts the time spent parked (#874).
- A step and its snapshot carry no isolation scope, so a tenant-scoped step runs unscoped (#873).
- `maxRetries` is stored and never read: a throwing step is compensated on its first failure (#865).
- Closing the engine interrupts running steps and compensates their instances (#866).
- Flow persistence boots without its table and then fails every schedule (#868).

**Owner:** Flow subsystem.

**Resolution:** one ADR for the isolation scope of an instance, the wake-at time, retry and the restart contract, so that `FlowSnapshot` and the snapshot table change once. #671 lands before #867: restoring at startup without an owner fence would let two engines resume the same instance.

**Merge Gate:** an end-to-end test on PostgreSQL in which a tenant-scoped saga parks, the process is killed, and a second boot completes it with no effect applied twice; TCK cases for retry before compensation, for a step interrupted by shutdown, and for restoration at startup; a boot without the snapshot table fails and names it.

**1.0 disposition:** **1.0-blocking**, due in the first release candidate.

**Status (v1.0): NOT STARTED.** The seven issues above are open.

---

### Events: A Handler Does Not Run Under Its Publisher's Isolation Scope (surfaced 2026-12-22)

**Gap:** `EventBus.publish` runs each handler on a virtual thread that inherits no binding. The publisher's tenant reaches the handler only as an ordinal, and `IsolationKeyRegistry` has no lookup from ordinal to key. `subscribeScoped` (ADR-101) needs the tenant when the subscription is made, which a subscriber composed at boot does not have.

**Owner:** Events subsystem.

**Resolution:** dispatch binds the publisher's isolation scope around the handler, on the in-memory and the brokered path alike. Request-scoped resources do not travel with it (#872).

**Merge Gate:** the event-bus TCK holds every binding to it: a handler of a scoped event observes the publisher's scope, a handler of an unscoped event observes none, and neither observes the publisher's request session.

**1.0 disposition:** **1.0-blocking**, due in the first release candidate.

**Status (v1.0): NOT STARTED.**

---

### Persistence: A Nested `executeManaged` Depends on Where the Caller Runs (surfaced 2026-12-22)

**Gap:** Inside an HTTP request a nested `executeManaged` reuses the pinned connection and is refused with SQLSTATE `25001`. Outside a request it opens a second connection and commits independently. `TransactionalExecutor` states neither (#870).

**Owner:** Persistence subsystem.

**Resolution:** one stated rule for a nested call, the same in both settings: it joins the enclosing transaction, and a call that cannot be honoured on that connection is refused without touching it. See `docs/subsystems/persistence.md`.

**Merge Gate:** a TCK case runs the same nested call with and without a request session and expects one outcome; Community binding green.

**1.0 disposition:** **1.0-blocking**, due in the first release candidate.

**Status (v1.0): DONE.** `AbstractNestedTransactionTck`, bound in Core and Community over a pinning and a non-pinning engine. A host can ask about pinning through `PersistenceEngine.connectionAffinity` (#822).

---

### HTTP Client: Outbound TLS Cannot Be Stated Per Client Through the SPI (surfaced 2026-12-22)

**Gap:** `HttpProvider.createClientEngine(HttpConfig)` cannot say whether the peer speaks TLS. The Community driver uses verified TLS whenever a crypto provider is bound, so a client for a plain-HTTP peer fails in the handshake. The overload that takes a requirement is on the Community class, and the only other switch is process-wide (#871).

**Owner:** HTTP subsystem.

**Resolution:** an additive SPI way to state the outbound TLS requirement per client engine. An unstated requirement keeps today's behaviour, and a stated requirement for verified TLS never falls back to plaintext.

**Merge Gate:** an integration test on a kernel with a bound crypto provider in which one client reaches a plain-HTTP peer and another a TLS peer; the SPI gate reports the change as additive.

**1.0 disposition:** **1.0-blocking**, due in the first release candidate.

**Status (v1.0): DELIVERED** — `HttpProvider.createClientEngine(HttpConfig, HttpClientTls)` (ADR-074 A4), a default method; `CommunityHttpBootstrapIntegrationTest#httpSubsystemServesHealthEndpointOverTls` runs a `VERIFIED` and a `PLAINTEXT` client on one booted kernel, and `AbstractHttpClientTlsRequirementTck` judges the contract.

---

### Cross-Cutting: Operational Limits With No Configuration Path (surfaced 2026-07-31)

**Gap:** Several protective limits are compile-time constants with no key, no override, and no way to disable them. They are reasonable *defaults* and poor *only settings* — a deployment cannot raise one for scale, lower one for a constrained node, or switch one off to measure something else.

**PAQS has no configuration surface at all.** `AdmissionController` is constructed as `new AdmissionController(arbiter)` — no config object — and neither the transport scheduler package nor the community events package reads the config provider once. There is no `paqs.*` or `events.*` key anywhere.

| Constant | Value | Location | Note |
|---|---|---|---|
| `MAX_ACTIVE_STREAMS` | 5 000 | `AdmissionController` | Its own Javadoc: sheds "regardless of memory pressure" |
| `SPIN_THRESHOLD` | 10 000 | `PaqsScheduler` | |
| `TRANSLATION_CACHE_MAX_ENTRIES` | 1 024 | `JdbcPersistenceConnection` | |
| `DEFAULT_NETWORK_OFF_HEAP_THRESHOLD` | 32 KiB | `CommunityMemoryAllocator` | |
| `FLOW_PROGRESS_ORDINAL_PROBE_LIMIT` | 32 | `FlowProgressPublisher` | |
| `MAX_RECLAIM_CADENCE_MS` | 5 000 | `CommunityTenantPoolRegistry` | |

The HTTP/1 ÷ HTTP/2 rows are the sharpest: `http.maxRequestHeaderSize` and `http.maxRequestHeaderCount` are honoured on HTTP/1 and silently stop applying once a client negotiates h2. Nothing on the config surface says so.

**A second class is worse than hardcoding — knobs that are not configuration.** Four settings are read straight from `System.getProperty`, so they sit outside the config provider: not hot-reloadable, invisible to `KernelConfigRegistry`, and undocumented beside the `http.*` / `transport.*` keys — `exeris.transport.maxTlsRecordsPerRead` (32), `exeris.transport.queueBackpressureEnabled` (false), the memory JFR sampling interval, and the socket-backend selector. These *look* configurable to whoever wrote them and are undiscoverable to whoever operates them.

**Owner:** Transport / HTTP / Persistence / Memory, coordinated — the shape of the answer should be one convention, not four.

**Resolution:** Promote the operational limits above onto the config provider under their subsystem namespaces, and decide **once** what "disable" means for a protective limit — an explicit unbounded sentinel, or a documented refusal to offer one. That decision is the substantive part: an admission controller with no ceiling is a legitimate configuration for a JVM-controlled deployment and a foot-gun for a shared one, and the contract should say which it supports rather than leaving it to whether a constant happens to be reachable. The four system properties either become real keys or are documented as deliberate escape hatches; the present state is neither. Protocol invariants (HPACK table shapes, status-code ranges, UTF-8 boundaries) stay hardcoded and are explicitly out of scope.

**Status (v0.13): DELIVERED — the header limits and the admission ceiling are wired (v0.12), the four constants and the four system properties are settled in the two child entries (v0.12), and the Merge Gate holds as worded below, its TCK clause met for the three HTTP/2 header keys by a contract suite (v0.13).** [ADR-071](adr/ADR-071-operational-limit-configuration-path.md) settled the disable semantics and made the two h1 header keys true (exeris-systems/exeris-kernel#342), the three h2 header keys followed (#362), and `transport.paqs.maxActiveStreams` now carries the PAQS admission ceiling on `TransportConfig`, read at **both** sites that build one — the transport subsystem and the HTTP listener's own carrier — with `-1` meaning no ceiling and `0` refused at startup. Admission has the TCK coverage the gate asks for: a lowered ceiling bounds concurrently served streams under load, and the unbounded sentinel admits past the default.

**Two corrections this slice made to the table above rather than to the code.** `SPIN_THRESHOLD` is listed here as a PAQS operational limit and is not one — it is reachable only from `PaqsScheduler.close()` and bounds how the shutdown drain spends CPU while waiting, so it stays a constant with a documented refusal rather than becoming a key nobody should turn. And the constant in that class an operator might genuinely have a view about is missing from the table: `DRAIN_DEADLINE_NANOS` (60 s), whose own javadoc reasons about container grace periods. It already carries a reasoned refusal; the point is that the sweep catalogued the wrong one of the two.

**Constants and system properties, settled per item.** `TRANSLATION_CACHE_MAX_ENTRIES` became `persistence.sqlTranslationCacheMaxEntries` (the constant is now `JdbcPersistenceConnection.DEFAULT_SQL_TRANSLATION_CACHE_MAX_ENTRIES`); `DEFAULT_NETWORK_OFF_HEAP_THRESHOLD`, `FLOW_PROGRESS_ORDINAL_PROBE_LIMIT` and `MAX_RECLAIM_CADENCE_MS` stay constants with a reasoned refusal, stated at each constant and in §"Config: The Four Hardcoded Constants, and Why Only One Became a Key". Of the four system properties, `transport.socket.backend` and `memory.jfr.sampleEvery` resolve through `ConfigProvider` first; `transport.maxTlsRecordsPerRead` and `transport.queueBackpressureEnabled` are documented direct `-D` knobs, with the class-load reason (§"Config: The Operational Knobs `ConfigProvider` Cannot See").

**Merge Gate, last clause.** It asks for no **undocumented** read rather than no read: `docs/subsystems/config.md` note ⁑ documents direct `-Dexeris.<key>` knobs as the shape ADR-071 permits, and a `static final` resolved at class load cannot read a provider that does not exist yet. Measured by enumerating every `System.getProperty`, `System.getProperties`, `System.getenv`, `Integer.getInteger`, `Long.getLong` and `Boolean.getBoolean` call in every module's `src/main`: each read of operational policy is documented — in `config.md`, or for node identity in `bootstrap.md`, the kernel profile in `operations/reference-deployment.md`, and the OpenSSL library paths in `crypto.md`. Two reads had no row and gained one in `config.md`: `exeris.transport.defaultMaxReactors` (the cap on `TransportConfig.DEFAULT_REACTOR_COUNT`) and the `exeris.persistence.properties.*` / `EXERIS_PERSISTENCE_PROPERTIES_*` JDBC data-source passthrough; the `transport.socket.backend` row now names the `SOCKET_BACKEND_ENV` alias its ladder also reads. The remaining reads are not operational policy: platform detection (`os.name`), the config provider's own `-Dexeris.<key>` / `EXERIS_<KEY>` resolution, the config directory and the graph backend's connection settings (endpoint and credentials), the TCK and benchmark harness properties in `exeris-kernel-tck`, the test-kit fixtures, and the JFR reporter's `java.version` stamp.

**Merge Gate, TCK clause.** Admission is covered by `AbstractPaqsSchedulerTck` (`ceilingBoundsConcurrentlyServedStreams`, `unboundedAdmitsPastDefaultCeiling`). **Ruled: the three HTTP/2 header keys — `http.maxHeaderBlockSize`, `http.maxHeaderListSize`, `http.maxStringLiteralSize` — need a TCK contract before 1.0**, because coverage below the TCK tier (`Http2HeaderBlockAssemblerTest`, `HpackDecoderTest`, the driver's `CommunityHttpRequestProcessorTest`) binds only the implementation it tests, and nothing would obligate a second HTTP/2 server to honour a bound an operator set. The contract is `AbstractHttp2HeaderLimitTck`, bound for Community by `CommunityHttp2HeaderLimitTckTest`. It judges each key on the wire, over cleartext HTTP/2 with prior knowledge and hand-built frames: a request whose measured quantity equals the limit is served, a request one octet over it is refused and never reaches the handler, and `http.maxHeaderListSize` is the value advertised as `SETTINGS_MAX_HEADER_LIST_SIZE`. A refusal is a `431` on the stream, `RST_STREAM` with an error code, or `GOAWAY` with an error code naming the stream unprocessed; a refusal that keeps the connection keeps the HPACK dynamic table in step, so a request that references entries the refused block added is served with them; a block that does not decode is `GOAWAY(COMPRESSION_ERROR)`. Community refuses an oversized block with `GOAWAY(PROTOCOL_ERROR)` and an oversized field section or literal with `431` on the stream after reading the block to its end.

**Merge Gate:** Each promoted limit has a key, a documented default, and a stated disable semantics; TCK coverage where the limit changes observable behaviour under load (admission and the HTTP/2 header limits at minimum); `docs/subsystems/*.md` config tables updated; no undocumented `System.getProperty` read for operational policy in `src/main`.

**1.0 disposition:** **1.0-blocking.** A runtime that cannot be tuned for the deployment it runs in is not operable, and the HTTP/2 asymmetry means an operator can believe a limit is set while it is not. Both are the kind of thing that has to be right *before* external consumers exist, because changing a limit's default or its disable semantics afterwards is the change nobody can absorb quietly.

---

## Platform Baseline for 1.0 GA — JDK 25 LTS + Preview-Clean Critical Path (decouple `StructuredTaskScope`)

### Runtime / Platform: a 1.0 GA artifact must not require `--enable-preview` of its consumers

**Gap:** The build today targets JDK 26 with `--enable-preview` enabled globally (`pom.xml` `maven.compiler.release=26` + `--enable-preview`). The **only** preview API on which the runtime depends is `StructuredTaskScope` (still preview in JDK 26, continuing the multi-release JEP 453→462→480→499→505 preview chain); every other Loom/Panama primitive the kernel stands on is already **GA**: virtual threads (JEP 444, GA in 21), `ScopedValue` (JEP 506, GA in **25 LTS**), and the Foreign Function & Memory API (JEP 454, GA in 22). `StructuredTaskScope` is on a long preview track (seventh preview in JDK 27, with the exception model still changing — `Joiner` join-exception type parameter, `FailedException` → `ExecutionException`) and its own design lead calls a JDK 29 exit from preview "optimistic". JEP 401 (value classes) is *also* only a preview in JDK 28. So neither of the two headline JDK 28 features is GA in 28.

This matters because `--enable-preview` is **not** a per-library opt-in — it is a whole-compilation + whole-JVM flag, and preview bytecode is stamped (`minor_version = 0xFFFF`) and pinned to one exact major: a class built with preview on 26 will not load on 25/27/28 *even with the flag*. For an open-core artifact published to Maven Central this **inverts the dependency contract** — every downstream application would have to build and run its *entire* codebase with `--enable-preview`, be pinned to our exact JDK, and accept that all of *its* code falls under the "may change/disappear next release" preview contract. Many enterprises ban preview in production outright, which would exclude exactly the LTS segment that `exeris-kernel-enterprise` targets. **A "1.0 GA" that depends on a preview API on its critical path is internally contradictory.**

**Verified scope (narrower than "the whole runtime", larger than "one bootstrap seam"):**
- The **SPI is already preview-clean for `StructuredTaskScope`**: zero `import …StructuredTaskScope` across `exeris-kernel-spi/src/main`; every mention is descriptive javadoc (`{@code StructuredTaskScope}`, not `{@link}`), so a consumer compiling against the SPI is **not** forced into `--enable-preview` by STS. The Wall already holds here.
- The preview *taint* lives in **shipped Core/Community bytecode**. Load-bearing `StructuredTaskScope` type usage (actual imports, verified on HEAD) is in exactly **four** default-path sites — `core/bootstrap/SubsystemOrchestrator` (parallel subsystem start), `core/events/InMemoryEventBus`, `core/events/outbox/OutboxOrchestrator`, and `community/events/CommunityEventLoop`. These compile with `--enable-preview` and ship as major-pinned bytecode.
- **Anticipated, not yet present:** the planned `KafkaEventLoop` (ROADMAP §"Events: Kafka/Redpanda Driver — Core-Shared Implementation Model", step 4) *intends* to wrap the consumer poll cycle with `StructuredTaskScope`, but it is **not implemented** today (zero `StructuredTaskScope` in `exeris-kernel-community-kafka/src/main`). Build it on the GA structured-concurrency layer from the start so it never becomes a fifth taint site.

**Track policy, stated as a rule rather than left implicit (settled 2026-08-06).** The two lines select
their JDK by opposite criteria, and every guardrail below reads differently depending on which one it is
about:

| | Default line (`main`) | `preview` branch |
|---|---|---|
| JDK | **LTS only** — JDK 25 today, 29 next | **Latest, LTS or not** — JDK 28 today |
| Preview flags | none; `--enable-preview` is the thing being removed | `--enable-preview`, by definition |
| Concurrency | virtual threads + explicit `ScopedValue` rebind (both GA) | `StructuredTaskScope` |
| Carriers | records / immutable finals, Valhalla-*ready* by discipline | JEP 401 value classes, once exercised |
| Artifact | the distributable `1.0` | `1.0-preview`, for JVM-controlled deployments |

The preview branch is not a research fork: it is the intended future `main`, and it converges at an LTS.
If `StructuredTaskScope` exits preview in **JDK 29 LTS**, the preview line *becomes* the GA line at that
release — which is why "track the newest JDK" is a requirement on it and not an indulgence. It has to
have already absorbed the API churn by the time the LTS lands.

**JDK 28 confirmed (checked 2026-08-04), and it does not move the GA floor.** Targeted JEPs: **401 Value
Objects (Preview)**, **539 Strict Field Initialization in the JVM (Preview)**, 535 Shenandoah
generational-by-default. Both Valhalla-relevant JEPs are **preview**, so 28 changes nothing for `main` —
it is the preview branch's next JDK, exactly as step 3 anticipated. JEP 539 was not in the original
analysis and is worth naming: strict field initialization is the companion that makes value classes
sound, so the "Valhalla-ready carriers" guardrail moves from a style rule to something **executable on
the preview branch** once that branch is on 28. Testing it there is the point of the branch existing;
`main` keeps the discipline without the flag.

**Resolution (target: complete before 1.0 RC; phased across v0.10–v0.12):**
1. **Baseline at JDK 25 LTS**; compile the *default* artifacts **without** `--enable-preview`. (First confirm via audit that no *other* preview API is on the critical path or in shipped bytecode — STS is believed to be the only one; treat this as the first acceptance step.) A syntactic audit of **JEP 507** (primitive types in patterns / `instanceof` / `switch`, preview in 25/26 — the obvious second candidate given the kernel's primitive density) found **zero** usage in `*/src/main`: no primitive `instanceof`, no `case <primitive> var` type patterns, and all 37 `switch` selectors are over enum / `String` / `char` / `int` (i.e. pre-JEP-507 GA forms — no `long`/`float`/`double`/`boolean` selector). So STS remains the sole *known* preview dependency; the **definitive** confirmation is a clean no-`--enable-preview` compile of the default reactor (the gate below).
2. **GA-clean substitution at the orchestration seam the bootstrap already exposes — for the distributed `main` only** (The Wall): a thin GA implementation — `fork` / `join-as-unit` / `cancel-on-failure` over **virtual threads** (GA 21) with **`ScopedValue`** binding-propagation re-established manually in the fork helper (`ScopedValue.where(...).call(...)` around each child, since automatic inheritance is the part ergonomically fused to STS). Substitute it at the four STS sites on `main` at the existing concurrency-policy method boundary (e.g. the private `startParallel` in `SubsystemOrchestrator`) — not a new injectable strategy, and `main` holds only the substitution, never two implementations side by side. This is a **temporary GA-clean cut, not a permanent replacement**: `StructuredTaskScope` stays the *intended* implementation (carried on the preview branch, step 3) and returns to `main` once STS is GA. Determinism + per-phase custom JFR startup events make the substitution a usable property in its own right, but it is not positioned as the long-term default.
3. **The `StructuredTaskScope` version (and, later, the JEP 401 value-class version of the carriers) lives on a thin, temporary `preview` branch — the *intended* future `main`, not an adapter artifact.** Direction matters: `preview` is the richer, target kernel; `main` is its preview-clean cut (step 2), not the other way round. The preview branch builds with `--enable-preview` on the **newest** JDK, LTS or not, and **tracks the moving STS API across releases** (26 → 27 → 28 …) — a separate build line on its own toolchain absorbs that naturally, where a same-reactor module would not (`--enable-preview` pins bytecode to one major). Tracking the newest is a requirement, not a preference: this branch converges into `main` at an LTS, so it must have absorbed the churn before that LTS lands, not after. It is published as a separate `1.0-preview` artifact for JVM-controlled deployments (BudgetHQ and a closed-source consumer) and EA testing. When STS — and value classes — reach GA, **`preview` replaces `main`** and the branch dissolves. Because the preview-bearing code is never on `main`, the default tree cannot be accidentally contaminated (there is nothing to pull in).
4. **Certify on JDK 29 LTS from launch.** 28 is an STS (~6-month) release; the enterprise segment runs LTS. Since the GA primitives in 25 are also present in 29 (29 ⊇ 28 ⊇ 25 for GA features), certifying 29 is near-free — do **not** pin 1.0 solely to JDK 28. "Ready for JEP 401 value classes on 28" stays a forward-portability / marketing-position story, not a floor pin.

**Note on the repository guardrail** (`.agents/policies/jdk-and-preview-track.md`)**:** the repo strong-default "prefer `StructuredTaskScope` for orchestration concurrency" remains the *design ideal* and stays in force for JVM-controlled deployments and the `preview` branch (which is, after all, the intended future `main`). This baseline is the justified exception for the **distributable default artifact**, where the preview-distribution constraint (whole-app flag + bytecode major-pinning + enterprise preview bans) outweighs the ergonomic preference. The exception is scoped to the four sites on `main`; everywhere a JVM is controlled, STS stays preferred.

**Merge Gate:** the default Core + Community reactor compiles and all TCK/CI gates pass on **JDK 25 LTS with no `--enable-preview`**; two **airtight, binary** acceptance checks are CI-enforced — (1) **no preview type in any exported SPI signature or in generated (codegen) code**, and (2) **the default `main` artifact contains zero preview bytecode** (`minor_version 0xFFFF` scan). There is no adapter dependency to exclude: the preview-bearing code is not on `main` at all (it lives on the `preview` branch), so the contamination paths that would otherwise need guarding — co-packaging, eager `ServiceLoader` discovery, a stray transitive dependency — cannot arise on the default tree. The preview branch builds separately with `--enable-preview` on the STS-target JDK. The gate applies to **shipped `main` bytecode only**: test and TCK fixtures continue to compile under `--enable-preview` exactly as today (they are not distributed), so STS may stay in test scope. *(Overtaken in v0.12 — see "The test-scope carve-out is closed" below. The gate's scope is unchanged; the carve-out it left open is now empty.)*

**ADR:** the GA-clean orchestration substitution on `main` + the `preview`-branch distribution model (`preview` = intended future `main`) is an architecture decision and warrants a dedicated ADR — **reserve the next free number in `~/exeris-systems/exeris-docs/adr-index.md` when the design firms up** (do not claim a number now). It ties to the existing bootstrap-orchestration-seam direction.

**Status (v0.11): DELIVERED.** Surfaced 2026-06-18 from the JEP 401 + `StructuredTaskScope` GA-timeline analysis; closed 2026-08-08 under **ADR-066**. The distributed artifact now builds on **JDK 25 LTS with no `--enable-preview` on main sources** and imposes neither on consumers.

**Measured, not asserted.** Acceptance step 1 asked for "a clean no-`--enable-preview` compile of the default reactor" as the definitive confirmation that `StructuredTaskScope` was the only preview dependency. Run on a real JDK 25 LTS, the two blockers proved separable and very unequal:

- **The JDK-26 target cost nothing.** The full reactor is green at `--release 25` on JDK 25 — no JDK-26-only API is used anywhere, so the `26` was never load-bearing. What it did cost was four constants that fail the build *before* any preview error appears, and therefore mislead anyone attempting this without measuring first: `@SupportedSourceVersion(SourceVersion.RELEASE_26)` in both `build-config` annotation processors, and a hardcoded `--release 26` in two processor tests. A fifth, found only by running it: **`--enable-final-field-mutation=ALL-UNNAMED` in CI's `MAVEN_OPTS` is a JDK 26 flag and JDK 25 refuses to start with it.**
- **The preview flag was the whole of the work**, and `exeris-kernel-spi` compiled clean without it — upgrading "the SPI is already preview-clean" from a grep result to a compiler result.

**Two of the four sites did not become forks, and that is the finding worth carrying forward.** `OutboxOrchestrator` and `CommunityEventLoop` moved to `StructuredScope.openWithoutBindings()` — not a compromise, since both loop threads are plain virtual threads holding no bindings, so the scope they replace inherited an empty set anyway. The other two could not be ported to *any* fork-based helper:

- **`InMemoryEventBus.publishAndAwait`** — `AbstractEventBusTck`'s golden case binds a `ScopedValue` created inside the test and asserts the handler reads it. A `Carrier` can only carry values named in advance, so no GA mechanism reaches that contract. Handlers now run on the calling thread, in subscription order; the golden test passes **unchanged**.
- **`SubsystemOrchestrator` phase start** — rebuilding the kernel's own carrier and forking with it was implemented and **failed**: the HTTP subsystem started with no handler bound and every route answered 404. The lost binding was `HTTP_SERVER_HANDLER`, bound by the *application* around `boot()`; `KernelBootstrap` binds `CURRENT_CONFIG` in a second invisible layer. Subsystems now start in dependency-safe rounds on the booting thread.

The rule this establishes: **you cannot propagate what you cannot enumerate.** Forking stays correct where the body needs only kernel-defined slots, which `open(Carrier)` carries explicitly.

**A preview leak no signature audit could have found.** `StructuredTaskScope.open()` defaulted to `Joiner.awaitAllSuccessfulOrThrow()`, so `join()` threw the **preview** class `FailedException` (unchecked, verified by running it). Every non-FOUNDATION phase started in parallel, so a mandatory subsystem failure reached callers as a preview type — `CoreFailurePolicyTckTest` already caught `BootstrapException \| FailedException` for that reason. It also meant `startParallel`'s failure-collection block was **dead code**; a phase now always throws `BootstrapException`.

**Costs, stated rather than buried.** `publishAndAwait` latency is the sum of handler durations rather than the longest. Boot latency is the sum of a phase's subsystem start times rather than the longest — paid once per JVM, and `FOUNDATION` was already sequential.

**Gate:** `tools/preview-bytecode-scan/` reads the published jars — scoped to the reactor's declared modules, so a partial build fails rather than passing on one scanned artifact — and fails on any distributed class carrying `minor_version 0xFFFF` or a class-file major other than the LTS baseline — bytecode rather than a source grep, because the stamp is what a consumer trips over and it survives generated code a grep would miss. Proven to fail on both modes by byte-level mutation, and on a partial build by removing a module's jar. Current state: **15 177 classes scanned across 8 published modules, of which 2 278 are ours — all at major 69, zero preview-stamped**. The larger figure counts the dependencies the diagnostics CLI shades in, which the gate checks for the preview stamp too: a vendored stamped class breaks a consumer exactly as one of ours would. Test fixtures outside those jars remain preview-stamped and are not published.

**The test-scope carve-out is closed (v0.12, T1-10).** The clause above let fixtures keep `StructuredTaskScope` because they are not distributed. Ten of them still did; they now use `TckScope`, and the flag is gone from the POMs, the surefire JVMs, the JMH forks, `MAVEN_OPTS` in both workflows, and the SPI API-diff tool. **No source in this repository uses a preview API in any scope.**

**What that carve-out actually cost — measured, and not what the clause assumed.** It was not shipping preview bytecode: the TCK test-jar, the only published artifact built from test sources, measured **0 preview-stamped classes of 467** before this change, because `javac` stamps classes that *use* a preview feature rather than every class in a compilation that enabled one. The 56 stamped classes sat in `exeris-kernel-core` (41 of 598) and `exeris-kernel-community` (15 of 459) test-classes, which nothing publishes. The cost was to **the build**: `--enable-preview` is legal only when `--release` equals the running JDK, so a repository baselined at `--release 25` with the flag set anywhere could be built by JDK 25 and nothing else — a contributor on 26 got `invalid source release 25 with --enable-preview`, a message that names the flag and not the cause. Verified by mutation: the full reactor installs on **JDK 26** on the converted tree and fails with exactly that message on the unconverted one.

**Three fixtures could not just move to `TckScope`, and one asserted the wrong thing.** The TLS loopback pair in Core, its Community twin and the Community guard benchmark drive two blocking OpenSSL peers: an FFM downcall blocks the carrier instead of unmounting the virtual thread, so on a one-CPU runner two virtual peers deadlock, and a stalled handshake hangs rather than fails. They share `BlockingPeerPair` — platform threads, a deadline, and an *outcome* rather than a failure vocabulary chosen for three callers that need three different ones. Separately, `SecurityIntegrationTest` asserted that `PRINCIPAL_CONTEXT` and `STORAGE_CONTEXT` are *inherited* across a fork. That is a property of the preview API, not of the kernel; on the GA line nothing is inherited. It now asserts the propagation the kernel actually offers — capture inside the binding, rebind explicitly through `StructuredScope.open(carrier)` — which is the seam a consumer has to write.

**Not done here, deliberately:** promotion of `StructuredScope` to SPI. It is a Core class, so ADR-065's compatibility gate does not cover it and it carries no stability row — it is not a supported consumer surface today, and making it one (with or without richer joiner policies) is its own decision.

---

## Open-Core / Community 1.0 Release Requirements

Community 1.0 requires:

- clear open-core/community product scope,
- stable and documented Community runtime boundaries,
- explicit memory/resource discipline,
- production-grade request path across transport / HTTP / security / persistence / telemetry,
- product-grade Flow support,
- practical Events support for outbox/projection/integration scenarios,
- product-important Graph support for baseline exercised paths,
- documented Community best-effort performance contract,
- reduced suppression / stronger maintainability baseline,
- SonarQube-backed quality gate,
- explicit separation from proprietary Enterprise work,
- reference deployment documentation,
- no unresolved ambiguity in docs about what is supported vs planned vs enterprise-only,
- TCK-complete coverage for all SPI-observable behavior introduced by roadmap items (with Community bindings and explicit out-of-repo Enterprise obligations),
- **a preview-clean critical path on a GA LTS baseline (JDK 25 LTS)** — the default artifact must build and run with **no `--enable-preview`** and impose none on consumers (see "Platform Baseline for 1.0 GA").
- **flow-resume correctness across deploys** — position-bound saga resume must fail closed so a definition change cannot silently mis-replay an in-flight saga. The arity guard shipped in v0.10; the same-arity reorder is closed by **ADR-062** (step identity in the snapshot, validated on wake). This line previously said the `SCHEMA_MISMATCH` guard was "documented-but-absent" — it has existed since v0.10 (see "Differentiator: Flow/Saga Definition Versioning").
- **kernel-owned schema evolution** — a versioned migration runner (schema-version ledger + apply-once ordering) so a kernel upgrade cannot silently break in-flight sagas (correctness, see "Table-Stakes: Kernel-Owned Table Schema Evolution").
- **supply-chain integrity** — published artifacts carry CycloneDX SBOM + verifiable signature + provenance attestation; a "1.0 GA" on Maven Central cannot ship unsigned (see "Table-Stakes: Supply-Chain Integrity").
- **automated SPI binary-compatibility gate** — revapi/japicmp baselined at the 1.0 SPI surface, enforcing the stability declaration in CI (see "Table-Stakes: SPI Binary-Compatibility Gate").
- **a declared native-image / GraalVM stance** in the support matrix (`supported` / `explicitly-not-supported` / `post-1.0`) rather than silence.
- **a narrowed, deep core** — the new v0.11/v0.12 SPIs (Blob, Job, Cache, WebSocket, ServiceResolver, coordination) are explicitly **post-1.0** *for the stable core*; `websocket` ships as a `preview` surface, which promises nothing semver-binding and so does not widen what 1.0 must hold; `storage.blob` and `scheduling` are `stable` since 0.13 (ADR-100) and are part of the 1.0 freeze; 1.0 is unbreakable on `transport / http / security / persistence / flow / events / crypto / scheduling / storage.blob` (+ `memory`) rather than shallow across fifteen surfaces.

---

## Summary by Importance

### Foundation
- `memory`

### Core runtime
- `bootstrap`
- `config`
- `transport`
- `http`
- `security`
- `persistence`
- `telemetry`

### Product-critical
- `flow`

### Product-important
- `events`
- `graph`

### Cross-cutting 1.0-critical
- JDK 25 LTS baseline + preview-clean GA critical path (GA-clean substitution at the bootstrap seam on `main`; the STS / value-class version lives on a temporary `preview` branch = intended future `main`, published as `1.0-preview`; certify on 29 LTS; preview branch in CI every commit, delta mechanically minimal)
- flow-resume correctness across deploys (fail-closed `SCHEMA_MISMATCH` guard) + kernel-owned schema-evolution runner — both correctness, see "Road to 1.0" section
- supply-chain integrity (CycloneDX SBOM + signed releases + SLSA provenance) — strategic EU/FENG sovereignty argument
- automated SPI binary-compatibility gate (revapi/japicmp baselined at 1.0 surface)
- declared native-image / GraalVM stance + explicit post-1.0 tag on the v0.11/v0.12 new-SPI stack (scope discipline)
- unified injectable Clock seam (consistency + DST backbone) — 1.0-recommended
- refactoring / PMD suppression reduction
- SonarQube
- docs truthfulness
- CI quality hardening
- open-core / enterprise separation
- OpenSSL 4 migration + provider-aware bindings
- off-heap key material zeroization
- FIPS readiness (optional, scope-decided before v0.9 closes)
