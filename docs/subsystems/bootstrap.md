---
title: "Kernel Subsystem: Bootstrap (L0 Orchestration)"
type: subsystem
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-28
---

# Kernel Subsystem: Bootstrap (L0 Orchestration)

**Physical Layout:**

- **SPI:** `eu.exeris.kernel.spi.bootstrap.*`  
  *(`Subsystem`, `SubsystemProvider`, `BootstrapSelector`, `BootstrapPhase`, `HealthProbe`)*  
  Exceptions: `eu.exeris.kernel.spi.exceptions.SubsystemException`,
  `eu.exeris.kernel.spi.exceptions.bootstrap.SubsystemCircularDependencyException`

- **Core:** `eu.exeris.kernel.core.bootstrap.*`  
  *(`KernelBootstrap`, `SubsystemOrchestrator` with its nested `FailurePolicy`, the package-private
  `SubsystemRegistryLoader` and `SubsystemTopologicalSorter`; `health.KernelHealthMonitor`;
  `jfr.BootstrapJfrEvents`, `jfr.KernelStartEvent`)*

- **Community:** `eu.exeris.kernel.community.bootstrap.*`  
  *(`CommunitySubsystemProvider` and its twelve subsystems, `CommunitySubsystemHealthWatcher`)*;
  `eu.exeris.kernel.community.health.HealthEndpointHandler`

> `KernelBootstrap` (entry point) lives in `eu.exeris.kernel.core.bootstrap`.
> The kernel installs no signal handler. `boot()` runs the application's `kernelMain` on the calling
> thread and stops the subsystems in a `finally` once `kernelMain` returns or throws. A standalone
> `boot()` also registers one JVM shutdown hook that runs `KernelBootstrap.shutdown()`, so `SIGTERM`
> stops the kernel in order; an embedding host that owns the process's signals disables the hook with
> `Builder#registerShutdownHook(false)` and calls `shutdown()` from its own lifecycle.

**Layer:** L0 (Orchestration)  
**Status:** Validated Architectural Prototype (TRL‑3) — JDK 25 LTS baseline

---

## Overview

The **Bootstrap subsystem** is the central orchestrator of the Exeris Kernel.  
It manages the ordered initialization and start of all subsystems, ensuring that foundational layers (Config,
Memory) are operational before higher‑level logic (Transport, Flow) is activated. It runs once per JVM and
never on a request path.

> **Diagnostics during boot:** Bootstrap reports through `System.Logger` and the JFR events listed under
> "Boot Observability". Those events are emitted from the first line of `KernelBootstrap.boot()` whenever
> Flight Recorder is initialized and the event type is enabled — they do not wait for a Telemetry
> subsystem, and there is none in the Boot DAG. Bootstrap writes to no pre-allocated crash buffer; the
> memory-mapped crash buffer below is target state.

### Key Characteristics

- **Dependency‑Ordered Init**  
  A directed acyclic graph (DAG) built from each subsystem's `dependsOn()` resolves the order.  
  Config is resolved first, before the orchestrator runs. The Phase 0 contract gate
  (`ContractBootstrapStep`, ADR-088 and ADR-089) then decides the execution contract, still before any
  subsystem is initialized, so a refused boot has allocated no memory and bound no socket. Memory is the
  only `FOUNDATION` subsystem in Community.

- **Dependency-Round Start**  
  `SERVICES` and `RUNTIME` subsystems start in dependency-safe rounds on the booting thread — see "Phase
  Start Strategy" below for why no subsystem is started on a thread of its own. Community ships
  `CommunitySecuritySubsystem`, which binds `KernelProviders.SECURITY_PROVIDER` when a `SecurityProvider`
  is discovered and leaves it unbound otherwise (ADR-061 §4).

- **Fail‑Fast vs Degrade**  
  `SubsystemOrchestrator.FailurePolicy`, set through the `KernelBootstrap` builder:
    - *FAIL_FAST* (the default) → any `initialize()` or `start()` failure aborts the boot.
    - *DEGRADE* → a failing subsystem that is outside `FOUNDATION` **and** reports `isOptional() == true` is
      dropped together with its transitive dependents, and each of them that was initialized is stopped at
      once, dependents first; every other failure still aborts. No Community
      subsystem declares itself optional, so on the Community tier alone `DEGRADE` boots exactly like
      `FAIL_FAST`.
    - What counts as a failure: a `SubsystemException`, any other `RuntimeException`, and any `Error` other
      than a `VirtualMachineError` — a `LinkageError` or `ServiceConfigurationError` from a missing native
      binding or a provider that cannot load is a failure of that subsystem like any other. A
      `VirtualMachineError` is not a subsystem failure: it is neither wrapped nor recorded, and it
      propagates unchanged under both policies.

- **Initialization Deadline**  
  `SubsystemOrchestrator.Builder#initializeDeadline(Duration)`, forwarded by `KernelBootstrap.Builder#initializeDeadline(Duration)`,
  bounds each `initialize()` call. The default is 300 seconds. `Duration.ZERO` disables the deadline, and a negative value
  or a positive one under 1 ms throws `IllegalArgumentException`. With a deadline set, each `initialize()` gets its own platform daemon watchdog,
  named `exeris-boot-init-deadline-<name>`. When the deadline passes, the watchdog emits the JFR event
  `SubsystemInitDeadlineExceeded`, marks the subsystem `FAILED`, and interrupts the booting thread. The deadline holds even
  when `initialize()` then returns normally: the boot fails with `SubsystemInitDeadlineException` (EX-BOOT-0003), and any
  throwable `initialize()` threw becomes its cause. The failure policy then applies as it does to any initialization
  failure, so an optional subsystem is dropped under `DEGRADE` together with its dependents. With the deadline disabled,
  no watchdog is armed and nothing is allocated for it.
  - *Scope.* Only `initialize()` is bounded. `start()` and `stop()` are not, and the orchestrator imposes no deadline on
    them.
  - *Limit.* `initialize()` runs on the booting thread, so the deadline can end it only when it responds to the
    interrupt. An `initialize()` that ignores interruption still holds the boot until it returns. A blocking socket read on
    a platform boot thread, such as `main`, is not interruptible. On a virtual thread the interrupt closes the socket.

