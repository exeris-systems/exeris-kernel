---
title: "WebSocket Subsystem — A Duplex Wire the Platform's Own Tools Can Embed"
type: subsystem
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-10-28
---

# WebSocket Subsystem — A Duplex Wire the Platform's Own Tools Can Embed

The HTTP subsystem answers a request and is done. Studio, the LSP server and a diagnostics adapter
need the opposite shape: a connection that stays open and carries messages in both directions for
as long as the peer is there. That is what this subsystem is, and it is a **sibling of HTTP rather
than a mode of it** — the two share a port and a handshake, and nothing else.

It shipped in v0.12.0, and it has **two entry points**: embedded without a kernel boot, or
bootstrapped alongside one. That distinction comes first below, because the embedded one is the
reason the SPI has the shape it has.

## Two modes

**Embedded, without a kernel boot.** `createServerEngine(config)`, then `setHandler(...)`, then
`start()` — no `KernelBootstrap`, no DI container, no configuration key:

```java
WebSocketProvider provider = ServiceLoader.load(WebSocketProvider.class)
        .stream()
        .map(ServiceLoader.Provider::get)
        .max(Comparator.comparingInt(WebSocketProvider::priority))
        .orElseThrow();

WebSocketServerEngine engine = provider.createServerEngine(
        WebSocketConfig.defaultServer("127.0.0.1", 0, List.of("http://localhost")));
engine.setHandler(exchange -> {
    String message;
    while ((message = exchange.receive()) != null) {
        exchange.send(message);
    }
});
engine.start();
```

ADR-084 §1 treats this as the deciding constraint rather than a convenience: **the platform must get
an endpoint without booting the kernel.** An LSP server starts per editor session, and requiring a
runtime boot to open a socket would make a developer tool pay for a runtime it does not use. HTTP and
persistence already behave this way; the WebSocket provider deliberately mirrors
`HttpProvider.createServerEngine` so the property is shared rather than re-argued.

**Select by `priority()`, not by `findFirst()`** — that is what the subsystem does, and an embedded
caller that diverges gets a different driver than a booted one on the same classpath. The open-core
convention puts Community at `0` and Enterprise at `100`, so `findFirst()` on a classpath carrying
both picks whichever the loader happened to enumerate first.

When ADR-084 §1 says "no `ServiceLoader`", it rules discovery out as a *requirement*, not as an
option — and discovery is the better route here, because it keeps a Community type off a consumer's
compile classpath, which is what the Wall exists to prevent.

**The engine covers its own dependency on this path.** `MEMORY_ALLOCATOR` is typically unbound when
nothing was booted — exactly the embedded case — so the engine creates a private allocator instead of
refusing, and `close()` releases it **only when the engine created it**. An ambient allocator belongs
to whoever bound it, and closing another component's allocator is the failure that ownership flag
exists to prevent.

**Bootstrapped, alongside the kernel.** The `websocket` subsystem constructs the same engine during
boot and wires the handler from the ambient binding. This mode is **off unless you turn it on**:
`websocket.enabled` defaults to `false`, and a boot with it unset brings up no engine and binds no
port. The embedded mode never reads that key — nothing reads configuration on that path.

**Neither path is preferred; they serve different deployments** (ADR-084 Amendment A2). §1 decided
that an endpoint is reachable *without* a boot, and that was read as deciding it is the only way in —
which left an application that does boot the kernel able to reach an endpoint only by naming
`CommunityWebSocketProvider`, putting a driver on its compile classpath. Both paths are supported
from v0.12.

## Contract

`WebSocketProvider` yields an engine, mirroring `HttpProvider` exactly so that a reader who knows
one knows the other:

```java
WebSocketServerEngine createServerEngine(WebSocketConfig config);
String providerId();
String providerName();
default int priority();
```

`WebSocketServerEngine` is `AutoCloseable` and carries `setHandler`, `setHandshakeHandler`,
`start()`, `stop()`, `boundPort()` and `close()`. Both handlers are set **before** `start()`; an
engine that has started has already read them.

**The application surface is `WebSocketExchange`**, and it is deliberately small:

