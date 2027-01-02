---
title: "Kernel Subsystem: Persistence (L1 Data & Integrity)"
type: subsystem
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-09-08
---

# Kernel Subsystem: Persistence (L1 Data & Integrity)

**Physical Layout:**

- SPI: `eu.exeris.kernel.spi.persistence.*` (Contracts, ConnectionInterceptor — StorageContext is in Security SPI)
  > Key SPI contracts: `PersistenceEngine`, `PersistenceProvider`, `PersistenceConfig`,
  > `PersistenceHealthStatus`, `PersistenceConnection`, `BaseRepository`, `EventStore`, `ConnectionInterceptor`, `TransactionalExecutor`, 
  > `RowCursor`, `QueryResult`, `PersistenceStatement`, `BulkInserter`, `EngineStats`, 
  > `TransactionIsolation`; codec sub-package: `codec.EntityEncoder`, `codec.EntityDecoder` 
  > (zero-copy off-heap encode/decode contract, TCK: `AbstractEntityCodecTck`).
  > Since v0.8 (ADR-022): additive `PersistenceStatement.bindInstant(int, Instant)` and
  > `RowCursor.getInstant(int)` for typed timestamp binding/reading on `TIMESTAMP WITH TIME ZONE`
  > columns. `null` maps to SQL NULL on the binder; `getInstant` returns `null` for SQL NULL
  > (reference-typed opt-out from the primitive-getter NPE convention).
- Core: `eu.exeris.kernel.core.persistence.*` (Transaction Manager, Initializers)
  > The Outbox Poller resides in the Events subsystem (`eu.exeris.kernel.core.events.outbox.*`). 
  > Persistence provides the `EventStore` SPI consumed by the Outbox Orchestrator.
- Drivers: `exeris-kernel-community` (JDBC-Native / VT-Optimized)

**Layer:** L1 (Data & Integrity)
**Status:** Validated Architectural Prototype (TRL-3)

---

## Overview

The **Persistence subsystem** is a high-performance, protocol-agnostic data access engine. It acts as the
**"Invisible Wall"** between business logic and physical storage, prioritizing **Virtual Threads + JDBC** over
complex reactive streams.

- **Tenant-Atheist Design:** The Core engine is blind to security contexts. It knows nothing about "Users",
  "Tenants", or authentication. It operates exclusively on a generic `StorageContext`, resolving isolation
  (RLS, schemas) as a transparent side-effect via `ConnectionInterceptor` plugins. This is the physical
  enforcement of "The Wall" between the Security (L1 Citadel) and Persistence subsystems.
- **Loom-First JDBC:** Virtual Threads (the GA line builds at JDK 25) make blocking I/O cheap. Simple, imperative
  code with full stack traces and minimal object churn — no reactive pipeline overhead, no `Mono<T>` wrappers, no
  callback hell.
- **Plug-and-Play Isolation:** Supports RLS (Shared Schema), Dedicated Schemas, and Dedicated Databases via the
  `ConnectionInterceptor` API — switched transparently by the `StorageContext` without any change in business code.
- **Transactional Outbox:** Guaranteed at-least-once delivery of domain events, atomically bound to the same
  database transaction as the triggering entity mutation.

---

## Core Philosophy: "Blocking is the New Non-Blocking"

### 1. Loom-First Architecture

We explicitly prefer standard, blocking JDBC drivers. Virtual Threads make blocking I/O cheap, allowing imperative
code with deep stack traces while avoiding the massive object allocation rate inherent in reactive frameworks like
R2DBC.

### 2. Tenant-Atheist Design (The Wall Enforcement)

Persistence Core MUST NOT import anything from the Security SPI. It treats isolation as a **side-effect**:

- **Global Mode (Default):** No context, zero overhead, direct SQL.
- **Isolated Mode:** Activated when a `StorageContext` is bound to `KernelProviders.STORAGE_CONTEXT` (ScopedValue) 
- by the Security layer before the persistence boundary is crossed. Zero `ServiceLoader` involvement.

The Security subsystem owns the `PrincipalContext`. The Persistence subsystem owns the `StorageContext`. The bridge
between them (extracting `tenantId` from `PrincipalContext` and constructing a `StorageContext`) lives in Core's
orchestration layer — never inside either SPI.

### 3. Trust the Storage Engine

We delegate data integrity to PostgreSQL. Constraints, RLS policies, and JSONB binary storage are used to minimize
Java-side logic and serialization waste.

---

## Responsibilities

**What Persistence SPI DOES:**

1. Define `BaseRepository<T, ID>` and `EventStore` contracts.
2. Provide the `StorageContext` and `ConnectionInterceptor` interfaces.
3. Define the `PersistenceException` hierarchy with `EX-PERS-` codes.
4. Define `RowCursor` and `QueryResult` as the zero-copy flyweight row accessor contracts. `RowCursor` is a single shared instance advanced by `QueryResult.next()` — callers must not retain references across calls.
5. Define `BulkInserter` for batch-insertion paths.
6. Define `PersistenceHealthStatus` as the observable engine state contract.
7. Define the `codec` sub-package (`EntityEncoder`, `EntityDecoder`) for binary entity serialisation. TCK: `AbstractEntityCodecTck`.

**What Persistence Core DOES:**

1. Orchestrate the transaction lifecycle and `ScopedValue` propagation.
2. Manage a registry of `ConnectionInterceptors`.
3. Manage a registry of `ConnectionInterceptor` instances via `InterceptorRegistry` (`eu.exeris.kernel.core.persistence.InterceptorRegistry`). The shipped Community interceptor (`RlsConnectionInterceptor`) handles RLS session-key publication and schema switching; the registry itself is generic and does not presuppose what a registered interceptor does.
4. Translate database-specific errors into standardized Kernel codes.

**When registration ends (Community).** The engine refuses `registerInterceptor` once the application has
opened a connection. A connection the kernel opens for its own work during the boot does not count: it
goes through `KernelConnections.open`, in the system scope and outside any request session, and is closed
before the host is handed the kernel. So a host can register an interceptor in the boot body, before it
opens a connection. Interceptors run at every checkout, so a pooled connection the boot used gets them
too. With an engine other than
`CommunityPersistenceEngine` that connection comes from `openConnection()` and does end registration. Locked in `CommunityInterceptorRegistrationAfterBootTest` (H2) and
`CommunityInterceptorRegistrationAfterBootPostgresIT` (`integration` tag).

---

## `RowCursor` value contract (ADR-080, since 0.12)

Every accessor answers three questions, and until ADR-080 most of them answered none of the three
out loud: eleven of the thirteen declared no exception at all. Two of the answers are stated and
asserted here; the third is the type domain, which ADR-080 rules and a later change makes executable.

**Column index.** An index outside `[0, columnCount())` throws `IndexOutOfBoundsException` — all
thirteen accessors, uniformly. Only `getInt` and `getSegment` said so before; the rest behaved this
way without declaring it, which is a coincidence and not something an implementor can rely on.

**SQL NULL.** The answer follows the return type rather than the column:

| Accessor | On SQL NULL |
|---|---|
| `getInt`, `getLong`, `getShort`, `getFloat`, `getDouble`, `getBoolean` | throws `NullPointerException` — a primitive has no null to return |
| `getString`, `getBytes`, `getUuid`, `getInstant` | returns `null` |
| `getSegment` | throws `NullPointerException` — a read-only view of nothing is not a segment |
| `getLength` | returns `-1` |
| `isNull` | returns `true` |