- **Ordered Shutdown**  
  `shutdown()` calls `stop()` in reverse topological order, on each subsystem whose `isRunning()` reports
  `true` and on each that was initialized and whose `start()` was never called or threw. A boot that fails
  or is stopped half-way therefore releases what `initialize()` acquired. An `initialize()` that throws
  releases its own resources: `stop()` is not called for it. The orchestrator imposes no deadline of its own: each `stop()` does whatever its
  subsystem does, and one that throws anything other than a `VirtualMachineError` is logged at `WARNING`
  and skipped. The transport subsystem's `stop()` is the one that drains: `NativeTcpCarrier.stop()` closes ingress, keeps the reactors serving
  while it waits, under one 60-second hard deadline, for streams in service to finish, queued writes to
  leave and peers to take what was sent, and only then force-closes what is left.

---

## Diagram 1 — Boot DAG (Flowchart)

The Community subsystem set as `CommunitySubsystemProvider` registers it. Arrows are declared
`dependsOn()` edges; the subgraphs are `BootstrapPhase` values. Config and the contract gate are steps of
`KernelBootstrap`, not subsystems, so they are drawn outside the phases with dashed edges.

```mermaid
flowchart TD
    CFG["Config<br/>(resolved by KernelBootstrap<br/>via ServiceLoader of ConfigProvider<br/>before the orchestrator runs)"]
    LIC["Contract gate<br/>(ContractBootstrapStep, boot() only:<br/>manifest, key scope, entitlement class, environment<br/>ADR-088 / ADR-089)"]

    subgraph FOUNDATION["FOUNDATION (sequential)"]
        MEM[memory]
    end

    subgraph SERVICES["SERVICES (dependency rounds)"]
        CRP[crypto]
        SEC[security]
        PER[persistence]
        SCH[scheduling]
        STO[storage]
        GRP[graph]
        TRP[transport]
    end

    subgraph RUNTIME["RUNTIME (dependency rounds)"]
        EVT[events]
        FLW[flow]
        HTTP[http]
        WS[websocket]
    end

    CFG -.-> LIC
    LIC -.-> MEM
    MEM --> CRP & SEC & PER & STO & GRP & TRP
    CRP --> TRP
    PER --> GRP
    MEM --> EVT & HTTP & WS
    PER --> FLW
    PER -.->|"unless event.durableLogEnabled=false"| EVT

    EVT & FLW & HTTP & WS --> RDY([KERNEL STARTED])

    style FOUNDATION fill:#1a1a2e,color:#e0e0e0,stroke:#444
    style SERVICES fill:#16213e,color:#e0e0e0,stroke:#444
    style RUNTIME fill:#533483,color:#e0e0e0,stroke:#444
    style RDY fill:#00b894,color:#000,stroke:#00b894
```

`scheduling` declares no dependency. The labelled dashed edge from `persistence` to `events` is a
declared edge too, present by default and removed by `event.durableLogEnabled=false` (since 0.13.2).
Being in the DAG does not make a subsystem active: `transport` stays
inert unless `transport.mode`/`network.transportMode` is set, `http` unless an HTTP mode or port is
configured, `websocket` unless `websocket.enabled=true`, and `crypto`/`security` unless a provider is
discovered. Such a subsystem still passes through `initialize()` and `start()`, but reports
`isRunning() == false`, so it is never stopped.

---

## Diagram 1b — Subsystem State Machine

These are the per-subsystem states `KernelHealthMonitor.SubsystemState` tracks. Core's
`SubsystemOrchestrator` drives the boot transitions, which are irreversible — there is no `RESTART`. The one
reversible axis is the post-boot health state `RUNNING ↔ DEGRADED`, driven not by the orchestrator but by the
Community `CommunitySubsystemHealthWatcher` (see "Kubernetes Health Probes" below): a live-but-impaired
dependency degrades readiness and recovers when it returns, without killing the process.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> REGISTERED : discovered, selected\nand topologically sorted

    REGISTERED --> INITIALIZED : initialize() returned
    REGISTERED --> FAILED      : initialize() threw (EX-BOOT-0002)
    REGISTERED --> FAILED      : initialize() ran past the deadline (EX-BOOT-0003)

    INITIALIZED --> RUNNING    : start() returned
    INITIALIZED --> FAILED     : start() threw (EX-BOOT-0002)

    INITIALIZED --> STOPPED    : shutdown() before start() — stop() returned
    INITIALIZED --> DROPPED    : DEGRADE: a dependency was dropped
    REGISTERED --> DROPPED     : DEGRADE: a dependency was dropped

    RUNNING --> STOPPED        : shutdown() — stop() returned\n(only if isRunning())
    RUNNING --> DEGRADED       : Health watcher: dependency lost\n(post-boot, reversible)
    DEGRADED --> RUNNING       : Health watcher: dependency recovered
    DEGRADED --> STOPPED       : shutdown() — stop() returned

    STOPPED --> [*]
    DROPPED --> [*]

    note right of FAILED
        Mandatory failure: kernel FAILED,
        readiness FAILED / liveness DOWN,
        boot() throws. The kernel never exits the JVM.
        DEGRADE + optional: subsystem and its
        transitive dependents leave the boot order.
        Shutdown stops it and leaves the state FAILED.
    end note

    note right of DEGRADED
        Live but impaired (required dep lost post-boot).
        Readiness 503 (DEGRADED), liveness 200.
        Watcher-driven, post-boot only, reversible.
    end note
```

A dependency cycle (`EX-BOOT-0001`) or a `dependsOn()` name no provider supplies aborts the boot before any
subsystem is registered with the monitor, so neither appears in this diagram. Kernel-level state is separate:
`KernelHealthMonitor.KernelState` latches `INITIALIZED`, `STARTED`, `SHUTTING_DOWN` and `FAILED`.

---

## Diagram 2 — Shutdown (Sequence)

```mermaid
sequenceDiagram
    autonumber
    participant APP as Application (kernelMain)
    participant KB  as KernelBootstrap.boot()
    participant ORC as SubsystemOrchestrator
    participant SUB as Subsystems (reverse topological order)

    participant HOOK as JVM hook / host thread

    alt kernelMain returns or throws
        APP-->>KB: kernelMain returns or throws
        KB->>KB: close DynamicConfigFileWatcher
        KB->>ORC: shutdown()  (in finally)
    else SIGTERM, or the host calls KernelBootstrap.shutdown()
        HOOK->>ORC: shutdown()  (via KernelBootstrap.shutdown())
    end
    Note over KB,ORC: one caller wins a compare-and-set and runs the stop, and every other caller waits for it
    ORC->>ORC: markKernelState(SHUTTING_DOWN) — readiness 503
    loop each subsystem, last initialized first
        alt isRunning() == true, or initialized and never started
            ORC->>SUB: stop()
            SUB-->>ORC: returned — SubsystemStopped JFR, state STOPPED
        else started and isRunning() == false
            Note over ORC,SUB: skipped — stop() is never called
        end
    end
    ORC->>ORC: KernelShutdownComplete JFR
    ORC-->>KB: returns (a stop() that throws is logged and skipped)
    KB->>KB: remove the JVM shutdown hook
    KB-->>APP: boot() returns, or throws BootstrapException
