---
title: "ADR-007: Next-Gen Runtime Architecture (Exeris Kernel)"
type: adr
slug: adr/ADR-007
visibility: public
owning-repo: exeris-kernel
status: active
---

# ADR-007: Next-Gen Runtime Architecture (Exeris Kernel)

| Attribute      | Value                                                  |
|:---------------|:-------------------------------------------------------|
| **Status**     | **ACCEPTED** (2025-12-11, upd. 2027-01-01)             |
| **Deciders**   | Arkadiusz Przychocki                                   |
| **Date**       | 2025-12-11 (Updated: 2027-01-01)                       |
| **Compliance** | [Strategic Pillar: No-Waste Compute](../whitepaper.md) |
| **Amended**    | 2027-01-01 — the standalone transport's stream handler on §3; 2026-12-27 — what the transport stop waits for on §5; 2026-10-23 — the stream write contract on §3 (terminal wake, non-waiting `queueWrite`, `write` backpressure); 2026-10-23 — a send to a vanished peer on §3 (EX-NET-4008); 2026-10-20 — initialization deadline on §5 (EX-BOOT-0003); 2026-10-07 — §5 Kernel Lifecycle and Process Termination (**ACCEPTED** 2026-10-08), see [Amendments](#amendments) |

## Context and Problem Statement

To achieve **"Hyper-Density"** (100k+ concurrent connections per node), legacy Java frameworks (Netty/WebFlux) are
insufficient due to **"Callback Hell"**, JNI overhead, and massive heap allocations. We need a runtime that leverages
the full power of **Java 26** to achieve zero-copy, zero-allocation, and imperative code simplicity.

## 🏁 The Decision

We build the **Exeris Kernel** as a tiered, vertical architecture (**"The Wall"**), rejecting traditional monolithic
designs.

### 1. Tiered Vertical Layout ("The Wall")

Strict separation into layers by trust and execution role:

- **SPI:** Pure contracts and value records. Zero implementation details.
- **Core:** Protocol-agnostic orchestration (The Brain).
- **Drivers (Community/Enterprise):** Protocol-specific execution (The Muscle).

### 2. Execution Model

We reject event loops in favor of the **Virtual Thread-per-request** model (Project Loom).

- **Virtual Threads (JEP 444/491):** 1:1 Request-to-Thread mapping. ~100 bytes of memory vs. ~1 MB for OS threads.
- **Scoped Values (JEP 506):** Immutable, Virtual Thread-safe context propagation. `ThreadLocal` is **BANNED**.
- **Structured Concurrency (JEP 525):** All parallel operations are strictly bound within a
  `StructuredTaskScope`. The sole exception is PAQS ingress: `StructuredTaskScope.fork()` enforces
  `WrongThreadException` for any caller that did not open the scope, making a shared long-lived STS
  incompatible with the multi-carrier ingress model (NIO selectors + io_uring rings calling `schedule()`
  concurrently). Per-stream VTs spawned by PAQS act as Request Tree roots; all operations within them
  MUST run inside a structured scope.

  > **Amended 2026-08-08 by ADR-066 — mechanism, not principle.** The requirement that every parallel
  > operation be bound within a scope that owns its lifetime stands unchanged; what changed is which
  > scope implements it, and it now differs by distribution line. The distributed artifact uses
  > `eu.exeris.kernel.core.concurrent.StructuredScope` (virtual threads + explicit `ScopedValue`
  > carrier, both GA) so that it imposes no `--enable-preview` on its consumers; the `preview` branch
  > keeps `StructuredTaskScope`. Two call sites reached the principle a third way: where a task must
  > observe `ScopedValue` bindings the kernel does not define — an application's own — no fork can
  > deliver them, and the work runs on the calling thread instead. The owner-thread constraint cited
  > above for PAQS is unchanged: `StructuredScope` enforces the same confinement, by design.

### 3. Protocol-Agnostic Transport (L2)

We reject the concept of a "QUIC-only" kernel.

- **Community Tier:** Standard **TCP / HTTP/2** based on non-blocking NIO.2.
- **Enterprise Tier:** **QUIC / HTTP/3** using **Panama FFM** and **io_uring** for direct kernel-bypass I/O
  (RFC 9000).
- **PAQS:** Priority-Aware Queue Scheduler integrated at the transport edge.
- **A send to a vanished peer** reports the closed-stream signal for the peer (`EX-NET-4008`), with the
  transport failure as its cause, and a TLS `close_notify` ends writes in Community.
  _(Amended 2026-10-23: the send-to-a-vanished-peer clause — see Amendments.)_