`isNull` is the intended pre-check for the primitive accessors, and the reason the NULL rule is worth
stating rather than inferring: a caller reading a nullable column through `getLong` gets an exception
on a value that is not an error, and the fix is a different call, not a catch.

**Type domain.** What a converting accessor accepts, and what it does outside that set, is ruled by
[ADR-080](../adr/ADR-080-rowcursor-value-contract.md) over the measured set in
[`docs/rowcursor-type-set.md`](../rowcursor-type-set.md). `getString` is total over Tiers A and B and
refuses outside them with `EX-PERS-5008`; a mismatched typed accessor widens where widening is
lossless and throws where it is not.

The refusal reads the **declared type name**, never a JDBC type code and never an OID range. That is
not a stylistic preference — measured through pgjdbc, `bool` (rendered) and `bit` (refused) are both
reported as `Types.BIT`, so the code cannot separate them, and a native `enum` arrives as
`Types.VARCHAR` under the application's own type name, so only the name catches it. It is also a
property of the **column, not the row**: a SQL NULL in an unsupported column refuses, because `null`
would report "no value here" when the truth is "this column cannot be rendered".

### The rendering guarantee is scoped to PostgreSQL

ADR-080 §2 contracts *the server's* `<type>_out` rendering, over a set measured on PostgreSQL. That
does not travel: H2 in PostgreSQL compatibility mode renders `bool` as `TRUE` where PostgreSQL
renders `t`, and names its types in SQL-standard spellings (`CHARACTER VARYING`) sharing no
vocabulary with the measured set. So the Community driver applies the guarantee — and the refusal
that gives it an edge — on PostgreSQL connections, detected once per result set. On any other engine
`getString` remains the JDBC pass-through it has always been, with no §2 promise attached.

Stated here rather than left implicit, because the alternative readings are both worse: enforcing the
allow-list everywhere would refuse every column on an engine whose names were never enumerated, and
promising the rendering everywhere would be a guarantee the driver provably cannot keep.

**TCK:** `AbstractRowCursorTck` — index and NULL groups, every binding, default build.
`AbstractRowCursorTypeSetTck` — the rendering and refusal contract, bound only against PostgreSQL 17
(`CommunityRowCursorTypeSetIT`, `@Tag("integration")`), since two rows of the set are gated above
PostgreSQL 16.

---

## Statement parameters

A parameter is addressed by its number: `$1` is index 0, wherever it stands and however often it
appears. One `bind*` call supplies every appearance. The numbers run from `$1` with no gap; a gap is
refused with `EX-PERS-5003`.

Community translates `$N` to the JDBC `?` marker at `prepare`. SQL that writes `$1, $2, …` once each
in ascending order is translated marker for marker and keeps no map; any other numbering carries a
map from JDBC position to parameter number, and a `bind*` call sets each position of its number. A
statement with `$N` placeholders cannot also carry a `?` parameter marker, which has no number, and is
refused with `EX-PERS-5003`; `??`, the PostgreSQL driver's escape for the `?` operator, is not a marker.
Placeholders inside string literals, quoted identifiers, comments and dollar-quoted bodies are text.

**TCK:** `AbstractPersistenceStatementTck`, bound by Community on H2 (default build) and on
PostgreSQL (`CommunityPersistenceStatementIT`, `@Tag("integration")`).

---

## Multi-Tenancy Isolation Strategies

Exeris supports three levels of physical isolation, resolved transparently through the `StorageContext`:

| Strategy                | Mechanism                     | Target Use-Case                        |
|:------------------------|:------------------------------|:---------------------------------------|
| **Shared Schema (RLS)** | `set_config('exeris.tenant_id', value, false)` — session-scoped, not transaction-local | Standard SaaS, High-Density |
| **Dedicated Schema**    | `SET search_path TO [schema]` | Professional Tier, easier migrations   |
| **Dedicated Database**  | Dynamic DataSource Routing    | Maximum physical isolation             |

**`SEPARATED_SCHEMA` requires `persistence.rlsEnabled=true`.** `search_path` is set by
`RlsConnectionInterceptor`, which the `persistence` subsystem registers only under that key (default
`true`). The strategy arrives with each `StorageContext`, so the Community engine checks the
precondition when a connection is opened, not at boot: under this strategy it refuses with
`EX-PERS-5006` when the key is `false`, whatever interceptors were registered by hand, and when the
key is `true` with no `ConnectionInterceptor` registered. The refusal comes before any pool is touched
and before the request session is consulted, and the cause names the strategy and what is missing, the
key or a registered interceptor. The request
session's contextless acquire is refused the same way under an ambient `SEPARATED_SCHEMA` context. An
engine built directly, outside the subsystem, registers `RlsConnectionInterceptor` itself. The refusal
with the key `false` is an SPI obligation of every engine (`AbstractSeparatedSchemaPreconditionTck`).

**`persistence.rlsEnabled` is `true` unless it is set.** Before the Community engine registers
`RlsConnectionInterceptor` it writes both session keys and reads them back, once, on the shared pool. A
database that fails this is refused at boot with `EX-PERS-5001`, and the cause names the key. H2 fails it:
its PostgreSQL mode accepts `set_config` and stores nothing. Set the key to `false` for such a database;
the testkit fixtures do so unless the system property is set. A dedicated datasource is not checked. With
the key `true`, each connection acquisition runs one `set_config` statement and one `SET` or `RESET
search_path`; their cost has not been measured.

The Mechanism column is what each strategy adds, not all it issues. **Every strategy publishes both
`exeris.tenant_id` and `exeris.shared_scope` on connection acquisition**, in one `set_config` statement,
whether or not its own isolation reads them — and publishes `""` when the context declares none. Both
names are published as constants on the persistence SPI (`ConnectionInterceptor.SESSION_KEY_TENANT_ID`,
`SESSION_KEY_SHARED_SCOPE`) so a generator or migration tool can reference them instead of retyping
them: a policy naming a key the runtime never publishes sees it absent on every statement, and the
reference policy's raising tenant arm then fails every statement against the table.

