---
title: "Kernel Subsystem: HTTP (HPACK + HTTP/2 + HTTP/1.1)"
type: subsystem
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-25
---

# Kernel Subsystem: HTTP (HPACK + HTTP/2 + HTTP/1.1)

**Layer:** L2 (Wire Translation)  
**Status:** Validated Architectural Prototype (TRL-3) — SPI shipped v0.5.0, extended through v0.13.0 (SSE, route policy, WebSocket, HTTP/2 flow control and stream routes)

---

## Overview

HTTP in the current repository is implemented as:

- **Contracts (SPI):** `eu.exeris.kernel.spi.http.*` in `exeris-kernel-spi`
- **Codec implementation (Core):** `eu.exeris.kernel.core.http.*` in `exeris-kernel-core`
- **Contract tests (TCK):** `eu.exeris.kernel.tck.contract.http.AbstractHttp*Tck` in `exeris-kernel-tck`

There is intentionally **no separate** `exeris-kernel-spi-http` or `exeris-kernel-http` Maven module
in the root reactor. HTTP contracts are embedded in `exeris-kernel-spi` and the codec
implementation lives in `exeris-kernel-core` — this avoids an extra dependency hop on the hot
path and keeps the module graph flat (see ADR-009).

---

## SPI Scope (exeris-kernel-spi)

HTTP SPI package: `eu.exeris.kernel.spi.http`

Key contracts:

- `HttpProvider`
- `HttpServerEngine`, `HttpClientEngine`
- `HttpHandler`, `HttpExchange`
- `HttpExchange.remoteAddress()` / `remotePort()` — the immediate transport peer (see *Client transport address*)
- `HttpRequest`, `HttpResponse`, `HttpHeader`, `HttpStatus`
- `HttpConfig`, `HttpMode`, `HttpMethod`, `HttpVersion`
- `HttpKernelProviders` (ScopedValue slots)

Typed Response Encoding contracts:

- `HttpTypedResponse` — typed response carrier
- `HttpResponseBodyEncoder` — encoder SPI interface
- `HttpResponseBodyEncoderRegistry` — encoder resolution contract
- `HttpResponseEncodingContext` — encoding parameter carrier
- `HttpEncodedBody` — encoded output carrier

Streaming (server-push) contracts — ✅ shipped v0.10, ratified by [ADR-043](../adr/ADR-043-kernel-http-streaming-spi.md) (ACCEPTED); per-item delivery status below:

- `HttpStreamExchange` — sibling of `HttpExchange` for SSE server-push; `emit(StreamEvent)` may be called repeatedly until the stream closes. The respond-once `HttpExchange` invariant is left **untouched** — streaming is a separate, opt-in surface selected by route metadata.
- `StreamEvent` — Valhalla-ready record (`event` / `data` / `id` / `retryMillis`) mapping directly to the SSE wire format; event-shaped and implementation-blind (never a raw byte buffer).
- `HttpStreamHandler` — `@FunctionalInterface` sibling of `HttpHandler` (`void handle(HttpStreamExchange)`); disconnect is signalled by `emit()` throwing the unchecked `StreamClosedException` (Loom-idiomatic imperative emit loop, no parked-VT leak).
- `emit()` parks the calling virtual thread under egress backpressure (no on-heap queue), and transfers `LoanedBuffer` ownership to the engine — identical to `HttpExchange.respond()`. The credit window bounds the bytes outstanding, not the size of one event: an event larger than the window is admitted once nothing is outstanding, so it never waits for credit that cannot return.
- New error codes: `EX-HTTP-4011` (emit-after-close) and `EX-HTTP-4012` (JWT expired mid-stream, fail-closed per ADR-012 §5). Stream-open admission shedding reuses the existing `EX-NET-4006` + `StreamShedEvent` (see [transport.md](transport.md)), not a new HTTP code.

**v0.10 delivery status (ADR-043).** The SSE mechanism is wired end-to-end in production (Core `HttpStreamEngine` + `SseEventEncoder`, Community dispatch): open → `emit`-N (park-the-VT backpressure) → graceful `close`, peer-disconnect → `StreamClosedException`/`EX-HTTP-4011`, abortive teardown, four single-phase JFR events, all pinned by `AbstractHttpStreamExchangeTck`. Two obligation **mechanisms are built + TCK-pinned but their production binding is deferred**, by design:
- **JWT-expiry fail-closed (`EX-HTTP-4012`)** — the deadline enforcement lives in `HttpStreamEngine`, but production dispatch passes no deadline until the IdentityProvider SPI (ADR-040) surfaces a principal `exp` on the streaming path (ADR-043 §6: Community-internal until then).
- **Streaming-occupancy ceiling** — `StreamAdmissionController` enforces a long-lived-slot ceiling distinct from sub-ms request accounting, but it is not yet wired into production dispatch. The safety property (new stream-opens shed under load) still holds via carrier-edge PAQS; plumbing the dedicated ceiling is a follow-up.

Additional follow-ups (mechanism works; refinement deferred):
- **Wire framing** — the SSE body is written as a raw, close-delimited HTTP/1.1 response (`Connection: close`, no `Content-Length`, no chunk framing; RFC 9112 §6.3). `Transfer-Encoding: chunked` per-event framing (so SSE streams through buffering reverse proxies / CDNs that hold length-unknown responses) is a follow-up. The response head of the `HttpStreamEngine` HTTP/1.1 path is HTTP/1.1-specific; over HTTP/2 a `StreamEgress` writes the head as a `HEADERS` frame and each event as `DATA` frames (see *Stream routes over HTTP/2* above).
- ~~**Zero-copy emit**~~ — **done in v0.10.0.** `SseEventEncoder` frames each event as two passes over one shared traversal: `encodedLength(StreamEvent)` measures the UTF-8 block and `encodeInto(StreamEvent, MemorySegment, long)` writes it field-by-field straight into the egress `LoanedBuffer` — no intermediate `StringBuilder`/`String`/`byte[]` and no array→segment copy. `HttpStreamEngine` calls both on the emit path. The heap `encode(StreamEvent)` wrapper is retained for tests and non-hot-path callers only.

**Test gating.** The streaming contract is verified at three layers. The fast, deterministic layer gates CI: `SseEventEncoderTest` (wire framing), `HttpRouterTest` streaming registration and resolution, `AbstractStreamRouteResolverTck` (bound to `HttpRouter` by `CoreStreamRouteResolverTckTest` and to a forwarder over a router slot by `CommunityStreamRouteResolverTckTest`), `CommunityStreamResolutionDelegationTest` (resolution through a bound handler that is not an `HttpRouter`), and the ArchTest Wall pin. One real-boot stream test gates CI as well: `GeneratedAppStreamRouteReachabilityIntegrationTest` boots the kernel with a forwarder of the generated application's shape bound to `HTTP_SERVER_HANDLER` and reads over a socket one SSE event per stream route, next to the respond-once twin that answers when a stream route is not resolved; one of its routes also shows that no slot bound at boot reaches a stream handler. Each of its streams emits one event and closes, and its client reads to end of stream, so it holds no stream open and asserts no timing window. It passed all 12 cases in each of 20 fresh JVMs on a many-core host with the carriers held to two (`-XX:ActiveProcessorCount=2 -Djdk.virtualThreadScheduler.parallelism=2 -Djdk.virtualThreadScheduler.maxPoolSize=2`), in 10 more with the JVM also pinned to two CPUs by `taskset`, and in the module's full build under `-P coverage`, and it is untagged. A second real-boot test, `CommunityHttp2StreamRouteIntegrationTest`, gates CI in the same way for HTTP/2: it reads a stream route that emits three events and closes over TLS with ALPN `h2`, over prior knowledge, and after an `h2c` upgrade by a client that sends the connection preface after `101`, on a server built by `CommunityHttpProvider`, and it is part of the TLS matrix. It passed all 3 cases in each of 20 fresh JVMs with the carriers held to two (`-XX:ActiveProcessorCount=2 -Djdk.virtualThreadScheduler.parallelism=2 -Djdk.virtualThreadScheduler.maxPoolSize=2`). `Http2StreamRouteTest`, `Http2StreamJfrTest` and `HttpStreamEngineEgressTest` gate CI for the HTTP/2 stream model over a scripted transport, and `Http2ConnectionWriterTest` forces every interleaving of a window change, a transport release, a reset or a connection end with an emitter about to park through the writer's test seam. The real-NIO loopback suite (`AbstractHttpStreamExchangeTck` bound by `CommunityHttpStreamExchangeTckTest` + the JFR `RecordingStream` test, `@Tag("stream-loopback")`) is run **on demand / locally**, not in the CI gate — like the `stress`/`flamegraph` suites it starves and times out on constrained 2-vCPU CI runners (server reactor + per-stream VT + client) even though it passes deterministically on many-core boxes. `CommunityHttp2cStreamExchangeTckTest` binds the same TCK over HTTP/2 with prior knowledge, where a client that withholds flow-control credit while it keeps reading makes the emitter park on the stream window, and is in the same group; `CommunityHttp2TlsStreamExchangeTckTest` binds it over TLS with ALPN `h2`, where an 8 KiB send buffer lets the socket fill as well as the window and the backpressure probe fails unless a TLS write stalled, and `CommunityHttp1TlsSlowReaderTest` sends a 4 MiB HTTP/1.1 body over TLS to a client that reads nothing until the transport's TLS write stalls. Run the group with `mvn test -DincludedGroups=stream-loopback -DexcludedGroups=` (or `-Dtest=CommunityHttpStreamExchangeTckTest`). Making the loopback robust under scarce carriers so it can gate CI is a tracked follow-up, and the real-boot measurement above does not settle it: the loopback cases hold streams open and assert disconnect, backpressure-park and JFR timing within bounded windows, none of which the real-boot test does.

