---
title: "ADR-074: A request names its own peer — the client stops dialling the address its server listens on"
type: adr
visibility: public
owning-repo: exeris-kernel
status: active
slug: adr/ADR-074
---

# ADR-074: A request names its own peer — the client stops dialling the address its server listens on

| Attribute       | Value                                                                                     |
|:----------------|:------------------------------------------------------------------------------------------|
| **Status**      | **ACCEPTED — REVISED 2026-10-20**                                                         |
| **Deciders**    | Arkadiusz Przychocki                                                                      |
| **Date**        | 2026-08-26                                                                                |
| **Revised**     | 2026-09-27, 2026-10-20 — [Amendments](#amendments)                                        |
| **Scope**       | `kernel/http`                                                                             |
| **Owning Repo** | `exeris-kernel`                                                                           |
| **Driven By**   | [RFC-2026-06-29](../rfc/RFC-2026-06-29-webclient-service-addressing.md) Open Question 1; 1.0 scope per its split disposition |
| **Compliance**  | [docs/subsystems/http.md](../subsystems/http.md), [docs/stability-matrix.md](../stability-matrix.md) |

## Context and Problem Statement

RFC-2026-06-29 was accepted with a **split disposition**: multi-peer addressing is 1.0 scope, the
`ServiceResolver` seam is post-1.0. That record fixed *when*, deliberately not *how*, and said so —
its Open Question 1 is owed "an option table, costs and recorded dissent of its own" before an ADR
may treat the shape as settled. This ADR discharges that.

**A code spike ran first, and it moved the problem.** Every document in this repository describes the
client as *single-host*. It is narrower than that:

- `CommunityHttpClientEngine` has **zero public constructors**. Every one is package-private.
- Its only reachable path is `CommunityHttpProvider.createClientEngine(config)`, which routes through
  the single-argument constructor and sets `targetHost = config.bindHost()`, `targetPort = config.port()`.
- `HttpConfig` documents `bindHost` as *"listener bind address for SERVER / DUAL modes"*. The client
  reads a **listen** address as a **dial** address.
- **No client-target configuration key exists anywhere** in SPI, Core or Community.

So through the supported path the kernel's HTTP client dials the address its own server listens on.
An application cannot address even the **first** external peer, let alone a second, and in
`CLIENT`-only mode `bindHost` is not semantically defined for it at all. The gap is not "we cannot
express a second peer" but "we cannot express any peer".

*(Amended 2026-09-27: each engine does reach one peer — the one written into its listen address —
see [Amendments](#amendments).)*

Two further spike findings bear directly on the option costs, and one of them removes an assumed one:

- **`send` opens a fresh connection per call.** `transport.connect(targetHost, targetPort)` sits
  inside `send`, in try-with-resources. There is no connection pool. An engine is therefore **not**
  naturally host-bound — it is host-bound only because it has nowhere else to read the host from.
- **The `Host` header is derived from the `TransportConnection`**, not from the request
  (`CommunityHttpClientRequestEncoder`). Today the two always agree because the connect target is the
  only notion of a peer. Any shape that separates a *named* peer from a *dialled* endpoint has to
  decide which one `Host` follows.

## Options Considered

The RFC's options A–E all answer *how a logical name resolves*. None evaluates **addressing without a
resolver**, which is what 1.0 needs, so the table below is over a different axis.

### Option 1 — The addressee rides on `HttpRequest` *(chosen)*

Add an `authority` component to the record; one engine serves many peers.

- **Cost:** adding a component to a `stable` record is a **binary break**. Mitigated by retaining the
  previous canonical constructor as a bridge — the pattern used three times on `FlowSnapshot` during
  v0.11, so it is precedented in-tree rather than theoretical.
- **Benefit that decides it:** the engine already connects per call, so this removes an accident
  rather than adding a feature. Nothing is pooled, so nothing is invalidated by varying the peer.
- **It is the only option the enricher can see.** `HttpClientRequestEnricher.enrich(HttpRequest)`
  receives the request and nothing else. Binding an outbound credential's audience to the peer
  (ADR-040) is therefore expressible here and **structurally inexpressible** in Option 2, where the
  peer lives on the engine the enricher never sees.
- **It composes forward.** A future `ServiceResolver` returns an endpoint, which becomes the
  authority on the request. No rework of this decision is implied by the post-1.0 half.

### Option 2 — A per-host engine pool behind the client

`KernelWebClient` keeps a `Map<host, HttpClientEngine>`; `HttpRequest` is untouched.

- **The advantage claimed for it does not exist.** The RFC describes this as maintaining "a per-host
  engine/connection-pool", which reads as preserving something. There is no pool to preserve.
- **Cost:** N peers means N engines, each holding its own `TransportEngine` with a
  `start`/`stop`/`close` lifecycle. For a runtime whose thesis is No Waste Compute, one transport
  engine per peer is the wasteful shape.
- **It does not avoid an SPI change**, it relocates one: engines are unconstructable from outside
  their package, so this needs a public per-host factory on `HttpProvider` — a break on a `stable`
  interface instead of on a `stable` carrier.
  *(Amended 2026-09-27: the one public factory takes the peer from `bindHost` — see [Amendments](#amendments).)*

### Option 3 — The client holds a resolver plus an engine factory

This is the `ServiceResolver` seam, which the 1.0 = narrow-deep-core ruling explicitly holds out of
1.0 and RFC-2026-06-29's split leaves post-1.0. Listed for completeness; **not available for this
decision** without reopening a ruling this ADR has no mandate to reopen.

### Option 4 — Only fix the self-addressing: a client-target config key

Add `http.client.targetHost` / `…targetPort`, distinct from `bindHost`, and stop.

- Fixes the real defect with the smallest possible change and no SPI break.
- **Does not discharge the 1.0 commitment.** Adopting it means deciding that 1.0 ships a
  single-peer client, which contradicts "unbreakable on `http`" and would require amending the
  ROADMAP rather than satisfying it.
- Rejected as a *terminus*; its substance survives as the default-authority mechanism below.

### Option 5 — Do nothing

The dissent recorded in RFC-2026-06-29 keeps Option E live for the **resolver** half. It does not
apply here: this half has a consumer today, namely any application talking to any peer that is not
itself, and the spike shows that set currently includes every application.
*(Amended 2026-09-27: each such application reaches its peer through a listen address, at one
engine per peer — see [Amendments](#amendments).)*

## 🏁 The Decision

**`HttpRequest` gains an `authority` component, and it is the request that names the peer.**

1. **The carrier.** `HttpRequest(method, authority, path, version, headers, body)`. `authority` is
   the RFC 3986 authority — `host` or `host:port` — and may be `null`, meaning *"the engine's
   configured default peer"*. The previous canonical constructor is **retained** as a compatibility
   bridge that passes `null`, so every existing call site compiles and behaves unchanged.

   *(Amended 2026-09-26: the port is required; amended 2026-09-27: call sites compile, but an
   unaddressed request no longer reaches `bindHost:port` — see [Amendments](#amendments).)*

2. **A default peer becomes configurable, and stops being the listener.** The client engine resolves
   its default target from client-scoped configuration rather than from `http.bindHost`. This is
   Option 4's substance kept as the mechanism that makes `authority = null` meaningful — and it is
   what actually closes the self-addressing defect.

3. **`Host` follows the authority, not the connection.** The encoder derives the header from the
   request's effective authority. Today the two agree; stating it now means a resolver that separates
   a logical name from a dialled endpoint inherits a correct rule instead of a latent bug.
   *(Amendment A2, 2026-09-27: the two do not agree — see [Amendments](#amendments).)*

4. **TLS peer verification follows the authority too** — SNI and certificate hostname matching are
   performed against the effective authority, for the same reason.

   *(Amendment A1, 2026-09-26: this decision states how the Community client implements it, and
   where it holds — see [Amendments](#amendments).)*

5. **Ordering is fixed as authority-then-enrich-then-send.** The enricher observes the final
   authority, so an outbound credential's audience can be bound to the peer it is actually sent to
   (ADR-040). An enricher that rewrites the authority is out of contract.

6. **Retry (ADR-045) re-sends the same request**, therefore the same authority. Re-addressing on
   failure is a resolver concern and stays post-1.0.

## Consequences

**A `stable` carrier breaks, on purpose, at the last moment it is cheap.** `HttpRequest` is `stable`
since 0.5.0 in `stability-matrix.md`, so ADR-065's compatibility gate will report it and the change
lands with its baseline note in the same commit. Pre-1.0 this costs a bridge constructor; after 1.0
the same change costs a major version. That asymmetry is the argument for doing it now rather than a
reason to avoid it — and this repository does not use "breaking change" framing pre-1.0 for exactly
this reason.

**The TCK gains the contract, not just the field.** `AbstractHttpClientEngineTck` must assert that a
request carrying an authority reaches that peer, that a `null` authority reaches the configured
default, and that `Host` reflects the effective authority — the last one being the assertion that
would fail if an implementation kept deriving it from the connection.
*(Amendment A2, 2026-09-27: the `Host` assertion sits in the loopback TCK, not here — see [Amendments](#amendments).)*

**A documented-but-wrong configuration key stops being both.** `bindHost` returns to meaning what
`HttpConfig` says it means. Any deployment that relied on the client reaching its own server keeps
working by configuring that explicitly, which is the difference between a coincidence and a setting.
*(Amended 2026-09-27: which setting, and what a deployment that sets none observes — see [Amendments](#amendments).)*

**What this does not decide:** whether `resolve` returns one endpoint or a weighted set; cache
ownership and TTL; the failure-mode taxonomy for unresolved names. All three are resolver concerns,
all three stay with the post-1.0 seam, and none is blocked by this decision.

### 🚫 Non-Goals

- Resolver behaviour: the three questions above stay with the post-1.0 `ServiceResolver` seam.
- A per-host engine pool behind the client (Option 2).
- Re-addressing a request on failure (decision 6), and an enricher that rewrites the authority
  (decision 5).
- A setting that keeps TLS and skips peer verification (A1).

### ⚠️ Risks and Assumptions

- **Assumes:** the client engine opens a connection per `send` and pools nothing, so varying the peer
  per request invalidates no shared state (Option 1).
- **Reversed by:** a code path that treats a `null` authority as anything other than "the configured
  default". Dissent recorded names that clause as the first to revisit, in favour of a required
  authority.
- **Risk:** a deployment that reached its peer through `http.bindHost` and `http.port`, and sets
  neither `http.client.defaultAuthority` nor a per-request authority, boots cleanly. Its first
  unaddressed request is refused, so the application notices at its first call, not at boot.

## Dissent recorded

Option 2 has a real advocate case that survives its costed rejection: it leaves the `stable` carrier
untouched, and a project that publishes a stability matrix should be reluctant to break rows in it.
The counter relied on is that it breaks a `stable` *interface* instead, and that it cannot express
audience binding at all — so it trades a mitigable break for an unmitigable gap.

The weaker part of this decision is `authority = null` meaning "default". A nullable component in a
carrier is a smell, and the honest alternative is to require an authority everywhere and take the
call-site churn. It was rejected because that churn falls on downstream code this repository does not
own, for no gain in expressiveness — but if a later revision finds the null carrying meaning it
should not, this is the clause to revisit first.

## Cross-references

- [RFC-2026-06-29](../rfc/RFC-2026-06-29-webclient-service-addressing.md) — the accepted record whose
  Open Question 1 this discharges; its split disposition is what makes this 1.0 scope.
- [ADR-065](ADR-065-spi-compatibility-gate.md) — the gate that will report this change and the reason
  the stability-matrix row lands in the same commit.
- [ADR-040](ADR-040-identity-provider-spi.md) — outbound credential audience binding, whose
  expressibility decides between Options 1 and 2.
- [ADR-045](ADR-045-client-side-http-retry-policy-spi.md) — retry re-sends the same authority.
- [ADR-009](ADR-009-http-codec-module.md) — the codec surface that derives `Host`.

## Engineering Protocol

- The carrier change, the retained bridge constructor, the `stability-matrix.md` note and the
  `stability-surfaces.conf` entry land in **one commit** — ADR-065's gate fails the build on an
  unclassified SPI class, and splitting them means a red build between two green ones.
- The TCK assertion for `Host`-follows-authority must be **mutation-checked** against an
  implementation that derives it from the connection. That is the current behaviour, so the check is
  free: revert the encoder line and the test must redden.
  *(Amendment A2, 2026-09-27: the check is not free — see [Amendments](#amendments).)*
- No `ServiceResolver` type, package, or configuration key is introduced. A resolver-shaped name
  appearing in this slice is scope creep into a post-1.0 seam.

## Amendments

Each amendment is marked in place at the text it changes, not rewritten (`adr-conventions.md`
rule 7). This section indexes them.

- **2026-09-26 — decision 1: the port is required.** Settled during implementation in v0.12: an
  authority is `host:port`, with an IPv6 address bracketed, because `HttpRequest` carries no scheme
  to default a port from, and the listener's port is the default this decision removes. A
  `defaultAuthority` without a port is refused when `HttpConfig` is constructed, and a request
  authority without one is refused at send, which `AbstractHttpClientEngineTck` asserts.
- **2026-09-26 — A1: §4 is implemented, and its scope and mechanism are stated.** The Community TLS
  client used `SSL_VERIFY_NONE` for every context, loaded no trust, sent no server name and checked
  no host, so §4 did not hold. From 0.12.0 it does, where TLS is armed:
  - **Mechanism.** A client context verifies its server (`SSL_VERIFY_PEER`) against an
    `X509_STORE` the carrier opens once and shares across its connections under a reference-counted
    lease. Each connection's engine expects the host of the authority it dialled, classified without
    a DNS lookup (`TlsPeerIdentity`). A DNS name is checked with `X509_VERIFY_PARAM_set1_host` under
    `X509_CHECK_FLAG_NO_PARTIAL_WILDCARDS` and `X509_CHECK_FLAG_NEVER_CHECK_SUBJECT` — the subject
    common name is never consulted and `f*.example` matches nothing — and is sent as the server name
    indication. An IP literal is checked with `X509_VERIFY_PARAM_set1_ip` against IP entries only,
    and no server name is sent. A handshake that completes with a verification result other than
    `X509_V_OK` is refused whatever the context's verify mode.
  - **Trust.** `crypto.tls.client.trustFile` (the kernel configuration, else
    `-Dexeris.crypto.tls.client.trustFile`) names a PEM file that **replaces** OpenSSL's default
    trust. Unset, the carrier uses OpenSSL's default locations, which `SSL_CERT_FILE` and
    `SSL_CERT_DIR` override. `X509_V_FLAG_PARTIAL_CHAIN` is off: a chain must end at a certificate the
    trust holds as an anchor.
  - **Failure.** A server that fails verification fails the handshake before any request byte is
    sent, with `TlsHandshakeException` (`EX-NET-2001`), detail `peer certificate verification failed`
    and the `X509_V_*` code. A host that is neither a DNS name nor an IP literal is refused before
    any socket opens.
  - **No opt-out.** No setting keeps TLS and skips verification. `-Dexeris.transport.tls=false`
    declines TLS altogether, process-wide.
  - **Scope.** Outbound TLS is armed only where a crypto provider is bound when the transport is
    built and `exeris.transport.tls` is not `false` — and, for a `DUAL` carrier, only when its
    listener holds certificate material. An engine built anywhere else — outside a booted
    kernel's scope, or before its crypto subsystem binds — dials plaintext. Both hold except where
    the engine's owner states the scheme of the peer it dials (the S3 blob client): plaintext for
    `http`, verified TLS or no engine for `https`. Each `CLIENT` or `DUAL` carrier records its
    decision, and the requirement it was held to, in the
    `eu.exeris.kernel.transport.TransportTlsClientPosture` JFR event and an INFO log line, so the
    plaintext case is visible rather than inferred. *(Amendment A4, 2026-12-23: any owner of a
    client engine states the requirement through the SPI — see [Amendments](#amendments).)*
  - **A provider that cannot verify.** A bound crypto provider other than the Community one fails a
    `CLIENT` carrier at construction and a `DUAL` carrier's `connect`, rather than dialling
    unverified; a carrier whose owner requires plaintext is built.
  - **Verification.** The contract is the `@implSpec` of `HttpClientEngine#send`, and
    `AbstractHttpClientTlsPeerVerificationTck` judges it: a suite of its own, apart from
    `AbstractHttpClientEngineTck`, so that a provider binds it once its client verifies rather than
    the general client contract going red first. The Community client binds it.
  - **Not decided here.** No CRL or OCSP checking, and no trust reload without a restart. The
    Community server sends its leaf certificate only, not its intermediates, so an Exeris client
    talking to an Exeris server whose certificate is chained needs those intermediates in its
    `trustFile`. *(Amendment A3, 2026-10-20: the Community server now sends its whole chain — see
    [Amendments](#amendments).)* The Enterprise client is outside this amendment: bringing the
    Enterprise HTTP
    clients and transport up to A1 and A2 is pending in the Enterprise tier.
- **2026-09-27 — what the spike found, and what existing deployments observe.** Checked against
  v0.11.0 while writing the 0.12 upgrade notes:
  - **The Context and the options.** Each engine does reach one host, but it reads that host from a
    listen address. Through the supported path an engine dials the `bindHost` and `port` of the
    `HttpConfig` it was built from. The engine the kernel binds as its HTTP client is built from
    `http.bindHost` and `http.port`: in `DUAL` mode that is its own server's listener, and in
    `CLIENT` mode it is the one peer written into those keys. Any other peer needs an engine of its
    own, built through `HttpProvider.createClientEngine` with that peer's address written into
    `HttpConfig.bindHost` — one engine per peer, which is how the kernel's own `CommunityS3Client`
    reached its storage endpoint. The gap is not "we cannot express any peer" but "we cannot express
    one except by writing it into a listen address, at one engine per peer"; the one public factory
    takes the peer from `bindHost`, which is why Option 2 needs a per-host factory.
  - **Decision 1.** Every existing call site compiles, but it does not behave unchanged: an
    unaddressed request resolves to the engine's configured default (decision 2), which is no longer
    `bindHost:port`, and is refused when no default is configured.
  - **Consequences.** A deployment whose client reached its peer through `http.bindHost` and
    `http.port` — a `CLIENT`-only deployment pointing them at a remote peer, or a `DUAL` deployment
    calling its own server — keeps working by setting `http.client.defaultAuthority` to that
    `host:port`, or by addressing each request. A `DUAL` deployment on the default `0.0.0.0` bind
    names its own server by a loopback address and the listener's port, such as `127.0.0.1:8080`,
    not by `0.0.0.0`: the authority is a dial address, and it is also what the `Host` header
    carries. A deployment that does neither boots cleanly, and its first unaddressed request is
    refused.
- **2026-09-27 — A2: the two ends differ, and the `Host` assertion needs a peer.** Settled while
  implementing the TCK clause:
  - **Decision 3.** "Today the two agree" does not hold. The request's effective authority and the
    connection differ whenever the caller names its peer by host name:
    `TransportConnection#remoteAddress()` is an IP address literal on both ends, so a dialled
    connection reports the address it reached, while `Host` selects a name-based virtual host and has
    to carry the name the caller wrote. A resolver that separates a logical name from a dialled
    endpoint therefore inherits a rule that already holds rather than introducing one.
  - **Where the TCK asserts it.** It is asserted where a peer exists:
    `AbstractHttpProviderLoopbackTck$PeerAddressing` runs a provider's client against that provider's
    server and asserts that a request carrying an authority reaches that peer rather than the
    configured default, that an unaddressed request reaches the configured default, and that the
    server receives exactly one `Host`, equal to the effective authority
    (`hostFollowsTheRequestAuthority`, `hostFollowsTheConfiguredDefaultAuthority`). Both `Host` cases
    address the server by host name, so they are the assertions that fail if an implementation
    derives `Host` from the connection, whose `remoteAddress()` is the address literal
    `AbstractTransportConnectionTck` checks. `AbstractHttpClientEngineTck` supplies no server and its
    Core binding never dials, so it asserts what an engine shows on its own: `defaultAuthority()`
    reports the configured default, and `null` when none is configured; a request naming no
    authority on an engine with no default, and an authority carrying no port, are refused.
  - **The mutation check.** With the encoder writing `Host` from the connection's `remoteAddress()`
    and `remotePort()`, both `Host` cases must redden. They can only on a transport whose dialled end
    reports the address it reached rather than the name it was dialled by, which is why
    `AbstractTransportConnectionTck` checks that end.
- **2026-10-20 — A3: the Community server sends its whole certificate chain.** The limitation in the
  "Not decided here" paragraph of A1 is lifted. The server loads its certificate file with
  `SSL_CTX_use_certificate_chain_file`, so every certificate the file holds after the leaf is sent to
  the peer, and a client that trusts the root alone verifies a chained server. The Enterprise client
  remains outside this amendment, as A1 states.
- **2026-12-23 — A4: the engine's owner states the TLS requirement through the SPI.** A request has
  no scheme, so the owner of a client engine is the one who knows it.
  `HttpProvider.createClientEngine(HttpConfig, HttpClientTls)` takes `UNSTATED`, `PLAINTEXT` or
  `VERIFIED`; `UNSTATED` is the decision A1 describes. It is a default method that refuses a stated
  value, not an `HttpConfig` component: a provider that predates a component compiles and ignores it,
  and one that predates the method refuses. `AbstractHttpClientTlsRequirementTck` judges a provider
  that honours it. A scheme on the authority and a per-request choice are not decided here.