**Publishing the keys is the kernel's half; enforcing them is the deployment's, and `ENABLE` alone
does not enforce.** The kernel ships no RLS policy and cannot introspect one. A conforming policy —
the canonical example is in `RlsConnectionInterceptor`'s javadoc — must `ALTER TABLE … ENABLE ROW LEVEL
SECURITY` **and** `FORCE ROW LEVEL SECURITY`, because PostgreSQL exempts a table's owner from its own
policies unless the table is forced. An application connecting as the role that owns its tables (the
default in every quick-start) otherwise gets a policy that is enabled, listed in `pg_policies`, and
never applied: no error, and other tenants' rows in every read.

**A role that bypasses RLS is refused (ADR-012 §4c.4, since 0.13).** A role with `SUPERUSER` or
`BYPASSRLS` skips every policy, `FORCE`d ones included, so isolation would rest on application code
alone. When `RlsConnectionInterceptor` is registered, the Community engine reads its role's `pg_roles`
row once per pool and refuses a bypassing role with `EX-PERS-5009` (`providerName`, `roleName`,
`attribute`). The remedies are `ALTER ROLE … NOSUPERUSER NOBYPASSRLS` or the explicit consent
`persistence.rlsAllowBypassRole=true`, which turns the refusal into an ERROR log line and a
`eu.exeris.kernel.persistence.RlsBypassRole` JFR event on every boot. The check covers PostgreSQL only
(detected through the driver's product name). It runs at registration, after migrations and pool
warm-up, which therefore run as the connecting role; the kernel's own tables carry no policy. Tenant
pools share the shared pool's credentials and are covered by its probe. A dedicated pool may carry other
credentials, so it is probed before it is first used and refused at its first request, and the refusal is
remembered. A probe that cannot run is refused with `EX-PERS-5001`, even with the consent. Not detected:
a later `SET ROLE`, and the table-owner exemption of a table that is not `FORCE`'d.

**A dedicated pool is built on first use, once per datasource key.** Requests that arrive during the
build wait for it and share its pool or its failure. Other datasource keys, tenant pools, the shared
pool and `close()` do not wait for it, and a build that ends after the engine has closed closes its
pool and throws `IllegalStateException`. A failed build is not remembered, so the next request tries
again. The pool is named `exeris-community-dedicated-<key>`.

**The first connect is bounded, separately from `connectionTimeoutMs`.** A PostgreSQL datasource that
sets no `loginTimeout` of its own gets 10 seconds; one in the URL wins over one in the datasource's
properties. The driver's limit covers connecting only, not queries on an established connection. A
request waiting for another's build gives up 2 seconds after that limit with `EX-PERS-5002`, as it
does if its thread is interrupted (the interrupt flag stays set), and `close()` releases it at once.
Other drivers get no property, so their building request is bounded only by the driver, and requests
waiting for it give up after 12 seconds. pgjdbc abandons a connect that outlives `loginTimeout`
without closing it: against a server that stays silent, each attempt leaves one driver thread and
socket behind until the server drops the connection.

### Writes pin the scope tag (ADR-012 §4c.2, since 0.13)

The reference owner policy pins the shared-scope tag of a written row as well as its owner, so a row's
own column never grants visibility that no verified token carried:

```sql
ALTER TABLE table_name ENABLE ROW LEVEL SECURITY;
ALTER TABLE table_name FORCE  ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON table_name
  USING (tenant_id = (SELECT public.exeris_required_setting('exeris.tenant_id')))
  WITH CHECK (tenant_id = (SELECT public.exeris_required_setting('exeris.tenant_id'))
              AND COALESCE(shared_scope, '') IN ('', current_setting('exeris.shared_scope', true)));

CREATE POLICY shared_scope_read ON table_name FOR SELECT
  USING (shared_scope = NULLIF(current_setting('exeris.shared_scope', true), ''));
```

- **Scoped by token only.** A written row is tenant-private or carries the scope the request published;
  an insert or update tagging a row with any other scope fails, and so does tagging a row from a request
  that published no scope.
- **`''` and `NULL` are always admissible.** Both are tenant-private; `NULL` needs a nullable tag column,
  and `COALESCE` is what keeps a `NULL` tag from evaluating the check to `NULL`.
- **Un-sharing is admitted.** An owner may re-tag its own row to `''` from a request that does not carry
  the row's scope, because narrowing visibility widens nothing.
- **Keeping a tag from a request without the scope is refused.** `WITH CHECK` sees only the new row, so
  an owner whose request lacks scope `S` cannot update a row tagged `S` and leave the tag in place.

Moving a row from a scope the request does not hold into the scope it publishes is admitted by this
policy, for the same reason. A per-deployment trigger comparing old and new rows can refuse both that
and the keep-tag case; the kernel ships no such trigger, and the matrix TCK pins neither.

The tenant arm shown is the `TEXT` form, and it calls the function the next subsection defines. Update
`tenant_isolation` on an existing deployment with `ALTER POLICY` (see `MIGRATION.md`).

#### On `uuid` columns

A `uuid` owner and a `uuid` tag column take this form of the same two policies:

```sql
ALTER TABLE table_name ENABLE ROW LEVEL SECURITY;
ALTER TABLE table_name FORCE  ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON table_name
  USING (tenant_id = current_setting('exeris.tenant_id', true)::uuid)
  WITH CHECK (tenant_id = current_setting('exeris.tenant_id', true)::uuid
              AND (shared_scope IS NULL
                   OR shared_scope = NULLIF(current_setting('exeris.shared_scope', true), '')::uuid));

CREATE POLICY shared_scope_read ON table_name FOR SELECT
  USING (shared_scope = NULLIF(current_setting('exeris.shared_scope', true), '')::uuid);
```

- **`NULL` is the only private tag.** A `uuid` column cannot hold `''`, so the check has no `COALESCE`.
  A published scope `S` admits a row tagged `NULL` or `S`; a request that published no scope admits
  `NULL` only; re-tagging to `NULL` is admitted, so un-sharing works as on `TEXT`.
- **The `TEXT` tag check does not transfer.** Installing `COALESCE(shared_scope, '') IN ('', ...)` on a
  `uuid` column fails at `CREATE POLICY`, before any write: PostgreSQL casts the `''` literal to `uuid`
  and answers SQLSTATE `22P02`, `invalid input syntax for type uuid: ""` (measured on PostgreSQL 16).
- **The tenant arm is the unguarded cast.** `''` is not a uuid, so a tenant-less context raises `22P02`,
  reported as `EX-PERS-5003`, with no helper function. Guarding it with `NULLIF(..., '')` makes a
  tenant-less read return an empty result, which the matrix refuses; a tenant-less write is refused
  either way, because the guarded arm yields `NULL` and the check fails with `42501`.
- **A published scope that is not a uuid fails closed.** Every row the policy evaluates raises `22P02`.
- **Bound by** `CommunityPersistenceSharedScopeUuidIT`, which runs `AbstractSharedScopeAccessMatrixTck`
  on `uuid` keys and binds them with `PersistenceStatement.bindUuid`, without a SQL cast.

### An absent tenant raises (ADR-012 §4c.3, since 0.13)

The kernel publishes `exeris.tenant_id` as `''` for a context that declares no tenant
(`ImmutableStorageContext.GLOBAL`, a `permitAll()` route, `TransactionOrchestrator`'s default) and does
not refuse such a context: most of them touch no scoped table, and the kernel cannot tell which
statements will. What `''` yields is the policy's decision, and the reference policy decides that a
statement against a scoped table **fails** rather than returning an empty result. A mis-scoped read
that looks like a read of an empty table is the failure this rules out, and so is a tenant-less write
that a plain `tenant_id = current_setting(...)` check admits as a row owned by the empty tenant, which
every later tenant-less request reads back.

On a `TEXT` tenant column the deployment installs this function. The kernel does not install it:

```sql
CREATE FUNCTION public.exeris_required_setting(key text) RETURNS text
  LANGUAGE plpgsql STABLE AS $$
DECLARE v text := current_setting(key, true);
BEGIN
  IF v IS NULL OR v = '' THEN
    RAISE EXCEPTION 'session key % is not published', key USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN v;