HTTP exceptions in SPI:

- `eu.exeris.kernel.spi.exceptions.http.HttpException`

Wall invariant:

- SPI HTTP remains transport-agnostic and does not expose `io_uring`, QUIC internals,
  NIO channel details, or codec implementation classes.

---

## Core Scope (exeris-kernel-core)

HTTP codec package: `eu.exeris.kernel.core.http`

Implemented components:

- **HPACK / Huffman:** `hpack.*`, `hpack.huffman.*`. A dynamic-table entry and a decoded field section are sized from the octets on the wire (RFC 7541 §4.1, RFC 9113 §6.5.2), never from a re-encoding of the decoded String. Names and values are decoded one char per octet (ISO-8859-1), as the HTTP/1.1 parser does, so an obs-text octet reaches a handler unchanged and counts one.
- **HTTP/2 framing:** `http2.*` — consumed by the Community **server** engine only. The Community
  **client** engine (`CommunityHttpClientEngine`) is HTTP/1.x-only by its own class doc and never
  imports this package: every outbound request the kernel sends goes out as HTTP/1.1, regardless
  of what the server side of the same process can accept.
- **HTTP/1.1 codec:** `http1.*`
- **Routing:** `routing/` — `HttpRouter` — transport-agnostic `HttpHandler` implementation with exact, path-template (`{name}` placeholder), and prefix routing plus HEAD→GET fallback (RFC 9110 §9.3.2). Resolution precedence is exact → template → prefix; a template hit captures each placeholder and exposes it to the handler via `HttpExchange.pathParams()` (the router wraps the exchange in a `PathParamHttpExchange` decorator — Core never depends on a concrete transport-side exchange). `HttpRouterRegisteredEvent` (JFR) records exact/template/prefix route counts.
  The **streaming table follows the same rules** — exact before template, same `{name}` syntax, captured values reaching the handler through `HttpStreamExchange.pathParams()` via a `PathParamStreamExchange` decorator. It did not always: until v0.11 the streaming table was an exact-match map while the tooling generator emitted templated stream paths, so a per-action stream route registered successfully and then never matched a concrete request. A registration that cannot match is now unrepresentable — a malformed brace throws at `Builder.streamRoute`, and a well-formed one compiles to a template. Both tables share one compiled `PathTemplate`, so they cannot drift into disagreeing about what `/x/{id}` means.
  **A driver resolves stream routes through the bound handler** ([ADR-043](../adr/ADR-043-kernel-http-streaming-spi.md) Amendment A1). Once per request, before route authorization and before `handle`, the Community driver asks the handler bound to `HTTP_SERVER_HANDLER` for a stream route through `StreamRouteResolver`, an SPI contract in `eu.exeris.kernel.spi.http` (`stable`, pinned by `AbstractStreamRouteResolverTck`) whose answer is the SPI record `StreamMatch`; `HttpRouter` is one implementation of it, and a handler that does not — a lambda over a router, for example — is served respond-once only, so its stream routes never match. A handler that wraps a router implements `StreamRouteResolver` by delegating. When a binding of its own must reach the stream handler, it wraps the handler it gets back, derives any per-request value inside that wrapper and forwards the captured parameters unchanged; the driver runs the returned handler inside the bindings it establishes for the stream, so the kernel's scope is outermost, then the wrapper's, then the route's. A binding around a stream is held for the stream's whole life, so a wrapper binds immutable or stateless values (a tenant, a storage context) and nothing pooled or lazily acquired (a persistence session). The thread a stream handler runs on carries exactly these bindings: the transport's per-stream `TransportScopes` slots (`STREAM_PRIORITY`, `STREAM_ID`, `ENGINE_NAME`, `DRAIN_COORDINATOR`, `STREAM_WORK`), which `PaqsScheduler` binds around every transport stream it runs; `KernelProviders.MEMORY_ALLOCATOR`; `HttpKernelProviders.HTTP_REQUEST_BODY_DECODER_REGISTRY`, when the provider exposes one; `KernelProviders.PRINCIPAL_CONTEXT` and `STORAGE_CONTEXT`, when the route's requirement ran the security interceptor; and whatever the wrapper added. No other slot bound at boot reaches it — not `EVENT_ENGINE`, not `PERSISTENCE_ENGINE` — so a stream handler receives those through its constructor.
  **Stream routes over HTTP/2.** A request that reaches HTTP/2 by TLS with ALPN `h2`, by a prior-knowledge preface, or by an `h2c` upgrade, after which the session reads the client connection preface and answers the upgrade request on stream 1, resolves a stream route the way an HTTP/1.1 request does, through `StreamRouteResolver`, but the work is split between two threads. The frame loop resolves the route on its own thread, before authorization and outside any handler binding, registers the response stream with the connection's writer and forks it into the connection's `StructuredScope`. The fork opens the stream, authorizes it and runs the handler for the stream's whole life, through the same dispatch HTTP/1.1 uses, so a route's `PRINCIPAL_CONTEXT` and `STORAGE_CONTEXT` are bound on the stream's own thread and a denial is framed on that stream as a response with `END_STREAM`. The scope carries the `TransportScopes` slots bound on the thread that first forked, and the dispatch binds the memory allocator and the request-body decoder registry as it does on HTTP/1.1. The head is a `HEADERS` frame with `:status 200`, `content-type: text/event-stream; charset=utf-8` and `cache-control: no-cache`, and no `content-length`; an event is one `DATA` frame, or several of at most 16 KiB when it is larger than the credit; a graceful close is an empty `DATA` frame with `END_STREAM`, which leaves the connection open; an authorization that expires while the stream is open resets it with `RST_STREAM(CANCEL)`, and a stream ended by a transport failure, an interrupted wait or a peer reset writes nothing more, because its connection or its stream is already closed; a handler that throws resets only its stream with `INTERNAL_ERROR`; a stream open that admission sheds is `RST_STREAM(REFUSED_STREAM)`. `emit` parks, and never queues on the heap, while the smaller of the stream's and the connection's window is zero, and while the stream's bytes handed to the transport and not yet released reach `exeris.http.stream.creditWindowBytes` (64 KiB by default), which bounds the off-heap memory a peer that grants a large window and never reads can hold. A peer `RST_STREAM` makes that stream's next `emit` throw `EX-HTTP-4011` and leaves its siblings and the connection alone. A response stream holds its `SETTINGS_MAX_CONCURRENT_STREAMS` slot until its handler returns, not until `END_STREAM` or a reset, so open-and-reset in a loop cannot pile up live handler threads past the cap. A peer `GOAWAY`, the end of the connection or a protocol error ends every open stream: the writer marks them closed and wakes them, and the scope interrupts and joins the handlers before the transport closes. The server's SETTINGS carry `SETTINGS_MAX_HEADER_LIST_SIZE` only; the cap of 100 concurrent streams is enforced and answered with `REFUSED_STREAM`, not advertised. The four stream JFR events carry `protocolStreamId`, the HTTP/2 stream id and `0` on HTTP/1.1, next to the connection's transport stream id in `streamId`, and `StreamBackpressurePark` carries `windowBytes`, the smaller window at the park and `-1` on HTTP/1.1. `http.maxVersion=HTTP_1_1` still keeps a connection off HTTP/2: it disables the `h2c` and prior-knowledge paths and a TLS listener then offers `http/1.1` alone.

Current placement reality:

- Wire codec code currently lives in Core.
- Community transport implementations are expected to consume these primitives
  via Core in this repository state.

JFR Events (Core):

- `HttpAggregateBufferHeldEvent` (`eu.exeris.kernel.core.http.AggregateBufferHeld`) — emitted when aggregate buffer is held open
- `HttpAggregateBufferForcedReleaseEvent` (`eu.exeris.kernel.core.http.AggregateBufferForcedRelease`) — emitted when aggregate buffer is force-released

---

## Header field charset (since 1.0)

One rule for HTTP/1.1 and HTTP/2, in both directions: a header field is one char per octet (ISO-8859-1).

- **Received.** Both server parsers and the client response decoder materialise one char per octet, so `value.getBytes(ISO_8859_1)` returns the octets on the wire.
- **Sent.** `HttpFieldOctets` (Core) is what `Http1ResponseEncoder` (server responses, the client request, the HTTP/1.1 stream head) and `HpackEncoder` (HTTP/2) write under. A name holds printable ASCII. A value holds `HTAB`, `U+0020`–`U+007E` and `U+0080`–`U+00FF`; CR, LF, NUL, other control characters and chars above `U+00FF` are refused with `IllegalArgumentException`.
- **Where a response refusal surfaces.** `HttpExchange.respond` throws before anything is sent, releases the body and leaves the exchange unanswered. A handler that lets the exception escape is answered `500`. The HTTP/2 writer checks a whole field section before the first field reaches the HPACK encoder, so a refused block adds nothing to the dynamic table.
- **Where a request refusal surfaces.** `HttpClientEngine.send` throws the `IllegalArgumentException` itself. The Community client checks the request's fields, and the authority when it becomes `Host`, before it takes a connection from the pool or opens one; the body stays the caller's, as on every `send` path.
- **Outside the rule.** The request line of the client encoder, the HTTP/1.1 reason phrase of a response and the WebSocket handshake response are written by their own code; the WebSocket one encodes as US-ASCII and does not check `Sec-WebSocket-Protocol`.

