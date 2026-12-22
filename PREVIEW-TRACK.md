---
title: "The `preview` line"
type: reference
visibility: public
owning-repo: exeris-kernel
status: active
last-verified: 2026-08-13
---

# The `preview` line

This branch is **not** a research fork and **not** an adapter. It is the *intended future `main`*:
the richer kernel, built on the newest JDK, which converges into the default line at the LTS where
the features it exercises reach GA. `main` is its **preview-clean cut**, not the other way round.

Cut from `development/0.11.0` at `e9f5aefe`, deliberately **before** the ADR-066 substitution slice
(#301) landed — the GA `StructuredScope` layer is `main`'s downgrade artefact and would be dead code
here, where `StructuredTaskScope` is the mechanism.

## What `0.12.0-preview` contains

**The milestone itself is the distributed line's, and it is not restated here.** Read
[`docs/release/v0.12.0-release-notes.md`](docs/release/v0.12.0-release-notes.md) for what v0.12
delivered; every word of it applies to this artifact too, because this line carries the same
subsystems, the same SPI, and the same fixes.

This document is the **delta**, and only the delta: what differs is the table below, the
`StructuredTaskScope` sites the default line substituted away, the JEP 401 value-class modifiers on
the kernel's carriers, and the coordinates. There is deliberately no parallel release-notes file. A second copy of the same
milestone would need keeping in step with the first, and this repository has already paid for that
lesson twice in one milestone — a class count of `930`, then `15 181`, each true when written and
false by the next merge, in documents nobody thought to re-measure.

`0.12.0` adds nothing of this line's own beyond the delta above: the records the milestone
introduced carry the `value` modifier here like every other carrier, and one allocation test is
excluded on this JDK (see [§The v0.12 merge-up](#the-v012-merge-up-the-base-is-not-where-git-looks-for-it)).

**`0.11.1` was the first version this line carried that the distributed one does not**, and its
entire content is [§JEP 401](#jep-401-the-carriers-are-value-classes-here) below: the kernel's
carriers became value classes. That section *is* the release note — the same reason there is no
`docs/release/v0.11.1-*.md`. Nothing else moved: no SPI type gained, lost or retyped a component, and
the distributed artifact stays at `0.11.0`, compiling the same sources without the modifier.

## How this line differs from `main`

| | `main` | `preview` (this branch) |
|---|---|---|
| JDK | 25 LTS | **newest, LTS or not** — JDK 28 EA today |
| Preview flag | main sources compile without it | `--enable-preview`, by definition |
| Concurrency | `core.concurrent.StructuredScope` (virtual threads + explicit `ScopedValue` carrier) | `StructuredTaskScope` |
| Artifact | `eu.exeris:*:0.12.0` | **`eu.exeris.preview:*:0.12.0`** — a distinct groupId, same version line |
| Distributed bytecode | major 69, **zero** preview-stamped | major 72, **1343 of 2549** preview-stamped — expected here |

Tracking the newest JDK is a **requirement, not an indulgence**: this line converges into an LTS, so
it has to have absorbed the API churn *before* that LTS lands, not after.

## Merge-up: the v0.11 review sweep (#324, #325, #326)

Carried up from `development/0.11.0`. Most of it is track-neutral — the RLS session-key fix, the S3
download clamp and HEAD/GET split, the cron step revert, `FlowMigrationState`'s payload cap, the two
arrow-switch conversions, the `queueWrite` ownership TCK, and the japicmp gate now asking source
compatibility as well as binary. Three items needed a decision, and they are the reason a merge-up on
this line is never a fast-forward:

- **`OutboxOrchestrator`'s swallowed loop failure applies here too, and by a different route.** The
  default line lost it through `StructuredScope.join()` being await-all. This line reaches the same
  place through `Joiner.allUntil(_ -> false)`, whose `join()` also returns normally on a failed
  subtask. The fix is ported against `Subtask.state()` rather than `ForkedTask.state()`; the
  mechanism differs, the hole did not.
- **`SubsystemOrchestrator`'s round fail-fast fix does NOT apply here.** It repaired a property the
  in-thread substitution lost. This line still forks with `StructuredTaskScope.open()`, whose default
  joiner cancels siblings on the first failure, so the property was never lost. Preview's shape kept.
- **`InMemoryEventBus`: mechanism kept, two fixes — and one of them is this line's alone.** Handlers
  still fork here. The interrupt path dropping already-collected handler failures was the same defect
  on both lines, so that carried. Running the default line's regression case here then reported
  "expecting code to raise a throwable": an `Error` out of a forked handler killed its subtask
  without the fork body's `catch (RuntimeException)` seeing it, `allUntil` returned normally, and
  `publishAndAwait` told the publisher delivery had succeeded. Fixed by inspecting `Subtask.state()`
  after `join()` — the same shape as the outbox fix above, found the same way. The two lines still
  differ in HOW the failure arrives: unwrapped on the distributed line, where dispatch is sequential
  and unwinds the publisher's own stack; suppressed inside `EventBusException` here, where it is
  aggregated. The case says so.

**`TckScope` is not carried.** It is the TCK's own copy of the same downgrade — the default line
needs a GA fork helper there because the TCK cannot depend on Core (the reactor cycle), and this line
has `StructuredTaskScope` directly. The merge brought it into 13 call sites across 10 files; nine
files took `preview`'s spelling back wholesale, `AbstractSecurityInterceptorTck` was converted by hand
because it also carries real new cases, and the class and its test are deleted here.

**Pre-existing on this line, not introduced by a merge-up:** the standalone architecture-guard
command (`.agents/references/build-and-ci.md`) (`mvn -pl exeris-kernel-tck -am -Dtest=ExerisArchitectureTest ... test`)
fails here with `[No Class Loaded]` — the guard's own non-vacuity assertion, reporting that ArchUnit
scanned nothing, because it cannot read class-file major 72. The full build excludes the guard on this
line, so it does not run there either: the Wall is verified on the development line, over the same
sources. Anyone following the default line's runbook here will read that failure as a boundary breach.

**Still to measure on JDK 28:** the bytecode row in the table above (`311 of 927`) predates this
merge and is stale by whatever it added. Recomputing it needs a JDK 28 build, which
this merge-up now has — but the figure is a release-time measurement and belongs with the next cut of
this line, not with a merge-up.

## What the first JDK 28 build already absorbed

The `StructuredTaskScope` API moved in four ways between JDK 26 and 28. Every one of them was found
by compiling, not by reading release notes:

1. **A third type parameter.** `StructuredTaskScope<T, R>` → `StructuredTaskScope<T, R, R_X extends Throwable>`,
   where `R_X` is what `join()` throws.
2. **`Joiner.awaitAll()` was removed.** "Await every subtask, failures included" is now
   `allUntil(_ -> false)`. Three test sites and three production sites used it.
3. **`FailedException` was removed**, replaced by `java.util.concurrent.ExecutionException`.
   `CoreFailurePolicyTckTest` caught the old type by name and stopped compiling.
4. **`join()`'s failure is now checked.** On 26 it threw the unchecked `FailedException`, so nothing
   declared or caught it; on 28 every `join()` site needs a `throws` or a `catch`. Twelve test sites
   plus `SubsystemOrchestrator`.

Point 4 is worth keeping in view, because it fixes something on this line too. On JDK 26 the unchecked
`FailedException` escaped `SubsystemOrchestrator.startParallel` entirely, which made that method's own
failure-collection block **unreachable** — a mandatory subsystem failure surfaced as a preview class
rather than the `BootstrapException` the contract names. The checked exception forces a catch, and the
catch restores the intended type. The default line reached the same outcome by a different route
(ADR-066 §2).

## Five gates cannot run here — and the reason is structural, not temporary

Three of the five read class files, and **class-file readers ship support after a JDK releases**. This
line tracks the newest JDK, usually while it is still EA. The two facts do not reconcile: by the time
a tool supports the JDK this branch is on, this branch has moved to the next one.

That was measured, not assumed. ArchUnit 1.4.2's shaded ASM knows class-file versions only up to
**V26**; even the newest ArchUnit reaches 27, and JDK 28 is major 72. JaCoCo **0.8.15** — a release
newer than the one the build pins — still fails with "Unsupported class file major version 72".

So the correct expectation is not "re-enable when the tool catches up" but **these gates are
unavailable on this line as a standing condition**. Each is recorded rather than quietly skipped:

- **PMD** (`pmd.skip` in the root POM). PMD 7.22.0 cannot parse JDK 28 class files — type resolution
  fails on `java/lang/String` itself. With types unresolved it reports ~20 false positives on SPI
  sources that are clean under the same PMD on JDK 25/26.
- **ArchUnit** — the Wall guard in `exeris-kernel-tck` and the driver-side suites in
  `exeris-kernel-community` (`KernelTierDirectionArchitectureTest`, `CommunitySchedulingArchitectureTest`,
  `KernelTierBanArchitectureTest`, and `JfrEventCatalogueCoverageTest`, which imports with ArchUnit to
  find every JFR event class). ArchUnit 1.4.2 imports **zero** classes at major 72. This was caught by
  the suites' own non-empty-analysis assertions (`verifyClassesArePresent`,
  `allThreeTiersAreOnTheAnalysisClasspath`), which exist precisely so an empty analysis can never pass
  as a green one.
- **Checkstyle** (`checkstyle.skip` in `exeris-kernel-spi`, `exeris-kernel-core`,
  `exeris-kernel-community`, `exeris-kernel-community-kafka` and `exeris-kernel-community-testkit` —
  **not** the root: `tck` and `diagnostics-cli` carry no `value` syntax and keep real Checkstyle
  coverage, verified in the build log). **This is the one this document previously
  singled out as unaffected** — "syntax-level and unaffected" — and JEP 401 falsified it. Checkstyle
  13.2.0's Java grammar does not know the `value` modifier and fails to *parse* the file: "no viable
  alternative at input 'value'", reported as a configuration error rather than a style finding.

  The skip started in two modules because only two carried the modifier. The full carrier sweep put
  it in three more, and that is a real cost, paid deliberately: PR #307 had gone out of its way to
  keep those modules gated. What makes it acceptable is the inheritance argument below, and only
  that — the same sources, minus the modifier, are fully Checkstyle-gated on `main`.

  It also **widens the rule rather than repeating it.** PMD, ArchUnit and JaCoCo fail on the class-file
  **major version**, so they break when this line bumps its JDK. Checkstyle fails on preview **source
  syntax**, so it breaks the moment this line uses a preview *language* feature at all — which is what
  the line exists to do. Tool lag reaches source-level tools too, not only bytecode readers.
- **JaCoCo** (`jacoco.skip` in the root POM). JaCoCo 0.8.14 fails report generation outright —
  "Unsupported class file major version 72" — on the first module it reaches, and would fail
  identically on every one. Unlike the other two this is not noise: it fails
  `mvn clean verify -P coverage`, which is precisely the command CI runs. Coverage floors are not
  abandoned; they are ratcheted per module and enforced on `main` over the same sources. What is lost
  here is the ability to *observe* coverage on the preview toolchain. For the same reason the root
  POM excludes every source from SonarCloud's coverage (`sonar.coverage.exclusions`): without a
  report, the quality gate's coverage condition reads 0% on all new code, which is a measurement of
  the missing tool, not of the code.

- **The javadoc gate** (`.github/workflows/javadoc.yml`, `branches-ignore: [preview]`). It is the
  shared `javadoc-gate` workflow, which provisions Temurin 25 and runs Checkstyle and doclint over the
  SPI and the TCK: it can neither compile `--release 28` nor parse the `value` modifier. The same
  sources are gated on `main`; a pull request into this branch does not run it.

**How this one was missed, and the rule it produced.** The first version of this branch reported
"`mvn clean install` green, 4123 tests" — true, and irrelevant, because CI runs
`mvn clean verify -P coverage` and `install` does not activate that profile. The JaCoCo failure was
invisible locally for exactly that reason. **Verify this line with the command CI runs, not a
neighbouring one**; the same slip produced two red gates on the default line's PR in the same week.

**Why the bar is not lowered:** all five gates' subject is identical on the two lines — the SPI /
Core / Community boundaries, the lint rules, and the coverage floors, over the same sources — and
`main` runs all five on JDK 25 LTS where the tools work.

**The permanence of the gap makes one constraint governing rather than advisory.** This line is
**never self-verifying** for boundaries, lint, or coverage; that verification is always inherited from
`main`. Inheriting is only sound while the two lines differ solely in the concurrency mechanism and
the build. **Keeping the delta small is therefore not a matter of taste — it is what makes this branch
verifiable at all.** Any structure added here that `main` does not have arrives with no boundary
guard, no lint and no coverage floor behind it, and nothing will say so.

The POM comment beside each skip carries the one command that re-tests the tool. Worth re-running at
each JDK bump — but expect the answer to stay "no" more often than not, for the reason above.

## Cutting a release on this line — and reopening it

The distributed line splits the two jobs across two branches: `main` carries release versions,
`development/*` carries the `-SNAPSHOT`. **This line has one branch doing both**, which is why the
reopen below is a step rather than an afterthought.

1. **Cut.** Bump the eleven reactor poms to the plain version, land it,
   then tag `preview/vX.Y.Z` on that commit. The `preview/` prefix is load-bearing: the SPI-diff gate
   selects its baseline by a strict `vMAJOR.MINOR.PATCH` match, and an unprefixed `v0.11.1` on this
   line would sort **above** the distributed line's `v0.11.0` and hand the GA baseline a tree that is
   not its ancestor.
2. **Reopen immediately.** Bump the same eleven poms to the next `-SNAPSHOT` in the *same* session
   as the cut. The Sonar analysis takes its version from the reactor, so no other file names it.

**Step 2 is not hygiene, and skipping it is silent.** The publish step fires on *every* push to this
branch (`.github/workflows/maven.yml`), GitHub Packages treats a release version as **immutable**, and
the step carries `continue-on-error: true` — deliberately, so a 409 on a re-run of an already-published
release cannot fail an unrelated merge. Put together: a branch left sitting at a plain version answers
every subsequent push with a swallowed 409. Nothing is published and nothing says so.

That is not hypothetical. `preview/v0.11.1` was cut at `673c0c2f` on 2026-08-13 and the branch then ran
**five commits past it** — the #336 merge-up, the doc corrections, the sonar version fix and two
dependabot bumps — with the poms still reading `0.11.1`. None of it was consumable, and the only way to
find that out was to read the workflow.

**`release.yml` is not this line's release path.** It publishes the distributed line to Maven
Central, provisions JDK 25, and its tag trigger accepts only a strict `vMAJOR.MINOR.PATCH` from
`main`. This line publishes through `maven.yml` to GitHub Packages. A `workflow_dispatch` dry run of
`release.yml` from this branch cannot compile `--release 28`, so it is not a check of anything here.

**Consumers depend on a cut, not on this branch.** `eu.exeris.preview:*:0.12.0` is what a preview
adopter pins; `0.13.2-SNAPSHOT` is what a local `mvn clean install` from this branch produces.

## Keeping this line in sync with `development/*`

Shared work lands on `development/*` first and reaches this branch by **merge-up**, not by a second
PR. Authoring twice is how `tools/spi-api-diff/spi-api-diff.sh` ended up with the same fix made
independently on both lines with different fallbacks, conflicting with itself.

Measured on the v0.11 merge-up: **13 conflicts, 35 files clean**, and every conflict was one or two
hunks. The resolution is mechanical, and `git rerere` records it:

| conflict group | resolution |
|---|---|
| the four concurrency sites + `CoreFailurePolicyTckTest` | keep this branch's — the two mechanisms are in direct opposition |
| root POM, `build-config` POM, both annotation processors and their tests, `maven.yml`, `spi-api-diff.sh` | keep this branch's — JDK level and toolchain |
| everything else | take the incoming side |

**The conflicts are the safe part. The hazard is what merges cleanly.** Two SPI javadocs arrived with
no conflict and were **false here**: `EventBus.publishAndAwait` claimed the in-memory binding runs
handlers on the calling thread, and `BootstrapPhase` claimed the orchestrator starts subsystems on the
booting thread. Both describe the default line. They have been rewritten to state the *contract* and
the constraint behind it rather than one line's mechanism, so they are now true on both — **`main`
should adopt the same wording**, at which point those two files stop conflicting forever.

Two standing costs, so neither is a surprise next time:
- `core/concurrent/StructuredScope` and its test are **deleted here** — they are the default line's
  downgrade artefact and would be dead code on a branch that uses `StructuredTaskScope`. The price is
  a modify/delete conflict on every future merge-up that touches them.
- `tools/preview-bytecode-scan/` is **kept, byte-identical to `main`'s, and deliberately unwired**
  here: it asserts zero preview bytecode, which is the exact inverse of this line's design. Identical
  files never conflict, which is why keeping it costs less than deleting it.

### The v0.12 merge-up: the base is not where git looks for it

`development/0.12.0` descends from `main`'s squash of v0.11.0, and that squash is not an ancestor of
this branch, so git computes the merge base as `v0.10.2` and replays all of 0.11 a second time:
**355 conflicted files**. Done in two merges instead:

1. **`development/0.11.0` first** — the tail this line had taken by squash (#327) but git still
   counted as unmerged. 19 conflicts, every one resolved to this branch's side; it records ancestry
   and carries the two v0.11.0 release-notes sections.
2. **`development/0.12.0` against `v0.11.0` as base.** The base is supplied by a *local* graft
   (`git replace --graft v0.11.0 <its parent> origin/development/0.11.0`) that exists only for the
   merge computation and is deleted afterwards — it is never pushed. **141 conflicted files**: 65 agent
   files, 11 poms, about 12 docs, 49 Java files with 54 hunks.

The table above gains three rows for this shape:

| conflict group | resolution |
|---|---|
| `.agents/`, `.claude/`, `.github/` agent files (the ADR-085 v2 schema) | take the incoming side; re-apply this line's statements to `AGENTS.md`, the branch policy and the tagged-gate runner; keep `jdk-and-preview-track.md` whole |
| a record declaration | this branch's `value` modifier on the incoming record, with the incoming Javadoc |
| Javadoc saying a carrier "can be migrated to a `value record` once JEP 401 is mainline" | rewrite: on this line it already is one |

**What merged cleanly and was wrong here**, found by the build and the sweeps below rather than by
the conflicts:

- **The GA line's fixture conversion.** Ten test fixtures moved to `TckScope`, three TLS fixtures to
  `BlockingPeerPair`, and `--enable-preview` left four poms and the benchmark harness. All reverted
  here; `TckScope`, `BlockingPeerPair` and `StructuredScope` stay deleted.
- **Imports removed by a clean hunk** while the conflict that used them kept this branch's body —
  a compile error, not a semantic one, but only a full compile shows it.
- **Two independent fixes of one race.** Both lines fixed the same check-then-stop race in
  `CommunityConnectionRefusalTest`, differently; the merge composed this branch's helper with the
  incoming body, which no longer declares the variable the helper reads. The incoming fix is taken.
- **A duplicated `<properties>` block** in a pom both sides had edited near the top.
- **22 new records without the modifier** — caught by the per-module value-carrier registry test,
  which is what it exists for.
- **An allocation measurement that depends on the JVM it shares.** `StreamResolutionMissAllocationTest`
  asserts a stream-route miss allocates zero bytes per call. On JDK 28 EA it reads a few bytes to a
  few dozen per call in most full Core runs and zero alone; on JDK 25 it is stable. Making `value`
  records identity again does not change that. Excluded in `exeris-kernel-core/pom.xml` with the
  re-enable check beside it; the contract is held on the development line.

The TCK now publishes its contract from `src/main` (incoming), so on this line the TCK's main sources
use `StructuredTaskScope` and its jar is preview-stamped, like every other module here.

**Always finish a merge-up by running `mvn clean verify -P coverage` — the command CI runs.** A clean
merge is not evidence of a correct one.

**Sweep the incoming delta, not the files you thought of.** The same miss happened three times on the
v0.11 merge-up — two SPI javadocs, then two subsystem docs, then two CHANGELOG bullets — and each time
the sweep was a grep over files chosen by hand, which is why each round found a different subset. The
check that catches all three looks at what the merge *brought in*:

```bash
git diff "$(git merge-base origin/preview HEAD)"..HEAD -- '*.md' '*.java' \
  | grep -nE '^\+.*(calling thread|booting thread|in-thread|`StructuredScope`|preview-clean)' \
  | grep -vE 'on the .0\.[0-9]+\.[0-9]+. artifact|distributed line|on .main.'
```

The first grep finds every added line that describes a mechanism; the second drops the ones already
qualified by line. Run it after every merge-up, before pushing. Verified against this milestone's
history: it flags both CHANGELOG bullets and both subsystem-doc sites that three hand-made sweeps
missed.

### The v0.13 merge-up: the release commit, merged directly

The v0.12 merge-up recorded `v0.12.0` as an ancestor, so git computes the base of a merge of the
v0.13.0 release commit (`main`'s squash of `development/0.13.0`) as `v0.12.0` itself: no graft. The
merge also records `v0.13.0` as an ancestor, and `development/1.0.0` descends from it, so the next
merge-up computes its base the same way. **32 conflicted files**: 11 poms (version only), 11 Java
files, 2 policies, 2 docs, 3 tool scripts, `maven.yml`, and the two `StructuredScope` files deleted
here (kept deleted; the GA line's change to them prunes its own task list, which this line does not
have).

| conflict group | resolution |
|---|---|
| a record the GA line extended | the incoming components with this branch's `value` modifier |
| `InMemoryEventBus.publishAndAwait` | this branch's fork-per-handler dispatch over the incoming isolation filter (`targets`, `match`), plus the `catch (Throwable)` that releases unreached wrappers, which the method's comment described and this branch lacked |
| `CoreFailurePolicyTckTest` | the incoming `bootCapturing` binding: the TCK obligation changed shape, and this branch's difference was a comment |
| `maven.yml` publish step | the incoming policy (a refusal fails on `main`, is tolerated elsewhere) with `preview` kept among the publishing refs |
| `spi-api-diff.sh` header | this branch's reason for deriving the release from the running JDK |

**What merged cleanly and was wrong here:**

- **`Http2Connection` forked response tasks into a `StructuredScope`.** Ported to `Http2StreamScope`
  over `StructuredTaskScope`: a joiner that records no subtask, so a long-lived connection holds only
  running tasks, and a `close()` that interrupts the registered task threads, joins and closes, since
  `StructuredTaskScope` cancels only through its joiner and refuses `close()` from an owner that never
  joined. The call sites are unchanged. Tasks inherit the frame loop's bindings at open, so the
  explicit carrier the GA line builds is not needed.
- **`BlockingPeerPair` is restored here**, reversing the v0.12 merge-up's deletion. It runs two
  platform threads under one deadline and depends on no scope type; its reason — two blocking FFM
  handshakes on virtual threads can deadlock a single carrier — holds on this line as much as on the
  GA one, and 0.13 made the TCK's own `TckTlsServerHandshake` depend on it.
- **`SubsystemOrchestrator` parallel start wrapped a `VirtualMachineError`.** A subtask carries it out
  of `doStart` unchanged; the join surfaced it as a bootstrap failure until `rethrowIfFatal` was
  applied to the subtask's exception.
- **`shutdown()` from `start()` deadlocked.** `BootSession` recognised the boot by thread identity, and
  here `start()` runs in a subtask. The boot now binds a `ScopedValue` to its session, which forked
  tasks inherit, so a stop requested from inside the boot returns at once on either line's mechanism.
- **20 new records without the modifier** — 6 in SPI, 10 in Core, 4 in Community — caught by the
  value-carrier registry tests and checked against the rubric below; none hits a disqualifier.
- **Two new ArchUnit suites**, `StableSignatureArchitectureTest` (TCK) and
  `KernelTierJfrArchitectureTest` (Community), import zero classes on JDK 28 and are excluded beside
  the existing four.
- **Child JVMs without `--enable-preview`**: `SyscallErrnoFreshJvmTest` and three new
  `DiagnosticsCliShadedJarIT` cases could not load a preview-stamped class.
- **The two `native-smoke` modules** arrived under `eu.exeris`; they carry `eu.exeris.preview` here.
  They build only under the opt-in `native` profile, and no GraalVM targets JDK 28.
- **Mechanism statements**: two paragraphs of `docs/subsystems/http.md` named the connection's
  `StructuredScope`, and an `EventBusZeroAllocTck` comment described in-thread dispatch; they now
  state what holds on both lines. ADR-101 keeps its decision text, which describes the distributed
  line: there `publishAndAwait` runs handlers on the calling thread. **On this line it forks one
  subtask per handler**, and since a subtask inherits the publisher's bindings, the ADR's conclusion
  — handlers observe every binding the publisher had — holds here too; only the subscription-order
  sequencing does not.

`EventBusZeroAllocTck`'s same-instance check asserts with `isSameAs` on `EventDescriptor`, a value
record here: it passes, but cannot tell an equal copy from the published instance on this line.

### The v0.13.2 merge-up: the patch releases, in one merge

`v0.13.2` contains `v0.13.1`, and `v0.13.0` is an ancestor here, so one merge of the v0.13.2 commit
brings both. **13 conflicted files, all poms**, on `<version>` and on `eu.exeris.preview` beside it.
No `preview/v0.13.0` is cut: the line goes from `0.12.0` to `0.13.2`.

**What merged cleanly and was wrong here:**

- **`close()` and `EventLoop.stop()` from a manual-commit Kafka handler deadlocked.** `KafkaEventEngine`
  recognised such a call by thread identity, and here `publishAndAwait` runs each handler in a subtask
  the loop thread is joining, so the call waited for the loop until its bound ran out. The loop now
  binds a `ScopedValue` that the subtasks inherit, as `BootSession` does, and either thread is
  recognised.
- **`KafkaManualCommitTest` and `CommunityKafkaRawRecordIT` asserted that handlers run on the poll
  thread.** Here they assert the subtasks; the contract, that the batch commit follows every handler,
  is unchanged. The second is tagged `integration`, so only the Kafka gate reaches it.
- **`CommunitySecuritySubsystemJwksTest` read a class through ArchUnit**, which imports nothing at major
  72. The one case that did so reads the method's code with `java.lang.classfile` here, so the check
  that the key set is built after the JFR warm-up still runs on this line.
- **Two new records without the modifier**: `CommunityJwksSettings` and `KafkaFramedTopics.Snapshot`.
  Neither hits a disqualifier; the `AtomicReference` that holds the snapshot is only read and set, so
  no comparison depends on its identity.
- **Mechanism statements** in `docs/subsystems/events.md` and the `KafkaEventEngine` Javadoc said that
  manual-mode handlers run on the loop thread. They now say that the loop waits for them. The v0.13.2
  release notes keep their text, which describes the distributed artifact.

## Still to do on this line

- **JEP 539 (Strict Field Initialization)** — now exercised, but only incidentally: every value class
  gets strict init, so the 159 carriers below carry it. Nothing here yet exercises it *deliberately*,
  and the two hand-written value classes were the only places it constrained anything.
- **A benchmark for the value carriers.** 159 are declared (below) and none is measured; the numbers
  need the benchmark harness and are deliberately post-cut. This document makes **no claim** about
  what value classes buy until one exists — and most of these carriers hold reference components,
  which will not flatten.
- **Coordinates for a preview RELEASE: decided at the 0.11.0 cut — a distinct groupId,
  `eu.exeris.preview:*`, with a *cut* carrying a plain version — `0.12.0` is the latest.** Between cuts
  the branch carries `-SNAPSHOT` (see [Cutting a release on this line](#cutting-a-release-on-this-line--and-reopening-it));
  the plain version belongs to the tag, not to the working branch. Opting in is therefore an
  explicit coordinate change, and the two lines never share a version axis to compete on. The version
  numbers advance independently: this line reached `0.11.1` for a change the distributed one does not
  carry.

  The hazard that forced the decision is real but narrower than this document first claimed. Measured
  on `maven-artifact` 3.9.16:

  ```
  ComparableVersion:  0.11.0-preview  >  0.11.0     and  >  0.10.2
  VersionRange     :  [0.11.0,) contains 0.11.0-preview  ->  true
  exact pin        :  <version>0.11.0</version>          ->  resolves to 0.11.0
  ```

  So an **exact pin is immune** — Maven never upgrades a pinned version. What `0.11.0-preview` under
  shared coordinates would have captured is narrower: a version **range**, `RELEASE`/`LATEST`
  resolution, and the `<release>` field of `maven-metadata.xml`, which makes update tooling report a
  "newer" version to mainline consumers. The earlier wording here — that it "would capture precisely
  the consumers who came for the preview-clean artifact" — overstated it, and that overstatement is
  what made this read as a blocker on every cut.

  It was still worth closing now rather than at the first Central deploy, and that is the actual
  reason: today both lines publish only to GitHub Packages, which nobody resolves without configuring
  it, so the exposure is theoretical. **Maven Central is where it stops being reversible** — a
  published version can never be replaced or withdrawn there. Changing coordinates today costs an
  edit to eleven poms; after a Central deploy it costs a groupId migration for every consumer.

## JEP 401: the carriers are value classes here

**159 carriers** — 157 `value record` and two hand-written `value class` (`RouteRequirement` in SPI,
`CoreSslHandles` in Core). Per module: SPI 79, Core 41, community 35, kafka 3, testkit 1. This is the
whole of the kernel's carrier surface; what is left out is left out for a stated reason, below.

This began as six, chosen because the repository already *claimed* they were Valhalla-ready and
converting them tested the claim rather than asserting a new one. The claim held, so the sweep
discharged it everywhere else.

### Two records are deliberately not value classes

- **`SubsystemTopologicalSorter.DependencyGraph`** — it would compile and run correctly as a value
  record. Its fields are final and nothing compares it with `==`. But `runKahnBfs` mutates the `Map`
  it holds, in place, during the sort, so the modifier would assert an immutability that is false.
  This is the one criterion below a compiler cannot check.
- **`RequiresRoleProcessor.MethodDescriptor`** in `exeris-kernel-build-config` — the annotation
  processor. Build tooling, not a runtime carrier, and never in scope.

The `AbstractLoanedBuffer` / `LoanedBuffer` family is **permanently** excluded rather than re-audited
each cycle: it has a mutable ref-count behind a `VarHandle`, registers with `Cleaner`, uses
`System.identityHashCode` as its forensic leak id, and is recycled by slab pools. It hits four
disqualifiers at once, and every one of them is load-bearing.

JFR event classes are excluded by construction, not judgement: they extend `jdk.jfr.Event`, and a
value class may extend only `Object` or an abstract value class.

### The rubric

Applied in order; first hit disqualifies. This is the reusable part — a reader deciding about a new
carrier needs this section and nothing else.

| # | Disqualifier | How to check it |
|:--|:--|:--|
| D0 | Not a carrier — not a `record`, or a `final class` with any non-final field | declaration site; a non-final field is a compile error under `value` |
| D1 | The type is used as a monitor | `grep -rhoE 'synchronized *\([^)]*\)' --include=*.java */src/main/java \| sort -u` — **enumerable once for the whole repo**, not per type |
| D2 | Reaches `WeakReference` / `Soft` / `Phantom` / `Cleaner` / `WeakHashMap` | one site repo-wide, in the buffer family |
| D3 | Reaches `System.identityHashCode` or `IdentityHashMap` | one site repo-wide, same family |
| D4 | Compared with `==` / `!=` | **exception**: `this == other` as a fast path inside the type's *own* `equals`/`compareTo` is fine — it becomes a deep compare that still implies `equals` |
| D5 | Is the **non-null expected value** of a reference CAS | the silent one; `compareAndSet(null, x)` is unaffected |
| D6 | Owns mutation machinery — `VarHandle` on its own field, pooling, `resetForReuse` | the buffer shape |
| D7 | `Serializable` and not a record | zero hits repo-wide |
| D8 | The *represented value* mutates in place — fields final, but a held object is mutated | the only judgement call |

**Not disqualifiers**, each compiled to confirm on 28-ea+10: a `MethodHandle`, `MemorySegment`,
`Arena` or `SymbolLookup` component; a live service, engine, handler or `Runnable` component; array
components; a ref-counted resource as a component; an `Object` component that is used as a monitor
*elsewhere*; generics; nesting inside an interface; implementing a sealed interface; a compact
constructor doing null-checks or defensive copies.

The three that look worst and are fine: `HttpRequest`/`HttpResponse`/`HttpEncodedBody` carry a
`LoanedBuffer`, `RequestPersistenceSession` carries a live JDBC connection, and `TlsContext` carries
the `Object` that `NativeTcpStreamPendingWrite` synchronizes on. In each case the *component* keeps
its identity and its lifecycle; only the carrier around it loses identity. Monitor-as-component is
not monitor-as-carrier.

**JEP 539 costs nothing on records.** Under `--enable-preview` on JDK 28 every record already adopts
strict field initialization, so `record` → `value record` adds no construction constraint whatsoever.
The burden falls only on hand-written classes: all fields final, every field assigned before any use
of `this`, no instance initializer block.

### Four semantics change, all silently

| | identity `record` | `value record` |
|:--|:--|:--|
| `a == b` for structurally equal | `false` | **`true`** — comparison is by value |
| `System.identityHashCode` differs | yes | **no** |
| `IdentityHashMap` holding two equal instances | size 2 | **size 1** |
| `compareAndSet(expected, x)`, `expected` non-null | succeeds only for *that instance* | **succeeds for any equal value** |

The fourth is the one this sweep added to the table, because it is the one that actually blocked a
conversion. `AtomicReference.compareAndSet` is specified against `==`, and on JDK 28 `Unsafe` takes a
substitutability path for value objects — verified in the JDK source and by execution. A CAS that
means *"only if nobody swapped this exact object"* silently degrades to *"only if the contents still
look like this"*. It does not throw and it does not warn.

`synchronized` on a statically value-typed expression is a **compile error**; on an `Object`-typed
reference holding a value it is a runtime `IdentityException`. Weak references and `Cleaner.register`
throw `IdentityException` too. Those are the loud ones — the table above is the dangerous half.

### Two identity dependencies were removed before the sweep

- **`FileSink`** compared queued events against a `POISON` sentinel with `!=`. Deleted rather than
  relocated: `close()` already clears `running` and the loop already knew how to stop. Removing it
  exposed that the drain-on-close contract, stated in the test class's own javadoc, was pinned by
  nothing — a writer discarding its entire backlog passed all 16 tests.
- **`CommunityRotatingKeySet`** used `compareAndSet` with a non-null expected value on `Generations`.
  Every write is inside `synchronized (refreshLock)` and there is no second writer, so the CAS always
  succeeded and would still succeed after conversion — it was not a live defect. It was a redundant
  CAS asserting an exclusivity witness that value semantics cannot provide.

### How the modifier is held in place

Per-carrier `ValhallaReadiness` blocks do not scale to 159, and a list of converted names is worse
than useless: it silently under-reports the moment someone forgets an entry. Each module has a
`ValhallaValueCarrierRegistryTest` stating the check in the strong direction instead — **every record
discovered in the module must be a value class** unless it appears in `IDENTITY_BY_DESIGN` with a
reason, and an excused record must still *be* an identity class, so the exclusion map cannot rot into
stale to-dos.

Non-vacuity is the point, and it is guarded three ways, because a reflective sweep that discovers
nothing passes every assertion made over it — which is exactly how `ExerisArchitectureTest` came to
inspect zero Core and Community classes while reporting green:

- a discovery floor per module, so a broken class-file walk reddens instead of passing;
- `isValue()` and `accessFlags()` asserted as two independent reads of the same bit (interfaces
  excluded — they are neither, and the first draft of this check got that wrong);
- JDK controls in both directions: `Integer` is a value class on this JDK, `String` is not.

Proven by mutation, in both directions: dropping `value` from `StreamId` reddens
`everyRecordIsAValueClass` naming the type, and adding `value` to `DependencyGraph` reddens
`excusedRecordsAreStillIdentityClasses` printing its stated reason back.

**Verified in the bytecode, with a control**, because compiling only proves the modifier parsed:
`ACC_IDENTITY` (0x0020, formerly `ACC_SUPER`) is clear on converted carriers across all three tiers
and **set** on `DependencyGraph`. The control is now that record — the previous version of this
document used `FlowSnapshot`, which this sweep converted.

The Core registry also pins **`ScopedValue.Carrier` as an identity class**. Nothing else does, and
`SubsystemOrchestrator:575` decides whether a provider contributed bindings by comparing two carriers
with `!=`. If a future JDK migrates `Carrier`, that probe silently reports "no bindings" and provider
wiring is dropped at boot with nothing thrown.

### What this sweep does not claim

**No benchmark.** 159 carriers are declared and none is measured. Most of them hold reference
components and will not flatten. This document still makes **no claim** about what value classes buy.

**The SPI compatibility gate was never in question, and that was checked rather than assumed.**
`spi.memory` is on the `stable` list and has carried a `value record` since #307 with
`spi-api-diff --fail-on-stable` green. JEP 401 is explicit that adding or removing `value` on a final
class with final fields is binary-compatible.

**One open question, recorded rather than closed.** `CommunityConnectionRefusalTest` failed three
times in seven runs on the sweep branch and zero times in two runs on the pre-conversion baseline.
The mechanism is a check-then-stop race in the test — `recordRefusal` increments the counter *before*
emitting the JFR event, and the test stopped the recording as soon as the counter moved. The test now
waits for the event; four consecutive clean runs followed. Whether the conversion widened that window
was not established: `emit()` reads five accessors off `TransportConfig`, a value class, in exactly
that gap, and a two-run baseline cannot separate that from machine load.