END $$;
-- USING / WITH CHECK (tenant_id = (SELECT public.exeris_required_setting('exeris.tenant_id')))
```

- **The policy names the function with its schema.** A session's `search_path` can put a schema the
  tenant role writes to ahead of `public` (the SEPARATED_SCHEMA strategy sets `<schema>, public`), and an
  unqualified name would resolve to whatever function of that name the role created there. Install it
  where the tenant role cannot create objects, and reference it qualified.
- **The failure is `EX-PERS-5003`** with SQLSTATE `42501` and a message that names the key.
- **On a `uuid` column the unguarded cast does the same job:**
  `tenant_id = current_setting('exeris.tenant_id', true)::uuid` raises
  `invalid input syntax for type uuid` on `''`, reported as `EX-PERS-5003`. Do not guard the cast with
  `NULLIF(..., '')`: that turns the error back into an empty result.
- **The shared-scope arm does not raise.** An absent scope is the legitimate tenant-private request, so
  `NULLIF(current_setting('exeris.shared_scope', true), '')` matches nothing.
- **Kernel-owned tables are unaffected.** They carry no policy, so system paths that touch only them
  never meet the function.
- **Conformance.** Raising is a MUST for a policy that claims conformance, not a deployment choice:
  `AbstractSharedScopeAccessMatrixTck` and `PersistenceIsolationLeakTck` each assert that a read and a
  write from a tenant-less context fail with `EX-PERS-5003`, with a control that succeeds under a tenant.
- **A read of a table with no rows does not raise.** The function runs when a row is evaluated, so a
  `SELECT` that reaches none returns an empty result. A tenant-less `INSERT` always raises, because
  `WITH CHECK` is evaluated for the new row. A zero-row `UPDATE` or `DELETE` has not been measured.
- **Not measured.** The uncorrelated `(SELECT ...)` is meant to let the planner evaluate the function
  once per statement rather than per row; neither that nor its cost has been measured.

Placement decides which connection a request lands on; it does not decide what the previous borrower
left in the session. `set_config(..., false)` is session-scoped, so with `persistence.perTenantPooling`
at its default of `false` a Dedicated-Schema request is served from the pool a Shared-Schema request
last used. Skipping the tenant key there leaves the predecessor's value in place for any RLS policy on
a table the request touches. The same reasoning is why Shared and Dedicated Database both `RESET
search_path`: a setting a strategy never writes is not a setting it is free to ignore.

---

### Dedicated datasources (`DEDICATED`)

A `DEDICATED` context is served from the datasource that `PersistenceConfig.dedicatedDataSources()`
holds under its `dataSourceKey()`. A key that is absent or not configured fails with `EX-PERS-5006`;
the shared database does not stand in. `AbstractDedicatedRoutingTck` is the contract suite.

**A booted Community kernel has no dedicated datasource.** The `persistence` subsystem reads no
configuration key for `dedicatedDataSources`, so under it every `DEDICATED` context is refused. The map
is available to code that builds the engine itself, through
`PersistenceProvider.createEngine(PersistenceConfig)`.

---

## What a Standalone Statement Commits (since 1.0)

Outside an explicit transaction, a data-modifying statement is committed when its execute method
returns normally, whether it returns a count (`executeUpdate`) or rows (`executeQuery`, such as
`INSERT ... RETURNING`). If the commit fails, the method throws and returns no result. Inside a
transaction nothing is committed before `commit()`.

The Community driver tells a write from a read by the statement text: `INSERT INTO`, `MERGE INTO`,
`DELETE FROM` (unless `delete` follows `SELECT`, `DISTINCT`, `ALL`, a comma or a period, where it is a
column), `UPDATE` other than a `FOR [NO KEY] UPDATE` locking clause, or a `CALL` that opens a
statement. Literals, quoted identifiers and comments are skipped.

| Statement run through `executeQuery`, no transaction | Outcome |
|:--|:--|
| A recognised write, also inside a `WITH` clause or `EXPLAIN ANALYZE` | The whole result is read into heap, without a bound, then committed, at one extra round trip. |
| A plain `SELECT` or `WITH`, `SELECT ... FOR UPDATE` | No commit. The server-side cursor stays. |
| A write the text does not show, such as `SELECT writing_fn()` | Not committed: closing the connection rolls it back without an error. A later standalone write on the same connection commits it. |
| An unquoted column named `update` in a `SELECT` | Treated as a write: one extra commit, result read in full. |

- **`query()` is not read-only.** Each recognised write commits on its own and stays committed if the
  callback throws afterwards. Use `executeManaged` for atomicity and for functions that write.
- **A commit ends earlier cursors.** A standalone result still open on the same connection fails at
  its next fetch from the server, after a commit by `executeQuery` or `executeUpdate`.

---

## Request Session and the Scope Key

One HTTP request is one connection — **on a route that returns promptly**. `CommunityHttpRequestDispatcher`
binds a `PersistenceSessionBox` for the request; the first persistence call acquires a
connection, every later call reuses it, and `box.release()` in the handler's
`finally` returns it to the pool.

### Asking whether a connection is pinned (since 1.0)

`PersistenceEngine.connectionAffinity(storageContext)` answers, without opening anything, whether
`openConnection(storageContext)` on this thread would return the connection pinned to the current
scope. A host that must suspend a transaction uses it to refuse before any inner work runs.

| Answer | Community engine |
|:--|:--|
| `PINNED` | A request session of this engine is bound, and holds no connection yet or holds one under the context's scope key. |
| `INDEPENDENT` | No request session (no request, or a `LONG_RUNNING` route), another engine's session, or another scope key. |
| `UNKNOWN` | The open would fail: closed engine, released request session, a `DEDICATED` key with no datasource, or a context refused for a missing `persistence.rlsEnabled` or interceptor (`SEPARATED_SCHEMA`; `SHARED` with an isolation key while the key is `true`). |

`UNKNOWN` is also the SPI default, so a driver or decorator that does not implement the question is
never read as `INDEPENDENT`. The answer reports pinning, not whether a transaction is open.

### The promise is scoped to `PROMPT` routes (ADR-077, since 0.12)

`PROMPT` is what every `RouteRequirement` factory returns, so a route that declares nothing
gets exactly the paragraph above.

A route that **blocks** can say so — `RouteRequirement.authenticated().longRunning()` — and then no
session is bound at all. Each persistence call acquires and releases through the engine, landing on
the ownership rule every path outside a request session already runs, flow threads included.

The reason is that the promise inverts under blocking. A handler that waits holds its pooled
connection across the wait, while the work it waits on draws from that same pool: hold-and-wait on
one pool, and an availability collapse rather than a slowdown. What the declaration buys is that
nothing pooled is pinned across the block; what it costs is more acquires, and therefore more
`RlsConnectionInterceptor` round-trips, since isolation is re-established per acquisition.

Two consequences worth stating plainly:

- **A `LONG_RUNNING` handle is owning.** Its `close()` is real, not the no-op a request-scoped
  handle hands out, so a missed close is a genuine pool leak. Try-with-resources is not a style
  preference on such a route.
- **The declaration can go stale.** A route marked `LONG_RUNNING` that stops blocking keeps paying
  the extra acquires forever. `eu.exeris.kernel.http.RouteExecution` carries the handler duration on
  every such request so the mismatch is detectable; the kernel deliberately sets no threshold, since
  what counts as "too fast to be blocking" is a deployment's judgement, not the runtime's.

The default does not move until three measurements exist — the acquire-rate multiplier inside
`[1.0×, 3.17×]` counted as reuses crossing a transaction boundary, the interceptor's session-key
cost at that rate, and a saga-benchmark re-run with `ConnectionHold` enabled. ADR-077 records why.

### Measuring how long a connection is actually held (since 0.12)

Two JFR events cover the pool, and it is worth knowing which question each answers.
`eu.exeris.kernel.persistence.ConnectionAcquire` carries `acquireLatencyNs` — the time spent
*getting* a connection. `eu.exeris.kernel.persistence.ConnectionHold` is emitted when the connection
goes back to the pool and carries `holdDurationNs` — the time it was *kept*.

The second exists because the first has no counterpart on the release side, and the only hold
measurement the kernel had came from `RequestSessionLifecycleEvent`, which is emitted from
`PersistenceSessionBox` and nowhere else. A caller with no request session — a flow step on a bare
virtual thread, a scheduled job, the migration runner — produced an acquire event and then nothing.
That made pool residency for background work unmeasurable, and it made the *absence* of session
events on those threads look like a finding when it is a property of where the instrument sits.
`ConnectionHold` is emitted at the pool return itself, so every acquire has a matching hold whoever
asked.

Three fields make the residency apportionable and say how it ended. `withinRequestScope` and
`acquiredOnVirtualThread` are sampled **at acquire**, not at release — the returning thread is not
necessarily the acquiring one:

| Field | Meaning |
|---|---|
| `withinRequestScope` | A request session was in scope on the acquiring thread. **Not an ownership claim** — a deliberate `openPhysical()` inside a request reads `true`, which is right for apportioning residency and wrong as a statement about who owns the connection. |
| `acquiredOnVirtualThread` | The acquiring thread was virtual. Background work in this kernel runs virtual, so `withinRequestScope=false` with `acquiredOnVirtualThread=true` is the flow-step signature. |
| `discarded` | The connection was **evicted, not returned**. A pool eviction reaches the same `close()` a healthy return does, so without this flag the two are the same event. The eviction path this kernel actually takes is `discardAfterInterceptorFailure` — a `ConnectionInterceptor` threw, so the connection is thrown away because the RLS session keys could not be published. Reported as an ordinary hold, a burst of those reads as a burst of very short *healthy* returns. |

Both events are single-phase and hand their `commit()` to a platform thread through `JfrCommitGate`:
a hold spans arbitrary caller work, so the release nearly always follows a park/remount, which is
exactly the condition that makes a carrier-bound `EventWriter` flush a stale buffer.

The box keys that session by a **scope key** taken from the request's
`StorageContext`: `isolationKey`, `schemaName`, or `:dedicated:<ds>` per
strategy, and `shared` when none is declared. A call whose scope key does not
match the session's is refused (`BYPASS_SCOPE_MISMATCH`) and takes its own
connection. That refusal is deliberate: a request genuinely addressing a
second tenant must not be served the first tenant's session.

**Both `openConnection()` overloads MUST derive that key from the same source.**
The no-arg overload resolves `KernelProviders.storageContextOrSystem()` and
delegates to the context overload; it does not key the session `shared` on its
own. Two overloads deriving the key from different sources would have consequences
beyond connection counts:

- Any request touching both overloads would mismatch by construction. A Saga does:
  the flow snapshot store, the outbox adapter and the event log all call the
  no-arg overload while repositories arrive through the context one.
- A bypass connection would run **no** `ConnectionInterceptor`. `RlsConnectionInterceptor`
  publishes its keys with session-scoped `set_config(..., false)`, which
  survives pool checkin, so that connection would arrive carrying the *previous
  borrower's* tenant: a cross-tenant read under RLS, and a write judged by the
  wrong `WITH CHECK`.

The second point is why this is an isolation rule rather than a pooling
optimisation. `CommunityRequestScopeBypassIsolationIT` pins it: two pooled
connections primed under `tenant-a`, one `tenant-b` request, and the connection
its second call receives must report `tenant-b`, see only `tenant-b` rows, and
run on the same backend as its first call.

## Admission Control & Backpressure Integration

### Overview

The Persistence subsystem provides **SPI-level admission control** to prevent thread starvation in high-concurrency scenarios. This is enforced via the `PersistenceEngine.canServiceRequest()` method, which is called by the HTTP layer before creating a session box.

### Design: No Starvation Contract

```java
/**
 * Query whether this engine can service a new request without thread starvation.
 * Called by the HTTP layer to implement admission control.
 *
 * Sheds (returns false) when admitting would exceed the No-Waste-Compute latency
 * bound — i.e. under a queue deep enough that the expected acquire wait is unbounded —
 * or when the engine is shutting down. The exact shed trigger is tier/config-defined.
 */