## TCK Scope (exeris-kernel-tck)

HTTP abstract TCK suites present:

- `AbstractHttpProviderTck`
- `AbstractHttpServerEngineTck`
- `AbstractHttpClientEngineTck`
- `AbstractHttpHandlerTck`
- `AbstractHttpExchangeTck`
- `AbstractHttpProviderLoopbackTck` — verifies real transport round-trip and that the server closes a connection it answered with `Connection: close`; bound at Community tier (`CommunityHttpProviderLoopbackTckTest`)
- `AbstractHttpHeaderCharsetTck` (since 1.0) — the header field charset on the wire, over HTTP/1.1 and cleartext HTTP/2 against raw sockets: an obs-text request value reaches the handler one char per octet, an echo puts the same octets back, an unwritable name or value is refused with the refused body released once and the exchange still answerable (and, on HTTP/2, the HPACK state still usable), an `HTAB` inside a value passes, and a client engine sends and reads such a value the same way and leaves a refused request's body to its caller. Bound at Community tier (`CommunityHttpHeaderCharsetTckTest`).
- `AbstractHttp2HeaderLimitTck` (since 0.13.0, [ADR-071](../adr/ADR-071-operational-limit-configuration-path.md)) — the three HTTP/2 header keys of `HttpConfig`, judged on the wire over cleartext HTTP/2 with prior knowledge: a header block (`maxHeaderBlockSize`, compressed, HEADERS plus CONTINUATION), a decoded field section (`maxHeaderListSize`, sized per RFC 9113 §6.5.2) and a single decoded name or value (`maxStringLiteralSize`) equal to its limit is served, and one octet over is refused without reaching the handler — by `431` on the stream, `RST_STREAM`, or `GOAWAY` naming the stream unprocessed (`400` is not a refusal of a field section that is too large); `maxHeaderListSize` is the value advertised as `SETTINGS_MAX_HEADER_LIST_SIZE`. A refusal that keeps the connection open must also keep the HPACK dynamic table in step with the client (RFC 9113 §4.3): the suite sends an over-limit block whose later fields use literal-with-incremental-indexing, then a request that references those entries by dynamic index, and requires it to be served with exactly the fields the client sent. Bound at Community tier (`CommunityHttp2HeaderLimitTckTest`), where an oversized header block draws `GOAWAY(PROTOCOL_ERROR)`, an oversized field section or literal a `431` on the stream after the block has been read to its end (every insertion and table-size update applied, the fields discarded), and a block that fails to decode any other way `GOAWAY(COMPRESSION_ERROR)`. Obs-text octets in a value count one each, both against `maxHeaderListSize` and in the dynamic table, where a request referencing an entry older than an obs-text insertion must be served.
- `AbstractHealthEndpointTck` (since 0.7.0) — pins the readiness/liveness endpoint contract for any `HttpHandler` binding that surfaces a `HealthProbe`. Bound at Community tier (`CommunityHealthEndpointTckTest`).
- `AbstractHttpClientTlsPeerVerificationTck` (since 0.12.0, [ADR-074](../adr/ADR-074-http-client-peer-addressing.md) Amendment A1) — the TLS clause of `HttpClientEngine#send`, a suite apart from `AbstractHttpClientEngineTck`; bound at Community tier (`CommunityHttpClientTlsPeerVerificationTckTest`), not by the Core fixture client, which speaks no TLS, nor by Enterprise. See *Client TLS* below.
- `AbstractHttpServerPeerAddressTck` (since 0.13.0, [ADR-009](../adr/ADR-009-http-codec-module.md)) — pins `HttpExchange.remoteAddress()` / `remotePort()` as the connecting socket's own address and port: plaintext HTTP/1.1, two live connections on different ports, a keep-alive connection, HTTP/1.1 and HTTP/2 over TLS (ALPN confirmed before the observation is judged), cleartext HTTP/2 with prior knowledge, and on Linux a client bound to `127.0.0.2`, so the address itself is discriminated. Its `startServer` must serve TLS, so a binding cannot skip the TLS cases. Bound at Community tier (`CommunityHttpServerPeerAddressTckTest`).
- `AbstractHttpResponseBodyEncoderTck` and `AbstractHttpResponseBodyEncoderRegistryTck` (since 0.13.0, [ADR-034](../adr/ADR-034-client-side-body-codec-spi.md)) — pin the server-side `HttpResponseBodyEncoder` and its registry: `supports` per payload type, a live non-empty body allocated through the context allocator and released back to it, a `null` payload answered rather than rejected, no close or retention of the returned buffer, every buffer released when an encode fails, the declared `content-type`; the registry resolves an encoder that supports the type, answers `null` rather than a fallback for a type nothing supports, and `empty()` resolves nothing. Bound at Community tier (`CommunityJsonResponseBodyEncoderTckTest`, `CommunityResponseBodyEncoderRegistryTckTest`). The Community encoder supports every non-null payload type, so the two unsupported-type obligations (`supports` answers `false`, the registry answers `null`) are defined but not exercised by any binding: their cases run only for a binding that declares an unsupported type (TCK debt, [#743](https://github.com/exeris-systems/exeris-kernel/issues/743)).
- `AbstractHttpStreamExchangeTck` (since 0.10.0, [ADR-043](../adr/ADR-043-kernel-http-streaming-spi.md)) — pins the SSE streaming contract: open / emit-N / graceful close / disconnect-via-`StreamClosedException`, backpressure park-and-resume on window credit, an event larger than the credit window being admitted once nothing is outstanding, no respond-once regression, and (v0.11) `pathParams()` being non-null and immutable — the map is routing state, so a handler able to write to it could change what a later request resolves to. Community binding required; Enterprise native overlay declared as a cross-repo obligation.

Further suites cover the other contracts of the package: `AbstractHttpRequestBodyEncoderTck`,
`AbstractHttpResponseBodyDecoderTck` and `AbstractHttpRequestBodyDecoderTck` (the ADR-034 / ADR-036 codec
quadrant, with the server-side encoder above), `AbstractHttpClientRequestEnricherTck` (ADR-032),
`AbstractHttpRoutePolicyTck` (ADR-061 / ADR-077), `AbstractHttpRetryPolicyTck` (ADR-045),
`AbstractStreamRouteResolverTck` (ADR-043 Amendment A1) and `AbstractWorkloadAdmissionTck` (ADR-089).

These verify SPI-level HTTP contract behavior and ServiceLoader/provider semantics.

---

## Current Validation Topology (Factual)

At this repository stage, HTTP contract validation is wired as:

- `exeris-kernel-tck`: abstract HTTP contract suites (`AbstractHttp*Tck`)
- `exeris-kernel-core` (test scope): concrete bindings extending those suites
- `exeris-kernel-core` (test scope): minimal fixture provider/engines/exchange used only to satisfy SPI lifecycle contracts

```mermaid
graph TD
  SPI[exeris-kernel-spi\n eu.exeris.kernel.spi.http.*]
  TCK[exeris-kernel-tck\n AbstractHttpProviderTck\n AbstractHttpServerEngineTck\n AbstractHttpClientEngineTck\n AbstractHttpHandlerTck\n AbstractHttpExchangeTck\n AbstractHttpProviderLoopbackTck]
  CORETEST[exeris-kernel-core tests\n CoreHttpProviderTckTest\n CoreHttpServerEngineTckTest\n CoreHttpClientEngineTckTest\n CoreHttpHandlerTckTest\n CoreHttpExchangeTckTest]
  FIXTURE[CoreHttpProviderFixture\n test-only SPI fixture]
  COMMUNITY[exeris-kernel-community\n CommunityHttpProviderTckTest\n CommunityHttpServerEngineTckTest\n CommunityHttpClientEngineTckTest\n CommunityHttpHandlerTckTest\n CommunityHttpExchangeTckTest\n CommunityHttpProviderLoopbackTckTest\n CommunityHttpTransportIntegrationTest\n HttpDispatcherBackpressureTckTest\n CommunityHttpRequestProcessorTest\n CommunityHttpSecurityAdmissionIntegrationTest]

  SPI --> TCK
  TCK --> CORETEST
  CORETEST --> FIXTURE
  TCK --> COMMUNITY
```

What this currently guarantees:

- SPI contract semantics are executable and verified in CI.
- ServiceLoader selection semantics are verified for HTTP provider contract.
- Production wire engine behavior (socket bind/accept loop, real client transport) — covered by Community integration tests.
- End-to-end runtime transport semantics — covered by Community tier (`CommunityHttpTransportIntegrationTest`).

---

## Core HTTP vs Engine Responsibility

Current `exeris-kernel-core` HTTP package holds codec/wire primitives and the transport-agnostic
layers above them:

- `http1.*`
- `http2.*`
- `hpack.*`
- `hpack.huffman.*`
- `routing.*` (`HttpRouter`)
- `sse.*` (`HttpStreamEngine`, `SseEventEncoder`, `StreamEgress`, `StreamAdmissionController`)
- `client.*` (`KernelWebClient`)
- `jfr.*`

**Community tier is implemented.** The Community HTTP source tree remains a single flat package,
`eu.exeris.kernel.community.http`; a `shared/` / `client/` / `server/` / `h2/` subpackage split was
proposed as an optional follow-up in the v0.8 Sprint 3 ADR-026 amendment (2026-05-17) but has not been
executed. The production classes include:
- `CommunityHttpProvider`, `CommunityHttpServerEngine`, `CommunityHttpClientEngine`
- `CommunityHttpClientConnectionPool`, `CommunityHttpClientPoolEvent` (JFR)
- `CommunityHttpRequestProcessor`, `CommunityHttpTransportFactory`
- `CommunityHttpExchange`, `Http2DecodedRequest`, `Http2RequestStreamState`, `Http2SessionContext`, `CommunityHttp2SessionProcessor`
- `InMemoryHttp2Exchange`, `JsonBodyEncoder`
- `CommunityHttpLifecycleEvent` (JFR)

The typed HTTP client facade is `KernelWebClient` (with nested `WebClientException`), which lives in
`exeris-kernel-core`'s `eu.exeris.kernel.core.http.client` package as a tier-neutral class, not a
Community class — typed HTTP verbs + Jackson 3 JSON binding on top of `HttpClientEngine`; the SPI
surface consumed by `exeris-tooling`'s `KernelClientGenerator` for typed per-entity clients.

**Request-body ownership:** the caller of `HttpClientEngine#send` keeps ownership of the request
body and releases it after `send` returns or throws; the engine reads it during `send` and neither
closes nor retains it. `KernelWebClient`, as that caller, releases each attempt's encoded body before
any retry wait (ADR-034 Amendment A1).

### Client transport address (since 0.13.0)

`HttpExchange.remoteAddress()` and `HttpExchange.remotePort()` report the peer of the connection that
carries the exchange: the IP address literal and port of the socket the request arrived on. Behind a
proxy or load balancer that peer is the proxy. The kernel interprets no `Forwarded`,
`X-Forwarded-For` or `X-Real-IP` header; whether to trust one, and which hop to read it from, is
deployment policy. Every HTTP/2 stream on one connection reports the same peer. An exchange that no
network transport backs returns `null` and `-1`, and a per-client limiter must treat `null` as its
own case rather than as a shared key. The values are read from the connection on each call, so the
exchange holds no copy of them. `HttpStreamExchange` carries the same pair under the same contract.

### Client peer addressing (since v0.12.0, [ADR-074](../adr/ADR-074-http-client-peer-addressing.md))

An outbound request names the peer it is sent to. `CommunityHttpClientEngine` resolves the
destination of each send in this order:

1. the request's own authority — `HttpRequest.withAuthority(String)`, or
   `KernelWebClient.withAuthority(String)` for every request a derived client builds;
2. otherwise the engine's configured default, `HttpConfig.defaultAuthority()`, read from
   `http.client.defaultAuthority`;
3. otherwise the send is refused with `IllegalStateException` naming that key.

An authority is `host:port`. The port is required, because `HttpRequest` carries no scheme and so
gives no basis for choosing 80 or 443, and an IPv6 address is bracketed (`[::1]:8443`). The key's
value is checked when `HttpConfig` is built, where a missing port, an unbracketed IPv6 address, or a
scheme or path fails at startup (a blank value reads as unset); that the port is a number from 1 to
65535 is checked at send, and so are the port and bracket rules for an authority set on a request. `http.bindHost`
and `http.port` are the server's listen address and play no part in choosing the destination: a
`CLIENT` or `DUAL` kernel with no default authority boots cleanly and refuses its first unaddressed
send. Unless the request carries its own `Host` header, the one the client writes is the effective
authority, not the connection's remote address.

### Server connection lifetime (HTTP/1.1)

The Community server closes a connection after the response is written when the request does not ask
for keep-alive, when a graceful drain has started, or when the response's `Connection` header lists
`close` (comma-separated, any letter case; RFC 9112 §9.6). No further request is read or dispatched
from a closing connection, a pipelined one already buffered included. A streaming response is
close-delimited, so its connection ends with the stream.

A graceful stop waits for requests in flight, and a request is in flight from when its head has
arrived. It does not wait for a connection that has sent nothing, or part of a request line or header
block, over cleartext or TLS. Such a connection closes at once where the server has written nothing to
it. A kept-alive connection that has had a response closes through the lingering close: as soon as the
peer closes too, otherwise after up to 1 s, or up to 10 s where the send buffer cannot be read.

A request whose head has arrived and whose body is still coming is waited for, and answered with
`Connection: close` if the body arrives before the idle timeout or the drain deadline ends the
connection. A request that arrives while the stop begins may be closed without a response. An `h2c`
upgrade is in flight from its HTTP/1.1 head: after the `101` it holds the stop until the peer has sent
its preface and `SETTINGS`, or the idle timeout ends the connection. See
[transport: graceful-shutdown phase order](transport.md#graceful-shutdown-phase-order-since-011).

### Handler failures

A `RuntimeException` that leaves an `HttpHandler` is answered with a `500` with no body, unless the
handler had already responded. One that leaves an `HttpStreamHandler` comes after the response head,
so no status follows it: the HTTP/1.1 connection is closed, and the HTTP/2 stream is reset with
`INTERNAL_ERROR`. In every case the Community server logs it at `WARNING` with its stack trace and
the route (method and path, without the query string, control characters replaced by `?`) and commits
`eu.exeris.kernel.http.HandlerFailure`. No request header value is recorded.

A client disconnect is not a handler failure. From a request handler, a closed-stream signal raised
after the response was given is recorded as the event and not logged. From a stream handler, a
closed-stream signal raised once the stream has ended, thrown as it is or as the cause of the
handler's own exception, is neither logged nor recorded. The stream learns of a disconnect from an
`emit`, so an exception thrown before that is reported as a failure.

### Client connection pooling and keep-alive (since v0.12.0)

Outbound HTTP/1.1 requests managed by `CommunityHttpClientEngine` support persistent TCP connection reuse via `CommunityHttpClientConnectionPool`:

- **LIFO Reuse Queue:** Reuses connections per authority using a synchronized LIFO queue (`ArrayDeque` wrapped in a `DequeHolder` with atomic retirement protection). LIFO ordering keeps the warmest connections active, avoiding keep-alive expiration races on the remote peer; the internal deque is pre-sized to `maxIdlePerPeer` to prevent array resizing, with zero heap allocations during `poll` and single-allocation `PooledConnection` tracking during `release`.
- **Bounds & Eviction:** Global pool capacity is bounded by `HttpConfig.maxConnections()`, and per-authority idle capacity is `maxConnections()` clamped to `[1, 64]`. Empty authority holders are pruned atomically upon draining to eliminate memory leaks. Idle connections exceeding `HttpConfig.idleTimeoutMillis()` (default 30s; `0` disables idle timeout) are evicted on acquire. When the pool reaches global capacity upon release, capacity eviction first scans for expired connections, then reclaims the oldest idle connection from another authority (FIFO tail of that authority's deque) to transfer its capacity slot to the offered connection before falling back to closing it.
- **Carrier Disconnect & Zombie Prevention:** Sockets closed remotely (e.g. peer `FIN`) are marked as closed by the transport layer (`NativeTcpStream` calls `markClosedByCarrier()` on its `NativeTcpConnection`), ensuring zombie sockets are not leased from the pool.
- **Keep-Alive Qualification (RFC 9110 / RFC 9112):** Connections are returned to the pool only when:
  1. The underlying connection is still open, the stream has zero pending unconsumed bytes (`!stream.hasPendingData()`), and the decoder validates that no unconsumed trailing bytes remain in the response buffer when framed via `Content-Length` or bodyless (failing closed to prevent stream desynchronization per RFC 9112 §6.3 / §9.3).
  2. The protocol is HTTP/1.1 (or HTTP/1.0 with explicit `Connection: keep-alive`).
  3. The response is properly framed — either explicitly via `Content-Length` or inherently bodyless (e.g., `HEAD` requests, `204 No Content`, or `304 Not Modified`). Responses with `1xx` informational status codes (including `101 Switching Protocols`), requests/responses with `Connection: upgrade` or `Upgrade`, and requests/responses with `Transfer-Encoding` are strictly excluded from connection reuse.
  4. Neither request nor response carries `Connection: close` (including comma-separated token lists).
- **No Implicit Transport Retries (ADR-045 / ADR-026):** `CommunityHttpClientEngine` performs zero silent or transport-level retries on failed pooled connections. If a pooled connection is closed or fails during an exchange, the connection is closed and the exception is propagated immediately to caller. Application-level or policy-driven retries remain strictly the responsibility of `KernelWebClient` and `HttpRetryPolicy`.
- **JFR Telemetry:** `CommunityHttpClientPoolEvent` (`eu.exeris.kernel.community.http.HttpClientPool`) records pool lifecycle events: `ACQUIRE_HIT`, `ACQUIRE_MISS`, `RELEASE`, `EVICT_IDLE`, and `EVICT_CAPACITY` with authority and active pool size.

### Client TLS (since v0.12.0 — [ADR-074](../adr/ADR-074-http-client-peer-addressing.md) §4, Amendment A1)

A request carries no scheme, so whether `CommunityHttpClientEngine` speaks TLS is decided by its
transport, once, when the engine is built (a booted kernel builds it when the `http` subsystem
starts): TLS when `exeris.transport.tls` is not `false` and a crypto provider is bound there,
plaintext otherwise
([transport.md](transport.md#client-tls) lists the postures and the event that records them). The
client engine's transport is always a `CLIENT` transport, with no listener and no certificate, whatever
`HttpMode` says; in `DUAL` the server engine's transport is the one that listens.

**Stating the requirement (since v1.0).** `HttpProvider.createClientEngine(HttpConfig,
HttpClientTls)` states what one engine must do, so a client for a plain-HTTP peer and a client for a
TLS peer live side by side in one kernel:

| `HttpClientTls` | Community engine |
| :-- | :-- |
| `UNSTATED` | the decision above, as `createClientEngine(HttpConfig)` |
| `PLAINTEXT` | plaintext, whatever crypto provider is bound |
| `VERIFIED` | TLS that verifies the server, or no engine: under `exeris.transport.tls=false`, with no crypto provider bound or with a provider that cannot verify, the factory throws `HttpException` (`EX-HTTP-4007`, caused by `TransportException` `EX-NET-4004` naming why) |

The SPI method's default refuses `PLAINTEXT` and `VERIFIED` with `EX-HTTP-4007`, so a provider that
does not implement it never ignores a stated requirement. The requirement is not a `HttpConfig`
component because a provider that predates a component reads the record without it. The engine a
booted kernel binds states nothing. `AbstractHttpClientTlsRequirementTck` judges a provider that
honours the requirement, bound by `CommunityHttpClientTlsRequirementTckTest`.

Over TLS the engine verifies the server before any request byte is sent: the certificate chain
against its trust (`crypto.tls.client.trustFile`, else OpenSSL's default), and the certificate's
subject alternative names against the host of the effective authority — `HttpRequest#authority()`,
else `HttpClientEngine#defaultAuthority()`. A DNS host is matched against DNS entries, never against
the subject common name, and is sent as the server name indication; an IP literal is matched against
IP entries and sends none. A server that fails is refused with `TlsHandshakeException`
(`EX-NET-2001`, detail `peer certificate verification failed`, `rawArgs[0]` the `X509_V_*` code), which
`send` throws unwrapped. An authority host that is neither a DNS name nor an IP literal is refused
earlier, at connect and before any socket opens: `send` throws `HttpException` (`EX-HTTP-4009`),
caused by `TransportException` (`EX-NET-4001`), caused by `TlsHandshakeException` (detail
`authority host is neither a DNS name nor an IP literal`). `HttpClientEngine#send` states this
obligation in its `@implSpec`; the Community engine meets it, the Enterprise engine is outside it.

`AbstractHttpClientTlsPeerVerificationTck` is the executable form of that `@implSpec`, a suite apart
from `AbstractHttpClientEngineTck` so that a provider binds it once its client verifies. It runs the
client against the JDK's own TLS server and a ClientHello probe: trust and its absence (a configured
anchor, and the default trust refusing a private authority), a DNS host against DNS entries only and
never the common name, an IP literal against IP entries only (a DNS entry spelling the address does
not match), the request's authority over the engine's default, the server name for a DNS host and
none for an IP literal, and no request read by a server the client refused.
`CommunityHttpClientTlsPeerVerificationTckTest` binds it and also asserts the `X509_V_*` code of each
refusal.

`CommunityHttpRetryPolicy` classifies any transport failure of an idempotent request as retryable,
and a verification failure is one: a `KernelWebClient` built with that policy retries it, so the
outcome is still the refusal, but it arrives after the policy's backoff and each attempt runs another
handshake. A `KernelWebClient` built without a policy (`HttpRetryPolicy.none()`) reports the first
refusal.

### JSON mapper customization (since v0.10.1 — [ADR-052](../adr/ADR-052-community-json-mapper-customization-seam.md))

The Community JSON codecs (`JsonBodyEncoder` + the three ADR-034/036 body codecs) each accept an
injected `tools.jackson` `ObjectMapper`. Since v0.10.1 `CommunityHttpProvider` sources that mapper
**per codec quadrant** through the customization seam in `eu.exeris.kernel.community.json`
(`CommunityJsonMappers.forScope(JsonMapperScope)`), instead of a single hardcoded `new ObjectMapper()`.
Applications register a `ServiceLoader`-discovered `JsonMapperCustomizer` to tune the mapper — e.g. add
the Blackbird module so response-body property access compiles to monomorphic `invokedynamic` call-sites
instead of the shared megamorphic `MethodHandle` accessor on the `respond()` hot path. With **no**
customizer registered every mapper is the kernel default (§"JSON values are not converted"); Jackson stays a Community
driver detail (The Wall — the seam and `ObjectMapper` never enter SPI). Scopes: `HTTP_RESPONSE_ENCODE`,
`HTTP_REQUEST_ENCODE`, `HTTP_RESPONSE_DECODE`, `HTTP_REQUEST_DECODE` (events uses `EVENTS`). There is no
web-client scope — `KernelWebClient` is app-constructed with its own registries (ADR-034), so a
per-instance client mapper is already an application capability.

Since 1.0 that default is the Jackson default for writing only: reading refuses a value of the wrong JSON
type, as the next section states.

### JSON values are not converted (since 1.0 — [ADR-052](../adr/ADR-052-community-json-mapper-customization-seam.md) amendment A1)

Every Community codec mapper, the four HTTP quadrants and `EVENTS`, refuses a value it would change or
guess:

| In the document | Into |
|:--|:--|
| a fraction, `12.7` or `1.0` or `1e3` | an integer type |
| an integer outside the type's range, `200` included | `byte`, also in a `byte[]` or as a map key |
| a number that overflows to infinity, `1e400` | `double`, `float`, `Object`, `Number`, `JsonNode` |
| an integer the type cannot hold exactly, `16777217` into `float` | `double`, `float` |
| a number or boolean | `String`, `char`, `StringBuilder` or a string-backed type such as `URI` |
| a boolean | a number; and a number into a boolean |
| a quoted number or boolean, `"12"`, `"true"` | a number or a boolean |
| a number, quoted or not, or a boolean | an enum, one with a `@JsonCreator` taking a `String` included |
| an empty or blank string | anything but a string |
| a number, a boolean, an array or a string of digits | a `java.time` type, `Date`, `Calendar`, the `java.sql` date types, `XMLGregorianCalendar` |
| a string of digits as a map key | a date type or `Month` |
| a date-time, or a value ending in `Z` | `LocalDate`, `LocalTime`; and a zoned date-time into `LocalDateTime` |
| a name that appears twice in one object | anything |

**Rounding stays.** A decimal is read into `double` or `float` at the nearest value the type holds, as in
Java, and an `Object` or `Number` target gets a `Double` for it: digits beyond the type's precision are
dropped without a refusal. Bind `BigDecimal` to keep them. An integer into `Object` or `Number` is exact.

**Offsets are normalised.** An `OffsetDateTime` or `ZonedDateTime` is read at UTC: the instant is kept, the
written offset and zone are not.

It still reads an integer into a wider or decimal type, ISO-8601 strings, UUIDs and enum names into their
types, and what the encoder writes that looks like a conversion: an integer for `Year` and for `Month`;
the empty string for `URI`, `Locale` and `Pattern`; and, for a floating-point value, the strings `"NaN"`,
`"Infinity"`, `"-Infinity"` and Jackson's other spellings of them, `"+Infinity"`, `"INF"`, `"+INF"` and
`"-INF"`. Unknown properties are handled as Jackson handles them.

A property's own `@JsonFormat` keeps what it declares: a numeric shape reads numbers (an enum's ordinal,
`1` and `0` for a boolean, an epoch value for a date), the array shape reads arrays, and a pattern says what
a string means. A `STRING` shape does not let numbers in. A deserializer or key deserializer the
application registers is left alone.

A refused request body is a `RequestBodyDecodeException` (`EX-HTTP-4013`, `FaultOrigin.CALLER`), which the
handler answers with `400`; one that lets it out is answered with `500`, because the kernel server does not
map it. A refused response body is the decoder's `IllegalStateException`, which `KernelWebClient` reports as
a `WebClientException`. The cause of either, and of a refused event payload, names the failure, its line and
column and the path of record components, never a value or a map key of the document; a step that is a map
key, a property of a class or a renamed property is written `?`. A `JsonMapperCustomizer` runs after these defaults and can relax them,
for the scopes it applies to ([MIGRATION](../../MIGRATION.md)). `AbstractJsonRequestBodyStrictBindingTck`
and `AbstractJsonResponseBodyStrictBindingTck` hold a JSON binding to this.

### JSON response-body zero-copy encoding (since v0.10.2)

`JsonBodyEncoder.encode` streams Jackson's output **directly into the loaned off-heap response
segment** via `SegmentSink` — an `OutputStream` over a `LoanedBuffer` that grows to a larger buffer on
overflow — instead of serializing to a heap `byte[]` and `MemorySegment.copy`-ing it in. This removes a
per-response heap allocation and a full extra pass over the payload; output is byte-identical and no SPI
surface changes (an internal Community reimplementation, The Wall holds). The `java.io.OutputStream` is
the Jackson `writeValue(OutputStream, …)` seam only: no heap buffering happens — each write lands
straight in the off-heap segment — so this is the zero-copy path *by construction* (the bridge, not a
buffer), not the `java.io`-on-hot-path case the guardrails warn about. Ownership is single-live-buffer:
the sink transfers the buffer to the returned `HttpEncodedBody` on success and releases it on every
failure path. The mirror-image `CommunityJsonRequestBodyEncoder` (client request bodies) streams
through the same `SegmentSink` with identical ownership semantics.

### Route authorization (since 0.11, ADR-061)

`HttpKernelProviders.HTTP_ROUTE_POLICY` carries an application-supplied `HttpRoutePolicy`, read
defensively via `httpRoutePolicy()`. The slot follows the ADR-036 `HTTP_REQUEST_BODY_DECODER_REGISTRY`
shape: optional, application-bound, empty meaning "none supplied".

`CommunityHttpRequestProcessor` captures it at construction rather than reading it per request — the
same reason the decoder registry is captured there. The admission path runs on reactor threads that
are not structured forks of the boot scope, so a request-time read would see an unbound slot.

**Operational trap when adopting a policy.** Before 0.11 the driver's own `/health`, `/health/live`,
`/health/ready` and `/db/ping` routes were unconditionally reachable — they did not start with
`/secure`, so the admission test was always false for them. They are now ordinary routes: a policy
with a fail-closed unmatched default denies them, and an orchestrator's liveness and readiness probes
start failing against a perfectly healthy process. This bites the deployment that binds a policy but
**no** `HTTP_SERVER_HANDLER`, since that is exactly when the driver installs its built-in health
handler (`CommunityHttpSubsystem` falls back to `CommunityHttpHealthRoutes` only when the application
supplied no handler). Declare those paths `permitAll()`. The kernel deliberately does not exempt them:
ADR-061 obligation 5 rules that a driver-local notion of "public" would be a competing answer to a
question the policy now owns.

The policy answers `RouteRequirement` (`permitAll` / `authenticated` / `requiringAnyScope` /
`requiringAllScopes`); `RouteAuthorizationEnforcer` in Core turns that plus the bound
`PrincipalContext` into admit / `401` / `403`. Roles are not expressible here — see
[`security.md`](security.md) for why the edge checks scopes and `@RequiresRole` stays at the method.

**A policy may decline a route, so two authors can share the URL space (since 0.12, ADR-061 A2).**
`requirementFor` is total, which is right for one policy and is exactly what stopped two from
coexisting: whichever was bound had to answer for every route, including those it knew nothing about,
and its only options were the fail-open/fail-closed pair the application had already chosen. Build-time
tooling hit this first — a generated policy can describe generated routes and nothing else.

`RouteRequirement.abstain()` says *"this policy does not describe this route"*, which is neither
`permitAll()` (that describes it as public) nor `null` (that is a defect).
`HttpRoutePolicy.firstDeclared(policies, whenNoneDeclares)` folds an ordered list and takes the first
non-abstaining answer. Three properties are load-bearing:

- **Totality moves to the fold.** A composed policy is total over its own routes; the composition is
  what is total. A policy bound directly to the slot is still total alone, because nothing folds for
  it — an abstention reaching the enforcer is a defect and denies, exactly as `null` does.
- **`whenNoneDeclares` has no default.** It is the unmatched stance, and giving it a default would
  re-create the problem abstention solves: a second author answering a question the application had
  already answered. Passing an abstention there is refused at composition time.
- **Order is the declaration.** With two policies claiming one route the earlier wins and the later
  never runs, so composing a generated policy *after* a hand-written one is how an application keeps
  the last word on a route it wrote.

Abstention covers the whole carrier, execution facet included — `abstain().longRunning()` throws
rather than returning a non-declaration marked long-running. Two policies cannot each contribute half
a route's answer; splitting the facets would be a different decision and ADR-061 A2 does not take it.

**A route also declares how it executes (since 0.12, ADR-077).** `RouteRequirement` carries an
execution facet — `PROMPT` by default, `LONG_RUNNING` via `longRunning()`. It is about the route, not
about a connection: this SPI stays blind to what a driver holds, and the Community dispatcher is what
draws the consequence (a `LONG_RUNNING` route gets no request-scoped persistence session bound, so a
handler that blocks pins nothing pooled across the block). The facet changes no authorization
decision — `AbstractHttpRoutePolicyTck` asserts that a requirement and its `LONG_RUNNING` twin decide
identically on every shape and every principal. See [`persistence.md`](persistence.md) for the cost
side of the trade.

**A stream open passes the same gate as a request, through the same code.** Opening an SSE stream is
a request that happens to be answered by an engine rather than an exchange, so it is subject to the
route requirement identically: `CommunityHttpRequestDispatcher.dispatchStream` runs the same
`authorize` as `dispatch`, and only the response tail differs, because a stream writes its own head
and must not receive the respond-once tail. Until 0.11 it did not: the streaming branch returned
before `dispatch` was ever reached, so a bound policy and the `SecurityInterceptor` were both skipped
and an SSE handler ran with no `PrincipalContext` bound. The separate entry point exists to keep the
response handling apart, **not** the decision — one implementation, one place it can drift.

The binding covers the stream's whole life rather than its open alone: the stream dispatcher runs the
handler's emit loop on the calling thread, inside `SecurityInterceptor.intercept`'s scope. The denial
exchange is supplied lazily, so an admitted open — every open, in a healthy deployment — does not
allocate one.

---

### Duplex: WebSocket (since 0.12, [ADR-084](../adr/ADR-084-websocket-provider-spi.md)) — `preview`

**A separate package, not an extension of this one.** `eu.exeris.kernel.spi.websocket` carries the
provider, engine, per-connection exchange and session, handshake decision, close codes and config.
Only the handshake is HTTP, and it reuses `HttpRequest` and `HttpStatus` rather than minting parallel
carriers — the handshake *is* an HTTP GET and its refusal *is* an HTTP response. The record's `body`
is meaningless there and is `null`.

**Why it exists at all.** SSE (ADR-043) is one-directional by construction, so a bidirectional
request/response protocol cannot ride it. That is the whole justification, and it is structural
rather than a preference: RFC-2026-06-18 deferred WebSocket precisely because "the dominant use case
is unidirectional server push", and recorded it as a later, separately-justified addition.

**The engine is embeddable.** `WebSocketProvider.createServerEngine(config)` → `setHandler` →
`start()`, deliberately the same lifecycle as `HttpServerEngine`, so a consumer obtains an endpoint
**without booting the kernel**. A tool that starts per editing session should not pay for a runtime
it does not use.

**Three contract properties worth knowing before writing a handler:**

| Property | What it means |
|---|---|
| Text-only on the surface | `send(String)` / `receive()`. Control and continuation frames are the codec's — a peer fragmenting a large message is speaking the protocol correctly and the handler sees one message. The *binary opcode* is declined and closes the connection. |
| `send` parks and serialises | Parks the virtual thread under backpressure, never queues on the heap (ADR-043 obligation 4). RFC 6455 forbids interleaving two messages' frames, so concurrent senders are ordered rather than rejected — and **a slow peer therefore blocks every sender on that connection**. |
| The directions end differently | `receive()` returns `null` at close, because that is the ordinary end of a loop; `send()` throws `WebSocketClosedException` (`EX-HTTP-4014`), because a handler that had something to say and could not has to see it. |

**The handshake refuses by default.** A WebSocket handshake is not subject to CORS, so a server that
ignores `Origin` can be opened by any page the user has visited, carrying their cookies — and a
browser cannot set request headers, which leaves `Origin`, cookies, `Sec-WebSocket-Protocol` and the
query as the only channels a consumer has. `WebSocketConfig.allowedOrigins` is a **hard pre-filter**
and the optional `WebSocketHandshakeHandler` can only **narrow** it; an empty allowlist accepts no
browser origin rather than any. Forgetting to write a callback therefore produces a refusal somebody
notices, not a hole nobody does.

A request carrying **no `Origin` at all is not a browser**, and the allowlist does not apply to it.
That is deliberate: the attack being defended against is CSWSH, which works because the victim's own
browser attaches ambient cookies, and a client that chooses its own headers has none to abuse.
Refusing header-less clients would break every non-browser consumer — an LSP over a plain socket
among them — while stopping an attacker who need only omit one header.

**The Community binding (since 0.12.0)** is `eu.exeris.kernel.community.websocket`:
`CommunityWebSocketProvider`, `CommunityWebSocketServerEngine`, `CommunityWebSocketUpgrade` (the
HTTP upgrade and the origin pre-filter), `CommunityWebSocketExchange` and a JFR lifecycle event. It
runs the Core RFC 6455 codec over the community TCP carrier, one virtual thread per connection, and
binds `AbstractWebSocketExchangeTck` over a real loopback socket.

**Both directions use `LoanedBuffer`, one per connection**, and the reason is mechanical rather than
stylistic. `TransportStream` documents its segments as off-heap; the community carrier hands them to
a POSIX `send()` downcall built without `Linker.Option.critical`, which **rejects a heap segment**,
and that rejection is absorbed by a `catch (Throwable)` that falls back to NIO. A heap buffer here
therefore does not fail — it throws and is caught on every frame, leaving the fast seam permanently
unused. One buffer for the connection's life, grown when a frame does not fit, rather than one
allocation per frame: a duplex connection sends many small messages over a long life.

**One thing it does not do, stated rather than left to be found: `keepAliveIntervalMillis` is not
honoured — no server-initiated pings are sent.** The function a keepalive usually serves here *is*
served, by a different mechanism: the carrier receives `idleTimeoutMillis` and the transport's idle
reaper reclaims a connection that has moved no bytes for that long, so a dead peer is detected and
released. What is missing is the other use — holding a NAT or proxy path open through a quiet period,
which only an outbound frame can do. A client that sends its own pings is answered: a `PING` is
always replied to with a `PONG` carrying the same payload (RFC 6455 §5.5.2). The knob stays on the
SPI because an enterprise engine with its own timer wheel can honour it; this is one of the gaps the
benchmark evidence gating promotion (ADR-084 §10) has to close.

**Session identity is per connection and does not survive a reconnect.** A consumer wanting
continuity builds it on the handshake — a returning client presents its own token. The kernel does
not own resumption because the cost concentrates in buffering the disconnect window, which is the
on-heap queue obligation 4 forbids, and without that buffer resumption restores identity rather than
the stream.

**`preview`, on stated criteria.** The TCK is not the promotion gate: a contract test proves a shape
is honoured, not that it survives, and for a long-lived duplex protocol that is where the two
diverge. `stable` is gated on benchmark evidence — concurrent connections, frame throughput,
backpressure under a slow reader, teardown of a dead peer.

### HTTP/2 stream admission (since v0.8 Sprint 5, HTTP-112)

`Http2SessionContext.admitClientStreamId(int)` enforces two RFC 7540 invariants that the Community h2c session previously did not validate:

- **§5.1.1 stream-id monotonicity** — peer-initiated stream IDs MUST be odd and strictly greater than the previous client-initiated ID. Even IDs (server-reserved) and stale/equal IDs return `REJECT_INVALID_ID`; `CommunityHttp2SessionProcessor` responds with `GOAWAY(PROTOCOL_ERROR)` and stops the frame loop (connection-fatal).
- **§5.1.2 `SETTINGS_MAX_CONCURRENT_STREAMS` cap** — the cap counts the requests still arriving plus the response streams a continuation task still holds (see *HTTP/2 outbound flow control* below); when that total reaches the cap, admission returns `REJECT_OVER_CAP`; the processor responds with per-stream `RST_STREAM(REFUSED_STREAM)` and keeps the connection alive for other streams. The watermark advances only on `ACCEPT`, so an OVER_CAP id may be re-admitted later when the table drains.
- **Default cap:** `HTTP2_DEFAULT_MAX_CONCURRENT_STREAMS = 100` (RFC 7540 §6.5.2 recommended floor). A future SETTINGS extension can raise it.
- **Coverage:** `Http2SessionContextAdmissionTest` (7 pure-function cases, no I/O).

### HTTP/2 outbound flow control (since 0.13)

A response never exceeds the windows the peer has granted (RFC 9113 §6.9). The connection's send window and each response stream's send window are `Http2FlowController`s owned by `Http2ConnectionWriter`, one writer per connection.

- **Windows.** The connection window starts at 65 535. A stream's window starts at the peer's current `SETTINGS_INITIAL_WINDOW_SIZE` (default 65 535) plus any `WINDOW_UPDATE` the peer sent while the request was still arriving, which `Http2RequestStreamState` holds until the response stream exists. A frame is sent with `min(stream window, connection window)` credit, so a window smaller than a frame still makes progress.
- **What the frame loop applies.** `WINDOW_UPDATE` on stream 0 and on a response stream, and `SETTINGS_INITIAL_WINDOW_SIZE` (the difference moves every open response stream's window, which may go negative). Errors: a stream `WINDOW_UPDATE` of 0 is `RST_STREAM(PROTOCOL_ERROR)` and one that overflows 2^31−1 is `RST_STREAM(FLOW_CONTROL_ERROR)`; a connection `WINDOW_UPDATE` of 0 is `GOAWAY(PROTOCOL_ERROR)`, an overflow is `GOAWAY(FLOW_CONTROL_ERROR)`, a length other than 4 is `GOAWAY(FRAME_SIZE_ERROR)`; an initial window above 2^31−1, or a change that overflows an open stream's window, is `GOAWAY(FLOW_CONTROL_ERROR)`.
- **Untracked streams.** A `WINDOW_UPDATE` for a stream the server no longer tracks (finished, reset, never seen) is ignored rather than treated as a connection error, because a peer may still credit a stream the server finished.
- **Respond-once bodies count.** The head and as much of the body as both windows carry are written in the same single coalesced write as before. A body that does not fit finishes on a task forked into the connection's `StructuredScope`, which waits for credit while the frame loop keeps reading the `WINDOW_UPDATE` that frees it. The frame loop never waits for credit itself. That task holds a `SETTINGS_MAX_CONCURRENT_STREAMS` slot until it returns, so a peer that opens and resets streams cannot pile up live tasks past the cap.
- **Frames split at 16 KiB.** DATA frames carry at most 16 384 bytes, the payload every peer must accept (RFC 9113 §4.2). Inbound frames are validated against the server's own advertised `SETTINGS_MAX_FRAME_SIZE`, which is 16 384 by omission; a larger frame is `GOAWAY(FRAME_SIZE_ERROR)`, a peer value outside [16 384, 16 777 215] is `GOAWAY(PROTOCOL_ERROR)`, and a peer's value never changes the inbound limit.
- **One writer per connection.** Every byte written after the session starts, from the frame loop or from a continuation task, is written under one `ReentrantLock`, whole frames per hold. The HPACK encoder is owned by the writer and used only under that lock, so a header block is encoded and written in one hold and encode order is wire order. A sender without credit publishes itself while holding the lock, releases it and parks; every window change, reset and connection end is applied under the lock and unparks the senders it affects, so a wakeup cannot be lost and no timed backstop exists. Every frame written under the lock goes through `queueWrite`, which the transport contract forbids from waiting on the peer, so a slow peer never holds the writer lock. The design relies on the transport admitting one reader and one writer at once; `CommunityWebSocketEgress` orders WebSocket senders the same way. Control frames (PING and SETTINGS acknowledgements, RST_STREAM, GOAWAY) queued this way have no cap: a peer that keeps provoking them and never reads makes the connection hold their bytes without bound.
- **Graceful drain.** A connection with no request in flight and no open stream, whether or not a frame or a header block is part-way in, is sent `GOAWAY(NO_ERROR)` with the last processed stream id and reported idle to the drain. Its socket is then closed by lingering: a peer that closes on the `GOAWAY` is released within a round trip, and one that ignores it and sends nothing can add up to 1 s to the stop where the send buffer can be read (Linux with both `--add-opens` flags) and up to 10 s where it cannot, as on a JVM started without them. One that ignores it and keeps sending, as with periodic `PING` frames, adds up to 10 s in the first case and is held to the 60 s drain deadline in the second. A `HEADERS` or `CONTINUATION` frame that arrives after that `GOAWAY` ends the connection without being served. See [transport: graceful-shutdown phase order](transport.md#graceful-shutdown-phase-order-since-011).
- **Connection end.** On end of stream, a peer `GOAWAY` or a protocol error the writer marks every open response stream closed and wakes its sender, the scope interrupts and joins the tasks, and only then does the transport close, so no task or body buffer outlives the connection.
- **Fairness.** The connection window is shared first come first served: after a connection `WINDOW_UPDATE` the frame loop may serve the next small request before a woken continuation takes the lock, so a client that keeps sending small requests can delay a large body.
- **Body ownership.** A continuation owns the response body after the request body has been closed, so a handler must not respond with the request body buffer itself or a view of it.
- **DATA after the request ended.** DATA on a stream the writer still serves resets it with `STREAM_CLOSED` through the writer, which stops the task serving it; DATA on a stream the server does not know is refused with `REFUSED_STREAM`.
- **Coverage:** `Http2ConnectionWriterTest` (every park and wake interleaving through the writer's test seam, each with a mutation of the matching production line that turns it red), `Http2ConnectionWriterAllocationTest` (the writer's window and reset methods allocate nothing while the lock is uncontended), `Http2FlowControlProcessorTest` (the frame loop over a scripted transport).

### HTTP/2 inbound flow control (since 0.13)

A request body larger than 64 KiB completes because the session returns receive credit as it consumes DATA (RFC 9113 §6.9, §6.9.1).

- **Windows.** The connection has one receive window and each request stream under assembly has its own, both 65 535: the server advertises no `SETTINGS_INITIAL_WINDOW_SIZE` and sends no initial connection `WINDOW_UPDATE`, so the protocol default is the grant. Both are `Http2FlowController`s confined to the frame loop; the connection's lives in `Http2SessionContext`, a stream's in `Http2RequestStreamState`.
- **Consumption point.** A DATA frame is charged for its whole payload, pad length and padding included, and credit goes back when the frame loop has taken the frame off the read buffer: appended to the request, or discarded because the stream is unknown, reset or refused. It does not go back when the bytes arrive on the socket or when a handler finishes. The loop buffers a body only up to the windows and `http.maxRequestBodyBytes`, so a slow handler cannot make a connection hold more.
- **Half-window top-up, coalesced.** Credit is returned once a window has fallen to half of its size or less, up to the full size, so a peer is credited in batches and not once per frame. A frame that moves both windows returns both increments in one buffer and one write. A request's last DATA frame returns connection credit only, before the request is dispatched.
- **Stream target.** A stream is offered at most 65 535 bytes of window, and no more than `http.maxRequestBodyBytes` still leaves room for, so credit never invites bytes the server would then refuse. With the limit unlimited (`-1`) the target is the full window.
- **Per-connection budget.** The bodies held across every request still arriving on one connection may total at most `http.maxRequestBodyBytes` (unlimited when `-1`). A DATA frame that would take the total past it resets its stream with `RST_STREAM(REFUSED_STREAM)` and releases that stream's bytes; no configuration key is added. Without the budget a peer could pin the limit once per stream, up to the concurrent-stream cap.
- **Errors.** A frame that exceeds the connection window is `GOAWAY(FLOW_CONTROL_ERROR)`. A frame that exceeds a stream's window is `RST_STREAM(FLOW_CONTROL_ERROR)` and the stream is discarded; the connection window was already charged and is refilled as for any consumed frame. A stream over `http.maxRequestBodyBytes` is `RST_STREAM(CANCEL)`.
- **Coverage:** `Http2InboundFlowControlTest` (the frame loop over a scripted transport, against a peer that tracks the windows it was granted), `CommunityHttp2RequestBodyIntegrationTest` (1 MiB over TLS with ALPN `h2` and over cleartext prior knowledge on a real server, from a client that sends only what the windows allow).

### Developer-licence workload envelope (since 0.13, ADR-089)

A kernel that runs under a developer-licence contract holds its HTTP traffic to the contract's
`WorkloadEnvelope` at `HARD`. The mechanism is in place and inert: the contract gate binds
`WorkloadAdmission.UNGATED` until a contract policy selects the developer gate, and under `UNGATED` a driver
makes no admission call and writes no marker. The obligations every server-side driver owes are written on
`spi.contract.WorkloadAdmission`, cross-referenced from `HttpServerEngine`, and pinned by
`AbstractWorkloadAdmissionTck`.

- **The gate is read once, in `start()`.** `CommunityHttpServerEngine.start()` reads
  `ContractKernelProviders.workloadAdmission()` inside the kernel scope and hands it to
  `CommunityHttpRequestProcessor` as a final field. The connection threads inherit no binding, so a read on
  one of them finds the slot unbound and enforces nothing; the TCK's enforcement cases fail a driver that
  does that while its direction controls still pass.
- **Requests.** Each HTTP/1.1 message and each HTTP/2 stream asks `tryAdmitRequest()` before the route is
  looked up and before any handler runs; a stream-route request is gated before it is resolved. A refused
  request is answered `429 Too Many Requests` with `Retry-After: 1` and no body (`CommunityHttpThrottle`), through
  the exchange or writer every other response uses. HTTP/1.1 keeps the connection open; HTTP/2 answers with
  `HEADERS` carrying `END_STREAM`, never `RST_STREAM`. The refused HTTP/2 stream still counts toward the
  Rapid Reset budget as dispatched work, because the request reached dispatch.
- **HTTP/2 stream routes.** The frame loop asks the gate before it resolves the route and before it forks the
  stream's task, so a refused stream route is answered `429` on its stream and forks no handler thread. The
  stream head `Http2ConnectionWriter.writeStreamHead` encodes carries the marker, and a denial framed on the
  stream goes through `encodeResponseHeaders`, which stamps it and drops an application header of that name.
- **The marker.** Every final response carries `Exeris-License: development`, written after the application's
  headers; an application header of that name is dropped in any letter case, so a handler can neither remove
  the marker nor change its value. It is stamped where each head is encoded: `CommunityHttpResponseHeaders`
  (the HTTP/1.1 block, which also carries every kernel-generated 4xx and 5xx), `Http2ConnectionWriter`
  (`encodeResponseHeaders`, the one place an HTTP/2 response head is encoded, which also carries the
  `400` and `431` the session writes), `HttpStreamEngine` (the server-sent-events head), the `101` that
  completes an h2c upgrade and the WebSocket handshake. No configuration key disables it.
- **WebSocket.** A handshake counts as one request and is refused `429` before the origin check and the
  handshake callback run. The `101` and every refusal the handshake writes carry the marker.
- **Not stamped.** `RST_STREAM`, `GOAWAY` and the responses of an outbound client are not responses of this
  server. `Http1Codec.writeStatusAndConnection` and `writeH2cSwitchingProtocols` have no caller in a driver.

### HTTP/2 Rapid Reset flood defense (CVE-2023-44487, since v0.9)

The §5.1.2 concurrent-stream cap alone does **not** defend against Rapid Reset: a peer that opens a stream and immediately sends `RST_STREAM` frees the slot before the cap is ever reached, so it can drive unbounded request setup/teardown on a single connection (CVE-2023-44487, the 2023 HTTP/2 Rapid Reset DoS).

- **Net rapid-reset budget** — `Http2SessionContext` keeps a per-connection net counter: each inbound `RST_STREAM` (`recordInboundRstStream()`) increments it, and each request that reaches dispatch (`recordDispatchedRequest()`) credits it back (floor 0). A peer doing legitimate work — even one that cancels streams — keeps the net count low; an open-then-reset flood that performs no work drives it past the budget.
- **Trip** — once the net count exceeds `HTTP2_RAPID_RESET_BUDGET` (`200`, 2× the §6.5.2 concurrent-stream floor), `CommunityHttp2SessionProcessor` emits `GOAWAY(ENHANCE_YOUR_CALM)` (RFC 7540 §7, code `0x0B`) and stops the frame loop (connection-fatal).
- **Budget knob** — codec-internal constant, **not** an `HttpConfig` SPI field (the v0.9 hardening is "no SPI change"; The Wall holds — an HTTP/2 logical stream is multiplexed over one TCP `TransportStream`, so the budget has no implementation-blind SPI seam).
- **Telemetry** — `Http2RapidResetFloodEvent` (JFR, `eu.exeris.kernel.http.Http2RapidResetFlood`) on trip: secret-safe, carrying only the net reset count + last processed stream id (never request content); maps to `EX-HTTP-4010`.
- **Coverage:** `Http2RapidResetSpecTest` (flood-trips-at-budget + legitimate-cancels-do-not-trip).

---

## Architectural Notes (Current State)

- `QPACK` / HTTP/3 implementation is not present in this open repository module set.
- Root Maven modules are currently: `build-config`, `bom`, `parent`, `spi`, `tck`, `core`,
  `community-testkit`, `community`, `community-kafka`, `diagnostics-cli`. HTTP code lives only in
  `spi`, `core`, `community`, and `tck`.
- Documentation and design discussions that mention dedicated `exeris-kernel-http` module
  should be treated as target/roadmap unless that module appears in the root reactor.

---

## Operational Endpoints

### `HealthEndpointHandler` (Community, since 0.7.0)

`eu.exeris.kernel.community.health.HealthEndpointHandler` is an `HttpHandler` that surfaces an SPI `HealthProbe` (canonically `KernelHealthMonitor`) over HTTP for Kubernetes-style readiness/liveness probes. Default paths: `/healthz/readiness`, `/healthz/liveness`. Status code carries the probe verdict (`200` healthy / `503` not). The textual status from the probe snapshot is mirrored into the `X-Exeris-Health` response header. Non-matching paths return `404`; non-`GET` methods on a probe path return `405` with `Allow: GET`. Full operational contract — including the K8s manifest snippet — lives in [`bootstrap.md` § Kubernetes Health Probes](bootstrap.md#kubernetes-health-probes).

---

## Owning ADRs

- [ADR-009](../adr/ADR-009-http-codec-module.md) — HTTP Codec Placement (Core-Embedded)
- [ADR-026](../adr/ADR-026-client-side-application-api.md) — Client-Side Application API — `CommunityWebClient`
- [ADR-032](../adr/ADR-032-http-client-request-enricher-spi.md) — `HttpClientRequestEnricher` SPI — Implicit Context Propagation to Outbound HTTP
- [ADR-034](../adr/ADR-034-client-side-body-codec-spi.md) — Client-Side Body Codec SPI — `HttpRequestBodyEncoder` / `HttpResponseBodyDecoder` + `KernelWebClient` Facade
- [ADR-036](../adr/ADR-036-server-side-request-body-decoder-spi.md) — Server-Side Request Body Decoder SPI — `HttpRequestBodyDecoder` + Generated-Handler Resolution
- [ADR-043](../adr/ADR-043-kernel-http-streaming-spi.md) — Adopt SSE-First Kernel HTTP Streaming via a Sibling `HttpStreamExchange`
- [ADR-045](../adr/ADR-045-client-side-http-retry-policy-spi.md) — `HttpRetryPolicy` SPI — Opt-in Client-Side Retry for `KernelWebClient`
- [ADR-061](../adr/ADR-061-declarable-http-route-authorization-policy.md) — Replace the hardcoded `/secure` prefix with a declarable HTTP route-authorization policy
- [ADR-074](../adr/ADR-074-http-client-peer-addressing.md) — A request names its own peer — the client stops dialling the address its server listens on
- [ADR-077](../adr/ADR-077-route-declared-connection-lifetime.md) — A route declares how it executes, and the dispatcher draws the connection consequence
- [ADR-089](../adr/ADR-089.link.md) — the developer-licence workload envelope a driver enforces: the request gate, `429` and the `Exeris-License` header

## Stability

This subsystem's SPI surface (`eu.exeris.kernel.spi.http.*`) is **stable** as a whole package in the
[SPI Stability Matrix](../stability-matrix.md) from 0.13.0 ([ADR-100](../adr/ADR-100-spi-surfaces-stable-at-1-0.md)):
the engines, exchange and handler, the request/response carriers, `HttpClientRequestEnricher`, the
body-codec quadrant (ADR-034), client retry (`HttpRetryPolicy`, ADR-045), route authorization
(`HttpRoutePolicy` / `RouteRequirement`, ADR-061/ADR-077), and the SSE streaming and stream-route
resolution contracts (`HttpStreamExchange` / `HttpStreamHandler` / `StreamEvent` / `StreamRouteResolver`,
ADR-043). `eu.exeris.kernel.spi.websocket` is a separate surface (see above) and stays **preview**. See the
matrix's `…spi.http` per-surface breakdown for the semver policy and TCK coverage status.