- **The stream write contract.** Every transition that ends a stream wakes the threads blocked in `read` or
  `write` on it; `queueWrite` never waits for the peer and its release is the caller's credit; `write` parks
  at `TransportConfig#maxQueuedWriteBytes()` and never on an event-loop thread.
  _(Amended 2026-10-23: the stream write contract — see Amendments.)_

### 4. Memory Management (Loan Pattern)

We abandon buffer ownership by business logic. Buffers are exclusively **"loaned"**.

- **Zero-Allocation:** Buffers are never "owned" by business logic; they are "loaned" via `LoanedBuffer` (SPI).
- **FFM API:** All high-performance I/O takes place in **Off-Heap** segments (`MemorySegment`).
- **Ref-Counting:** `VarHandle`-based atomic reference counting eliminates GC pressure.
- **MemoryAllocator:** All allocations MUST go through `MemoryAllocator`. Direct use of `Arena.ofConfined()` or
  `Arena.ofShared()` in business logic is **BANNED**.

### 5. Kernel Lifecycle and Process Termination

> **ACCEPTED 2026-10-08** (proposed 2026-10-07) — see [Amendments](#amendments). Implemented in 0.13:
> `KernelBootstrap.shutdown()`, the standalone shutdown hook and
> `KernelBootstrap.Builder#registerShutdownHook(boolean)`.

#### 5.1 Context

`KernelBootstrap.boot(Runnable)` runs `kernelMain` on the calling thread and calls
`SubsystemOrchestrator.shutdown()` in a `finally` once `kernelMain` returns or throws. That is the only path
to an ordered stop. Measured on `development/0.13.0`:

- No `Runtime.addShutdownHook`, `sun.misc.Signal`, `System.exit` or `Runtime.halt` call exists in any
  kernel module's main sources (the only `System.exit` calls are in the `tools/jfr-reporter` command-line
  entry point).
- `KernelBootstrap` has no public `shutdown()` or `close()`. Its public instance surface is `boot`,
  `inspect` and `healthMonitor`.
- `SubsystemOrchestrator.shutdown()` guards re-entry with `terminated.get()` followed by
  `terminated.set(true)` — two steps, not a compare-and-set — so two concurrent callers can both run the
  stop sequence.
- The ordered stop already exists: `SubsystemOrchestrator.shutdown()` marks the kernel `SHUTTING_DOWN`
  (readiness turns `503`), then calls `stop()` in reverse topological order. The transport stops first:
  `NativeTcpCarrier.stop()` closes ingress, drains streams in service through `PaqsScheduler.close()`
  bounded by `PaqsScheduler.DRAIN_DEADLINE_NANOS` (60 s), then tears down. Memory stops last. Both
  `NativeTcpCarrier.stop()` (a CAS on `draining`) and `PaqsScheduler.close()` (a sealed coordinator) are
  already idempotent.