boolean canServiceRequest();
```

### Recalibrated semantics (ADR-035)

Prior to ADR-035 the Community gate shed on the *first* queued acquire (`idle==0 && queued>0`)
or at `active/max ≥ 0.90`. On a CPU-constrained profile the adaptive pool collapses to ~2
connections, so a modest client burst tripped the gate and shed the overwhelming majority of an
otherwise trivial workload as `503` (a real benchmark regression vs v0.5, which queued briefly
and returned 0 errors).

The gate now admits while pending acquires stay within a **pool-size-scaled allowance** and sheds
only once the queue is genuinely deep:

```
allowance = ceil(maxPoolSize × queueDepthAllowanceRatio)   // default ratio 8.0
shed (full/saturated pool) ⇔ pendingAcquires > allowance
```

A full pool with no (or a shallow) queue is **admitted** — the request queues briefly on the
connection-acquire path. This restores availability on small pools while keeping backpressure for a
genuinely deep queue. Setting `queueDepthAllowanceRatio=0` recovers the strict pre-035 behavior.

### Tunable thresholds (`persistence.admission.*`)

| Key | Default | Meaning |
|---|---|---|
| `persistence.admission.queueDepthAllowanceRatio` | `8.0` | pending acquires tolerated per unit of pool size before shedding; `0` = strict pre-035 |
| `persistence.admission.hardSaturationThreshold` | `0.90` | `active/max` at which a queued pool sheds |
| `persistence.admission.guardBandThreshold` | `0.85` | early-fairness band entry ratio |
| `persistence.admission.fairnessStressThreshold` | `0.90` | fairness ratio declaring sustained stress |
| `persistence.admission.fairnessQueueDepthThreshold` | `1` | queue depth considered for fairness stress |
| `persistence.admission.earlyGuardBandHeadroomRatio` | `0.15` | headroom fraction for early guard-band reject |
| `persistence.admission.earlyGuardBandHeadroomCap` | `3` | absolute cap on the early guard-band window |

**Resolution and reload:** `CommunityAdmissionConfig.CURRENT` is a `@Dynamic` `volatile` field,
resolved from `persistence.admission.*` at bootstrap by `CommunityPersistenceSubsystem`, which also
registers a watch callback that re-resolves the record. The Community `ConfigProvider` reads system
properties and environment variables only, and the callback re-reads through it, so in practice the
thresholds are fixed for the life of the process. The callback is registered with `KernelConfigRegistry`
(through `RegistryBackedConfigProvider`) for the exact key `persistence.admission` in `persistence.json`,
so it fires only when that file changes a line keyed exactly `persistence.admission`; editing a
`persistence.admission.<name>` threshold in the file does not fire it, whatever provider is bound. The thresholds live entirely in Community (`CommunityAdmissionConfig`) — no SPI
field is added, so The Wall is untouched.

### HTTP Integration: 503 Service Unavailable

When `canServiceRequest()` returns false, the HTTP processor responds with:
```
HTTP/1.1 503 Service Unavailable
Retry-After: 1
Content-Length: 0
```

This prevents:
- Unbounded thread creation
- Connection pool queue buildup beyond the allowance
- Cascading latency spikes (fairness inversion)

### TCK Compliance

`AbstractPersistenceEngineAdmissionControlTck` verifies the **cross-tier** invariants only
(shedding on a forming queue is a tunable tier policy, not a universal contract):
- Returns true when the pool has idle capacity
- Returns false (or throws) after engine shutdown
- Decision is non-blocking and consistent in the same state
- Decision flips to admit when capacity is released
- Zero-allocation on hot path (JFR verified)

Tier-specific shed thresholds (strict reject machine; recalibrated small-pool admit / deep-queue
shed) are covered by the Community admission tests.

---

## Error Codes

> **Source of truth:** `KernelErrorCodes.java` in `exeris-kernel-spi`. The `rawArgs` binary layout is defined
> in the Javadoc of each constant and must not diverge from this table.

| Code           | Meaning                          | Glass-Box Payload (`rawArgs`)                                     |
|:---------------|:---------------------------------|:------------------------------------------------------------------|
| `EX-PERS-5001` | Provider Bootstrap Failure       | `[0] String providerName, [1] String sanitizedConnectionUrl`      |
| `EX-PERS-5002` | Connection Pool Exhausted        | `[0] String providerName, [1] long timeoutMs, [2] int activeConns`|
| `EX-PERS-5003` | Query Execution Failure          | `[0] String sqlState, [1] String detail`                          |
| `EX-PERS-5004` | Authentication Failure           | `[0] String authMechanism, [1] String serverMessage`              |
| `EX-PERS-5005` | Persistence Transport Failure    | `[0] String transportName, [1] long fd, [2] int errno`            |
| `EX-PERS-5006` | Interceptor failed, or the engine cannot apply the context's isolation as configured | `[0] String interceptorClass` (failing or required), `[1] String isolationKey` |
| `EX-PERS-5007` | No Provider on Classpath         | `[0] String message` — **Fatal:** add a persistence provider implementation jar |
| `EX-PERS-5008` | RowCursor Type Outside Accessor Domain (since 0.12, ADR-080 §2) | `[0] String declaredTypeName, [1] Integer columnIndex, [2] String accessor` |
| `EX-PERS-5009` | Role Bypasses Row-Level Security (since 0.13, ADR-012 §4c.4) | `[0] String providerName, [1] String roleName, [2] String attribute` |

**Privacy note for `EX-PERS-5001`:** The `sanitizedConnectionUrl` field MUST have the `user:password@` userinfo
segment stripped before capture. Emitting raw credentials constitutes a CWE-532 violation. See
`KernelErrorCodes.EX_PERS_5001` Javadoc for the canonical enforcement comment. A failed role probe of a
dedicated pool puts `dedicated datasource <key>` in that field and no part of the URL, because query
parameters can carry credentials.

**Lifecycle note for `EX-PERS-5006`:** A connection an interceptor failed on MUST NOT be returned to the pool.
The engine must discard it immediately to prevent a poisoned connection from serving future requests. A refusal
for configuration, such as `SEPARATED_SCHEMA` while `persistence.rlsEnabled` is `false`, hands out no connection.

---

## Code Examples

### 1. Agnostic Interceptor API (SPI)

Persistence does not know about Security. It only provides the "slot" for isolation logic.

```java
package eu.exeris.kernel.spi.persistence;