```

The last two steps belong to the `boot()` thread and run once `kernelMain` has returned. When the JVM shutdown
hook starts the stop, the JVM is exiting: `boot()` does not return in that process, and `kernelMain` is neither
interrupted nor ended.

`shutdown()` has no timeout and no second attempt. A `stop()` that throws is caught, logged at `WARNING`, and
the subsystem is not marked `STOPPED`.

---

## The "Holy Order" of Initialization

`initialize()` runs for every subsystem first, in one topological order, before any `start()`; phases govern
only the start. A phase starts only after every subsystem of the phase before it has returned from `start()`.

```
contract:     ContractBootstrapStep, once, before any subsystem (boot() only; inspect() skips it)
initialize:   all subsystems, topological order (Kahn's algorithm, ties broken by name)
start:
  FOUNDATION: memory (sequential)
  SERVICES:   crypto, persistence, scheduling, security, storage   → then graph, transport
  RUNTIME:    http, events, flow, websocket
stop:         reverse of the initialize order, running subsystems only
```

For the Community set the initialize order is `memory, crypto, http, persistence, events, flow, graph,
scheduling, security, storage, transport, websocket`, so the stop order is its reverse. That order holds
while `events` depends on `persistence`, which is the default. With `event.durableLogEnabled=false`
(since 0.13.2) `events` declares only `memory`; under `BootstrapSelector.all()` persistence still boots,
but the name tie-break now puts `events` before it — `memory, crypto, events, http, persistence, flow,
graph, …` — so `persistence` and `http` stop before `events`, and `forNames("events")` no longer pulls
`persistence` in. The key is read once, when the Community subsystem set is built. Stop order follows
declared `dependsOn()` edges and the name tie-break, not phases: `http` declares only `memory`, so in the
default order it stops after `persistence`, `events`, `flow` and `transport`. A subsystem that must outlive another at shutdown has
to declare it.

> **Config** is resolved by `KernelBootstrap` via `ServiceLoader<ConfigProvider>` (highest `priority()` wins)
> before the orchestrator runs — it is not a `Subsystem`. `Exceptions` is not a Subsystem layer.
>
> **The contract gate** is not a `Subsystem` either. `KernelBootstrap.boot()` runs `ContractBootstrapStep`
> after Config and before the orchestrator, and binds its result, a `ContractDecision` of the contract and a
> `WorkloadAdmission`, to `ContractKernelProviders.EXECUTION_CONTRACT` and `WORKLOAD_ADMISSION` for
> the whole kernel scope; the HTTP and transport drivers read the admission once in `start()`. The environment
> comes from the configuration key `environment` (`development` when unset; the kernel profile plays no part).
> `inspect()` initializes nothing, so it does not run the gate and binds no contract. The gate decides in every
> environment alike; the environment is where the kernel says it runs, never a reason to skip a check:
>
> | Manifest | `EntitlementRequirement` declared | Decision |
> |:--|:--|:--|
> | none | no | Community contract, `UNGATED` |
> | none | yes | `EX-LIC-0005`, in every environment |
> | present | no | verified inside its key's scope; the declared environment must lie in that scope (`EX-LIC-0009`); `UNGATED` |
> | present | yes | as above, then every declared requirement's class must be one the key may entitle, listed by the manifest or not (`EX-LIC-0012`), then the contract must authorize the environment (`EX-LIC-0007`) and each capability (`EX-LIC-0004`) at the level its enforcement rules set |
>
> A manifest signed by the developer key (`exeris-dev-…`), with a requirement declared, binds a
> `DeveloperWorkloadAdmission`: 50 requests per second and 10 connections at `HARD`, and `Exeris-License:
> development` on every response. Every other decision binds `WorkloadAdmission.UNGATED`, so a Community-only
> classpath is never gated. A `HARD` capability or environment breach, and every scope breach, throws out of
> `boot()` as `ContractBreachException` before any subsystem exists; a scope breach is `HARD` whatever the
> manifest's `enforcementRules` say. The gate's own checks run after the verifier, including its validity
> window: the class of a declared requirement (`EX-LIC-0012`) and the declared environment against the key's
> scope (`EX-LIC-0009`) come last, so a manifest that is expired and also short of a class reports its time code
> (`EX-LIC-0003` or `EX-LIC-0006`) first. The manifest's validity window is judged at the instant of
> `TimeKernelProviders.timeSource()`, the platform clock until a time provider is bound.
>
> **A key's scope.** The embedded `TrustedIssuerKeyStore` pins three keys, each with an `IssuerKeyScope`.
> `exeris-prod-…`: all six environments, no maximum validity, no workload ceiling, commercial artifacts.
> `exeris-dev-…`: `development` only; at most 30 days from `issuer.issuedAt` to `validUntil` plus the grace
> period, with `issuedAt` required and no `PERPETUAL_INTERNAL`; a workload envelope present and no higher than 50
> requests per second, 10 connections and a growth allowance of 0; the `capability` and `environment` rules at
> `HARD`; commercial artifacts. `exeris-ent-…`: as `prod`, and enterprise-private artifacts too. A manifest from a
> key with no ceiling may not set `workloadEnvelope` to `HARD`: hard-dropping traffic is reserved for the
> developer licence.
>
> **Issuance-facing surface of Core (preview until 1.0).** `IssuerKeyScope`, `TrustedIssuerKey`,
> `IssuerKeyResolver.ofScoped` and `IssuerKeyResolver.embedded` (the pinned keys, for a post-check of what was signed), `LicenseManifestVerifier.verifyScoped` with `VerifiedManifest`,
> `TrustedIssuerKeyStore.resolve` and `TrustedIssuerKeyStore.trustedKeyIds()` are public so that a tool which
> signs licences can verify what it is about to sign under the same rules: a manifest signed by a key of the
> tool's own, under `IssuerKeyScope.PROD`, `DEV` or `ENT`, either passes `verifyScoped` or fails with the
> scope code the kernel would raise. `ContractBootstrapStep.decide(environment, requirements, manifest, now,
> resolver)` is public for the same reason, so a conformance suite can run the gate's decision under a key it
> holds; its result is never bound into a kernel scope. The bootstrap path never accepts a resolver.
>
> **Operators: declare the environment.** With `CommunityConfigProvider` the key `environment` is the system
> property `-Dexeris.environment` or the variable `EXERIS_ENVIRONMENT`; the manifest path is
> `-Dexeris.license.manifest.path` or `EXERIS_LICENSE_MANIFEST_PATH`. A deployment that declares nothing runs as
> `development`, and a manifest whose key does not cover `development` refuses the boot. A value outside the six
> environment ids fails the boot with `ConfigProviderException` `EX-CFG-1002`; a manifest path bound to a blank
> value fails it with `EX-LIC-0001`. The manifest is read from `license.manifest.path` when that key is bound
> (and only from there: the working directory and the classpath are not consulted), else from
> `license-manifest.json` in the working directory, else from the classpath. The classpath may hold at most
> one: more than one distinct `license-manifest.json` URL (the same URL reported twice by a loader chain
> counts once) fails the boot with `EX-LIC-0001`, the message listing every URL, because the first one in
> classpath order would otherwise decide the contract; bind `license.manifest.path` to choose. An
> `EntitlementRequirement` that cannot be loaded, throws, or declares `null`, nothing, a malformed capability
> id or no class, fails it with `EX-LIC-0008`, in every environment.

---

## Core Philosophy

### 1. Deterministic Startup

No classpath scanning.  
Subsystems are discovered only through `ServiceLoader<SubsystemProvider>`; the orchestrator has no
registration API. Providers are sorted by `priority()` descending, and on a name collision the
higher-priority provider's subsystem is kept (Community = 0, Enterprise = 100).

### 2. Failure Sovereignty

Bootstrap decides whether the Kernel comes up:

- **FAIL_FAST** → the default, and the policy the `FailurePolicy` Javadoc recommends for production.
- **DEGRADE** → recommended there for dev and canary environments. It only ever saves an optional,
  non-`FOUNDATION` subsystem, and the cost is silent: the dropped subsystem takes every transitive dependent
  out of the boot with it. A subsystem dropped because a `start()` failed keeps its `providerBindings()`: the
  kernel's scope is open by then and cannot be narrowed. Code that reads such a provider gets an instance
  that has been stopped.

A dependency cycle is fatal under either policy.

### 3. Who Starts the Stop

The kernel handles no OS signal itself. The stop sequence starts from one of three triggers, and runs once
however many fire: `kernelMain` returning or throwing (`boot()`'s `finally`); the JVM shutdown hook that a
standalone `boot()` registers, which runs `KernelBootstrap.shutdown()` on `SIGTERM`; or a host calling
`KernelBootstrap.shutdown()` from its own lifecycle. The caller that wins the orchestrator's compare-and-set
runs the stop; every other caller returns only after it completed.

- A `shutdown()` that arrives while `boot()` is still resolving configuration, initializing or starting
  subsystems is recorded: `kernelMain` is not run, `boot()` stops what started and returns normally.
- `shutdown()` never interrupts or ends `kernelMain`; application code decides when to return.
- `stop()` may run on a thread with no kernel `ScopedValue` bindings, so it acts on references captured in
  `initialize()`/`start()`; it must not call `System.exit`, `Runtime.exit` or `Runtime.halt`, nor wait without
  bound for a thread of its own. `initialize()` and `start()` must not call `System.exit` either: they run on
  the booting thread, which the hook waits for.

---

## Responsibilities

### What Bootstrap SPI **does**

- Defines `Subsystem` (lifecycle contract: `name()`, `dependsOn()`, `phase()`, `initialize()`, `start()`,
  `stop()`, `isRunning()`, `isOptional()`, `providerBindings()`)
- Defines `SubsystemProvider` (ServiceLoader discovery; `priority()` default = 0)
- Defines `BootstrapSelector` (immutable record: `all()`, `none()`, `forNames(...)` — expanded by the
  orchestrator to its transitive dependency closure)
- Defines `BootstrapPhase` enum (`FOUNDATION`, `SERVICES`, `RUNTIME`)
- Config is NOT a Subsystem — resolved by `KernelBootstrap` via `ServiceLoader<ConfigProvider>` before the orchestrator runs
- Health state is tracked by `KernelHealthMonitor` (Core). The class implements the SPI read-only contract
  `eu.exeris.kernel.spi.bootstrap.HealthProbe` (since 0.7) so HTTP handlers, sidecar reporters, and
  Enterprise observers can consume probe state without coupling to the Core orchestrator class.

### What Bootstrap Core **does**

- Discovers providers, applies the selector closure, and topologically sorts the result
  (`SubsystemRegistryLoader`, `SubsystemTopologicalSorter`)
- Initializes, starts and stops subsystems, and enforces the failure policy (`SubsystemOrchestrator`)
- Composes each subsystem's `providerBindings()` into the `ScopedValue` scope that `start()` and
  `kernelMain` run in, and binds `KernelProviders.SUBSYSTEMS` for the `KernelDiagnostics` SPI (ADR-033)
- Tracks kernel state (`INITIALIZED → STARTED → SHUTTING_DOWN`, or `FAILED`) and per-subsystem state for
  probes (`KernelHealthMonitor`)
- Offers `KernelBootstrap.inspect(Runnable)`, which resolves the sorted subsystem inventory without calling
  any `initialize()` or `start()`, and without running the contract gate
- Runs the Phase 0 contract gate (`eu.exeris.kernel.core.contract.ContractBootstrapStep`) before the
  orchestrator, and binds `ContractKernelProviders.EXECUTION_CONTRACT` and `WORKLOAD_ADMISSION`

---

## Error Codes (Deterministic Telemetry)

| Code             | Carried by | `rawArgs` | When |
|------------------|------------|-----------|------|
| **EX‑BOOT‑0001** | `SubsystemCircularDependencyException` — a plain `RuntimeException`, not an `ExerisKernelException` | None. Members are read from `cycleMembers()` (insertion-ordered `Set<String>`); the JFR event `eu.exeris.kernel.bootstrap.CircularDependencyDetected` carries them as one `String` joined with `", "`, plus `errorCode`. | Dependency cycle found by the sort, during `SubsystemOrchestrator.initialize()` or `resolveTopology()`, before any subsystem is initialized. The set holds every subsystem the sort could not order, including those that only depend on the cycle. `KernelBootstrap` rethrows it unwrapped. |
| **EX‑BOOT‑0002** | `SubsystemException` | `[0] String subsystemName`, `[1] SubsystemException.Phase phase`, `[2] String detail` | `initialize()` or `start()` threw. The orchestrator wraps any other unchecked exception, including an `Error` other than a `VirtualMachineError`, in one (`detail` = the exception's message, or its `toString()` for an `Error`; original as cause) and, unless `DEGRADE` drops the subsystem, throws `SubsystemOrchestrator.BootstrapException` with it as cause. The orchestrator never raises it for `stop()`. The sorter's "depends on missing subsystem" `BootstrapException` cites this code in its message only, with no `rawArgs`. |
| **EX‑BOOT‑0003** | `SubsystemInitDeadlineException` | `[0] String subsystemName`, `[1] long deadlineMs` | An `initialize()` ran past the initialization deadline (see "Initialization Deadline" above). The orchestrator throws `SubsystemOrchestrator.BootstrapException` with this as cause, unless `DEGRADE` drops the subsystem. The throwable `initialize()` threw, if any, is this exception's cause. Never raised for `start()` or `stop()`. |
| **EX‑BOOT‑0004** | `MemoryBootstrapException` | `[0] String providerName`, `[1] long requestedBytes` (`-1` if unknown); the message-only constructor leaves `rawArgs` empty | `CommunityMemoryProvider` cannot create its allocator. Raised inside `memory`'s `initialize()`, so the caller sees it as the cause of an `EX-BOOT-0002`. |
| **EX‑BOOT‑3001** | `TelemetryBootstrapException` | `[0] String providerName`, `[1] String reason` | `CommunityTelemetryProvider` cannot construct a sink. Telemetry is not a Boot DAG subsystem. |

> **EX‑BOOT‑0001 is not a runtime event.** A dependency cycle is a build defect: the kernel cannot boot,
> under any failure policy. Fix the `dependsOn()` graph before shipping; `KernelBootstrap.inspect(...)`
> surfaces it without touching infrastructure.

A boot failure reaches the caller of `KernelBootstrap.boot()` as `KernelBootstrap.BootstrapException`
wrapping `SubsystemOrchestrator.BootstrapException` (a `VirtualMachineError` reaches it raw); a missing `ConfigProvider` fails with a
`KernelBootstrap.BootstrapException` whose message cites `EX-CFG-0001`. A refusal by the contract gate
reaches it unwrapped, as `ContractBreachException` with an `EX-LIC-` code (see
[exceptions.md](exceptions.md)), and is raised before the orchestrator exists: no subsystem was initialized,
so none is stopped, and no health state is recorded. A setting the `ConfigProvider` refuses while resolving its
settings (`EX-CFG-1002` for `telemetry.traceSamplingRatio` or `telemetry.inboundTracePolicy`, see
[config.md](config.md)) also reaches the caller unwrapped, as `ConfigProvider.ConfigProviderException`, from
both `boot()` and `inspect()`, before the orchestrator exists. The kernel never exits the JVM; the launcher decides
what a refused boot does to the process.

---

## Code Examples

### 1. Subsystem Registration (SPI)

```java
public class PersistenceSubsystem implements Subsystem {

    private volatile boolean running;

    @Override
    public String name() {
        return "persistence";
    }

    @Override
    public List<String> dependsOn() {
        return List.of("memory");
    }

    @Override
    public BootstrapPhase phase() {
        return BootstrapPhase.SERVICES;
    }

    @Override
    public void initialize() {
        ConfigProvider config = KernelProviders.CURRENT_CONFIG.get();
        // Setup connection pools using config
    }

    @Override
    public void start() { running = true; /* activate */ }

    @Override
    public void stop() { running = false; /* flush and release */ }

    @Override
    public boolean isRunning() {
        return running;   // the default is false, and then a started subsystem is never stopped
    }
}
```

The subsystem is returned from a `SubsystemProvider.getSubsystems(ConfigProvider)` registered under
`META-INF/services/eu.exeris.kernel.spi.bootstrap.SubsystemProvider`.

---

### 2. Phase Start Strategy (Core — on the booting thread)

Subsystems start in dependency-safe rounds, and **every round runs on the thread that called
`boot()`** rather than one virtual thread per subsystem. The reason is a hard limit rather than a
preference ([ADR-066](../adr/ADR-066-preview-clean-ga-baseline.md)).

A subsystem's `start()` reads `ScopedValue` bindings established by two callers the orchestrator
cannot see through: `KernelBootstrap` binds `CURRENT_CONFIG` around the boot, and the **application**
binds its own — `HTTP_SERVER_HANDLER` is the load-bearing example, and an application is free to bind
values the kernel has never heard of. A plain virtual thread inherits none of them, and a
`ScopedValue.Carrier` can only carry values named in advance. Forking with a rebuilt kernel carrier was
rejected for that reason: it starts the HTTP subsystem with no handler bound, and every route answers 404.

```java
// SubsystemOrchestrator.startParallel: one dependency-safe round, in order, on the booting thread.
for (Subsystem subsystem : ready) {
    if (Thread.interrupted()) {
        Thread.currentThread().interrupt();
        throw new BootstrapException("Bootstrap interrupted during phase " + phase);
    }
    doStart(subsystem, phase, profile);   // a failure that is not dropped under DEGRADE propagates here
}
```

**Failure semantics.** `doStart` routes a failure through the failure policy. Under `DEGRADE`, an optional
subsystem is removed with its dependents, each is stopped, and the round continues. Otherwise the orchestrator marks the kernel
`FAILED` and throws `BootstrapException` naming the subsystem, with its `SubsystemException` as cause, at once:
the rest of the round is not started, so no socket-binding subsystem comes up on a boot already known to have
failed. A round in which no pending subsystem has its dependencies started throws `BootstrapException`
("cannot make progress").

**Cost:** a phase takes the sum of its subsystems' start times rather than the longest. It is paid
once per JVM, and `FOUNDATION` is sequential either way.

After each `start()` that leaves `isRunning() == true`, the orchestrator initializes that subsystem's Core
hot-path JFR event classes on the booting thread (`CoreJfrEventCatalogue.warmHotPath`), so a virtual thread
never pins its carrier inside their `<clinit>`. The cost is counted in the subsystem's start time; a warm-up
failure is logged and never fails the subsystem.

---

## Testing Strategy

### Unit and TCK Tests (Core)

- `SubsystemOrchestratorKahnTest` — ordering, and `EX‑BOOT‑0001` thrown by `initialize()` before any
  subsystem is initialized
- `CoreBootstrapOrchestratorTckTest`, `CoreBootstrapOrchestratorRealSortTckTest` — `AbstractBootstrapOrchestratorTck`
- `CoreFailurePolicyTckTest` — `AbstractFailurePolicyTck` (FAIL_FAST vs DEGRADE)
- `CoreGracefulShutdownTckTest` — `AbstractGracefulShutdownTck` (stop order and drain, stub subsystems through the real bootstrap, with its trigger wired to `KernelBootstrap.shutdown()`)
- `CoreSubsystemErrorRoutingTckTest` — `AbstractSubsystemErrorRoutingTck` (routing non-fatal `Error` through failure policy; `VirtualMachineError` raw propagation)
- `CoreBootstrapZeroAllocTckTest` — `BootstrapZeroAllocTck`
- `CoreHealthMonitorTckTest`, `CoreProviderBindingLifecycleTckTest`, `KernelBootstrapTest`, `ScopedValueBindingTest`
- `KernelBootstrapShutdownTest`, `SubsystemOrchestratorShutdownTest` — the `shutdown()` entry point, the hook
  lifecycle, and the concurrency rules (racing callers, re-entry, a stop requested during boot)

### Integration Tests (Community)

- `SubsystemInitOrderIntegrationTest`, `KernelBootstrapIntegrationTest`, `CommunityDegradedModeIntegrationTest`
- `AbstractSubsystemLifecycleTck` bindings for `memory`, `transport`, `http` and `websocket`
- `HealthEndpointHandlerKernelMonitorIntegrationTest`, `CommunitySubsystemHealthWatcherTest`

Community: `KernelSigtermShutdownTest` forks a kernel JVM and sends a real `SIGTERM` (in-flight request drained,
ingress refused, subsystems stopped in reverse start order with memory last, exit status 143; a hook-disabled
control; `System.exit` from `kernelMain` and from a subsystem's thread), and
`CommunityShutdownUnboundThreadTest` stops the real subsystems from a thread with no bindings.

> **Note:** The transport drain is covered by
> `PaqsSchedulerTest`, `DrainCoordinatorTest` and `CommunityHttpDrainIntegrationTest`, not by this
> subsystem's tests.

---

## Summary

The Bootstrap subsystem is the guardian of the Kernel's lifecycle. It enforces a dependency-aware boot
sequence, starts each phase in dependency-safe rounds on the booting thread, fails the boot on the first
mandatory failure, and stops running subsystems in reverse topological order when `kernelMain` returns or
`shutdown()` is called. A standalone boot registers one JVM shutdown hook that runs `shutdown()`; the kernel
handles no signal itself and never exits the JVM, and it bounds shutdown time only where the transport drains
its streams (60 s).

---

## Kubernetes Health Probes

> **Status:** Probe state and an HTTP handler are implemented. An auto-bound health server on a dedicated
> port is **not implemented**; operators wire the handler into an HTTP server engine themselves.

### Probe contract

`KernelHealthMonitor` (Core) implements `eu.exeris.kernel.spi.bootstrap.HealthProbe` and exposes two snapshots:

- **Readiness** — `READY` only when the kernel has transitioned to `STARTED` and every required subsystem is `RUNNING`. Returns `STARTING` while the Boot DAG is in progress, while a required subsystem is still initializing, and during `SHUTTING_DOWN`. Returns `DEGRADED` (not ready) when a **required** subsystem has gone `DEGRADED` — live but impaired after boot, e.g. its broker died — so the load balancer drains the instance; a still-initializing required subsystem outranks `DEGRADED` for the status label. A **degraded optional** subsystem never sheds readiness. Returns `FAILED` after `FAILED` state.
- **Liveness** — `UP` after the kernel has transitioned to `INITIALIZED`. Returns `STARTING` before that point. Returns `DOWN` only after `FAILED` state. A `DEGRADED` subsystem never affects liveness — the process stays alive so it can recover (`DEGRADED → RUNNING` is reversible).

A subsystem is required when it is in `FOUNDATION` or reports `isOptional() == false`. One that was dropped
under `DEGRADE` because a dependency was is `DROPPED` and no longer required, so the kernel becomes `READY`
without it.

### `HealthEndpointHandler` (Community)

`eu.exeris.kernel.community.health.HealthEndpointHandler` is an `HttpHandler` that surfaces the probe over HTTP. Construct it with any `HealthProbe` implementation (the orchestrator-owned `KernelHealthMonitor` is the canonical caller) and register it with the HTTP server engine:

```java
HealthEndpointHandler health = new HealthEndpointHandler(bootstrap.healthMonitor());
httpServerEngine.setHandler(health);   // or compose into an application router
httpServerEngine.start();
```

`KernelBootstrap.healthMonitor()` answers only while `boot()` is running and throws
`IllegalStateException` otherwise; `SubsystemOrchestrator.healthMonitor()` returns the same monitor.

| Probe         | Default path             | Healthy            | Not healthy                                            |
|:--------------|:-------------------------|:-------------------|:-------------------------------------------------------|
| **Readiness** | `/healthz/readiness`     | `200 OK`           | `503 Service Unavailable`                              |
| **Liveness**  | `/healthz/liveness`      | `200 OK`           | `503 Service Unavailable`                              |

Custom paths are available via `new HealthEndpointHandler(probe, readinessPath, livenessPath)`. The textual probe status (`READY`, `STARTING`, `DEGRADED`, `UP`, `DOWN`, `FAILED`) is mirrored into the response header `X-Exeris-Health` for human diagnostics — Kubernetes probes evaluate the status code only, so responses are bodyless. A required-subsystem `DEGRADED` surfaces as readiness `503` + `X-Exeris-Health: DEGRADED` while liveness stays `200`.

The handler returns:
- `404 Not Found` for paths that match neither probe, without invoking the probe;
- `405 Method Not Allowed` with `Allow: GET` for non-`GET` methods on a probe path.

The contract is pinned by `eu.exeris.kernel.tck.contract.health.AbstractHealthEndpointTck` plus the Community binding `CommunityHealthEndpointTckTest`. End-to-end behavior with the real `KernelHealthMonitor` is pinned by `HealthEndpointHandlerKernelMonitorIntegrationTest`.

> **Not the same as the default HTTP routes.** When no `HTTP_SERVER_HANDLER` is bound, `CommunityHttpSubsystem`
> installs `/health`, `/health/live`, `/health/ready` and `/db/ping`. That `/health/ready` reports only
> whether the `http` subsystem itself is running, not `KernelHealthMonitor`; `/health` and `/health/live`
> always answer `200`. Point Kubernetes probes at `HealthEndpointHandler`.

### `CommunitySubsystemHealthWatcher` (Community, host-wired)

`KernelHealthMonitor` only marks a subsystem `RUNNING` at boot; it does not re-poll afterwards. To drop readiness when a dependency dies *after* boot (and restore it on recovery), `eu.exeris.kernel.community.bootstrap.CommunitySubsystemHealthWatcher` runs a background poll on a daemon platform thread that reconciles each registered subsystem's health into the monitor's reversible `RUNNING ↔ DEGRADED` axis. It transitions **only** that axis — never resurrecting `FAILED`/`STOPPED` nor racing the boot DAG — and treats a throwing health source as impaired. Each flip into or out of `DEGRADED` emits the JFR event `SubsystemHealthTransition`.

Like `HealthEndpointHandler`, the watcher is **wired by the host**, not by kernel `main` — it stays Wall-clean by knowing the *concrete* Community subsystems and pushing state through the public `markSubsystemState`; the SPI has no generic subsystem-health method. Construct it after boot, register each subsystem's health source (e.g. persistence's `canServiceRequest()` — the same signal that deterministically denies requests under ADR-012), `start()` it, and `stop()` it on shutdown:

```java
KernelHealthMonitor monitor = bootstrap.healthMonitor();
var watcher = new CommunitySubsystemHealthWatcher(monitor, Duration.ofSeconds(5).toNanos());
watcher.register("persistence", persistenceEngine::canServiceRequest);
watcher.start();                 // after the kernel reaches STARTED
// ... on shutdown:
watcher.stop();
```

The reconciliation + lifecycle is pinned by `CommunitySubsystemHealthWatcherTest`; the full `health-source → watcher → monitor → /healthz/readiness` path (503 + `X-Exeris-Health: DEGRADED` and recovery) by `HealthEndpointHandlerKernelMonitorIntegrationTest`.

### Kubernetes manifest snippet

```yaml
livenessProbe:
  httpGet:
    path: /healthz/liveness
    port: 8080                     # the application HTTP engine serving HealthEndpointHandler
  initialDelaySeconds: 0
  periodSeconds: 5
  failureThreshold: 3

readinessProbe:
  httpGet:
    path: /healthz/readiness
    port: 8080
  initialDelaySeconds: 0
  periodSeconds: 2
  failureThreshold: 60             # 60 × 2s = 120s max tolerated boot time

startupProbe:
  httpGet:
    path: /healthz/readiness
    port: 8080
  failureThreshold: 30
  periodSeconds: 5                 # 30 × 5s = 150s cold-start budget
```

> **Dedicated port (target state, not implemented):** a dedicated, non-data-plane health port that probes
> lifecycle state before the data-plane transport binds does not exist; no configuration key for it is read.
> Operators register the handler with the application HTTP engine and probe that port.

---

## Boot Observability

Bootstrap completion is recorded by the JFR event `eu.exeris.kernel.bootstrap.KernelBootReady`
(`BootstrapJfrEvents.KernelBootReadyEvent`), with fields `totalDurationMs`, `subsystemCount`, `profile`,
`nodeId` (the `exeris.node.id` system property, default `local`) and `selector`. `subsystemCount` is the
number of subsystems still in the boot order when start completes; subsystems dropped under `DEGRADE` are
not counted.

**Included in `totalDurationMs`** — from the start of `SubsystemOrchestrator.initialize()` to the end of
`start()`:
- provider discovery, selector closure and topological sort
- every `initialize()`, in topological order
- sealing the config registry, starting the dynamic config watcher, and building the provider scope
- every `start()`, phase by phase, including the per-subsystem JFR class warm-up

**Not included:** the `KernelStart` event and `ConfigProvider` resolution before it (timed by
`ConfigSettingsResolved.durationMs`), the contract gate after it, and `kernelMain`.

The full event set, all in category `Exeris Kernel / Bootstrap` (`ConfigSettingsResolved` adds a `Config` sub-category and `CircularDependencyDetected` a `Fatal` one): `KernelStart`, `ConfigSettingsResolved`,
`SubsystemInitialized` (also emitted on failure, with `success=false` and `errorMessage`),
`SubsystemStarted`, `KernelBootReady`, `SubsystemStopped`, `KernelShutdownComplete`,
`CircularDependencyDetected`, `SubsystemHealthTransition`, `SubsystemInitDeadlineExceeded`. The contract gate records each decision as
`eu.exeris.kernel.contract.Resolved` (`ContractResolvedEvent`, category `Exeris Kernel / Contract`): the
environment, the manifest source, the bound contract or the error code that refused the boot, the signing
`keyId`, whether the kernel runs under a developer licence (`developerLicence`), and `gateDuration`, which is the gate's time outside `KernelBootReady.totalDurationMs`. A `SOFT` or `AUDIT`
violation, and a manifest verified inside its grace period, emit `eu.exeris.kernel.contract.Enforcement`
(`ContractEnforcementEvent`); a `SOFT` one also logs a `WARNING` through `System.Logger`. Each distinct
violation is reported once per process. Both events exist only while a JFR recording with them enabled is
running, so an `AUDIT` violation with no recording leaves no trace.

> **JVM warm-up note:** The first requests after boot will experience JIT compilation overhead while C2 compiles the hot path. This is expected and distinct from bootstrap completion — the readiness probe reflects DAG completion, not first-request throughput.

---

## Rolling Deployment Strategy (Kubernetes)

In a rolling update, K8s terminates old pods only after new pods pass the readiness probe. What the kernel
contributes on the old pod is limited to what `shutdown()` does:

```mermaid
sequenceDiagram
    autonumber
    participant K8s as K8s ReplicaSet
    participant OLD as Old Pod (v1)
    participant NEW as New Pod (v2)

    Note over K8s,NEW: Rolling update starts
    K8s->>NEW: Start new pod
    NEW->>NEW: Boot DAG executes
    NEW-->>K8s: /healthz/readiness → 200

    Note over K8s,OLD: Traffic shifts to new pod
    K8s->>K8s: Remove old pod from Service Endpoints
    K8s->>OLD: SIGTERM
    Note over OLD: JVM shutdown hook runs shutdown()
    OLD->>OLD: shutdown(): readiness → 503 (SHUTTING_DOWN)
    OLD->>OLD: stop() running subsystems, reverse topological order
    OLD-->>K8s: process exits
```

> **What holds:** with `HealthEndpointHandler`, readiness turns `503` as soon as `shutdown()` begins, before any
> `stop()` runs. In a standalone process the JVM shutdown hook starts that stop when `SIGTERM` arrives; a host
> that disabled the hook (`registerShutdownHook(false)`) starts it by calling `KernelBootstrap.shutdown()`.

> **`terminationGracePeriodSeconds`:** the orchestrator imposes no overall deadline; the transport's `stop()`
> drains its streams for up to 60 s. Size the grace period to the application's own drain plus that
> transport drain plus the slowest other `stop()`; a `SIGKILL` before `shutdown()` finishes leaves the
> remaining subsystems unstopped.

---

## L0 Crash Observability — Memory-Mapped Crash Buffer (TRL-4 Requirement)

**Status: target state, not implemented.** Nothing in this repository maps a crash file, writes `.ring`
frames, or reads `EXERIS_CRASH_DIR`. The bootstrap path records failures through `System.Logger`, JFR and
the exception it throws. The contract below is what a producer has to meet to reach TRL-4.

### Problem

Diagnostic data held only in process memory is lost on a fatal JVM crash (`SIGSEGV`, `OutOfMemoryError`
before a JFR recording is dumped, hardware fault). The operator then has no post-mortem data.

### Contract

The L0 Glass-Box buffer **MUST** be backed by a memory-mapped file (`mmap`/`MapViewOfFile`) so that the OS
kernel keeps written bytes even on a hard JVM crash.

| Property        | Value                                                                                               |
|:----------------|:----------------------------------------------------------------------------------------------------|
| **Default path** | `/tmp/exeris-crash/kernel-<pid>.ring`                                                              |
| **Override ENV** | `EXERIS_CRASH_DIR` — if set, replaces `/tmp/exeris-crash/`                                        |
| **File size**    | Fixed-size, pre-allocated at L0 boot (default: 4 MB). Never grown dynamically.                    |
| **Format**       | Binary Glass-Box frames (same layout as the `GlassBoxSerializer` ring buffer — see `telemetry.md`) |
| **Lifecycle**    | Created at L0 init, closed (and optionally renamed to `kernel-<pid>-<timestamp>.ring`) on graceful shutdown. Survives JVM crash. |
| **Permissions**  | Owner read/write only (`0600`). File is not rotated — a new PID gets a new file.                  |

### Durability Contract

The producer does **not** call `msync` on the hot write path; L0 stays zero-syscall (see
`performance-contract.md`). Each frame is written with `VarHandle.releaseFence()` after the final field to
enforce JVM-level store ordering.

The OS page-dirty mechanism then handles asynchronous persistence of dirty pages to the filesystem
cache. **This does not constitute a hard durability guarantee.** On a sudden power failure or hard
kernel panic before the OS has flushed dirty pages, frames written after the last OS-driven page flush
may be lost. Operators requiring power-loss durability must ensure OS-level journaling or use a UPS.

For JVM crashes (`SIGSEGV`, uncaught exception) the dirty pages of a shared file mapping remain in the OS
page cache after the process dies — but this is OS behaviour, not a contract.

The canonical open crash-file decoder is expected to tolerate partial frames at the end of the
crash buffer (ring-wrap corruption) and skip undecodable frames.

### Operator Recovery

The kernel's role is producer-only: the L0 buffer will write `.ring` files in the shared
`exeris-telemetry-spec` wire format. Decoding belongs to the **single canonical open decoder** — the open
subset of the `exeris-enterprise-observability` decoder/forensics path (`FrameDecoder`, `FrameValidator`,
`CrashBufferReader`), which reads a `kernel-<pid>.ring` file and decodes each Glass-Box frame using the
`rawArgs` binary layout defined in `telemetry.md`. The kernel ships no decoder. The file=open /
live=enterprise decoder cut is recorded in
[ADR-039](../adr/ADR-039-open-core-observability-boundary.md) (Open-Core Observability Boundary); the
state-vs-event split (state via `KernelDiagnostics`, events via this binary format) is recorded in
[ADR-033](../adr/ADR-033-kernel-diagnostics-spi.md).

Illustrative: the decoder is not part of this repository and no producer writes `.ring` files yet, so this
block shows the shape of decoded frames rather than a captured run. Only a code thrown with `rawArgs` can
appear with a payload; `EX-BOOT-0001` carries none.

```
$ exeris-decode /tmp/exeris-crash/kernel-12345.ring
[0000000042ns] EX-BOOT-0002 [FATAL] Subsystem lifecycle failure
               rawArgs[0]: subsystemName=flow
               rawArgs[1]: phase=INITIALIZE
               rawArgs[2]: detail=Snapshot store unreachable

[0000000107ns] EX-MEM-1001 [CRITICAL] Off-heap exhausted
               rawArgs[0]: requestedBytes=65536
               rawArgs[1]: availableBytes=4096
```

### Implementation Notes (for Kernel Engineers)

- The mapped segment MUST be allocated through `MemoryAllocator` (infrastructure tier) — never via
  `Arena.ofConfined()` or `Arena.ofShared()` directly.
- Write pointer is a `VarHandle`-managed `int` at offset 0 of the segment — atomic, no lock.
- Each frame is written with `VarHandle.releaseFence()` after the last field to ensure ordering.
- The buffer wraps around on overflow (ring semantics) — oldest frames are overwritten.

---

## Stability

This subsystem's SPI surface (`eu.exeris.kernel.spi.bootstrap.*`) is classified **stable** in the
[SPI Stability Matrix](../stability-matrix.md). See the matrix for the semver policy and TCK
coverage status.

---

## Owning ADRs

- [ADR-005](../adr/ADR-005-jfr-first-telemetry-strategy.md) — JFR-first telemetry: bootstrap lifecycle and health transitions are JFR events.
- [ADR-007](../adr/ADR-007-next-gen-runtime-architecture.md) — runtime architecture; owning ADR of `…spi.bootstrap` in the stability matrix.
- [ADR-033](../adr/ADR-033-kernel-diagnostics-spi.md) — `KernelProviders.SUBSYSTEMS` and `KernelBootstrap.inspect(...)` feed the diagnostics SPI.
- [ADR-039](../adr/ADR-039-open-core-observability-boundary.md) — crash-file decoder cut (target-state crash buffer).
- [ADR-061](../adr/ADR-061-declarable-http-route-authorization-policy.md) — §4: Community security subsystem binding `SECURITY_PROVIDER`.
- [ADR-066](../adr/ADR-066-preview-clean-ga-baseline.md) — subsystems start on the booting thread, not in forked scopes.
- [ADR-088](../adr/ADR-088.link.md) — the license manifest the contract gate reads and verifies.
- [ADR-089](../adr/ADR-089.link.md) — the contract gate, its place ahead of FOUNDATION, and its enforcement levels.