A container stop sends `SIGTERM`. With no hook registered, the JVM exits without running any of this: in
flight requests are cut, subsystems are not stopped, the allocator is not released, and readiness stays
`200` until the process is gone (#542). `AbstractGracefulShutdownTck` states the ordering contract and has
no binding (#461).

An embedding host has no entry point either. The Spring host runtime stops the kernel from its
`SmartLifecycle.stop()` by releasing the latch its `kernelMain` waits on; it also looks up `shutdown()` and
`close()` on `KernelBootstrap` reflectively, finds neither, and falls through. The latch is the path that
works today.

#### 5.2 Options considered

- **A. The host always owns signals (the 0.12 position).** The kernel installs nothing; every
  deployment writes its own hook that makes `kernelMain` return. Cost: the default deployment — a
  container running `java -jar` — is a crash stop on every `SIGTERM`, and the `AbstractGracefulShutdownTck`
  contract holds only for hosts that remember to write the hook. It also leaves the embedding host without
  a direct stop call.
- **B. The kernel always installs a hook.** Cost: an embedding host with its own hook (Spring Boot
  registers one by default, which closes the context and so calls `SmartLifecycle.stop()`) gets two
  stop sequences started concurrently on `SIGTERM`. The JVM starts shutdown hooks in no specified order and
  runs them concurrently, so the kernel would stop on its own schedule, not at the host's lifecycle phase.
  A process that boots many kernels in sequence (the `exeris-kernel-community-testkit` fixtures do) accumulates hooks
  unless each is removed.
- **C. A public, idempotent stop entry point, plus one hook that an embedding host turns off
  *(ruled 2026-10-08)*.** Standalone boot gets an orderly `SIGTERM` stop with no host code; an embedding host
  keeps sole ownership of signals and calls the entry point from its own lifecycle. Cost: one new public
  method and one boot option, and an obligation on every `Subsystem.stop()` stated in §5.3.4.

#### 5.3 Decision

##### 5.3.1 A public stop entry point

`KernelBootstrap` gains a public `shutdown()`:

- **Idempotent and race-safe.** Any number of calls, from any thread, concurrently with `kernelMain`
  returning, run the stop sequence exactly once. `SubsystemOrchestrator.shutdown()` enters through a
  compare-and-set, replacing its two-step guard.
- **Returns after the stop has completed.** A caller that loses the race waits until the winner has
  finished, whichever thread that is. A hook that returned early would let the JVM halt mid-drain.
- **Never throws.** A `stop()` that throws is logged and skipped, as `SubsystemOrchestrator.shutdown()`
  does today.
- **Outside a running boot.** Before `boot()`, after `boot()` has returned, and during `inspect()` (which
  initializes nothing), it is a no-op.
- **During boot.** A call that arrives before `kernelMain` has started records the request; `boot()`
  then does not run `kernelMain`, and the stop runs in its `finally` once initialization has unwound.
- **It does not make `kernelMain` return.** `kernelMain` is application code; the kernel does not
  interrupt it. A standalone process exits once the hook has finished; an embedding host releases its own
  wait, as the Spring host runtime already does.

##### 5.3.2 One JVM shutdown hook in standalone boot

- `boot()` registers exactly one shutdown hook per boot, after the orchestrator is built and before any
  subsystem is initialized, so a `SIGTERM` that arrives during start-up also stops what has started.
- The hook's whole body is `shutdown()`. It runs on a named **platform** thread.
- `boot()` removes the hook in its `finally` after the stop has completed. `Runtime.removeShutdownHook`
  throws `IllegalStateException` once JVM shutdown is in progress; that case is expected (the hook is the
  caller) and is ignored.
- `inspect()` registers no hook.
- The ordered stop the hook runs is the existing one (§5.1): readiness `503`, transport ingress close, drain
  bounded by `DRAIN_DEADLINE_NANOS`, reverse topological `stop()`, memory and allocator release last. This
  amendment adds a trigger, not a new order.
- No stop path calls `System.exit` or `Runtime.exit`: inside a hook that call blocks forever, and the
  kernel hook waits on it.

##### 5.3.3 An embedding host turns the hook off

An embedding host disables the hook when it builds the bootstrap, and calls `shutdown()` from its own
lifecycle — for the Spring host runtime, from `SmartLifecycle.stop()`, alongside or instead of the latch
release. Exactly one party owns signals, so `SIGTERM` starts one stop sequence. Because `shutdown()` is
idempotent a second call is harmless, but that does not make two owners ordered, which is why the hook
is turned off rather than raced.

- **Default — ruled (2026-10-08): opt-out.** The hook is installed unless disabled. A default that
  stays crash-stop for every deployment that has not read this section repeats Option A. Consequence: an
  embedding host must disable the hook in the same release that adopts the kernel version carrying it,
  or it runs two owners (Option B's cost) until it does.
- **Switch — ruled (2026-10-08): a `KernelBootstrap.Builder` method**, because an embedding host
  builds the bootstrap in code (the Spring host runtime calls `KernelBootstrap.builder()`), and a boot
  option cannot be overridden by a configuration file the host does not control. This
  amendment defines no configuration key; a key that lets a standalone operator who owns signals turn
  the hook off without code would be a later amendment. Existing kernel keys are `<subsystem>.<camelCase>` (for example
  `http.h2cUpgradeEnabled`); no key under a `kernel.` or `bootstrap.` prefix is read through
  `ConfigProvider`, so there is no namespace to follow. If a key is
  ever added, the builder setting wins over it.

##### 5.3.4 What must hold on the stopping thread

The stop runs on whichever thread wins the race: the boot thread in `boot()`'s `finally`, the hook
thread, or the host's lifecycle thread. Two of those carry none of the kernel's `ScopedValue` bindings.

- **`Subsystem.stop()` does not read kernel `ScopedValue` bindings.** It acts on references captured at
  `initialize()`/`start()`. Measured, shallow: no `stop()` or `doStop()` body in the Community bootstrap
  package reads `KernelProviders` or a `ScopedValue` directly; transitive reads are not measured, which is
  what the unbound-thread test in §5.4 is for.
- **No virtual thread is forked from the stop path to do work that needs kernel bindings.** A thread
  forked from the hook inherits the hook thread's bindings, which are none.
- **JFR events on the stop path are single-phase.** The hook thread is a platform thread, so the
  virtual-thread `begin()`/blocking/`commit()` hazard does not arise on it, but the same `stop()` also runs
  on the boot thread, which an application may run as a virtual thread. A `stop()` emits after the
  operation it reports, as `CommunityTransportDrainEvent.emit` does.
- **Diagnostics after `SIGTERM` are best-effort.** The JVM runs its own shutdown hooks concurrently with
  the kernel's: a recording dumped on exit, and `java.util.logging` handlers that the log manager resets at
  shutdown, may miss what the kernel emits during the stop. The kernel does not order itself against them.

##### 5.3.5 Non-Goals

- **No overall stop deadline.** `shutdown()` remains bounded only where the transport drains (60 s). The
  platform's grace period stays the authority beyond that, as the `DRAIN_DEADLINE_NANOS` rationale states.
- **No signal handling beyond the JVM's.** The kernel installs no `sun.misc.Signal` handler; `SIGTERM`,
  `SIGINT` and `SIGHUP` reach it only through the JVM's shutdown sequence.
- **No change to the drain or to subsystem order.**

##### 5.3.6 Risks and Assumptions

- **Assumes:** no `Subsystem.stop()` depends, directly or transitively, on a kernel `ScopedValue`
  binding (§5.3.4 measured direct reads only). **Reversed by:** the unbound-thread test in §5.4
  failing for a `stop()` that cannot be rewritten to use references captured at start — the hook then
  cannot run the ordered stop on its own thread, and the stop has to be marshalled onto a bound thread
  instead.
- **Assumes:** the JVM runs shutdown hooks to completion within the platform's grace period, so a
  `SIGTERM` leaves time for the bounded drain. **Reversed by:** a supported deployment whose grace
  period is shorter than the drain deadline as a rule — the drain bound then belongs in configuration,
  which §5.3.5 leaves out.
- **Assumes (opt-out default):** embedding hosts adopt the kernel version carrying the hook together
  with disabling it. **Reversed by:** an embedding host that cannot disable the hook in the release that
  adopts it — the default then becomes opt-in, accepting crash-stop for deployments that do not opt in.
- **Risk:** the JVM's own hooks (dump-on-exit recording, `java.util.logging` reset) run concurrently with
  the kernel's, so diagnostics emitted during the stop can be lost. The forked-process test in §5.4 is
  the first to see it, which is why it records stop order through its own channel.

#### 5.4 Verification obligations

- **Real signal, separate process.** A test forks a JVM that boots the Community kernel with an HTTP
  handler held on a latch, starts a request, and sends that process a real `SIGTERM`. It asserts: the
  in-flight request receives a complete response; a new connection after ingress closes is refused;
  subsystems stop in the canonical order with memory last; the process exits with status 143. The child
  records stop order through its own channel (a test subsystem writing to a file or standard error), not
  through a dump-on-exit recording or `java.util.logging` (§5.3.4).
- **Negative control.** The same test with the hook disabled observes the in-flight request cut, so the
  positive case is shown to depend on the hook.
- **Race.** `shutdown()` called concurrently with `kernelMain` returning, over repeated fresh boots, runs
  each `stop()` once, and every caller returns only after the last `stop()` has returned.
- **Unbound thread.** `shutdown()` called from a platform thread with no kernel bindings completes the
  ordered stop.
- **No accumulation.** Booting and returning repeatedly in one JVM leaves no kernel hook registered after
  each `boot()` returns.
- **`AbstractGracefulShutdownTck` binding (#461)** whose `orchestratorShutdown` callback is
  `KernelBootstrap.shutdown()`, so the suite judges the shipped stop path and not test wiring.
- **Embedding host.** The Spring host runtime disables the hook and calls `shutdown()` from
  `SmartLifecycle.stop()`; its integration test asserts that one `SIGTERM` runs one stop sequence.
- `docs/subsystems/bootstrap.md` §"Shutdown Is Driven by the Caller", its shutdown sequence diagram and
  its rolling-deployment notes change in the same pull request as the implementation.

## ⚠️ Amendment: JEP 491 & Synchronization

**Update (Java 24+):** The `synchronized` keyword is no longer a global taboo.

- **PERMITTED:** For critical sections within off-heap memory pool internals (e.g., `SlabPool` slab
  reclamation, `SegmentPool` free-list management) where lock-free CAS sequences are susceptible to
  ABA problems — specifically, when a pointer can be reclaimed and reallocated between a `compareAndSet`
  load and its subsequent store, invalidating the assumption of pointer uniqueness. In these narrow cases,
  a brief `synchronized` block provides correctness guarantees that a single-word CAS cannot.
- **STRICTLY BANNED:** Around native FFM `downcall` invocations or any blocking I/O, as this can still induce
  **Thread Pinning**.

## Consequences

### ✅ Positive Outcomes

* **[+] Zero-Copy Hot Path:** Data moves from the NIC to the DB driver without hitting the JVM Heap.
* **[+] Operational Clarity:** Standard stack traces and deterministic error codes (`EX-`) replace reactive
  "debug-hell".
* **[+] Hardware Efficiency:** Direct mapping to NUMA nodes and CPU cache lines in the Enterprise tier.

### ⚠️ Trade-offs

* **[-] Tier Fragmentation:** Maintaining two transport stacks (TCP vs. QUIC) increases the testing surface.

* **[-] High Barrier to Entry:** Contributing to the Kernel requires mastery of a specific set of non-standard
  engineering disciplines. Concretely, a contributor must understand:

  1. **Off-Heap Memory Release Rules:** Every `MemorySegment` acquired through `MemoryAllocator` is bound to
     an `Arena`. The contributor must understand the Arena lifecycle (confined vs. shared vs. auto), know when
     to call `LoanedBuffer.release()`, and understand that forgetting to do so is a **silent memory leak** — not
     a Java `OutOfMemoryError`. Over-releasing (double-free) results in `IllegalStateException` on the release
     path, but may cause a `SIGSEGV` if the underlying native pointer is reused by the allocator.

  2. **`LoanedBuffer` Contract and `Arena.ofConfined()` Ban:** Business logic must **never** call
     `Arena.ofConfined()` or `Arena.ofShared()` directly. All allocations flow through `MemoryAllocator` to
     guarantee tier-specific slab pooling and `LoanedBuffer` ref-count lifecycle. Any direct Arena usage
     bypasses the pool and breaks the Zero-Allocation Covenant.

  3. **Glass-Box Debugging via JFR:** Native FFM `downcall` frames are opaque to the standard JDWP debugger.
     Debugging a failed `SSL_do_handshake` or a corrupted `io_uring` SQE requires reading JFR event streams
     (custom `@StackTrace(false)` events emitted around every FFM callsite) and correlating them with
     `perf`/`bpftrace` traces on the kernel side. The standard "set a breakpoint and inspect" workflow
     does not apply to the off-heap execution path.

## Amendments

- **2026-10-07 — §5 Kernel Lifecycle and Process Termination (ACCEPTED 2026-10-08, planned for 0.13; proposed 2026-10-07).** New
  section; no earlier text is changed. Adds a public idempotent `KernelBootstrap.shutdown()`, one JVM
  shutdown hook registered by standalone `boot()` that runs the existing ordered stop on `SIGTERM`, and a
  switch an embedding host uses to turn the hook off and call `shutdown()` from its own lifecycle. The hook
  is opt-out and the switch is a builder method (ruled 2026-10-08); no configuration key is
  defined beside the builder switch. Driven by #542; the TCK binding is #461.
- **2026-10-20 — Initialization deadline (EX-BOOT-0003) on §5 Kernel Lifecycle.** A subsystem whose `initialize()` never
  returns is a lifecycle failure as well as a boot failure, so §5 now bounds each `initialize()` by a deadline, 300 seconds by default. The deadline is set through the
  `KernelBootstrap` builder (`initializeDeadline(Duration)`), with no configuration key; `Duration.ZERO` disables it.
  A missed deadline interrupts the booting thread and fails the boot with `EX-BOOT-0003` under the same failure policy
  as any other initialization failure. Only `initialize()` is bounded. `start()` and `stop()` are not.

- **2026-10-23 — §3 A send to a vanished peer.** The original §3 text is kept; one clause is added. A send on a
  Community TCP or TLS stream that fails because the peer ended the stream, by a reset, a broken pipe or a TLS
  `close_notify`, reports the closed-stream signal for the peer (`EX-NET-4008`) with the transport failure
  (`EX-NET-4002`) as its cause, instead of the send failure itself; a TLS stream recognises a reset by the
  errno its fatal wrap status left (not on Windows, where only an observed end counts). The Community TLS engine does not support
  half-close: a write after the peer's `close_notify` is refused, and a write stalled across it is dropped and
  ends the stream; a TCP FIN stays a half-close and leaves writes working. The NIO fallback has no errno, so
  there a send that fails on the channel for any reason but a local close is read as the peer's end. Enterprise transports meet the same
  observable obligation through `AbstractTransportStreamTck`.

- **2026-10-23 — §3 The stream write contract.** The original §3 text is kept; three obligations are added to
  `TransportStream`, each pinned by `AbstractTransportStreamTck`.
  1. **Terminal wake.** Every transition that ends a stream — `close()`, `reset(long)`, the parent connection's
     `close()`, a send failure that ends it, the peer's reset, or a teardown by the transport — wakes every thread
     blocked in `read` or `write` on it. A woken `read` returns end of stream while it can still report one and
     otherwise throws the closed-stream signal; a woken `write` throws it. Whether the peer's end of its output
     also ends writes stays transport semantics: in Community a TCP FIN is a half-close and leaves a blocked
     writer waiting, while a TLS `close_notify` ends writes.
  2. **`queueWrite` never waits for the peer.** It returns once the loan is in the stream's outbound order,
     whatever the peer is reading. The one wait it may make is for the connection to finish being established,
     such as a TLS handshake, bounded by the driver's deadline and reported as `EX-NET-4003`. The loan is
     released once its bytes have left the stream's outbound queue, or when the stream ends, and not before, so
     the release is the caller's backpressure signal: a caller that must not block, a writer holding a lock that
     other senders wait on or an event loop, bounds the loans it has outstanding by their release. A transport
     whose `queueWrite` sends synchronously, or copies the bytes and releases the loan early, no longer
     conforms.
  3. **`write` parks at the outbound bound.** A transport bounds the bytes a stream holds that its peer has not
     taken, `TransportConfig#maxQueuedWriteBytes()` (ADR-071), and `write` blocks its caller while the bound is
     reached, until enough drain or the stream ends. It never blocks while holding a monitor, and a transport
     never blocks its own event-loop thread there: a call made on one queues past the bound. Bytes handed over
     through `queueWrite` count against the bound and never wait on it. `TransportConfig.UNBOUNDED_QUEUED_WRITE_BYTES`
     removes the blocking.

  The first two were already the observable behaviour of the Community stream's terminal paths and of its
  asynchronous flush; they are now contract, which an Enterprise transport meets through the TCK. The third was
  documented as a blocking `write` and not honoured by Community, which queued the remainder a full socket
  refused without limit.

- **2026-12-27 — §5 What the transport stop waits for (1.0).** The §5.1 text is kept; it records what
  `development/0.13.0` did. `NativeTcpCarrier.stop()` now makes three waits instead of one, all under the
  same 60 s drain deadline: until no stream is in service, until no stream holds
  queued writes, and until each connection that has sent data is closed by lingering. The order of the
  subsystems, the deadline and the idempotence of the stop are unchanged. An idle HTTP/1.1 or HTTP/2
  connection is no longer in service. The bounds of the lingering close, and what a peer can still lose,
  are in [transport.md](../subsystems/transport.md#graceful-shutdown-phase-order-since-011).

- **2027-01-01 — §3 The standalone transport's stream handler.** The §3 text is kept; this records how a
  booted kernel meets it. `transport.mode` never booted: the engine was built in `initialize()`, where no
  `MEMORY_ALLOCATOR` is bound. It is now built in `start()` behind a deferred `TransportEngine`, and the
  application supplies its `StreamHandler` through the new slot
  `spi.transport.TransportKernelProviders.TRANSPORT_STREAM_HANDLER`, bound around `boot()`, the shape of
  `WebSocketKernelProviders`. The handler runs with `MEMORY_ALLOCATOR` bound on the stream's thread. `SERVER` or `DUAL` with no handler refuses the boot; `CLIENT` needs none. A
  replaceable handler was rejected: `TransportEngine#setStreamHandler` is refused after `start()`, and stays
  so.

## Engineering Protocol

Once this decision is ACCEPTED, it must be committed to the repository to maintain the Single Source of Truth.