@FunctionalInterface
public interface ConnectionInterceptor {
    void onConnectionAcquired(PersistenceConnection connection, StorageContext storageContext);
}
```

### 2. StorageContext — The Atheist Bridge (SPI)

The context that drives isolation without knowing any business or security details.

```java
package eu.exeris.kernel.spi.security;

public interface StorageContext {
    Optional<String> isolationKey();
    IsolationStrategy strategy();
    Optional<String> schemaName();
    Optional<String> dataSourceKey();
    default Optional<String> sharedScopeKey() { return Optional.empty(); }
    default Map<String, String> attributes() { return Map.of(); }
}
```

> **Note:** StorageContext is defined in the Security SPI by design (The Wall) — Persistence only consumes it; it has no definitional role in the Persistence SPI.

### 3. Clean Imperative Repository (L2/L3 Layer)

No reactive wrappers. Pure, thread-safe, and debuggable. The `StorageContext` is injected into the DB connection
automatically by Core — the business layer never touches it.

```java
public class OrderService {
    private final OrderRepository repository;

    @Transactional
    public void placeOrder(Order order) {
        repository.save(order);
    }
}
```

### 4. Fail-Fast on Missing Provider (Core Bootstrap)

Simplified from `PersistenceBootstrap.load` — the real bootstrap selects the highest-`priority()`
provider rather than the first one `ServiceLoader` happens to yield, but the fail-fast shape and
exception are exactly this:

```java
PersistenceProvider provider = BootstrapProviderSelector.loadHighestPriority(
                PersistenceProvider.class,
                Comparator.comparingInt(PersistenceProvider::priority)
                    .thenComparing(p -> p.getClass().getName()))
        .orElseThrow(() -> PersistenceProviderException.noProviderAvailable(
                "No PersistenceProvider found on classpath. Add a persistence provider jar."
        ));
```

### 5. Transaction Boundary from the Kernel Slot (since 0.13)

Whenever persistence is bootstrapped, the kernel binds a `TransactionalExecutor` over the shared
engine to `KernelProviders.TRANSACTIONAL_EXECUTOR`, next to `PERSISTENCE_ENGINE` and for the same
scope. Code that needs a transaction boundary reads it instead of constructing a
`TransactionOrchestrator` of its own; a constructor parameter remains the way to supply a different
executor, for example in a unit test.

```java
KernelProviders.transactionalExecutor().executeManaged(conn ->
        conn.prepare("INSERT INTO events (id, data) VALUES ($1, $2)")
            .bindString(0, id).bindBytes(1, payload).executeUpdate());
