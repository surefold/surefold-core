# 0325 — Check the same application graph after an edit

## Problem

With Kotlin/JVM 2.5 and 0027, an application can read a `Module` property
in another file on a fresh build. Edit only `run` and the checker sees the
compiled property without its initializer: a good build fails under `-Werror`.
Change only that initializer to require a missing key and the unchanged
application is not checked. `compileKotlin` passes until `surefoldWiring` runs.

## Not doing

No new DSL, cross-module source reading, IDE changes, runtime validation
changes or consumer pins. Do not silence unread graphs, defer errors to
`classes`, disable incremental compilation, backups or snapshots, or change
0315's architecture rules and baseline checks.

## Shape

For all supported Gradle Kotlin/JVM projects with `dev.surefold.wiring`,
editing either file must give the same diagnostic severity, message and
`file:line:col` location as fresh outputs, with no duplicate warnings and
no opt-in DSL:

```kotlin
// Provider.kt, given class Pump and class Missing
val provider: Module = single<Pump> { Pump() }
// App.kt
object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
```

During normal Kotlin analysis, the compiler plugin records per-file graph
facts (declared `Module` properties/functions, `SurefoldApp` roots with
source anchors, callable references, and unread reasons) from the existing
`Reader` pass. When a recompiled root references an unchanged provider
whose `fir` body is absent, the checker reads that symbol's committed fact
fragment instead of emitting a false `SUREFOLD_APP_UNREAD`.

One shared validation implementation checks merged facts (staging edits
plus unchanged committed fragments) against every affected root, including
unchanged roots, shared/transitive providers and changed constructors.
A `compileKotlin` completion gate enforces failure before the task
succeeds even when the root file was not recompiled, reporting the root's
`App.kt:line:col` location while leaving `surefoldWiring` intact.

State uses separate staging and committed files keyed by compilation-input
fingerprint and source content hashes. Additions, deletions, renames and
input changes invalidate affected keys; only a passing `compileKotlin`
publishes committed state. Failed builds, cache restores, or missing or
corrupt state never leave stale passes or reuse bad facts—they fall back
safely to fresh analysis. Genuine unread graphs still warn.

## Why this shape

Kotlin 2.5.0 exposes no supported public Gradle or compiler hook to add
unchanged source files into the IC dirty set before FIR analysis (the
STOP condition from original question 1). The alternative—disabling IC or
using unsupported compiler internals—breaks incremental builds or upgrades.
Extracting serializable facts from the existing `Reader` keeps one graph
semantics, uses only public `KotlinCompilerPluginSupportPlugin` options,
and preserves IC, backups, snapshots, `-Werror`, and 0315 checks.

Proposed target budgets for a 224-file project (not yet benchmarked):
`<=50ms` median overhead for unrelated edits, `<=500ms` for affected
edits. Reference baseline (`phase/verified.txt`): `tree` (2,459 lines)
runs `compileKotlin` IC in ~92–100ms vs ~516–524ms fresh; `Focus`
multi-file analysis took ~327–360ms.

## Stack

- [ ] **`spec-0325-graph-facts`** — Extract per-file fact fragments and
      one shared validator from `Reader`/`ApplicationChecker`.
      Done when: unit tests prove identical diagnostics, locations and
      unread reasons between direct FIR reads and merged fragments.
- [ ] **`spec-0325-graph-store`** — Staging/committed fact store with
      input fingerprint, add/delete/rename tracking, reverse-edge root
      selection, and safe fallback on missing, corrupt, failed or cached
      state.
      Done when: tests cover edits, additions, deletes, renames, shared
      providers, changed constructors, failed builds and cache restores.
- [ ] **`spec-0325-graph-gate`** — Wire committed facts via public
      plugin option and add the `compileKotlin` completion check for
      affected unchanged roots.
      Done when: TestKit proves fresh-build parity (severity, message,
      `file:line:col`, no duplicate warnings, class outputs, genuine
      unread warnings, 0315 violations and stale baselines) with IC,
      backups, snapshots, `-Werror`, and `surefoldWiring` intact.
- [ ] **`spec-0325-graph-bench`** — Benchmark 224-file unrelated and
      affected edits against the proposed `<=50ms` / `<=500ms` budgets.
      Done when: measured medians are recorded with IC and full baselines.

## Acceptance

```bash
./gradlew :surefold-app-gradle:test :surefold-app-compiler:test :surefold-arch-compiler:test
./gradlew build
```

## Open questions

Resolved by Matt, 29 December 2026:

1. If Kotlin provides no supported mechanism to analyse affected
   graph sources together, stop implementation for design and
   performance review. Do not use unsupported compiler internals.
   *(STOP triggered: no supported Kotlin 2.5 pre-analysis hook found;
   this revision is submitted for design and performance review.)*

2. Clean-build parity is automatic for all supported Surefold
   Kotlin/JVM projects. No consumer opt-in is required.

Incremental compilation, backups, snapshots and all existing
compiler checks must remain enabled.

3. Approved by Matt, 29 December 2026: **yes** — use the revised
   four-entry stack (`spec-0325-graph-facts`, `spec-0325-graph-store`,
   `spec-0325-graph-gate`, `spec-0325-graph-bench`), including cached
   graph information and the mandatory `compileKotlin` completion-gate
   check that emits the unchanged root's `App.kt:line:col` diagnostic
   on task failure (rather than inside `kotlinc`'s `MessageCollector`),
   and commit this spec locally on `main` before implementation.
   No publishing.