```java
WebSocketSession session();
String receive();                                  // null once the peer has closed
void send(String message);
void close();
void close(WebSocketCloseCode code, String reason);
```

**Text frames only.** A binary frame is refused rather than delivered — an implementer owes that
refusal, and `AbstractWebSocketExchangeTck` pins it. `receive()` returning `null` is the loop's exit
condition, not an error: a handler is written as `while ((msg = exchange.receive()) != null)`.

`WebSocketSession` is `(UUID id, Optional<String> subprotocol, Optional<String> isolationKey)`.
**Identity is per connection.** It is stable while the connection lives and distinct across
connections; a reconnect is a new session and resumption is the consumer's problem, not the
kernel's.

**The allowlist is a browser control, not an access control.** A request carrying **no `Origin`
header is not filtered by it** and reaches the callback. That is deliberate: the attack §6 defends
against is CSWSH, where the victim's own browser supplies ambient cookies and cannot be told to omit
a header — while a client that chooses its own headers has no ambient credentials to abuse, and
refusing header-less clients would break every non-browser consumer, the embedded LSP among them.
The operator consequence is worth stating plainly: **`allowedOrigins` restricts browsers; it does not
keep other clients off the port.** Bind, network policy and the handshake callback are what do that.

**The handshake is visible, refusable, and refuses by default.**
`WebSocketHandshakeHandler.decide(HttpRequest)` receives the request — headers, path, authority —
and returns `WebSocketHandshake.accept()`, `accept(subprotocol)` or `refuse(HttpStatus)`. Origin
checking happens **before** the callback and cannot be overridden by it: an origin outside
`allowedOrigins` is refused with the callback never written, and refused even when a callback would
have accepted. Two TCK cases pin exactly that ordering, because a callback that could widen the
origin set would make the configuration advisory.

**Under a boot**, an implementer binds through `WebSocketKernelProviders`: `WEBSOCKET_PROVIDER`,
`WEBSOCKET_SERVER_ENGINE`, `WEBSOCKET_SERVER_HANDLER`, `WEBSOCKET_HANDSHAKE_HANDLER`. As with HTTP,
the handler is bound **around** `boot()` and not inside it — the subsystem reads the `ScopedValue`
during `start()`, and a binding established inside the boot lambda arrives after the subsystem that
needed it. An embedded caller binds nothing and hands the handler to `setHandler` directly.