```

The executor retries PostgreSQL `40001` and `40P01` according to
`persistence.transaction.retry.maxAttempts` (default `1`, a single attempt) and
`persistence.transaction.retry.baseDelayMs` (default `50`, doubling per retry). A retry runs the
whole callback again, so enable it only for work whose side effects stay inside the transaction.

### 6. Nested Executor Calls (since 1.0)

An executor call made from inside a managed transaction, on the thread running it and over the same
engine instance, **joins** that transaction. The outcome is the same on a request route, where the
engine pins one connection, and outside one. A managed transaction is `executeManaged`, or
`inReadSession` above `READ_COMMITTED`.

| Nested call | Outcome |
|:--|:--|
| `executeManaged`, `query`, `inReadSession` | Runs on the enclosing connection: no `BEGIN`, no `COMMIT`, no second pool slot, one attempt. |
| An exception leaves a joined call | The transaction is rollback-only. The outermost call rolls back and throws (`25P02`, cause attached), even if the exception was caught. No savepoints. |
| A `RuntimeException` of the callback's own leaves a joined `query()` | The transaction is not marked: caught, it does not stop the commit. A `PersistenceProviderException`, also as a cause, marks it as above. |
| A statement failed and its failure was hidden: caught, or replaced by an exception without the cause | `commit()` refuses the aborted transaction (`25P02`), nested or not, and the outermost call rolls back and throws. |
| A `40001` or `40P01` leaves a joined call | The outermost call retries under its own policy, whether the callback then returns or throws any `RuntimeException`, a wrapper of the failure included. Exhausted, it throws that failure with the callback's exception suppressed. An `Error` propagates as it is, without a retry. |
| Weaker or equal isolation | Joins. |
| Stronger isolation | Refused, `25001`. |
| Read-write `executeManaged` in a read-only transaction | Refused, `25006`. |
| Different `StorageContext` | Refused, `25001`. |
| `execute()` | Refused, `25001`. |

A refusal happens before the nested callback runs and leaves the transaction as it was.

- **`execute()` cannot be joined.** Its work owns `BEGIN` and `COMMIT`, so while that transaction is
  open a nested `executeManaged`, `execute` or isolated read session is refused.
- **A transaction the executor did not begin is left alone.** `execute`, `executeManaged` and an
  isolated read session are refused (`25001`) on a connection that already has one — on a request
  route, the transaction a host or a caller opened on the request's connection.
- **Threads.** A thread started with `Thread.ofVirtual()` or `StructuredScope` does not inherit the
  binding that marks the transaction, so its executor call is independent. A thread that does see the
  binding is refused. A thread that does not, but is handed the owner's pinned connection, is
  refused only for a call that would open a transaction on it (`execute`, `executeManaged`, isolated
  `inReadSession`); `query()` and a `READ_COMMITTED` read session there are unsupported and not
  detected.
- **`openConnection()` is not an executor call.** It returns what the engine returns for the scope,
  joined to nothing. Stores that manage their own connection (flow snapshots, outbox, event log) are
  unaffected by these rules.

Cost on a call that is not nested: one `ScopedValue` lookup, one scope object and one scope binding
per attempt.

---


## Connection Pool Sizing — Loom-First Guidance

Virtual Threads decouple concurrency from OS threads, but JDBC connection pools must remain
**physically bounded** — a connection represents a server-side resource on PostgreSQL, not a JVM
thread. The following guidance applies:

| Factor                         | Recommendation                                                                                                 |
|:-------------------------------|:---------------------------------------------------------------------------------------------------------------|
| **Pool size formula**          | `cores × 2 + effective_spindle_count` (PgBouncer rule). For NVMe-backed PostgreSQL: `cores × 2`. Ignore VT count entirely — pool size is a DB resource limit, not a thread limit. |
| **Typical range**              | 10–50 connections per JVM instance. Do NOT scale pool size proportionally to VT count (millions of VTs with 50 connections = correct; 1M connections = PostgreSQL crash). |
| **Overflow behaviour**         | When pool is exhausted, the JDBC driver blocks the VT (parking, not pinning — see VT Pinning Check below). If the acquisition timeout fires, `EX-PERS-5002` is thrown with `rawArgs[1]=timeoutMs`. |
| **HikariCP minimum config**    | `maximumPoolSize`: bounded (see formula); `connectionTimeout` (`persistence.connectionTimeoutMs`): 250 ms default, and a value below 250 is refused at engine construction; `idleTimeout` (`persistence.idleTimeoutMs`): 600 000 ms default; `maxLifetime` (`persistence.maxLifetimeMs`): 1 800 000 ms default; `keepaliveTime`: 30 000 ms (hardcoded, not operator-tunable); `validationTimeout`: 5 000 ms (hardcoded, not operator-tunable). |
| **Connection validation**      | Stale connections (idle timeout, PostgreSQL failover, `tcp_keepalive_time` breach) are detected via HikariCP's `keepaliveTime` heartbeat. A new connection is acquired transparently. If the pool cannot obtain a connection within `connectionTimeoutMs`: `EX-PERS-5002`. A query-time failure translates by SQLSTATE class, e.g. `08006` (connection failure) to `EX-PERS-5003`. |

> **Anti-pattern:** `maximumPoolSize=1000` in a 10-core Kubernetes pod. This creates 1000 PostgreSQL
> backend processes, each consuming ~5 MB RAM. On a 3-replica deployment that is 3000 backends —
> PostgreSQL will reject connections before any query runs. Always size the pool to the DB server,
> not to the concurrency level of the application.

---

## Database Schema Management — Migration Strategy

The Exeris Kernel **does not manage application schemas**. Schema creation, versioning, and migration
are the responsibility of the application layer or a dedicated migration tool.

> **Exception — internal kernel tables:** The Community tier includes an opt-in migration path
> (`persistence.runMigrations=true`) that executes built-in SQL scripts to create internal kernel
> tables (`exeris_outbox`, `exeris_outbox_dlq`, `exeris_saga_state` since 0.7, `exeris_event_log` since 0.10). This applies only to
> Kernel-owned tables and is explicitly disabled by default. The migration list is maintained in
> `CommunityPersistenceEngine.MIGRATION_RESOURCES`; new internal tables follow the
> `db/migration/V{version}__{name}.sql` naming convention. The runner is intentionally minimal
> (string split on `;`); it is not a Flyway substitute. Application schemas continue to be the
> operator's responsibility (see the recommendation table below).

### Apply-once is the runner's property, not the SQL's (since 0.12, ADR-073)

Re-running every script on every boot is harmless only while every migration is written
`CREATE TABLE IF NOT EXISTS`. The first migration that cannot be written that way breaks it, and
the shapes are ordinary: a data backfill re-applies **silently** (healthy boot, wrong data), a
constraint tightening fails the second boot outright.

`exeris_schema_history` therefore records one row per applied migration — version, script, checksum,
timestamp (`applied_at`). Three rules follow:

| Rule | Behaviour |
|---|---|
| **Apply-once** | A version already in the ledger is skipped, not re-run. |
| **Fail closed on drift** | A version in the ledger whose file now hashes differently **refuses the boot**. The database no longer matches the code, and warning-and-continuing is what makes a drifted database look healthy. Remedy: restore the file, or delete the row if the change is known to be applied already. |
| **One transaction per migration** | The ledger row is committed with the migration's own statements, so the ledger cannot claim something the database lacks. A failure at migration 4 keeps 1–3 applied *and recorded*, and the next boot resumes at 4. |

A refused boot also emits `eu.exeris.kernel.persistence.SchemaMigrationRefused` — version, script, and
**both** checksums — so an operator can see which migration and which direction without reading the
exception. Comparing the recorded checksum against another deployment tells a local edit from a bad
artefact.

The checksum folds `\r\n` to `\n` and normalises nothing else — without that, a checkout on Windows
refuses every boot with nothing wrong; with more, an edit could slip past.

The ledger table is created with `IF NOT EXISTS` and is deliberately not recorded in itself: it is
the one piece of schema whose creation must stay idempotent.

**Existing databases baseline themselves on first boot.** With no ledger the runner sees every
version as unapplied and runs the set; the guards make it a no-op and the ledger is then correct.
That works *because* the current scripts are idempotent — the property being retired — so it is a
one-time debt, not a mechanism.

**Not covered:** concurrent boot of multiple nodes (two kernels can both see an empty ledger; no lock
is taken, unchanged from before and tracked with the cross-node coordination seam), repair/baseline
tooling, out-of-order versions, and down-migrations.

| Concern                             | Recommendation                                                                                           |
|:------------------------------------|:---------------------------------------------------------------------------------------------------------|
| **Initial schema creation**         | Use Flyway or Liquibase, executed before the Exeris Kernel boots (K8s `initContainer` pattern).          |

---

## Transactional Outbox — Poison Message Handling

The Transactional Outbox guarantees at-least-once delivery. "Poison messages" — events that consistently
fail delivery to the broker regardless of retries — must be handled explicitly.

### Retry Policy

Retry is per-event, inside `OutboxBatchFlusher.retryEntry`, and runs only after the batch-level
`brokerPort.publish()` call reports that event as failed (or throws). The backoff is **linear**,
not exponential — `pollIntervalNanos × attempt` between attempts — and both the attempt budget and
the interval are `OutboxOrchestrator.Builder` fields with no bound config key wiring them to
`ConfigProvider` today (`CommunityEventEngine` sets only `batchSize` from config; `maxRetries` and
`pollIntervalNanos` stay at their builder defaults):

| Builder field | Default | Meaning |
|:---|:---|:---|
| `maxRetries` | `5` | per-event retry attempts before the entry is routed to the DLQ |
| `pollIntervalNanos` | `100_000_000` (100 ms) | also the retry backoff unit — attempt *n* waits `100 ms × n` |

With both at default, a failed event is retried 5 times with waits of 100/200/300/400/500 ms
(1.5 s total) before falling through to the DLQ.

### Dead Letter Queue (DLQ)

After the retry budget is exhausted, or a retry attempt raises an unhandled `RuntimeException`, the
record is moved atomically (`INSERT` into `exeris_outbox_dlq`, `DELETE` from `exeris_outbox`, one
transaction) and removed from the main outbox. A JFR event named `eu.exeris.kernel.core.events.jfr.OutboxDlqEvent`
is committed with fields `eventType` (the entry's registry ordinal as a decimal string),
`streamIdHigh`/`streamIdLow` (the aggregate stream UUID), `reason` (`"max retries exhausted"` or the
triggering exception's message), and `retryCount` (the *configured* limit, not necessarily the
attempts actually made).

**DLQ schema** (created by the same opt-in, ledger-tracked migration as `exeris_outbox` — see
*Database Schema Management* above, not a separate auto-create):

```sql
CREATE TABLE IF NOT EXISTS exeris_outbox_dlq (
    id             UUID PRIMARY KEY,
    stream_id      TEXT NOT NULL,
    event_type     TEXT NOT NULL,
    payload        BYTEA NOT NULL,
    occurred_at    BIGINT NOT NULL,
    failure_reason TEXT NOT NULL,
    moved_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW()
);
```

There is no `tenant_id` column — consistent with the Tenant-Atheist design: the outbox tables are
Core-owned kernel tables and carry no notion of tenant.

**Operator recovery:** Inspect `exeris_outbox_dlq` and either re-queue records manually
(`INSERT INTO exeris_outbox SELECT ... FROM exeris_outbox_dlq WHERE id = ?`) or discard them after
root cause analysis. There is no automatic re-queue from DLQ — this is intentional to prevent
infinite retry storms.

---

## Testing Strategy

### Unit Tests

- `StorageContext` resolution logic (key extraction from `PrincipalContext` bridge in Core orchestration).
- `InterceptorRegistry` execution order (registration, sealing, call order).
- `EX-PERS-5006` is thrown on interceptor failure and the connection is NOT returned to the pool.

### Integration Tests (TCK)

- **Isolation Leak Test:** Verify that `isolationKey` A cannot see data belonging to `isolationKey` B.
- **VT Pinning Check:** Verify that the JDBC driver does not pin the Carrier Thread under heavy I/O
  (`CarrierPinnedEvent` must not fire during standard query execution).
- **Outbox Durability:** Events are committed only if the main transaction succeeds; rolled back otherwise.
- **Pool Exhaustion:** `EX-PERS-5002` is thrown with correct `rawArgs` when all connections are in use.
- **No Provider:** `EX-PERS-5007` is thrown at bootstrap when no `PersistenceProvider` is on the classpath.

**TCK abstract class set (11 named here):** `AbstractPersistenceEngineTck`, `AbstractDedicatedRoutingTck`, `AbstractPersistenceProviderTck`, `AbstractPersistenceEngineAdmissionControlTck`, `AbstractOutboxGuaranteeTck`, `AbstractEventStoreTck`, `AbstractEntityCodecTck`, `PersistenceCarrierPinningTck`, `PersistenceIsolationLeakTck`, `PersistenceZeroAllocTck`, `AbstractRowCursorThroughputBenchmark` (JMH, lives in `tck/perf`, not `tck/contract/persistence`). The `tck/contract/persistence` package itself holds 18 `*Tck` classes; eight are not named above: `AbstractConnectionInterceptorInitTck`, `AbstractNestedTransactionTck`, `AbstractRowCursorTck`, `AbstractRowCursorTypeSetTck`, `AbstractRlsBypassRoleCheckTck`, `AbstractSeparatedSchemaPreconditionTck`, `AbstractSharedScopeAccessMatrixTck`, `AbstractTransactionalExecutorTck`.

---

## Summary

The Persistence subsystem is the "Atheist" engine of the Exeris Kernel. By decoupling data access from business
identity via `StorageContext`, leaning into Virtual Threads for lock-free blocking I/O, and delegating integrity
enforcement to PostgreSQL's native RLS, it provides a simple, hyper-fast, and extremely flexible storage layer.
Together with the Security subsystem (Citadel), it forms the **L1 Integrity Barrier** — the boundary that guarantees
no unauthorized data ever reaches the application layer and no unguarded mutation ever reaches persistent storage.

---

## Owning ADRs

- [ADR-012](../adr/ADR-012-security-trust-model-upgrade-for-resource-server-validation-and-fail-closed-runtime.md) — Security Trust Model Upgrade (row-level-security reference policy, bypass-role boot check)
- [ADR-022](../adr/ADR-022-persistence-spi-extension-instant-binders.md) — Persistence SPI Extension — Instant Binders and Readers
- [ADR-035](../adr/ADR-035-persistence-admission-control-tunability.md) — Persistence Admission Control Tunability and Small-Pool Recalibration
- [ADR-073](../adr/ADR-073-schema-history-ledger.md) — The migration runner gets a schema-history ledger, and stops relying on every migration being idempotent
- [ADR-077](../adr/ADR-077-route-declared-connection-lifetime.md) — A route declares how it executes, and the dispatcher draws the connection consequence
- [ADR-080](../adr/ADR-080-rowcursor-value-contract.md) — `RowCursor` states what it returns, and refuses what it cannot

## Stability

This subsystem's SPI surface (`eu.exeris.kernel.spi.persistence.*`) is classified **stable** in the
[SPI Stability Matrix](../stability-matrix.md). See the matrix for the semver policy and TCK
coverage status.