**`stop()` does not wait for a handshake that has not arrived.** A connection that has sent nothing,
or part of its upgrade request, is released at once without a status. An accepted session is an open
stream and is waited for until its handler returns, under the transport's drain deadline
([transport](transport.md#graceful-shutdown-phase-order-since-011)).

## Hot path

**Both directions work on a `LoanedBuffer`'s segment; neither copies through the heap to move
bytes.**

*Ingress* (`CommunityWebSocketFrameStream`) holds one inbound buffer and grows it to the largest
frame seen so far. A `fill()` that does not need to grow **allocates nothing**. Growth copies with
`MemorySegment.copy` into a larger loan and releases the old one; partial frames are compacted to
the front of the same segment rather than into a new one.

*Egress* (`CommunityWebSocketEgress`) takes **one pooled network buffer per frame**, encodes the frame
into it and hands it to the transport through `queueWrite`, which owns it from then on and releases
it once the frame's bytes have left the stream's outbound queue. A `ReentrantLock` orders the
enqueue: **any thread may call `writeText`, `writeFrame` or `sendCloseOnce`**, and frames reach the
transport in the lock's order, so two messages never interleave.

**A slow peer parks `send`; it never queues on the heap and never stalls the receive path.** Data
frames are admitted against a credit: the bytes handed to the transport and not yet released, against
`transport.maxQueuedWriteBytes`. A frame is admitted while that count is below the bound, so one
frame larger than the bound still goes out when nothing is outstanding. A `send` without credit
parks the virtual thread **without holding the egress lock** and resumes when the transport releases
bytes; concurrent senders take turns, and every sender on the connection waits behind a peer that
has stopped reading. Control frames (pong, close) never wait for credit: the frame loop answers a
ping or echoes a close while a `send` is parked, which is why the lock is never held across a wait
on the peer. With `transport.maxQueuedWriteBytes = -1` a `send` never waits. A `send` parked when
the connection closes throws `WebSocketClosedException`; an interrupted one throws
`IllegalStateException` with its interrupt status restored. A slow peer costs a parked
carrier-free thread rather than unbounded memory, which is the whole reason a duplex wire is
affordable here (ADR-084 §7).

The message-size ceiling is enforced, not advisory: a message over `maxMessageBytes` closes the
connection with `MESSAGE_TOO_BIG` and is **never truncated and delivered**. Truncation would hand a
handler a message that looks complete.

## Failure modes

| What happens | What the caller sees |
|:--|:--|
| The peer closes | `receive()` returns `null`; the handler falls out of its loop |
| The client sends a close code | The server observes **that** code, not a substituted one |
| A message exceeds `maxMessageBytes` | Connection closes with `MESSAGE_TOO_BIG` (1009); no partial delivery |
| A binary frame arrives | Refused — the application surface is text-only |
| `send` after close | `WebSocketClosedException`, **carrying no message content** |
| Origin not in `allowedOrigins` | Handshake refused before the callback runs |
| A request carries **no** `Origin` header | The allowlist does not apply; the callback decides |
| The callback refuses | The client receives the status the callback chose |
| `websocket.enabled=true` and no provider on the classpath | Boot fails, naming that exact condition — not a silent no-op |
| `websocket.enabled=true` and no handler bound | The engine starts and **drains** — messages are read and discarded, not refused |
| Embedded, with no allocator bound | The engine creates one it owns; `close()` releases it, and a second `close()` does not double-release |

`WebSocketCloseCode` distinguishes what may be **sent** from what may only be **observed**:
`NO_STATUS_RECEIVED` (1005) and `ABNORMAL_CLOSURE` (1006) report `sendable() == false`, because RFC
6455 forbids putting them on the wire. Sending one would produce a frame a conforming peer rejects.

## Owning ADRs

- [ADR-084](../adr/ADR-084-websocket-provider-spi.md) — the whole subsystem: provider shape, the sibling
  exchange, text-only, per-connection identity, the defaulted size ceiling, the refusable handshake,
  parking backpressure, surfaced close codes, and placement across the Wall.
- [ADR-006](../adr/ADR-006.link.md) — why the SPI names no driver and the Community binding names no
  Core type it does not go through.
- [ADR-043](../adr/ADR-043-kernel-http-streaming-spi.md) — the streaming decision this one is a sibling of; SSE
  is one-way and stays the right answer where one way is enough.

## Configuration and bootstrap

**This section is the bootstrapped mode.** An embedded caller constructs `WebSocketConfig` itself
and no key below is consulted.

`CommunityWebSocketConfigResolver` reads **eight** keys, each the way every Community key is
resolved — system property `exeris.<key>`, then environment `EXERIS_<KEY>`, then the compiled
default:

| Key | Default | Note |
|:--|:--|:--|
| `websocket.enabled` | `false` | Upgrading a dependency must not open a socket |
| `websocket.allowedOrigins` | *empty* | Comma-separated. Empty accepts **no browser origin** |
| `websocket.bindHost` | the loopback address | Asked of the JDK, so an IPv6-only host still binds |
| `websocket.port` | `8081` | RFC 6455 defines no default; an enabled endpoint must be told where |
| `websocket.maxConnections` | `1024` | |
| `websocket.idleTimeoutMillis` | **60 s** | |
| `websocket.keepAliveIntervalMillis` | **20 s** | Validated (positive, below `idleTimeoutMillis`) but **not honoured** by the Community engine: it sends no server-initiated pings, and answers a client's `PING` with a `PONG`. A dead peer is reclaimed by `idleTimeoutMillis` |
| `websocket.maxMessageBytes` | **1 MiB** | |

**`allowedOrigins` is the one an operator must set before a browser can connect**, and leaving it
alone is the refusing default rather than an oversight (ADR-084 §6).

**There is no `websocket.*` TLS key, because `WebSocketConfig` carries no TLS seam yet.** The
listener's transport takes its certificate material from the ambient `transport.certPath` and
`transport.keyPath` keys (falling back to `network.certPath` and `network.keyPath`) when a
configuration is bound; a listener that holds certificate material serves TLS and offers ALPN
`http/1.1` alone, so a `wss://` connection never selects `h2`. An engine embedded with no
configuration bound serves plaintext. A browser on `https://` cannot open `ws://`, so a browser-facing
deployment either supplies that material or terminates `wss://` at a proxy in front of the kernel.
ADR-084 §11 records the dedicated seam as required and additive — it is configuration, so it can
arrive without changing the handler surface.

The subsystem is named `websocket`, sits in phase `RUNTIME` and declares `dependsOn("memory")` — it
needs an allocator for the two buffers above. `BootstrapSelector.forNames("websocket")` expands that
closure for you.

## Stability

`eu.exeris.kernel.spi.websocket` is **preview** in the
[SPI Stability Matrix](../stability-matrix.md), since 0.12.0 — and preview for a stated reason
rather than a default one (ADR-084 §10). **A contract test proves a shape is honoured, not that it
survives**, and a duplex, long-lived, per-connection protocol is exactly where those diverge: the TCK
opens a connection, exchanges messages and closes, saying nothing about a thousand of them, a reader
that stops reading, or a peer that dies without a close frame.

Promotion to `stable` is therefore gated on benchmark evidence in `exeris-benchmarks` — concurrent
connection count, frame throughput, backpressure under a slow reader, teardown of a dead peer — not
on the TCK going green. The consequence is recorded rather than discovered later: **Studio and the
LSP server consume a `preview` surface for at least one release**, which also makes any migration
ours to absorb rather than a consumer's.

## Verification

`AbstractWebSocketExchangeTck` and `AbstractWebSocketProviderTck` are the executable half of the
contract above. They pin the round trip, fragment reassembly, the size ceiling closing rather than
truncating, the binary refusal, `receive()` returning `null` on peer close, close-code fidelity,
`send`-after-close carrying no content, both origin-refusal orderings, callback refusal and
subprotocol acceptance, and session identity within and across connections.

`CommunityWebSocketEmbeddedBootlessTest` pins the embedded mode itself: an engine that starts with no
`ScopedValue` bound and nothing booted, a provider reachable through `ServiceLoader`, and a repeated
`close()` that does not double-release an allocator the engine owns. The requirement had been stated
in ADR-084 and asserted nowhere, while the code refused an unbound allocator outright — the class
named the scenario and the method rejected it.

**The Community binding drives a real socket.** `TestWebSocketClient` opens a `java.net.Socket` to
the bound port, sends a genuine RFC 6455 handshake — `GET /ws HTTP/1.1`, `Upgrade: websocket`,
`Sec-WebSocket-Version: 13`, a generated `Sec-WebSocket-Key` — and reads the `101`. It frames by hand
rather than through the kernel codec, so a defect in the codec cannot hide by being shared with the
client that tests it.

`AbstractWebSocketProviderTck` binds no `ScopedValue` and boots nothing, so a binding that quietly
requires a kernel scope fails the shared suite instead of passing every wire-level test
(ADR-084 Amendment A1).

**What is not yet covered is the bootstrapped path's own wiring.** Nothing opens a client connection
against an engine the `websocket` subsystem started, and nothing asserts a handshake handler supplied
into a boot reaching that engine. Both need a socket-level fixture.

## Telemetry

One JFR event, `eu.exeris.kernel.websocket.Lifecycle`, carrying the phase and the port.
**Single-phase commit** — never `begin()`, then a blocking call, then `commit()` on a virtual
thread; that straddle has crashed the JVM in this repository.

## Not in scope

`permessage-deflate` is deferred, not rejected (ADR-084 §11): it is negotiated at the handshake and
does not touch the handler surface, so it stays additive. Binary frames are not a deferral — the
application surface is text by decision. Session resumption across reconnects belongs to the
consumer, because the kernel holds no session store.
